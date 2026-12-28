package chromahub.rhythm.app.core.domain.scan

import android.content.Context
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import chromahub.rhythm.app.core.domain.backup.snapshotSourceId
import chromahub.rhythm.app.features.local.data.database.RhythmDatabase
import chromahub.rhythm.app.features.local.data.database.entity.AssetEvidence
import chromahub.rhythm.app.features.local.data.database.entity.toSong
import chromahub.rhythm.app.shared.data.model.Song
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/** Resolve reads by stable key. A mutation must also match the exact preview the owner saw. */
internal class CurrentAsset(
    private val context: Context,
    private val db: RhythmDatabase = RhythmDatabase.getInstance(context),
    private val inventory: MediaInventory = MediaInventory(context)
) {
    suspend fun forUri(uri: Uri): Song? {
        if (uri.scheme == "file") {
            val file = File(uri.path ?: return null)
            if (Uri.fromFile(file) != uri || withContext(Dispatchers.IO) { file.canonicalFile != file }) return null
            val owner = db.recordingDao().ownersAtPath(file.path).singleOrNull() ?: return null
            return resolve(owner)?.takeIf { it.path == file.path }
        }
        val id = db.recordingDao().owners(uri.toString()).singleOrNull() ?: return null
        return resolve(id)?.takeIf { it.uri == uri }
    }

    suspend fun previewVersion(song: Song): Long? {
        val version = db.recordingDao().binding(song.id)?.version ?: return null
        return version.takeIf { preview(song, version) != null }
    }

    suspend fun preview(song: Song, version: Long? = null): Song? = resolve(song.id, version)?.takeIf {
        it.uri == song.uri && it.path == song.path && it.dateModified == song.dateModified &&
            it.uri.authority == MediaStore.AUTHORITY
    }

    /** Queue previews check access without hashing the entire selection. Playback still verifies bytes. */
    suspend fun readable(song: Song): Boolean = withContext(Dispatchers.IO) {
        val asset = db.recordingDao().binding(song.id)?.asset ?: return@withContext false
        if (asset.locator != song.uri.toString() || asset.path != song.path ||
            asset.installation != snapshotSourceId(context)) return@withContext false
        try {
            inventory.current(asset) && context.contentResolver.openFileDescriptor(song.uri, "r")?.use { true } == true
        } catch (_: SecurityException) {
            false
        } catch (_: java.io.IOException) {
            false
        } catch (_: IllegalStateException) {
            false
        }
    }

    suspend fun resolve(id: String, version: Long? = null): Song? = withContext(Dispatchers.IO) {
        try {
            val dao = db.recordingDao()
            val binding = dao.binding(id) ?: return@withContext null
            if (version != null && binding.version != version) return@withContext null
            val asset = binding.asset
            val song = dao.active(listOf(id)).singleOrNull()?.song ?: return@withContext null
            if (song.uri != asset.locator || song.path != asset.path ||
                asset.installation != snapshotSourceId(context) ||
                !inventory.current(asset)) return@withContext null
            val (digest, key) = inventory.fingerprint(Uri.parse(asset.locator), asset.size)
            if (digest != asset.sha256 || (asset.fileKey != null && key != asset.fileKey) ||
                !inventory.current(asset) || dao.binding(id) != binding) return@withContext null
            song.toSong()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
    }
}

internal fun Context.matchesAsset(asset: AssetEvidence): Boolean {
    val uri = Uri.parse(asset.locator)
    if (asset.namespace == "file") {
        val file = File(asset.path ?: return false)
        val volume = getSystemService(android.os.storage.StorageManager::class.java)
            .getStorageVolume(file) ?: return false
        val name = if (Build.VERSION.SDK_INT < 29) "external" else if (volume.isPrimary)
            MediaStore.VOLUME_EXTERNAL_PRIMARY else volume.uuid?.lowercase()
        return asset.volume == name && uri == Uri.fromFile(file) && file.canonicalFile == file &&
            file.length() == asset.size && file.lastModified() == asset.modifiedMs
    }
    if (asset.namespace != "media" || asset.alias.toLongOrNull() == null ||
        uri != Uri.withAppendedPath(MediaStore.Audio.Media.getContentUri(asset.volume), asset.alias)) return false
    val columns = mutableListOf("_id", "_data", "_size", "date_modified")
    if (Build.VERSION.SDK_INT >= 30) columns.addAll(listOf("generation_added", "generation_modified"))
    return contentResolver.query(uri, columns.toTypedArray(), null, null, null)?.use { row ->
        fun value(index: Int) = if (index < row.columnCount && !row.isNull(index)) row.getLong(index) else null
        val modified = asset.modifiedMs
        row.count == 1 && row.moveToFirst() && row.getString(0) == asset.alias &&
            row.getString(1)?.takeIf { it.isNotBlank() } == asset.path && row.getLong(2) == asset.size &&
            row.getLong(3) == (if (modified >= 100_000_000_000L) modified / 1000 else modified) &&
            value(4) == asset.generationAdded && value(5) == asset.generationModified
    } == true
}
