package chromahub.rhythm.app.network

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.math.abs
import kotlin.math.roundToInt

/** One cache entry covers all spelling attempts for one recording and source. */
internal class LyricSearch(private val clock: () -> Long = { System.nanoTime() / 1_000_000 }) {
    data class Key(
        val recording: List<Any?>, val artist: String, val title: String,
        val language: String = "und", val version: Int = RecordingComparison.VERSION,
        val consent: Long = NetworkClient.revision, val album: String? = null,
        val durationMs: Long? = null, val titles: List<String> = emptyList(), val artists: List<String> = emptyList()
    ) {
        fun queries(): List<Pair<String, String>> {
            val names = RecordingComparison.variants(title, titles)
            val credits = RecordingComparison.variants(artist, artists)
            if (names.isEmpty() || credits.isEmpty()) throw ProviderFailure(Block.REJECTED)
            return (listOf(artist to title) + artists.zip(titles) +
                names.map { artist to it } + credits.map { it to title } +
                names.flatMap { name -> credits.map { it to name } }).distinct().take(9)
        }

        fun matches(row: LrcLibLyrics) =
            RecordingComparison.sameEdition(title, row.trackName) &&
                RecordingComparison.credits(artist).size == RecordingComparison.credits(row.artistName).size &&
                (titles + title).any { RecordingComparison.same(it, row.trackName) } &&
                (artists + artist).any { RecordingComparison.sameCredit(it, row.artistName) } &&
                (album == null || RecordingComparison.same(album, row.albumName)) &&
                (durationMs == null || durationMs > 0 && row.duration != null &&
                    row.duration > 0 && abs(row.duration * 1000 - durationMs) <= 2000)
    }

    private data class Entry(val result: LrcLibLyrics?, val expires: Long)
    private val entries = LinkedHashMap<Key, Entry>()
    private val mutex = Mutex()

    fun clear() = synchronized(entries) { entries.clear() }

    suspend fun lrclib(key: Key, refresh: Boolean, api: LRCLibApiService): LrcLibLyrics? =
        lookup(key, refresh, precise = {
            try {
                listOf(api.precise(key.title, key.artist, key.album, (requireNotNull(key.durationMs) / 1000.0).roundToInt()))
            } catch (failure: ProviderFailure) {
                if (failure.reason != Block.NOT_FOUND) throw failure
                emptyList()
            }
        }) { credit, name -> api.searchLyrics(trackName = name, artistName = credit) }

    suspend fun lookup(
        key: Key, refresh: Boolean, precise: (suspend () -> List<LrcLibLyrics>)? = null,
        search: suspend (String, String) -> List<LrcLibLyrics>
    ): LrcLibLyrics? = mutex.withLock {
        suspend fun checkConsent() {
            currentCoroutineContext().ensureActive()
            if (key.consent != NetworkClient.revision) throw ProviderFailure(Block.DISABLED)
        }
        checkConsent()
        synchronized(entries) {
            if (refresh) entries.remove(key)
            entries[key]?.takeIf { it.expires > clock() }?.let { return it.result }
        }
        val queries = key.queries()
        val matches = mutableListOf<LrcLibLyrics>()
        var found: LrcLibLyrics? = null
        var candidates = false
        for (index in (if (precise == null) 0 else -1) until queries.size) {
            checkConsent()
            val results = if (index < 0) checkNotNull(precise).invoke()
                else search(queries[index].first, queries[index].second)
            checkConsent()
            candidates = candidates || results.isNotEmpty()
            matches += results.validated().filter(key::matches)
            if (matches.map { RecordingComparison.key(it.albumName) }.distinct().size > 1) {
                throw ProviderFailure(Block.REJECTED)
            }
            val instrumental = matches.filter { it.instrumental == true }
            if (instrumental.isNotEmpty()) {
                if (key.album == null || key.durationMs == null || matches.any { it.hasLyrics() || it.instrumental != true })
                    throw ProviderFailure(Block.REJECTED)
                found = instrumental.first()
                break
            }
            found = RecordingComparison.lyrics(key.artist, key.title, matches.mapIndexed { index, row ->
                row.copy(id = index, artistName = key.artist, trackName = key.title)
            }, key.language, key.durationMs?.div(1000.0))?.let { best ->
                val source = matches[best.id]
                best.copy(id = source.id, artistName = source.artistName, trackName = source.trackName)
            }
            if (found?.hasSyncedLyrics() == true) break
        }
        checkConsent()
        if (found == null && candidates) throw ProviderFailure(Block.REJECTED)
        synchronized(entries) {
            if (entries.size >= 32) entries.remove(entries.keys.first())
            entries[key] = Entry(found, clock() + if (found == null) 60_000 else 900_000)
        }
        found
    }
}
