package chromahub.rhythm.app.util

import android.app.RecoverableSecurityException
import android.content.Context
import android.content.IntentSender
import android.net.Uri
import androidx.core.net.toUri
import android.os.Build
import android.os.Environment
import android.media.MediaExtractor
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import android.provider.MediaStore
import android.system.Os
import android.system.OsConstants
import chromahub.rhythm.app.core.domain.backup.hex
import chromahub.rhythm.app.core.domain.backup.sha256
import chromahub.rhythm.app.core.domain.scan.MediaInventory
import chromahub.rhythm.app.features.local.data.database.entity.AssetEvidence
import java.io.File
import java.io.FileDescriptor
import java.security.MessageDigest

internal fun AssetEvidence.qualified(): Boolean = qualifiedAudio() && path?.endsWith(".flac", true) == true

internal fun AssetEvidence.qualifiedAudio(): Boolean {
    if (Build.VERSION.SDK_INT != 35 || namespace != "media" || volume != "external_primary" ||
        fileKey == null || generationAdded == null || generationAdded <= 0 || generationModified == null ||
        size !in 1..Int.MAX_VALUE.toLong() || path == null || path.substringAfterLast('.').lowercase() !in setOf("flac", "wav") ||
        alias.toLongOrNull()?.let { it > 0 && it.toString() == alias } != true) return false
    return Uri.withAppendedPath(MediaStore.Audio.Media.getContentUri(volume), alias).toString() == locator
}

internal fun copyVerified(source: File, destination: File, expected: String) {
    source.inputStream().use { input ->
        destination.outputStream().use { output ->
            check(input.copyTo(output) == source.length())
            output.fd.sync()
        }
    }
    check(destination.sha256() == expected)
}

internal fun requireCapacity(size: Long, free: Long) {
    require(size in 1..Int.MAX_VALUE.toLong() && free >= size * 3 + 16 * 1024 * 1024)
}

internal fun syncDirectory(dir: File) {
    val fd = Os.open(dir.path, OsConstants.O_RDONLY, 0)
    try { Os.fsync(fd) } finally { Os.close(fd) }
}

/** SAF supplies an independent listing, never a substitute audio destination.
 * Scoped MediaStore access alone cannot prove the absence of lyric sidecars. */
internal open class TagTarget(private val context: Context) {
    private val resolver = context.contentResolver
    private val inventory = MediaInventory(context)

    open fun freeSpace() = android.os.StatFs(context.filesDir.path).availableBytes

    open fun open(asset: AssetEvidence, mode: String): ParcelFileDescriptor =
        checkNotNull(resolver.openFileDescriptor(asset.locator.toUri(), mode))

    fun permission(asset: AssetEvidence): IntentSender? {
        try {
            open(asset, "rw").close()
            return null
        } catch (e: SecurityException) {
            return when {
                Build.VERSION.SDK_INT >= 29 && e is RecoverableSecurityException -> e.userAction.actionIntent.intentSender
                Build.VERSION.SDK_INT >= 30 -> MediaStore.createWriteRequest(resolver, listOf(asset.locator.toUri())).intentSender
                else -> throw e
            }
        }
    }

