package chromahub.rhythm.app.core.domain.scan

import android.app.RecoverableSecurityException
import android.content.Context
import chromahub.rhythm.app.util.PendingDeleteRequest
import android.content.pm.PackageManager
import androidx.core.net.toUri
import android.os.Build
import android.provider.MediaStore
import androidx.room.withTransaction
import chromahub.rhythm.app.core.domain.backup.snapshotSourceId
import chromahub.rhythm.app.features.local.data.database.Deletion
import chromahub.rhythm.app.features.local.data.database.RhythmDatabase
import chromahub.rhythm.app.features.local.data.database.SavedLink
import chromahub.rhythm.app.features.local.data.repository.PlaylistStore
import chromahub.rhythm.app.features.local.data.repository.SavedLibrary
import chromahub.rhythm.app.infrastructure.service.player.SavedQueue
import chromahub.rhythm.app.shared.data.model.AppSettings
import chromahub.rhythm.app.shared.data.model.Song
import chromahub.rhythm.app.shared.data.model.Playlist
import chromahub.rhythm.app.util.GsonUtils
import kotlinx.coroutines.sync.withLock
import java.util.UUID

internal class DeviceDeletion(
    private val context: Context, private val db: RhythmDatabase, private val settings: AppSettings,
    private val inventory: MediaInventory = MediaInventory(context)
) {
    private val state = db.playlistState()
    private val library = SavedLibrary(context, settings, db)
    private val current = CurrentAsset(context, db, inventory)

    suspend fun begin(song: Song): Deletion {
        library.load()
        val version = checkNotNull(current.previewVersion(song))
        return db.withTransaction {
            val binding = checkNotNull(db.recordingDao().binding(song.id))
            check(binding.version == version && db.workDao().owner(song.id) == null)
            val asset = binding.asset
            Deletion(UUID.randomUUID().toString(), song.id, version, asset.installation,
                asset.locator, asset.sha256, "intent").also { state.begin(it) }
        }
    }

    suspend fun request(row: Deletion): PendingDeleteRequest? {
        check(row.stage == "intent" && state.operation(row.operation) == row)
        val target = row.locator.toUri()
        checkNotNull(current.resolve(row.songId, row.version))
        val sender = if (Build.VERSION.SDK_INT >= 30) {
            MediaStore.createDeleteRequest(context.contentResolver, listOf(target)).intentSender
        } else {
            if (Build.VERSION.SDK_INT <= 28 && !canWriteLegacy()) null else try {
                effect(row, Build.VERSION.SDK_INT) { context.contentResolver.delete(target, null, null) }
                return null
            } catch (error: SecurityException) {
                if (Build.VERSION.SDK_INT != 29 || error !is RecoverableSecurityException) throw error
                error.userAction.actionIntent.intentSender
            }
        }
        check(state.advance(row.operation, "intent", "consent") == 1)
        return PendingDeleteRequest(sender, row.operation)
    }

    private fun canWriteLegacy() = context.checkSelfPermission(
        android.Manifest.permission.WRITE_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED

    suspend fun result(operation: String, approved: Boolean): Boolean {
        val row = state.operation(operation) ?: return false
        if (row.stage != "consent" || row.installation != snapshotSourceId(context)) return false
        if (!approved) {
            state.advance(operation, "consent", "cancelled")
            return false
        }
        if (Build.VERSION.SDK_INT <= 28) check(canWriteLegacy())
        effect(row, Build.VERSION.SDK_INT) { context.contentResolver.delete(row.locator.toUri(), null, null) }
        return finish(operation)
    }

    // 29 grants a retry. 30+ already performed the effect. Never issue another delete on recovery.
    suspend fun effect(row: Deletion, api: Int, delete: () -> Int) = RecordingJournal.locked(listOf(row.songId)) {
        check(state.operation(row.operation) == row && row.stage in setOf("intent", "consent"))
        if (api < 30) {
            check(db.workDao().owner(row.songId) == null)
            check(current.resolve(row.songId, row.version)?.uri.toString() == row.locator)
            if (delete() != 1) {
                state.advance(row.operation, row.stage, "failed")
                return@locked
            }
        } else check(row.stage == "consent")
        check(state.advance(row.operation, row.stage, "provider") == 1)
    }

    data class Review(val id: String, val label: String, val version: Long?)

    suspend fun review(before: Playlist): List<Review> = db.withTransaction {
        val current = PlaylistStore(db).read(before.id).single()
        check(current.revision == before.revision && before.reviewIds == current.reviewIds)
        val positions = db.playlistDao().getSongIdsForPlaylist(before.id).withIndex().associate { it.value to it.index }
        current.reviewIds.map { id ->
            val song = db.recordingDao().recording(id)?.song
            val label = if (song == null) id else "${song.artist} — ${song.title}"
            Review(id, "${positions.getValue(id) + 1}. $label", db.recordingDao().lastBinding(id)?.version)
        }
    }

    private suspend fun completeVolumes(): Boolean {
        val mounted = inventory.volumes()
        return db.recordingDao().inventory().all { previous ->
            mounted.any { it.volume == previous.volume && it.epoch == previous.epoch }
        }
    }

    /** Explicit external loss confirmation never grants a physical delete. Unknown legacy
     * links have no provable recording owner and may only be unlinked from this list. */
    suspend fun confirmMissing(before: Playlist, selected: Set<Review>) = MediaScanEngine.scanLock.withLock {
        check(selected.isNotEmpty() && completeVolumes() && review(before).containsAll(selected))
        val source = snapshotSourceId(context)
        val confirmed = selected.filter { it.version != null }.map { item ->
            val binding = checkNotNull(db.recordingDao().lastBinding(item.id))
            val asset = binding.asset
            check(binding.active == null && binding.version == item.version && asset.installation == source)
            check(db.recordingDao().recording(item.id)?.status == "missing" && inventory.lost(asset))
            Deletion(UUID.randomUUID().toString(), item.id, binding.version, source, asset.locator,
                asset.sha256, "confirmed")
        }
        db.withTransaction {
            check(review(before).containsAll(selected))
            for (row in confirmed) {
                state.begin(row)
                check(db.retireDeletedAsset(settings, row.songId, row.locator, row.version, row.operation))
                check(state.advance(row.operation, "confirmed", "committed") == 1)
            }
            val unknown = selected.filter { it.version == null }.map { it.id }.toSet()
            if (unknown.isNotEmpty()) {
                val sourceKey = "unlinked/${UUID.randomUUID()}"
                db.savedStateDao().preserve(db.playlistDao().members(before.id).filter { it.songId in unknown }
                    .mapIndexed { i, link -> SavedLink(sourceKey, i, link.songId, GsonUtils.gson.toJson(link)) })
                PlaylistStore(db).remove(before.id, unknown)
            }
        }
        library.load()
    }

    suspend fun finish(operation: String) = MediaScanEngine.scanLock.withLock {
        reconcile(operation)
    }

    // Called under the scan lock, including after death between provider success and Room commit.
    suspend fun recover() {
        for (row in state.pending()) reconcile(row.operation)
    }

    private suspend fun reconcile(operation: String): Boolean {
        val row = state.operation(operation) ?: return false
        if (row.stage != "provider" || row.installation != snapshotSourceId(context)) return false
        val binding = db.recordingDao().lastBinding(row.songId) ?: return false
        if (!completeVolumes()) return false
        if (binding.asset.installation != row.installation || binding.version != row.version ||
            binding.asset.locator != row.locator || binding.asset.sha256 != row.digest ||
            !inventory.lost(binding.asset)) {
            state.advance(operation, "provider", "held")
            return false
        }
        val removed = db.withTransaction {
            if (state.operation(operation) != row || !db.retireDeletedAsset(settings, row.songId,
                    row.locator, row.version, operation)) return@withTransaction false
            check(state.advance(operation, "provider", "committed") == 1)
            true
        }
        if (removed) library.load()
        return removed
    }
}

internal suspend fun RhythmDatabase.removeReferences(id: String, operation: String) = withTransaction {
    val saved = savedStateDao()
    val store = PlaylistStore(this)
    val archived = mutableListOf<SavedLink>()
    fun preserve(value: Any) {
        archived.add(SavedLink("removed/$operation", archived.size, id, GsonUtils.gson.toJson(value)))
    }
    val ordinal = saved.favorites().indexOf(id)
    if (ordinal >= 0) {
        preserve(mapOf("favorite" to ordinal))
        saved.removeFavorite(id)
    }
    for (member in playlistDao().linksTo(id)) {
        preserve(member)
        store.remove(member.playlistId, setOf(id))
    }
    val checkpoint = saved.checkpoint()
    checkpoint?.payload?.let { payload ->
        val queue = SavedQueue.decode(payload)
        if (queue.slots.any { it.id == id }) {
            preserve(queue)
            saved.save(checkpoint.copy(revision = checkpoint.revision + 1, payload = queue.without(id)?.encode()))
        }
    }
    if (archived.isNotEmpty()) saved.preserve(archived)
}
