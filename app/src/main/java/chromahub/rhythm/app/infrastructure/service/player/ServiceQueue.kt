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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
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
    private val fading: () -> Boolean = { false },
    private val drainPreloads: () -> Unit = {},
    private val cancelPreload: () -> Unit
) {
    private val assets = CurrentAsset(context, db)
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
    private var saving: kotlinx.coroutines.Job? = null
    private var saveFailed = false

    init { listening.queue = this }

    companion object {
        private val publication = Mutex()

        suspend fun refresh(db: RhythmDatabase) = withContext(Dispatchers.Main.immediate) {
            publication.withLock {
                val session = ListeningRecorder.current(db)?.queue ?: return@withLock
                check(session.rebind())
                val save = session.saving
                save?.join()
                check(save?.isCancelled != true && !session.saveFailed && session.saving === save)
            }
        }

        // The writer fence surrounds the Room change, never the service acknowledgement.
        // A session that appears or exits mid-operation cannot acknowledge another player's queue.
        suspend fun switchAudio(
            db: RhythmDatabase, operation: String, locators: Map<String, String>, publish: suspend () -> Unit
        ) = withContext(Dispatchers.Main.immediate) {
            publication.withLock {
                val recorder = ListeningRecorder.current(db)
                val session = recorder?.let { checkNotNull(it.queue) }
                suspend fun commit() {
                    AudioLeases.exclusive(locators, awaitReaders = true) {
                        ListeningRecorder.withCutoff(db) {
                            check(recorder === ListeningRecorder.current(db))
                            withContext(Dispatchers.IO) { publish() }
                        }
                    }
                    check(recorder === ListeningRecorder.current(db))
                }
                if (session == null) commit() else session.lock.withLock {
                    session.transfer(operation, locators, ::commit)
                }
            }
        }
    }

    private suspend fun transfer(operation: String, locators: Map<String, String>, publish: suspend () -> Unit) {
        check(kotlinx.coroutines.withTimeoutOrNull(5000) {
            while (fading()) kotlinx.coroutines.delay(25)
            true
        } == true)
        val master = player
        val before = items()
        val index = master.currentMediaItemIndex
        val filters = TemporaryQueue.active.value
        val order = master.shuffleIndices()
        val resume = master.playWhenReady
        val affected = before.any { it.mediaId in locators }
        cancelPreload()
        drainPreloads()
        if (!affected) {
            check(listening.cutoff(operation))
            publish()
            check(master === player && unchanged(before) && !fading())
            return
        }
        check(before.all { it.occurrence != null })
        applying = true
        master.pause()
        val position = master.currentPosition
        val token = listening.token
        var detached = false
        try {
            check(listening.cutoff(operation) && master === player && unchanged(before) &&
                index == player.currentMediaItemIndex && !fading())
            listening.beforeRebind(operation)
            detached = true
            master.stop()
            AudioLeases.stoppedMaster = master
            publish()
        } finally {
            AudioLeases.stoppedMaster = null
            applying = false
            withContext(kotlinx.coroutines.NonCancellable) {
                if (detached && ListeningRecorder.current(db) === listening && master === player) {
                    try {
                        val next = db.resolveQueue(before)
                        check(unchanged(before) && index == master.currentMediaItemIndex &&
                            filters == TemporaryQueue.active.value && !fading())
                        apply(next, index, position, order)
                        check(unchanged(before) && master.currentMediaItem?.occurrence == before[index].occurrence &&
                            items().zip(next).all { (a, b) -> a.localConfiguration == b.localConfiguration })
                    } finally {
                        listening.attach(master, operation)
                    }
                    check(listening.token == token && listening.cutoff(operation))
                    checkpoint = library.load()
                    capture()
                }
                if (resume && ListeningRecorder.current(db) === listening && master === player && unchanged(before)) master.play()
            }
        }
    }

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
            db.invalidationTracker.createFlow(*queueTables).collect { tables ->
                if (!exclusive && tables.none { it == "personal_bindings" || it == "personal_recordings" }) return@collect
                runCatching { publication.withLock { rebind() } }.onFailure { Log.w("ServiceQueue", "Cannot refresh queue", it) }
            }
        }
    }

    val exclusive get() = TemporaryQueue.active.value != null

    fun request(key: String?): ListenableFuture<SessionResult> {
        val result = SettableFuture.create<SessionResult>()
        val request = TemporaryQueue.pending?.takeIf { it.key == key }
        if (request != null) TemporaryQueue.pending = null
        scope.launch {
            val ok = runCatching {
                request != null && lock.withLock { generate(request) }
            }.onFailure { Log.w("ServiceQueue", "Queue change declined", it) }.getOrDefault(false)
            result.set(SessionResult(if (ok) SessionResult.RESULT_SUCCESS else SessionError.ERROR_INVALID_STATE))
        }.invokeOnCompletion { if (!result.isDone) result.cancel(false) }
        return result
    }

    private fun unchanged(before: List<MediaItem>) = before.size == player.mediaItemCount &&
        before.indices.all { before[it].occurrence == player.getMediaItemAt(it).occurrence }

    // Only an explicit request may admit new IDs. Automatic refresh and restore intersect
    // with the existing slots and cannot resurrect removals, even after a remount.
    private suspend fun eligible(filters: QueueFilters, ids: List<String>): Map<String, Song> {
        val allowed = ids.toSet()
        val catalog = db.queueCatalog(settings)
        val matches = withContext(Dispatchers.Default) {
            catalog.match(filters, ids)
        }
        return matches.copy(songs = matches.songs.filter { it.id in allowed })
            .readable(assets).songs.associateBy { it.id }
    }

    suspend fun generate(request: TemporaryQueue.Request): Boolean {
        if (request.expected != TemporaryQueue.active.value) return false
        val filters = request.filters
        if (filters == null) {
            TemporaryQueue.active.value = null
            capture()
            return true
        }
        if (filters.empty || request.ids.isEmpty()) return false
        val before = items()
        val master = player
        val catalog = db.recordingDao().revision()
        val ordered = eligible(filters, request.ids).values.toList()
        if (ordered.isEmpty()) return false
        val keep = request.shuffle == null
        if (keep && !exclusive) return false
        val shuffle = request.shuffle ?: (manualShuffle || master.shuffleModeEnabled)
        val native = if (keep) master.shuffleModeEnabled else shuffle && settings.shuffleUsesExoplayer.value
        val tokens = if (keep) before.associate { it.mediaId to it.occurrence } else emptyMap()
        val original = db.resolveQueue(ordered.mapIndexed { index, song ->
            song.queueItem(tokens[song.id] ?: java.util.UUID.randomUUID().toString(), original = index)
        })
        val next = if (shuffle && !native) original.shuffled() else original
        val traversal = if (native) next.indices.shuffled().toIntArray() else null
        val index = if (keep) next.indexOfFirst { it.occurrence == master.currentMediaItem?.occurrence } else -1
        val start = if (index >= 0) index else traversal?.first() ?: 0
        val current = master.currentMediaItem?.occurrence
        if (assets.resolve(next[start].mediaId) == null || db.recordingDao().revision() != catalog ||
            (filters.favorites && !db.savedStateDao().favorites().toSet().containsAll(ordered.map { it.id })) ||
            !unchanged(before) || master !== player || request.expected != TemporaryQueue.active.value ||
            (keep && master.currentMediaItem?.occurrence != current) ||
            settings.rhythmGuardTimeoutUntilMs.value > System.currentTimeMillis()) return false
        val position = if (index >= 0) master.currentPosition else 0L
        manualShuffle = shuffle && !native
        missing = emptySet()
        TemporaryQueue.active.value = filters
        apply(next, start, position, traversal, native)
        if (!keep) master.play()
        capture()
        return true
    }

    private fun items() = List(player.mediaItemCount) { player.getMediaItemAt(it) }

    private fun apply(items: List<MediaItem>, index: Int, position: Long, order: IntArray?,
                      nativeShuffle: Boolean = player.shuffleModeEnabled) {
        applying = true
        try {
            cancelPreload()
            player.shuffleModeEnabled = nativeShuffle
            player.setMediaItems(items, index, position)
            if (order != null) player.setShuffleOrder(RhythmShuffleOrder(order))
            player.prepare()
        } finally {
            applying = false
        }
    }

    private suspend fun rebind(): Boolean {
        val filters = TemporaryQueue.active.value
        if (filters != null) {
            lock.withLock {
                if (filters != TemporaryQueue.active.value) return false
                checkpoint = library.load()
                val allowed = eligible(filters, items().map { it.mediaId })
                // Only a generation request under this lock can add slots. Re-read live
                // indices after IO so concurrent removal and shuffle cannot skip pruning.
                val before = items()
                if (filters != TemporaryQueue.active.value) return false
                if (before.none { it.mediaId in allowed }) {
                    cancelPreload()
                    player.pause()
                    player.stop()
                    player.clearMediaItems()
                    capture()
                    return true
                }
                if (before.any { it.mediaId !in allowed }) {
                    cancelPreload()
                    if (player.currentMediaItem?.mediaId !in allowed) {
                        player.seekTo(before.indexOfFirst { it.mediaId in allowed }, 0)
                    }
                    for (index in before.indices.reversed()) {
                        if (before[index].mediaId !in allowed) player.removeMediaItem(index)
                    }
                    capture()
                }
            }
        }
        val retired = db.playlistState().deleted().toSet()
        // A history merge or reversal can remap saved slots without deleting a file.
        if (retired.isNotEmpty() || db.savedStateDao().checkpoint() != checkpoint) {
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
        if (before.isEmpty()) return true
        val catalog = db.recordingDao().revision()
        val next = db.resolveQueue(before)
        val live = items()
        if (before != live || before.indices.any { before[it].occurrence != live[it].occurrence }) return false
        if (before.indices.all { before[it].localConfiguration == next[it].localConfiguration }) {
            // Same occurrence and audio. Replace labels in place without seeking or restarting a listen.
            for (i in before.indices) {
                if (before[i].mediaMetadata != next[i].mediaMetadata) player.replaceMediaItem(i, next[i])
            }
            return db.recordingDao().revision() == catalog
        }
        val master = player
        val index = master.currentMediaItemIndex
        val operation = java.util.UUID.randomUUID().toString()
        if (!listening.cutoff(operation) || db.recordingDao().revision() != catalog) return false
        if (master !== player || index != player.currentMediaItemIndex || items() != before ||
            before.indices.any { before[it].occurrence != player.getMediaItemAt(it).occurrence }) return false
        listening.beforeRebind(operation)
        try {
            apply(next, index, player.currentPosition, player.shuffleIndices())
        } finally {
            listening.attach(master, operation)
        }
        capture()
        return db.recordingDao().revision() == catalog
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
                val allowed = queue.filters?.let { eligible(it, queue.slots.map { slot -> slot.id }).keys } ?: byId.keys
                val present = queue.playable(allowed)
                if (queue.filters != null && present != queue && expected == revision && !wasLive) {
                    checkpoint = library.save(row, present, emptyList()) ?: return@withLock Bundle.EMPTY
                }
                if (present != null) {
                    val ranks = present.original.withIndex().associate { it.value to it.index }
                    val media = db.resolveQueue(present.slots.map {
                        byId.getValue(it.id).queueItem(it.token, present.source, ranks[it.token] ?: -1)
                    })
                    val current = byId.getValue(present.slots[present.index].id)
                    if (current.isCatalogItem()) checkNotNull(assets.resolve(current.id))
                    val indices = present.slots.withIndex().associate { it.value.token to it.index }
                    val order = present.traversal.takeIf { it.isNotEmpty() }?.map { indices.getValue(it) }?.toIntArray()
                    val prior = listening.prior()?.takeIf { it.token == present.listenToken }
                    if (db.savedStateDao().checkpoint() == checkpoint && expected == revision && !wasLive &&
                        settings.queuePersistenceEnabled.value && settings.queueEpoch == row.epoch &&
                        player.mediaItemCount == 0) {
                        missing = queue.slots.filterNot { it.id in byId }.mapTo(hashSetOf()) { it.token }
                        TemporaryQueue.active.value = present.filters
                        restored = if (queue.filters == null) queue else present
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
        if (reorder && exclusive) {
            val ordered = if (enabled) listOfNotNull(player.currentMediaItem) +
                items().filter { it.occurrence != token }.shuffled() else items().sortedBy(::originalIndex)
            cancelPreload()
            // Replace only the windows around the current item, keeping its renderer and clock.
            val index = ordered.indexOfFirst { it.occurrence == token }
            applying = true
            try {
                player.removeMediaItems(player.currentMediaItemIndex + 1, player.mediaItemCount)
                player.replaceMediaItems(0, player.currentMediaItemIndex, ordered.take(index))
                player.addMediaItems(ordered.drop(index + 1))
            } finally {
                applying = false
            }
        } else if (reorder) {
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
        if (items.isEmpty()) {
            TemporaryQueue.active.value = null
            manualShuffle = false
        }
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
                items[index].mediaMetadata.extras?.getString(SOURCE), shuffle, player.repeatMode, listening.token, TemporaryQueue.active.value)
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
        saving = scope.launch(if (final) kotlinx.coroutines.NonCancellable else kotlin.coroutines.EmptyCoroutineContext) {
            try {
                lock.withLock {
                    val row = checkpoint?.takeIf { it.epoch == epoch } ?: library.load()
                    if (serial != revision || epoch != row.epoch) return@withLock
                    val merged = queue?.retainMissing(restored, missing)
                    checkpoint = library.save(row, merged, streams) ?: run {
                        saveFailed = true
                        return@withLock
                    }
                    restored = merged
                    saveFailed = false
                }
            } catch (e: Exception) {
                saveFailed = true
                Log.e("ServiceQueue", "Cannot save playback checkpoint", e)
            }
        }
    }
}
