package chromahub.rhythm.app.core.domain.scan

import chromahub.rhythm.app.features.local.data.database.entity.AssetEvidence
import android.content.Context
import android.content.pm.PackageManager
import android.database.Cursor
import android.net.Uri
import androidx.core.net.toUri
import android.os.Build
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import android.system.Os
import chromahub.rhythm.app.core.domain.backup.audioPermission
import chromahub.rhythm.app.core.domain.backup.hex
import chromahub.rhythm.app.shared.data.model.MediaScanMode
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.security.MessageDigest

data class VolumeStamp(val volume: String, val epoch: String, val generation: Long?)

data class ScanScope(
    val mode: MediaScanMode,
    val includedFolders: List<String>,
    val includedSongs: Set<String>,
    val excludedFolders: List<String>,
    val excludedSongs: Set<String>,
    val hidden: Boolean,
    val formats: Set<String>?,
    val minimumDuration: Long
)

data class MediaObservation(
    val source: String,
    val volume: String,
    val locator: String,
    val path: String?,
    val generationAdded: Long?,
    val generationModified: Long?,
    val size: Long,
    val modifiedMs: Long,
    val eligible: Boolean
)

data class ScanReport(
    val scope: ScanScope,
    val volumes: List<VolumeStamp>,
    val observations: List<MediaObservation>,
    val complete: Boolean,
    val unresolved: Set<String> = emptySet(),
    val catalogRevision: Long? = null
)

internal class UnstableFileTimestamp : IllegalStateException()

internal open class MediaInventory(private val context: Context) {
    internal open val retags by lazy {
        context.resources.getStringArray(chromahub.rhythm.app.R.array.verified_retags)
            .associate { it.substringBefore(':') to it.substringAfter(':') }
    }

    open fun current(asset: AssetEvidence): Boolean =
        volumes().any { it.volume == asset.volume && it.epoch == asset.epoch } && context.matchesAsset(asset)

    open fun volumes(): List<VolumeStamp> {
        if (context.checkSelfPermission(audioPermission) != PackageManager.PERMISSION_GRANTED) {
            throw SecurityException("Audio access unavailable")
        }
        check(Environment.getExternalStorageState() in setOf(Environment.MEDIA_MOUNTED, Environment.MEDIA_MOUNTED_READ_ONLY))
        val volumes = if (Build.VERSION.SDK_INT >= 29) MediaStore.getExternalVolumeNames(context)
            else setOf("external")
        check(volumes.isNotEmpty())
        return volumes.sorted().map { volume ->
            if (Build.VERSION.SDK_INT >= 30) {
                VolumeStamp(volume, checkNotNull(MediaStore.getVersion(context, volume)),
                    MediaStore.getGeneration(context, volume))
            } else VolumeStamp(volume, checkNotNull(MediaStore.getVersion(context)), null)
        }
    }

    // An ordinary scan hides trash and pending rows. Check all mounted volumes without
    // library filters, including same-sized candidates at a different path or row ID.
    open suspend fun lost(asset: AssetEvidence): Boolean {
        val before = volumes()
        if (before.none { it.volume == asset.volume && it.epoch == asset.epoch }) return false
        for (stamp in before) {
            val collection = MediaStore.Audio.Media.getContentUri(stamp.volume)
            val columns = arrayOf("_id", "_data", "_size")
            val cursor = if (Build.VERSION.SDK_INT >= 30) {
                context.contentResolver.query(collection, columns, android.os.Bundle().apply {
                    putInt(MediaStore.QUERY_ARG_MATCH_TRASHED, MediaStore.MATCH_INCLUDE)
                    putInt(MediaStore.QUERY_ARG_MATCH_PENDING, MediaStore.MATCH_INCLUDE)
                }, null)
            } else {
                @Suppress("DEPRECATION")
                val all = if (Build.VERSION.SDK_INT == 29) MediaStore.setIncludePending(collection) else collection
                context.contentResolver.query(all, columns, null, null, null)
            }
            cursor?.use { rows ->
                val count = rows.count
                var visited = 0
                while (rows.moveToNext()) {
                    visited++
                    val uri = Uri.withAppendedPath(collection, rows.getString(0))
                    if (uri.toString() == asset.locator || (asset.path != null && rows.getString(1) == asset.path))
                        return false
                    if ((rows.getLong(2) <= 0 || rows.getLong(2) == asset.size) &&
                        fingerprint(uri, rows.getLong(2)).first == asset.sha256) return false
                }
                if (count != visited) return false
            } ?: return false
        }
        return before == volumes() && asset.path?.let { java.io.File(it).exists() } != true
    }

    open fun query(volume: String, projection: Array<String>): Cursor? =
        context.contentResolver.query(MediaStore.Audio.Media.getContentUri(volume), projection,
            null, null, "date_added DESC")

    // Only a high-resolution filesystem change time can validate a warm scan.
    // Missing permissions, coarse providers and ambiguous file identities fall back to reading the file.
    open fun fileStamp(row: MediaObservation): String? {
        if (Build.VERSION.SDK_INT < 30 || row.size <= 0 || row.path == null ||
            row.generationAdded == null || row.generationModified == null) return null
        return try {
            val stat = context.contentResolver.openFileDescriptor(row.locator.toUri(), "r")?.use {
                Os.fstat(it.fileDescriptor)
            } ?: return null
            if (stat.st_size != row.size || stat.st_ino <= 0 || stat.st_ctim.tv_nsec == 0L) null
            else "${stat.st_dev}:${stat.st_ino}/${stat.st_ctim.tv_sec}:${stat.st_ctim.tv_nsec}/" +
                "${stat.st_mtim.tv_sec}:${stat.st_mtim.tv_nsec}"
        } catch (_: java.io.IOException) {
            null
        } catch (_: android.system.ErrnoException) {
            null
        } catch (_: SecurityException) {
            null
        }
    }

    // A provider revision, size and mtime are hints. Even when all three match,
    // read the exact locator before allowing it to carry a recording's history.
    open suspend fun fingerprint(uri: Uri, expectedSize: Long): Pair<String, String?> {
        val digest = MessageDigest.getInstance("SHA-256")
        val descriptor = checkNotNull(context.contentResolver.openFileDescriptor(uri, "r"))
        return ParcelFileDescriptor.AutoCloseInputStream(descriptor).use { input ->
            val before = Os.fstat(input.fd)
            val buffer = ByteArray(128 * 1024)
            var length = 0L
            while (true) {
                currentCoroutineContext().ensureActive()
                val n = input.read(buffer)
                if (n < 0) break
                digest.update(buffer, 0, n)
                length += n
            }
            val after = Os.fstat(input.fd)
            check(length > 0 && (expectedSize <= 0 || length == expectedSize))
            check(before.st_size == after.st_size)
            val stable = if (Build.VERSION.SDK_INT >= 27) {
                before.st_mtim == after.st_mtim && before.st_ctim == after.st_ctim
            } else {
                before.st_mtime == after.st_mtime && before.st_ctime == after.st_ctime
            }
            if (!stable) throw UnstableFileTimestamp()
            val fileKey = if (before.st_ino > 0) "${before.st_dev}:${before.st_ino}" else null
            digest.digest().hex() to fileKey
        }
    }
}
