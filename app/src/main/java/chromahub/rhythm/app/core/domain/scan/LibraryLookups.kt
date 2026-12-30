package chromahub.rhythm.app.core.domain.scan

import android.content.Context
import androidx.room.withTransaction
import chromahub.rhythm.app.core.domain.backup.sha256
import chromahub.rhythm.app.core.domain.backup.inspectArtwork
import chromahub.rhythm.app.core.domain.backup.inspectAudio
import chromahub.rhythm.app.features.local.data.database.LibraryLookup
import chromahub.rhythm.app.features.local.data.database.RhythmDatabase
import chromahub.rhythm.app.features.local.data.database.entity.AssetBinding
import chromahub.rhythm.app.features.local.data.database.entity.SongEntity
import chromahub.rhythm.app.features.local.data.database.entity.toSong
import chromahub.rhythm.app.features.local.data.repository.MusicRepository
import chromahub.rhythm.app.network.*
import chromahub.rhythm.app.shared.data.model.AppSettings
import chromahub.rhythm.app.shared.data.model.LyricOutcome
import chromahub.rhythm.app.shared.data.repository.historyHash
import com.google.gson.Gson
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File

private val gson = Gson()
private fun digest(vararg fields: Any?) = gson.toJson(fields).historyHash()

internal fun AppSettings.bulkEnabled(provider: String) = integrationsEnabled.value &&
    ProviderSettings.BULK in providers.choices.value && provider in providers.choices.value

internal fun AppSettings.sidecars(song: SongEntity): String {
    val file = File(song.path ?: return "")
    if (file.parentFile == null) return ""
    val custom = getSongCustomLrcFile(song.id)?.takeIf { File(it).name == it }
    val names = listOfNotNull(custom) + listOf("lrc", "elrc", "ttml", "srt", "xml", "txt").map {
        file.nameWithoutExtension + "." + it
    }
    return names.distinct().map { File(file.parentFile, it) }.filter {
        it.isFile && !java.nio.file.Files.isSymbolicLink(it.toPath())
    }.joinToString {
        val hash = if (it.canRead() && it.length() <= 2 * 1024 * 1024) runCatching { it.sha256() }.getOrDefault("unreadable") else "unreadable"
        it.name + ":" + hash
    }
}

private suspend fun RhythmDatabase.audioKey(binding: AssetBinding) =
    workDao().timing(binding.recordingId, binding.asset.sha256) ?: binding.asset.sha256

private fun AppSettings.inputs(song: SongEntity, audio: String, edit: Long, sidecars: String): List<LibraryLookup> {
    val identify = digest(audio, chromahub.rhythm.nativeaudio.NativeFingerprint.ALGORITHM, bulkEnabled(ProviderSettings.ACOUSTID))
    val text = digest(song.title, song.artist, song.album, song.albumId, song.duration)
    fun job(kind: String, hash: String) = LibraryLookup(song.id, kind, hash)
    return listOf(
        job("identify", identify),
        job("review", digest(identify, text, song.discNumber, song.trackNumber, bulkEnabled(ProviderSettings.MUSICBRAINZ))),
        job("cover", digest(audio, song.albumId, song.artworkUri, bulkEnabled(ProviderSettings.COVER))),
        job("lyrics", digest(audio, text, edit, sidecars, getSongCustomLrcFile(song.id), getSongLyricsPreference(song.id),
            lyricsSourcePreference.value, lyricsApiPriority.value, lyricsApiFallbackRetry.value, integrationsEnabled.value,
            lrclibApiEnabled.value, betterLyricsApiEnabled.value, lyricallyApiEnabled.value,
            ProviderSettings.BULK in providers.choices.value, RecordingComparison.VERSION))
    )
}

