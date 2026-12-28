package chromahub.rhythm.app.network

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.Locale

/** Cache only completed LRCLIB searches. An ambiguous nonempty reply is never a miss. */
internal class LyricSearch(private val clock: () -> Long = { System.nanoTime() / 1_000_000 }) {
    data class Key(val recording: List<Any?>, val artist: String, val title: String,
        val language: String = Locale.getDefault().toLanguageTag(), val version: Int = RecordingComparison.VERSION,
        val consent: Long = NetworkClient.revision)

    private data class Entry(val result: LrcLibLyrics?, val expires: Long)
    private val entries = LinkedHashMap<Key, Entry>()
    private val mutex = Mutex()

    fun clear() = synchronized(entries) { entries.clear() }

    suspend fun lookup(key: Key, refresh: Boolean, search: suspend (String, String) -> List<LrcLibLyrics>): LrcLibLyrics? =
        mutex.withLock {
            fun checkConsent() {
                if (key.consent != NetworkClient.revision) throw ProviderFailure(Block.DISABLED)
            }
            checkConsent()
            synchronized(entries) {
                if (refresh) entries.remove(key)
                entries[key]?.takeIf { it.expires > clock() }?.let { return it.result }
            }
            val names = RecordingComparison.variants(key.title)
            val artists = RecordingComparison.variants(key.artist)
            if (names.isEmpty() || artists.isEmpty()) throw ProviderFailure(Block.REJECTED)
            val queries = names.map { key.artist to it } + artists.map { it to key.title }
            var found: LrcLibLyrics? = null
            var candidates = false
            for ((credit, name) in queries.distinct().take(5)) {
                currentCoroutineContext().ensureActive()
                checkConsent()
                val results = search(credit, name).validated()
                candidates = candidates || results.isNotEmpty()
                found = RecordingComparison.lyrics(key.artist, key.title, results)
                if (found != null) break
            }
            currentCoroutineContext().ensureActive()
            checkConsent()
            if (found == null && candidates) throw ProviderFailure(Block.REJECTED)
            synchronized(entries) {
                if (entries.size >= 32) entries.remove(entries.keys.first())
                entries[key] = Entry(found, clock() + if (found == null) 60_000 else 900_000)
            }
            found
        }
}
