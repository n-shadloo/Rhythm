package chromahub.rhythm.app.core.domain.scan

import android.content.ContentValues
import android.content.Context
import android.content.IntentSender
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.annotation.Keep
import androidx.core.net.toUri
import androidx.documentfile.provider.DocumentFile
import chromahub.rhythm.app.core.domain.backup.sha256
import chromahub.rhythm.app.features.local.data.database.entity.AssetEvidence
import chromahub.rhythm.app.features.local.data.repository.PlaylistDocument
import chromahub.rhythm.app.infrastructure.worker.managedDocument
import chromahub.rhythm.app.shared.data.model.AppSettings
import chromahub.rhythm.app.util.DecodedAudio
import chromahub.rhythm.app.util.TagTarget
import chromahub.rhythm.app.util.copyVerified
import chromahub.rhythm.app.util.qualifiedAudio
import chromahub.rhythm.app.util.requireCapacity
import chromahub.rhythm.app.util.syncDirectory
import java.io.File

@Keep
internal data class Original(val id: String, val index: Int, val hash: String, val sidecars: Map<String, String>) {
    fun files() = listOf("audio" to hash) +
        sidecars.toSortedMap().values.mapIndexed { i, value -> "side-$i" to value }
}

internal open class UpgradeFiles(
    private val context: Context, private val settings: AppSettings,
    private val inventory: MediaInventory = MediaInventory(context)
) : TagTarget(context) {
    private val resolver = context.contentResolver

    open suspend fun decode(asset: AssetEvidence): DecodedAudio {
        val audio = checkNotNull(decodeFingerprint(context, asset.locator.toUri(), analyze = true)?.audio)
        check(audio.seekable && audio.lossless && read(asset) == asset)
        return audio
    }

    // Equal bytes at another independently identified row are common for duplicates.
    // Check the object being retired, including moves, trash, pending rows and path reuse.
    suspend fun gone(asset: AssetEvidence, restored: List<AssetEvidence> = emptyList()): Boolean {
        if (Build.VERSION.SDK_INT < 30) error("MediaStore retirement unavailable")
        check(asset.qualifiedAudio())
        val before = inventory.volumes().single { it.volume == asset.volume }
        check(before.epoch == asset.epoch)
        if (inventory.current(asset)) return false
        val collection = MediaStore.Audio.Media.getContentUri(asset.volume)
        val args = android.os.Bundle().apply {
            putInt(MediaStore.QUERY_ARG_MATCH_TRASHED, MediaStore.MATCH_INCLUDE)
            putInt(MediaStore.QUERY_ARG_MATCH_PENDING, MediaStore.MATCH_INCLUDE)
        }
        val columns = arrayOf("_id", "_data", "_size")
        checkNotNull(resolver.query(collection, columns, args, null)).use { rows ->
            val count = rows.count
            var read = 0
            while (rows.moveToNext()) {
                read++
                if (rows.getString(0) == asset.alias || rows.getString(1) == asset.path) return false
                if (rows.getLong(2) == asset.size || rows.getLong(2) <= 0) {
                    val uri = Uri.withAppendedPath(collection, rows.getString(0))
                    val (digest, key) = inventory.fingerprint(uri, rows.getLong(2))
                    if (key == null) return false
                    // Android may recycle a deleted inode for an earlier restore in this group.
                    // Only exempt that exact, independently reopened row during rollback.
                    if (key == asset.fileKey && restored.none {
                            it.locator == uri.toString() && it.fileKey == key && it.sha256 == digest && inventory.current(it)
                        }) return false
                }
            }
            check(count == read)
        }
        return before in inventory.volumes() && !File(checkNotNull(asset.path)).exists()
    }

    fun rescue(id: String, index: Int, asset: AssetEvidence, tree: Uri, root: File): Original {
        requireCapacity(asset.size, freeSpace())
        val dir = root.resolve(index.toString())
        check(dir.mkdirs())
        val copy = dir.resolve("audio")
        check(read(asset, copy) == asset && copy.sha256() == asset.sha256)
        checkCodec(copy)
        val sides = sidecars(asset, tree, settings.getSongCustomLrcFile(id), dir)
        syncDirectory(dir)
        syncDirectory(root)
        return Original(id, index, asset.sha256, sides).also { prove(root, it) }
    }

    fun prove(root: File, original: Original) {
        val scratch = File.createTempFile("restore", ".audio", context.cacheDir)
        try {
            for ((name, digest) in original.files()) {
                val file = root.resolve("${original.index}/$name")
                check(file.isFile && file.canonicalFile == root.canonicalFile.resolve("${original.index}/$name") && file.sha256() == digest)
                copyVerified(file, scratch, digest)
                if (name == "audio") checkCodec(scratch)
            }
        } finally {
            scratch.delete()
        }
    }

    open fun document(uri: String): PlaylistDocument {
        val tree = checkNotNull(settings.playlistSyncUri.value).toUri()
        check(settings.hasPlaylistGrant(tree))
        val root = checkNotNull(DocumentFile.fromTreeUri(context, tree)?.findFile(context.packageName))
        val file = root.listFiles().single { it.uri.toString() == uri && it.isFile }
        check(file.name?.substringAfterLast('.')?.lowercase() in setOf("m3u", "m3u8"))
        return managedDocument(context, settings, tree, file)
    }

    // An API 35 delete request itself performs the operation. There is no second delete on RESULT_OK.
    open fun request(asset: AssetEvidence): IntentSender {
        if (Build.VERSION.SDK_INT < 30) error("MediaStore retirement unavailable")
        check(asset.qualifiedAudio())
        return MediaStore.createDeleteRequest(resolver, listOf(asset.locator.toUri())).intentSender
    }

    // Restoration creates a new row. Never write to a vanished or recycled URI.
    suspend fun restore(
        asset: AssetEvidence, original: File, restored: List<AssetEvidence>, remember: suspend (Uri) -> Unit
    ): Uri {
        check(asset.qualifiedAudio() && gone(asset, restored) && original.sha256() == asset.sha256)
        val file = File(checkNotNull(asset.path))
        val parent = checkNotNull(file.parentFile).relativeTo(Environment.getExternalStorageDirectory())
        check(!parent.startsWith("..") && !file.exists())
        val uri = checkNotNull(resolver.insert(MediaStore.Audio.Media.getContentUri(asset.volume), ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, file.name)
            put(MediaStore.MediaColumns.RELATIVE_PATH, parent.invariantSeparatorsPath + "/")
            put(MediaStore.MediaColumns.MIME_TYPE, if (file.extension.equals("wav", true)) "audio/wav" else "audio/flac")
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }))
        remember(uri)
        val pfd = checkNotNull(resolver.openFileDescriptor(uri, "w"))
        android.os.ParcelFileDescriptor.AutoCloseOutputStream(pfd).use { out ->
            check(original.inputStream().use { it.copyTo(out) } == asset.size)
            out.fd.sync()
        }
        check(inventory.fingerprint(uri, asset.size).first == asset.sha256)
        check(resolver.update(uri, ContentValues().apply {
            put(MediaStore.MediaColumns.IS_PENDING, 0)
        }, null, null) == 1)
        return uri
    }

    open suspend fun restored(before: AssetEvidence, uri: Uri): AssetEvidence {
        val columns = arrayOf("_id", "_data", "generation_added", "generation_modified", "date_modified", "date_added")
        val (digest, key) = try {
            inventory.fingerprint(uri, before.size)
        } catch (_: UnstableFileTimestamp) {
            // MediaStore can finish indexing just after IS_PENDING clears. Discard the
            // entire read and require a stable descriptor and the original digest.
            kotlinx.coroutines.delay(150)
            inventory.fingerprint(uri, before.size)
        }
        check(digest == before.sha256)
        val asset = checkNotNull(resolver.query(uri, columns, null, null, null)).use {
            check(it.count == 1 && it.moveToFirst() && it.getString(1) == before.path)
            before.copy(alias = it.getString(0), locator = uri.toString(), generationAdded = it.getLong(2),
                generationModified = it.getLong(3), modifiedMs = it.getLong(4) * 1000, rawAdded = it.getLong(5), fileKey = key)
        }
        check(asset.qualifiedAudio() && read(asset) == asset)
        return asset
    }
}
