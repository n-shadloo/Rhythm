package chromahub.rhythm.app.infrastructure.service.player

import android.content.Context
import android.os.Bundle
import android.util.Log
import androidx.media3.session.SessionError
import androidx.media3.session.SessionResult
import com.google.common.util.concurrent.ListenableFuture
import com.google.common.util.concurrent.SettableFuture
import androidx.media3.common.MediaItem
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import chromahub.rhythm.app.core.domain.scan.CurrentAsset
import chromahub.rhythm.app.features.local.data.database.PlaybackCheckpoint
import chromahub.rhythm.app.features.local.data.database.RhythmDatabase
import chromahub.rhythm.app.features.local.data.database.entity.toSong
import chromahub.rhythm.app.features.local.data.repository.SavedLibrary
import chromahub.rhythm.app.shared.data.model.AppSettings
import chromahub.rhythm.app.shared.data.model.Song
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Player callbacks run on main. Only acknowledged service timelines can replace the durable queue. */
@UnstableApi
internal class ServiceQueue(
    private val context: Context,
    private val scope: CoroutineScope,
    private val activePlayer: () -> ExoPlayer,
    private val db: RhythmDatabase = RhythmDatabase.getInstance(context),
    private val settings: AppSettings = AppSettings.getInstance(context),
    private val listening: ListeningRecorder,
    private val cancelPreload: () -> Unit
) {
    private val library = SavedLibrary(context, settings, db)
    private val player get() = activePlayer()
    private val lock = Mutex()
    private var revision = 0L
    private var checkpoint: PlaybackCheckpoint? = null
    private var restored: SavedQueue? = null
    private var manualShuffle = false
    private var missing = emptySet<String>()
    private var wasLive = false
    private var applying = false

    fun observe() {
        scope.launch {
            settings.queuePersistenceEnabled.collect {
                try {
                    lock.withLock { checkpoint = library.load() }
                } catch (e: Exception) {
                    Log.e("ServiceQueue", "Playback checkpoint unavailable", e)
                    return@collect
                }
                if (it && player.mediaItemCount > 0) capture()
            }
        }
        scope.launch {
            db.invalidationTracker.createFlow("personal_bindings", "personal_recordings").collect {
                runCatching { rebind() }.onFailure { Log.w("ServiceQueue", "Cannot refresh queue", it) }
            }
        }
    }

    private fun items() = List(player.mediaItemCount) { player.getMediaItemAt(it) }

    private fun apply(items: List<MediaItem>, index: Int, position: Long, order: IntArray?) {
        applying = true
        try {
            cancelPreload()
            player.setMediaItems(items, index, position)
            if (order != null) player.setShuffleOrder(RhythmShuffleOrder(order))
            player.prepare()
        } finally {
            applying = false
        }
    }

    private suspend fun rebind() {
        val retired = db.playlistState().deleted().toSet()
        if (retired.isNotEmpty()) {
            lock.withLock {
                val row = library.load()
                if (row != checkpoint) {
                    checkpoint = row
                    restored = row.payload?.let(SavedQueue::decode)
                    missing = missing.intersect(restored?.slots.orEmpty().map { it.token }.toSet())
                }
            }
            val remove = items().indices.filter { player.getMediaItemAt(it).mediaId in retired }
            if (remove.isNotEmpty()) {
                cancelPreload()
                // Removing by descending index preserves duplicate survivors and the live playhead.
                // Media3 advances the current item using the active shuffle order.
                for (index in remove.asReversed()) player.removeMediaItem(index)
                capture()
            }
        }
        val before = items()
        if (before.isEmpty()) return
        val catalog = db.recordingDao().revision()
        val next = db.resolveQueue(before)
        val live = items()
        if (before != live || before.indices.any { before[it].occurrence != live[it].occurrence }) return
        if (before.indices.none { before[it].localConfiguration != next[it].localConfiguration }) return
        val master = player
        val index = master.currentMediaItemIndex
        val operation = java.util.UUID.randomUUID().toString()
        if (!listening.cutoff(operation) || db.recordingDao().revision() != catalog) return
        if (master !== player || index != player.currentMediaItemIndex || items() != before ||
            before.indices.any { before[it].occurrence != player.getMediaItemAt(it).occurrence }) return
        listening.beforeRebind(operation)
        try {
            apply(next, index, player.currentPosition, player.shuffleIndices())
        } finally {
            listening.attach(master, operation)
        }
        capture()
    }

    fun restoreReply(): ListenableFuture<SessionResult> {
        val response = SettableFuture.create<SessionResult>()
        scope.launch {
            try {
                response.set(SessionResult(SessionResult.RESULT_SUCCESS, restore()))
            } catch (e: Exception) {
                Log.e("ServiceQueue", "Queue restoration declined", e)
                response.set(SessionResult(SessionError.ERROR_INVALID_STATE))
            }
        }.invokeOnCompletion { if (!response.isDone) response.cancel(false) }
        return response
    }

    suspend fun restore(): Bundle = lock.withLock {
        val expected = revision
        val row = library.load()
        checkpoint = row
        var applied = false
        if (player.mediaItemCount == 0 && !wasLive && settings.queuePersistenceEnabled.value) {
            val queue = row.payload?.let(SavedQueue::decode)
            if (queue != null) {
                val songs = db.songDao().getSongsByIds(queue.slots.map { it.id }).map { it.toSong() }
                val available = db.recordingDao().playable(songs.filter { it.isCatalogItem() }.map { it.id })
                    .mapTo(hashSetOf()) { it.song.id }
                val byId = songs.filter { it.id in available || !it.isCatalogItem() }.associateBy { it.id }
                val present = queue.playable(byId.keys)
                if (present != null) {
                    val ranks = present.original.withIndex().associate { it.value to it.index }
                    val media = db.resolveQueue(present.slots.map {
                        byId.getValue(it.id).queueItem(it.token, present.source, ranks[it.token] ?: -1)
                    })
                    val current = byId.getValue(present.slots[present.index].id)
                    if (current.isCatalogItem()) checkNotNull(CurrentAsset(context, db).resolve(current.id))
                    val indices = present.slots.withIndex().associate { it.value.token to it.index }
                    val order = present.traversal.takeIf { it.isNotEmpty() }?.map { indices.getValue(it) }?.toIntArray()
                    val prior = listening.prior()?.takeIf { it.token == present.listenToken }
                    if (db.savedStateDao().checkpoint() == row && expected == revision && !wasLive &&
                        settings.queuePersistenceEnabled.value && settings.queueEpoch == row.epoch &&
                        player.mediaItemCount == 0) {
                        missing = queue.slots.filterNot { it.id in byId }.mapTo(hashSetOf()) { it.token }
                        restored = queue
                        manualShuffle = present.shuffle && order == null
                        wasLive = true
                        player.pause()
                        player.repeatMode = present.repeat
                        player.shuffleModeEnabled = order != null
                        listening.restore(media[present.index], prior)
                        apply(media, present.index, present.position, order)
                        applied = true
                    }
                }
            }
        }
        Bundle().apply {
            putBoolean("restored", applied)
            putLong("revision", revision)
            putString(OCCURRENCE, player.currentMediaItem?.occurrence)
            putString(SOURCE, player.currentMediaItem?.mediaMetadata?.extras?.getString(SOURCE))
            putBoolean("manual", !player.shuffleModeEnabled && manualShuffle)
        }
    }

    private fun originalIndex(item: MediaItem): Int =
        item.mediaMetadata.extras?.getInt(ORIGINAL_INDEX, -1)?.takeIf { it >= 0 } ?: Int.MAX_VALUE

    fun manualShuffle(token: String?, enabled: Boolean, reorder: Boolean): Boolean {
        if (token == null || token != player.currentMediaItem?.occurrence || player.shuffleModeEnabled) return false
        manualShuffle = enabled
        if (reorder) {
            // Keep the current window intact, including its position and any identical neighbours already played.
            val start = player.currentMediaItemIndex + 1
            val upcoming = items().drop(start)
            val next = if (enabled) upcoming.shuffled() else upcoming.sortedBy(::originalIndex)
            if (upcoming.map { it.occurrence } != next.map { it.occurrence }) {
                cancelPreload()
                player.replaceMediaItems(start, player.mediaItemCount, next)
            }
        }
        capture()
        return true
    }

    fun capture(final: Boolean = false) {
        if (applying) return
        val items = items()
        if (items.isEmpty() && !wasLive) return
        wasLive = true
        val serial = ++revision
        val epoch = settings.queueEpoch
        if (!settings.queuePersistenceEnabled.value) return
        val index = player.currentMediaItemIndex
        val queue = if (items.isEmpty()) null else {
            if (index !in items.indices || items.any { it.occurrence == null ||
                    it.mediaMetadata.extras?.getBoolean(EPHEMERAL) == true }) return
            val slots = items.map { QueueSlot(checkNotNull(it.occurrence), it.mediaId) }
            if (slots.distinctBy { it.token }.size != slots.size) return
            val traversal = player.shuffleIndices()?.map { slots[it].token }.orEmpty()
            val original = items.indices.sortedBy { originalIndex(items[it]) }.map { slots[it].token }
            if (player.shuffleModeEnabled) manualShuffle = false
            val shuffle = player.shuffleModeEnabled || manualShuffle
            SavedQueue(slots, original, traversal, index, player.currentPosition.coerceAtLeast(0),
                items[index].mediaMetadata.extras?.getString(SOURCE), shuffle, player.repeatMode, listening.token)
        }
        val streams = items.mapNotNull { item ->
            val uri = item.localConfiguration?.uri ?: return@mapNotNull null
            if (uri.scheme !in setOf("http", "https", "streaming")) return@mapNotNull null
            val meta = item.mediaMetadata
            Song(item.mediaId, meta.title.toString(), meta.artist?.toString().orEmpty(),
                meta.albumTitle?.toString().orEmpty(), duration = meta.durationMs ?: 0, uri = uri,
                artworkUri = meta.artworkUri)
        }
        // A final capture only carries immutable values. Let it finish after serviceScope is cancelled.
        scope.launch(if (final) kotlinx.coroutines.NonCancellable else kotlin.coroutines.EmptyCoroutineContext) {
            try {
                lock.withLock {
                    val row = checkpoint?.takeIf { it.epoch == epoch } ?: library.load()
                    if (serial != revision || epoch != row.epoch) return@withLock
                    val merged = queue?.retainMissing(restored, missing)
                    checkpoint = library.save(row, merged, streams) ?: return@withLock
                    restored = merged
                }
            } catch (e: Exception) {
                Log.e("ServiceQueue", "Cannot save playback checkpoint", e)
            }
        }
    }
}