// Called inside inventory publication. Unchanged rows keep their receipts and retry budgets.
internal suspend fun RhythmDatabase.enrollLookups(
    settings: AppSettings, songs: List<SongEntity>, bindings: Map<String, AssetBinding>,
    sidecars: Map<String, String>, refresh: Boolean, verifiedSetup: Boolean = false, verifyOnly: Boolean = false
) {
    val dao = lookups()
    val now = System.currentTimeMillis()
    for (chunk in songs.chunked(200)) {
        val ids = chunk.map { it.id }
        val existing = dao.rows(ids).associateBy { it.recordingId to it.kind }
        val edits = dao.edits(ids).associate { it.recordingId to it.revision }
        val timings = workDao().timings(ids).associate { (it.id to it.digest) to it.original }
        val changed = chunk.flatMap { song ->
            val digest = bindings.getValue(song.id).asset.sha256
            val audio = timings[song.id to digest] ?: digest
            settings.inputs(song, audio, edits[song.id] ?: 0, sidecars[song.id].orEmpty())
        }.filter { row ->
            val old = existing[row.recordingId to row.kind]
            verifiedSetup || old?.input != row.input || old.state == "held" ||
                refresh && old.state in setOf("miss", "retry", "blocked") && old.afterMs <= now
        }
        val receipts = if (verifiedSetup) changed.map {
            it.copy(state = if (it.kind == "identify" || it.kind == "review") "excluded" else "local")
        } else changed
        if (verifyOnly) check(existing.values.toSet() == receipts.toSet())
        else if (receipts.isNotEmpty()) dao.put(receipts.filter { existing[it.recordingId to it.kind] != it })
    }
}

internal data class LookupResult(val state: String, val evidence: String? = null, val delay: Long = 0)