    fun checkCodec(file: File) {
        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(file.path)
            check(extractor.trackCount == 1)
            val format = extractor.getTrackFormat(0)
            check(format.getString("mime") in setOf("audio/flac", "audio/raw")) { format.toString() }
            check(format.getInteger("sample-rate") > 0 && format.getInteger("channel-count") in 1..8)
            extractor.selectTrack(0)
            check(extractor.sampleTime >= 0)
        } finally {
            extractor.release()
        }
    }

    open fun version(asset: AssetEvidence): AssetEvidence {
        check(inventory.volumes().any { it.volume == asset.volume && it.epoch == asset.epoch })
        val columns = arrayOf("_id", "_data", "_size", "date_modified", "generation_added", "generation_modified",
            "is_pending", "is_trashed", "mime_type")
        return checkNotNull(resolver.query(asset.locator.toUri(), columns, null, null, null)).use {
            check(it.count == 1 && it.moveToFirst() && it.getString(0) == asset.alias &&
                it.getString(1) == asset.path && it.getLong(2) == asset.size &&
                it.getLong(4) == asset.generationAdded && !it.isNull(5) && it.getInt(6) == 0 && it.getInt(7) == 0 &&
                (if (asset.path?.endsWith(".wav", true) == true) it.getString(8) in setOf("audio/wav", "audio/x-wav")
                    else it.getString(8) == "audio/flac"))
            asset.copy(modifiedMs = it.getLong(3) * 1000, generationModified = it.getLong(5))
        }
    }

    fun read(asset: AssetEvidence, destination: File? = null): AssetEvidence {
        val before = version(asset)
        val hash = open(asset, "r").use { digest(it.fileDescriptor, asset, destination) }
        check(version(asset) == before)
        return before.copy(sha256 = hash)
    }

    fun digest(fd: FileDescriptor, asset: AssetEvidence, destination: File? = null): String {
        val stat = Os.fstat(fd)
        check(OsConstants.S_ISREG(stat.st_mode) && stat.st_nlink == 1L && stat.st_size == asset.size &&
            "${stat.st_dev}:${stat.st_ino}" == asset.fileKey)
        val hash = MessageDigest.getInstance("SHA-256")
        destination?.outputStream().use { out ->
            val buffer = ByteArray(65536)
            var position = 0L
            while (position < asset.size) {
                val n = Os.pread(fd, buffer, 0, minOf(buffer.size.toLong(), asset.size - position).toInt(), position)
                check(n > 0)
                hash.update(buffer, 0, n)
                out?.write(buffer, 0, n)
                position += n
            }
            out?.fd?.sync()
        }
        unchanged(fd, stat)
        return hash.digest().hex()
    }

    fun unchanged(fd: FileDescriptor, stat: android.system.StructStat) {
        if (Build.VERSION.SDK_INT < 27) error("Missing precise file timestamps")
        val after = Os.fstat(fd)
        check(stat.st_dev == after.st_dev && stat.st_ino == after.st_ino &&
            after.st_nlink == 1L && stat.st_size == after.st_size &&
            stat.st_mtim == after.st_mtim && stat.st_ctim == after.st_ctim)
    }

    open fun sidecars(asset: AssetEvidence, tree: Uri, custom: String?, directory: File?): Map<String, String> {
        val file = File(checkNotNull(asset.path))
        val parent = checkNotNull(file.parentFile)
        check(file.canonicalFile == file && tree.authority == "com.android.externalstorage.documents")
        val id = "primary:" + parent.relativeTo(Environment.getExternalStorageDirectory()).invariantSeparatorsPath
        check(tree == DocumentsContract.buildTreeDocumentUri(tree.authority, id))
        val listing = DocumentsContract.buildChildDocumentsUriUsingTree(tree, id)
        val columns = arrayOf(Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME, Document.COLUMN_SIZE,
            Document.COLUMN_MIME_TYPE)
        val entries = sortedMapOf<String, Long>()
        var exact = false
        checkNotNull(resolver.query(listing, columns, null, null, null)).use { cursor ->
            check(!cursor.extras.getBoolean(DocumentsContract.EXTRA_LOADING) &&
                cursor.extras.getString(DocumentsContract.EXTRA_ERROR) == null)
            val count = cursor.count
            var seen = 0
            while (cursor.moveToNext()) {
                seen++
                val name = cursor.getString(1)
                if (name == file.name) {
                    check(!exact && cursor.getString(0) == "$id/$name" && cursor.getLong(2) == asset.size)
                    exact = true
                } else if (name == custom || name.startsWith(file.nameWithoutExtension + ".", true) ||
                    name.startsWith("albumart", true) || name.startsWith("cover", true) ||
                    name.substringBeforeLast('.').lowercase() in setOf("folder", "front")) {
                    if (name != custom && name.substringAfterLast('.').lowercase() !in
                        setOf("lrc", "elrc", "ttml", "srt", "xml", "txt", "cue", "jpg", "jpeg", "png", "webp", "tif", "tiff", "bmp")) continue
                    check(cursor.getString(0) == "$id/$name" && File(name).name == name &&
                        cursor.getString(3) != Document.MIME_TYPE_DIR &&
                        !cursor.isNull(2) && cursor.getLong(2) in 0..8_388_608 && entries.size < 64)
                    check(entries.put(name, cursor.getLong(2)) == null)
                }
            }
            check(exact && count == seen && (custom == null || custom in entries))
        }
        check(entries.values.sum() <= 32L * 1024 * 1024)
        return entries.keys.withIndex().associate { (index, name) ->
            val uri = DocumentsContract.buildDocumentUriUsingTree(tree, "$id/$name")
            val hash = MessageDigest.getInstance("SHA-256")
            val dest = directory?.resolve("side-$index")
            checkNotNull(resolver.openInputStream(uri)).use { input ->
                dest?.outputStream().use { output ->
                    val bytes = ByteArray(65536)
                    var total = 0L
                    while (true) {
                        val n = input.read(bytes)
                        if (n == -1) break
                        total += n
                        check(total <= entries.getValue(name))
                        hash.update(bytes, 0, n)
                        output?.write(bytes, 0, n)
                    }
                    check(total == entries.getValue(name))
                    output?.fd?.sync()
                }
            }
            name to hash.digest().hex().also { check(dest == null || dest.sha256() == it) }
        }
    }
}
