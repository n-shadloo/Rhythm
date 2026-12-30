package chromahub.rhythm.app.infrastructure.service.player

import android.os.SystemClock
import android.util.Log
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import chromahub.rhythm.app.features.local.data.database.Listen
import chromahub.rhythm.app.features.local.data.database.ListenChange
import chromahub.rhythm.app.features.local.data.database.RhythmDatabase
import java.time.ZoneId
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** One FIFO across service lifetimes. Neither a saturated queue nor a failed commit can acknowledge a cutoff. */
internal class ListeningWriter(
    private val db: RhythmDatabase, previous: Job?, private val prepare: suspend () -> Unit = {},
    private val committed: (Listen, Long, Long) -> Unit = { _, _, _ -> }, private val report: (Boolean) -> Unit
) {
    private data class Request(
        val changes: List<ListenChange>, val ack: CompletableDeferred<Unit>? = null,
        val release: CompletableDeferred<Unit>? = null
    )

    private val pending = Channel<Request>(64)
    private val failure = AtomicReference<Exception>()
    val initial = CompletableDeferred<Listen?>()
    val finished = CompletableDeferred<Unit>()

    init {
        CoroutineScope(Dispatchers.IO).launch { drain(previous) }
    }

    private suspend fun drain(previous: Job?) {
        previous?.join()
        try {
            prepare()
            val dao = db.listeningDao()
            if (dao.interrupt() > 0) report(true)
            initial.complete(dao.latest())
        } catch (e: Exception) {
            fail(e)
            initial.complete(null)
        }
        for ((changes, ack, release) in pending) {
            try {
                failure.get()?.let { throw it }
                if (changes.isNotEmpty()) for (change in db.listeningDao().commit(changes)) {
                    val last = change.deltas.last()
                    try {
                        committed(change.listen, change.trackDuration, last.startMs + last.durationMs + last.clockShiftMs)
                    } catch (e: Exception) {
                        Log.w("ListeningWriter", "Playback reporting failed", e)
                    }
                }
                ack?.complete(Unit)
                release?.await()
            } catch (e: Exception) {
                fail(e)
                ack?.completeExceptionally(e)
            }
        }
        val error = failure.get()
        if (error == null) finished.complete(Unit) else finished.completeExceptionally(error)
    }

    private fun fail(error: Exception) {
        if (failure.compareAndSet(null, error)) {
            Log.e("ListeningWriter", "Listening checkpoint failed", error)
            report(false)
        }
    }

    fun offer(changes: List<ListenChange>) {
        if (changes.isNotEmpty() && failure.get() == null && pending.trySend(Request(changes)).isFailure) {
            fail(IllegalStateException("Listening backlog full"))
        }
    }

    fun barrier(release: CompletableDeferred<Unit>? = null): CompletableDeferred<Unit> {
        val ack = CompletableDeferred<Unit>()
        if (pending.trySend(Request(emptyList(), ack, release)).isFailure) {
            ack.completeExceptionally(IllegalStateException("Listening writer unavailable"))
        }
        return ack
    }

    fun close() = pending.close()
}

private fun MediaItem.listeningItem(): ListeningItem {
    val key = localConfiguration?.customCacheKey
    val binding = key?.takeIf { it.startsWith(ASSET_KEY) }?.removePrefix(ASSET_KEY)?.substringBefore('/')?.toLongOrNull()
    val namespace = when {
        binding != null -> "local"
        mediaId.startsWith("streaming://") || mediaId.contains("::") -> "streaming"
        localConfiguration?.uri?.scheme in setOf("http", "https", "streaming") -> "streaming"
        else -> "external"
    }
    val meta = mediaMetadata
    return ListeningItem(occurrence.orEmpty(), namespace, mediaId, binding, meta.title?.toString(),
        meta.artist?.toString(), meta.albumTitle?.toString())
}