internal class LibraryLookups(
    private val context: Context, private val db: RhythmDatabase, private val settings: AppSettings
) {
    private val dao = db.lookups()
    private val repository by lazy { MusicRepository(context, db, settings) }

    companion object {
        private val lock = Mutex()
    }

    // There is one application process. A killed worker leaves its read-only request queued.
    // Publish only against the exact input, including permissions and local edits.
    suspend fun drain(limit: Int = 128, perform: suspend (LibraryLookup) -> LookupResult = ::lookup) = lock.withLock {
        val until = android.os.SystemClock.elapsedRealtime() + 240_000
        var count = 0
        while (count < limit) {
            val batch = dao.pending(System.currentTimeMillis())
            if (batch.isEmpty()) break
            for (job in batch) {
                currentCoroutineContext().ensureActive()
                if (count++ >= limit || android.os.SystemClock.elapsedRealtime() >= until) return@withLock
                if (job !in dao.rows(job.recordingId)) continue
                val consent = NetworkClient.revision
                val result = try {
                    perform(job)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: ProviderFailure) {
                    when (e.reason) {
                        Block.DISABLED, Block.CREDENTIAL, Block.RIGHTS -> LookupResult("blocked")
                        Block.REJECTED -> LookupResult("review")
                        else -> LookupResult("retry", delay = e.retryMs)
                    }
                } catch (_: SecurityException) {
                    LookupResult("blocked")
                } catch (_: Exception) {
                    LookupResult("retry")
                }
                currentCoroutineContext().ensureActive()
                val outcome = if (consent == NetworkClient.revision) result else LookupResult("held")
                val state = if (outcome.state == "retry" && job.attempts < 2) "queued" else outcome.state
                val delay = when (outcome.state) {
                    "miss" -> 60_000L
                    "retry" -> maxOf(outcome.delay, 30_000L shl job.attempts)
                    else -> 0L
                }
                suspend fun settle() = dao.settle(job.recordingId, job.kind, job.input, job.attempts, state,
                    System.currentTimeMillis() + delay, outcome.evidence)
                if (job.kind == "identify" && outcome.evidence != null) db.withTransaction {
                    if (settle() == 1) dao.revisit(job.recordingId)
                } else settle()
            }
        }
    }

    suspend fun complete() {
        while (true) {
            drain()
            val next = dao.next() ?: break
            if (next > System.currentTimeMillis()) break
        }
        // Deferred retries and review are visible to the caller. Never signal a
        // successful Refresh merely because nothing else can run immediately.
        check(dao.unsettled() == 0) { "Library work needs attention" }
    }

    private suspend fun lookup(job: LibraryLookup): LookupResult {
        val id = job.recordingId
        val binding = db.recordingDao().binding(id) ?: return LookupResult("held")
        val record = db.recordingDao().active(listOf(id)).singleOrNull() ?: return LookupResult("held")
        val song = record.song
        val sidecars = if (job.kind == "lyrics") settings.sidecars(song) else ""
        val input = settings.inputs(song, db.audioKey(binding), db.workDao().lyricRevision(id), sidecars)
        if (input.none { it.kind == job.kind && it.input == job.input }) return LookupResult("held")
        fun wifi() {
            settings.providers.connection(true, true)?.let { throw ProviderFailure(it) }
        }
        fun evidence(value: Any): LookupResult {
            val json = gson.toJson(value)
            require(json.toByteArray().size <= 512 * 1024)
            return LookupResult("review", json)
        }
        when (job.kind) {
            "identify" -> {
                val measured = LocalFingerprints.measure(context, db, binding)
                inspectAudio(context, db, settings, song)
                if (!settings.bulkEnabled(ProviderSettings.ACOUSTID)) return LookupResult("excluded")
                wifi()
                val fingerprint = measured?.let { AudioFingerprint(it.fingerprint, it.durationMs) }
                    ?: LocalFingerprints.read(context, song.toSong()) ?: return LookupResult("unsupported")
                val hits = NetworkClient.bulkAcoustId.lookup(fingerprint).hits
                return if (hits.isEmpty()) LookupResult("miss") else evidence(hits)
            }
            "review" -> {
                if (!settings.bulkEnabled(ProviderSettings.MUSICBRAINZ)) return LookupResult("excluded")
                val parent = dao.rows(id).single { it.kind == "identify" }
                if (parent.state == "queued") return LookupResult("retry", delay = parent.afterMs - System.currentTimeMillis())
                wifi()
                check(CurrentAsset(context, db).resolve(id, binding.version) != null)
                val hits = parent.evidence?.let { gson.fromJson(it, Array<AcoustIdHit>::class.java).toList() }
                val offers = NetworkClient.bulkReleases.lookup(song, binding.tagIds(), hits.orEmpty())
                return if (offers.isEmpty()) LookupResult("miss") else evidence(offers)
            }
            "cover" -> {
                val target = db.reviewTarget(context, id) ?: return LookupResult("held")
                if (target.manualArt || Field.FRONT in target.state.locked) return LookupResult("kept")
                check(CurrentAsset(context, db).readable(song.toSong()))
                inspectArtwork(context, song)
                if (!settings.bulkEnabled(ProviderSettings.COVER)) return LookupResult("local")
                val edition = db.confirmedEdition(record, binding.version) ?: return LookupResult("review")
                wifi()
                if (target.state.pending != null) return LookupResult("review")
                val front = NetworkClient.bulkCovers.front(edition)
                val offer = target.review(edition, listOf(edition), front)
                val review = offer.copy(offers = offer.offers.filter { it.field == Field.FRONT })
                if (review.offers.isNotEmpty()) db.withTransaction {
                    check(job in dao.rows(id) && settings.bulkEnabled(ProviderSettings.COVER))
                    check(db.decide(context, settings, target, review, emptyMap(), front))
                }
                return LookupResult("review")
            }
            "lyrics" -> {
                val result = repository.fetchLyrics(song.artist, song.title, id, song.toSong().uri,
                    settings.lyricsSourcePreference.value, localOnly = ProviderSettings.BULK !in settings.providers.choices.value) ?: return LookupResult("held")
                return LookupResult(when (result.outcome) {
                    LyricOutcome.ERROR, LyricOutcome.THROTTLED, LyricOutcome.OFFLINE, LyricOutcome.WAITING -> "retry"
                    LyricOutcome.ACCESS, LyricOutcome.RIGHTS -> "blocked"
                    LyricOutcome.DISABLED -> "excluded"
                    else -> result.outcome.name.lowercase()
                })
            }
            else -> error("Unknown lookup")
        }
    }
}

internal suspend fun RhythmDatabase.suggestions(settings: AppSettings, song: SongEntity): List<Edition>? {
    val binding = recordingDao().binding(song.id) ?: return null
    val key = settings.inputs(song, audioKey(binding), 0, "").single { it.kind == "review" }
    return lookups().rows(song.id).singleOrNull {
        it.kind == "review" && it.input == key.input && it.state == "review"
    }?.evidence?.let { gson.fromJson(it, Array<Edition>::class.java).toList() }
}
