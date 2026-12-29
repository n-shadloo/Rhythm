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
    private val loaded = mutableMapOf<Any, (String, String) -> Boolean>()
    private var writing: Uri? = null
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

    suspend fun <T> exclusive(id: String, locator: String, block: suspend () -> T): T {
        val target = locator.toUri()
        var acquired = false
        try {
            withContext(Dispatchers.Main.immediate) {
                check(loaded.values.none { it(id, locator) }) { "Remove the loaded song from playback first" }
                synchronized(this@AudioLeases) {
                    check(writing == null && readers.values.none { overlaps(it, target) }) { "Local playback is still using audio" }
                    writing = target
                    acquired = true
                }
            }
            return block()
        } finally {
            if (acquired) synchronized(this) { writing = null }
        }
    }

    fun guard(factory: DataSource.Factory) = DataSource.Factory {
        val source = factory.createDataSource()
        object : DataSource by source {
            override fun open(dataSpec: DataSpec): Long {
                if (dataSpec.uri.scheme in listOf("content", "file", null)) synchronized(this@AudioLeases) {
                    if (writing?.let { overlaps(dataSpec.uri, it) } == true) throw IOException("Audio publication in progress")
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
