package chromahub.rhythm.app.infrastructure.service.player

import android.net.Uri
import androidx.core.net.toUri
import androidx.media3.common.MediaItem
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.IOException

/** Include prepared/paused sources whose underlying descriptor may already be closed.
 * Unknown local aliases (including document previews) conservatively block a write. */
@androidx.annotation.OptIn(UnstableApi::class)
internal object AudioLeases {
    // A stopped master retains its timeline solely to preserve occurrence identity.
    var stoppedMaster: androidx.media3.common.Player? = null
    private val loaded = mutableMapOf<Any, (String, String) -> Boolean>()
    private var writing = emptyList<Uri>()
    private val readers = mutableMapOf<DataSource, Uri>()

    fun register(owner: Any, check: (String, String) -> Boolean) { loaded[owner] = check }
    fun release(owner: Any) { loaded.remove(owner) }

    // Only a distinct, canonical audio row on the same volume rules out an alias.
    private fun overlaps(uri: Uri, target: Uri): Boolean {
        if (uri.scheme != "content") return uri.scheme == null || uri.scheme == "file"
        val row = uri.lastPathSegment?.toLongOrNull() ?: return true
        return row.toString() == target.lastPathSegment ||
            uri.toString() != target.toString().substringBeforeLast('/') + "/$row"
    }

    fun matches(item: MediaItem, id: String, locator: String): Boolean =
        item.mediaId == id || item.localConfiguration?.uri?.let { overlaps(it, locator.toUri()) } == true

    suspend fun <T> exclusive(id: String, locator: String, block: suspend () -> T): T =
        exclusive(mapOf(id to locator), block = block)

    suspend fun <T> exclusive(locators: Map<String, String>, awaitReaders: Boolean = false, block: suspend () -> T): T {
        require(locators.isNotEmpty())
        val targets = locators.values.map { it.toUri() }
        var acquired = false
        try {
            withContext(Dispatchers.Main.immediate) {
                val deadline = android.os.SystemClock.elapsedRealtime() + 5000
                while (!acquired) {
                    if (loaded.values.none { loaded -> locators.any { loaded(it.key, it.value) } }) {
                        synchronized(this@AudioLeases) {
                            if (writing.isEmpty() && readers.values.none { uri -> targets.any { overlaps(uri, it) } }) {
                                writing = targets
                                acquired = true
                            }
                        }
                    }
                    if (!acquired) {
                        check(awaitReaders && android.os.SystemClock.elapsedRealtime() < deadline) { "Local playback is still using audio" }
                        kotlinx.coroutines.delay(25)
                    }
                }
            }
            return block()
        } finally {
            if (acquired) synchronized(this) { writing = emptyList() }
        }
    }

    fun guard(factory: DataSource.Factory) = DataSource.Factory {
        val source = factory.createDataSource()
        object : DataSource by source {
            override fun open(dataSpec: DataSpec): Long {
                if (dataSpec.uri.scheme in listOf("content", "file", null)) synchronized(this@AudioLeases) {
                    if (writing.any { overlaps(dataSpec.uri, it) }) throw IOException("Audio publication in progress")
                    readers[this] = dataSpec.uri
                }
                return source.open(dataSpec)
            }

            override fun close() {
                try {
                    source.close()
                } finally {
                    synchronized(this@AudioLeases) {
                        readers.remove(this)
                    }
                }
            }
        }
    }
}
