package chromahub.rhythm.app.network

import androidx.annotation.Keep
import chromahub.rhythm.app.features.local.data.database.entity.SongEntity
import com.google.gson.GsonBuilder
import com.google.gson.JsonObject
import com.google.gson.Strictness
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.ResponseBody
import retrofit2.Retrofit
import retrofit2.http.GET
import retrofit2.http.Url
import java.time.LocalDate
import java.time.YearMonth
import kotlin.math.abs

internal val mbid = Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")
internal data class TagIds(val recording: String? = null, val release: String? = null, val track: String? = null)

@Keep
internal data class Credit(val id: String, val name: String, val join: String, val aliases: List<String>)

@Keep
internal data class Edition(
    val recording: String, val release: String, val group: String?, val track: String,
    val title: String, val aliases: List<String>, val artists: List<Credit>,
    val album: String, val albumArtists: List<Credit>, val country: String?, val edition: String?,
    val date: String?, val firstDate: String?, val disc: Int, val position: Int, val number: String?,
    val duration: Long?, val genres: List<String>, val sources: List<String>, val fetched: Long
)

private interface BrainzApi {
    @GET suspend fun get(@Url url: String): ResponseBody
}

private val json = GsonBuilder().setStrictness(Strictness.STRICT).create()
private fun JsonObject.text(key: String): String? = get(key)?.takeUnless { it.isJsonNull }?.let {
    require(it.isJsonPrimitive && it.asJsonPrimitive.isString)
    it.asString.trim().takeIf(String::isNotEmpty)?.also { value ->
        require(value.length <= 512 && value.none { c -> c.isISOControl() || c in '\u202a'..'\u202e' })
    }
}
private fun JsonObject.id() = requireNotNull(text("id")).also { require(it.matches(mbid)) }
private fun JsonObject.rows(key: String) = getAsJsonArray(key)?.map { it.asJsonObject }.orEmpty()
private fun JsonObject.names() = rows("aliases").take(8).mapNotNull { it.text("name") }
private fun JsonObject.credits() = rows("artist-credit").also { require(it.size <= 32) }.map {
    val artist = it.getAsJsonObject("artist")
    val name = it.text("name") ?: requireNotNull(artist.text("name"))
    Credit(artist.id(), name, it["joinphrase"]?.asString.orEmpty().also { join -> require(join.length <= 64) },
        (listOfNotNull(artist.text("name")) + artist.names()).distinct() - name)
}

private fun JsonObject.date(key: String) = text(key)?.takeIf {
    it.matches(Regex("[1-9][0-9]{3}(-[0-9]{2}(-[0-9]{2})?)?")) && runCatching {
        if (it.length == 10) LocalDate.parse(it)
        if (it.length == 7) YearMonth.parse(it)
        Unit
    }.isSuccess
}

private fun JsonObject.lengthMs() = get("length")?.takeUnless { it.isJsonNull }?.asLong?.takeIf { it in 1..86400000 }

private fun String.usable() = length in 1..160 && RecordingComparison.key(this) !in
    setOf("", "unknown", "<unknown>", "unknown artist", "unknown title") &&
    !contains('/') && !contains('\\') && none(Char::isISOControl)

internal fun recordingQueries(song: SongEntity, titles: List<String>, artists: List<String>): List<String> {
    fun variants(name: String, aliases: List<String>) =
        (listOf(name) + aliases.take(3) + RecordingComparison.variants(name.take(160)))
            .filter { it.usable() }.distinctBy { it.lowercase() }
    val names = variants(song.title, titles)
    val credits = variants(song.artist, artists)
    fun quote(value: String) = "\"" + value.replace("\"", "\\\"") + "\""
    val duration = song.duration.takeIf { it in 2001..86400000 }
    return names.flatMap { title ->
        credits.ifEmpty { listOf("") }.take(2).map { artist ->
            buildString {
                append("(recording:${quote(title)} OR alias:${quote(title)})")
                if (artist.isNotEmpty()) append(" AND artist:${quote(artist)}")
                if (duration != null) append(" AND dur:[${duration - 2000} TO ${duration + 2000}]")
            }
        }
    }.distinct().take(3)
}