internal class ListeningRecorder(
    private val db: RhythmDatabase, private val scope: CoroutineScope,
    installation: String, zone: ZoneId, prepare: suspend () -> Unit = {},
    committed: (Listen, Long, Long) -> Unit = { _, _, _ -> }, report: (Boolean) -> Unit
) {
    private val meter = ListeningMeter(installation, zone)
    private val writer = ListeningWriter(db, draining, prepare, committed, report)
    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    var queue: ServiceQueue? = null
    private var trackDuration = 0L
    private var generation = 0L
    private var source: Player? = null
    private var listener: Player.Listener? = null
    private var timer: Job? = null

    init {
        check(active == null)
        active = this
    }

    /** Observe only the raw master. An old listener may still be finishing an event batch on swap. */
    fun attach(player: Player, rebind: String? = null) {
        listener?.let { source?.removeListener(it) }
        val id = ++generation
        source = player
        val observer = object : Player.Listener {
            private var restart = false

            override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                restart = restart || reason == Player.MEDIA_ITEM_TRANSITION_REASON_REPEAT ||
                    reason == Player.MEDIA_ITEM_TRANSITION_REASON_AUTO
            }

            override fun onEvents(player: Player, events: Player.Events) {
                if (id != generation || player !== source) return
                if (events.containsAny(Player.EVENT_IS_PLAYING_CHANGED, Player.EVENT_MEDIA_ITEM_TRANSITION,
                        Player.EVENT_POSITION_DISCONTINUITY, Player.EVENT_PLAYBACK_STATE_CHANGED,
                        Player.EVENT_PLAYBACK_SUPPRESSION_REASON_CHANGED, Player.EVENT_PLAYER_ERROR,
                        Player.EVENT_PLAYBACK_PARAMETERS_CHANGED, Player.EVENT_PLAY_WHEN_READY_CHANGED)) {
                    val stopped = events.contains(Player.EVENT_PLAYBACK_STATE_CHANGED) &&
                        player.playbackState == Player.STATE_IDLE
                    sample(restart || stopped)
                    restart = false
                }
            }
        }
        listener = observer
        player.addListener(observer)
        sample(restart = id > 1 && rebind == null, rebind = rebind)
    }

    private fun sample(restart: Boolean = false, release: Boolean = false, rebind: String? = null): Long {
        val player = checkNotNull(source)
        val now = SystemClock.elapsedRealtime()
        val utc = System.currentTimeMillis()
        val ended = player.playbackState == Player.STATE_ENDED || player.playerError != null
        val item = if (ended) null else player.currentMediaItem?.listeningItem()
        val changes = meter.sample(generation, item, player.isPlaying && !release, now, utc, restart, rebind)
        writer.offer(changes.map { if (it.listen.ended) it.copy(trackDuration = trackDuration) else it })
        trackDuration = player.currentMediaItem?.mediaMetadata?.durationMs ?: player.duration.coerceAtLeast(0L)
        timer?.cancel()
        if (!release) meter.untilCheckpoint?.let { remaining ->
            timer = scope.launch {
                delay((now + remaining - SystemClock.elapsedRealtime()).coerceAtLeast(1))
                sample()
            }
        }
        return utc
    }

    val token get() = meter.token

    // Ignore transient empty/idle states while replacing the timeline. Both sides name the same operation.
    fun beforeRebind(operation: String) {
        sample(rebind = operation)
        generation++
    }

    suspend fun prior() = writer.initial.await()

    fun restore(item: MediaItem, prior: Listen?) {
        if (item.occurrence != null) meter.restore(item.listeningItem(), prior)
    }

    suspend fun cutoff(rebind: String? = null): Boolean {
        val id = generation
        sample(rebind = rebind)
        val token = meter.token
        writer.barrier().await()
        return generation == id && token == meter.token
    }

    fun release() {
        sample(release = true)
        generation++
        listener?.let { source?.removeListener(it) }
        source = null
        active = null
        draining = writer.finished
        writer.close()
    }

    companion object {
        fun current(db: RhythmDatabase) = active?.takeIf { it.db === db }
        private var active: ListeningRecorder? = null
        private var draining: CompletableDeferred<Unit>? = null

        /** Never wait for the recorder from inside a Room transaction it needs to finish. */
        suspend fun <T> withCutoff(db: RhythmDatabase, pin: suspend (Long?) -> T): T {
            val resume = CompletableDeferred<Unit>()
            try {
                val (ack, cutoff) = withContext(Dispatchers.Main.immediate) {
                    val recorder = active?.takeIf { it.db === db }
                    if (recorder == null) {
                        draining?.await()
                        null to null
                    } else {
                        val through = recorder.sample()
                        recorder.writer.barrier(resume) to through
                    }
                }
                ack?.await()
                return pin(cutoff)
            } finally {
                resume.complete(Unit)
            }
        }
    }
}
