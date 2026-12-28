package chromahub.rhythm.app.infrastructure.service.player

import android.content.Context
import android.net.Uri
import android.util.Log
import chromahub.rhythm.app.features.local.data.database.Listen
import chromahub.rhythm.app.features.streaming.di.StreamingMusicModule
import chromahub.rhythm.app.infrastructure.network.scrobble.MultiScrobblerManager
import chromahub.rhythm.app.shared.data.model.Song
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

internal fun Listen.shouldReport() = sequence == 1L || (ended && durationMs >= 3000L)

/** Called only on successful live inserts. Replays, reads and metadata edits have no reporting side effects. */
internal class ListeningReports(private val context: Context) {
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private var pending: Job? = null
    private val scrobbler by lazy { MultiScrobblerManager.getInstance(context) }

    fun send(listen: Listen, trackDuration: Long, utc: Long) {
        val start = listen.sequence == 1L
        if (!listen.shouldReport()) return
        val id = listen.mediaId
        val song = Song(id, listen.title.orEmpty(), listen.artist.orEmpty(), listen.album.orEmpty(),
            duration = trackDuration, uri = Uri.EMPTY)
        if (start) scrobbler.nowPlaying(song) else scrobbler.submit(song, listen.durationMs, utc)
        if (id.startsWith("streaming://") || id.contains("::")) {
            val before = pending
            pending = scope.launch {
                before?.join()
                try {
                    val repository = StreamingMusicModule.provideStreamingMusicRepository(context)
                    if (start) repository.reportPlaybackStart(id) else repository.reportPlaybackStop(id, listen.durationMs)
                } catch (e: Exception) {
                    Log.w("ListeningReports", "Playback report failed", e)
                }
            }
        }
    }
}