/** At most three searches, three recordings, five releases and two artist alias lookups. Search rank is only a lead. */
internal class ReleaseLookup(client: OkHttpClient) {
    private val api = Retrofit.Builder().baseUrl("https://musicbrainz.org/").client(client)
        .build().create(BrainzApi::class.java)
    private val lock = Mutex()
    private class Entry(val value: JsonObject, val time: Long, val generation: Long)
    private val cache = LinkedHashMap<String, Entry>()

    suspend fun lookup(
        song: SongEntity, ids: TagIds = TagIds(), hits: List<AcoustIdHit> = emptyList(),
        titles: List<String> = emptyList(), artists: List<String> = emptyList()
    ): List<Edition> {
        val generation = NetworkClient.revision
        fun consent() {
            if (generation != NetworkClient.revision) throw ProviderFailure(Block.DISABLED)
        }
        suspend fun request(path: String, query: String? = null): JsonObject? = lock.withLock {
            consent()
            val url = "https://musicbrainz.org/ws/2/$path".toHttpUrl().newBuilder()
                .addQueryParameter("fmt", "json").apply {
                    if (query != null) {
                        addQueryParameter("limit", "5")
                        addQueryParameter("query", query)
                    } else {
                        val inc = when (path.substringBefore('/')) {
                            "artist" -> "aliases"
                            "recording" -> "releases+artist-credits+aliases+genres"
                            else -> "recordings+artist-credits+release-groups+genres"
                        }
                        addEncodedQueryParameter("inc", inc)
                    }
                }.build().toString()
            val cached = cache[url]
            if (cached != null && cached.generation == generation &&
                System.nanoTime() - cached.time in 0..300_000_000_000L) return@withLock cached.value
            val result = try {
                api.get(url).use { json.fromJson(it.string(), JsonObject::class.java) }
            } catch (failure: ProviderFailure) {
                if (failure.reason == Block.NOT_FOUND) return@withLock null
                throw failure
            }
            consent()
            require(result != null && !result.has("error"))
            if (query == null) require(result.id() == path.substringAfter('/'))
            else require(result.has("recordings"))
            if (cache.size >= 16) cache.remove(cache.keys.first())
            cache[url] = Entry(result, System.nanoTime(), generation)
            result
        }

        try {
            val leads = linkedMapOf<String, MutableSet<String>>()
            fun lead(id: String, source: String) {
                if (id.matches(mbid)) leads.getOrPut(id) { linkedSetOf() }.add(source)
            }
            ids.recording?.let { lead(it, "Recording tag") }
            hits.forEach { hit -> hit.recordingIds.forEach { lead(it, "AcoustID ${hit.trackId} · ${hit.score}") } }
            val releaseIds = linkedSetOf<String>()
            ids.release?.takeIf { it.matches(mbid) }?.let(releaseIds::add)
            val loneTrack = ids.track?.takeIf { it.matches(mbid) && leads.isEmpty() && releaseIds.isEmpty() }
            if (loneTrack != null) {
                val matches = request("recording", "tid:$loneTrack")?.rows("recordings").orEmpty()
                matches.take(3).forEach { lead(it.id(), "Track ID search") }
            } else if (leads.isEmpty() && releaseIds.isEmpty()) {
                val ranked = linkedMapOf<String, Int>()
                for (query in recordingQueries(song, titles, artists)) {
                    val matches = request("recording", query)?.rows("recordings").orEmpty().take(5)
                    for (record in matches) {
                        val title = record.text("title")
                        val artist = record.credits().joinToString("") { it.name + it.join }
                        val score = listOf(
                            (titles + song.title).any { RecordingComparison.same(it, title) },
                            (artists + song.artist).any { RecordingComparison.sameCredit(it, artist) },
                            record.lengthMs()?.let { abs(it - song.duration) <= 2000 } == true
                        ).count { it }
                        ranked[record.id()] = maxOf(ranked[record.id()] ?: 0, score)
                    }
                    if (ranked.values.count { it == 3 } == 1) break
                }
                ranked.entries.sortedByDescending { it.value }.forEach { lead(it.key, "Text search") }
            }
            val recordings = linkedMapOf<String, JsonObject>()
            for (id in leads.keys.take(3)) {
                val recording = request("recording/$id") ?: continue
                recordings[id] = recording
            }
            val releases = recordings.values.map { recording ->
                recording.rows("releases").filterNot { it.text("status") == "Pseudo-Release" }
                    .sortedByDescending { RecordingComparison.same(song.album, it.text("title")) }
            }
            // Interleave recording families so a heavily reissued master cannot consume every slot.
            repeat(5) { index -> releases.forEach { it.getOrNull(index)?.id()?.let(releaseIds::add) } }
            val editions = mutableListOf<Edition>()
            for (id in releaseIds.take(5)) {
                val release = request("release/$id") ?: continue
                if (release.text("status") == "Pseudo-Release") continue
                val group = release.getAsJsonObject("release-group")
                media@ for (medium in release.rows("media")) for (track in medium.rows("tracks")) {
                    if (loneTrack != null && track.id() != loneTrack) continue
                    val linked = track.getAsJsonObject("recording")
                    val key = linked.id()
                    val recording = recordings[key] ?: linked
                    val title = track.text("title") ?: requireNotNull(linked.text("title"))
                    if (key !in leads && (leads.isNotEmpty() || (track.id() != ids.track &&
                            !RecordingComparison.same(song.title, title)))) continue
                    val sources = leads[key].orEmpty().toMutableList()
                    if (id == ids.release) sources.add("Release tag")
                    if (track.id() == ids.track) sources.add("Track tag")
                    val artistsOnTrack = track.credits().ifEmpty { recording.credits() }
                    val genres = recording.rows("genres").filter { it["count"]?.asInt?.let { n -> n > 0 } != false }
                        .mapNotNull { it.text("name") }.distinctBy { it.lowercase() }.take(10)
                    editions += Edition(key, id, group?.id(), track.id(), title,
                        (recording.names() + listOfNotNull(recording.text("title"))).distinct() - title,
                        artistsOnTrack, requireNotNull(release.text("title")), release.credits(),
                        release.text("country"), release.text("disambiguation"), release.date("date"),
                        group?.date("first-release-date"), medium["position"].asInt.also { require(it in 1..999) },
                        track["position"].asInt.also { require(it in 1..999) }, track.text("number"),
                        track.lengthMs() ?: recording.lengthMs(), genres, sources, System.currentTimeMillis())
                    if (editions.size == 20) break@media
                }
                if (editions.size >= 20) break
            }
            currentCoroutineContext().ensureActive()
            consent()
            val aliases = mutableMapOf<String, List<String>>()
            suspend fun enrich(credits: List<Credit>, local: String?): List<Credit> {
                if (local.isNullOrBlank()) return credits
                val parts = local.split(';').flatMap(RecordingComparison::credits)
                return credits.mapIndexed { i, credit ->
                    val part = parts.getOrNull(i) ?: return@mapIndexed credit
                    if ((credit.aliases + credit.name).any { RecordingComparison.same(part, it) }) return@mapIndexed credit
                    if (credit.id !in aliases && aliases.size < 2) {
                        aliases[credit.id] = request("artist/${credit.id}")?.names().orEmpty()
                    }
                    credit.copy(aliases = (credit.aliases + aliases[credit.id].orEmpty()).distinct())
                }
            }
            return editions.distinctBy { it.track }.map {
                it.copy(artists = enrich(it.artists, song.artist), albumArtists = enrich(it.albumArtists, song.albumArtist))
            }
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (_: RuntimeException) {
            throw ProviderFailure(Block.MALFORMED)
        }
    }
}
