/*
 * SPDX-FileCopyrightText: 2024-2026 Anjishnu Nandi <https://github.com/cromaguy>
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package chromahub.rhythm.app.util

import chromahub.rhythm.app.infrastructure.provider.RhythmAlbumArtProvider
import chromahub.rhythm.app.infrastructure.service.player.isCatalogItem
import chromahub.rhythm.app.core.domain.scan.CurrentAsset
import android.content.ContentResolver
import android.content.Context
import android.content.IntentSender
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import android.util.Log
import android.webkit.MimeTypeMap
import org.jaudiotagger.audio.AudioFileIO
import androidx.core.net.toUri
import chromahub.rhythm.app.shared.data.model.Song
import chromahub.rhythm.app.shared.presentation.components.bottomsheets.ExtendedSongInfo
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import com.kyant.taglib.TagLib
import android.content.res.AssetFileDescriptor
import android.os.ParcelFileDescriptor


/**
 * Data class representing a pending delete request for Android 10/11+
 */
data class PendingDeleteRequest(
    val intentSender: IntentSender?,
    val operation: String
)

/**
 * Utility class for handling media-related operations
 */
object MediaUtils {
    private const val TAG = "MediaUtils"
    private const val EMBEDDED_ARTWORK_CACHE_DIR = "embedded_artwork"
    private const val EMBEDDED_ART_CACHE_MAX_BYTES = 96L * 1024 * 1024
    private const val EMBEDDED_ART_CACHE_MAX_FILES = 600
    private const val EMBEDDED_ART_CACHE_CLEANUP_INTERVAL_MS = 10 * 60 * 1000L

    @Volatile
    private var lastEmbeddedArtworkCleanupMs: Long = 0L

    private val NO_FOLDER_COVER_SENTINEL = File("")
    private val folderCoverCache = ConcurrentHashMap<String, File>()

    private const val RAW_ART_CACHE_MAX_BYTES = 24L * 1024 * 1024
    private const val RAW_ART_MAX_ENTRY_BYTES = 8L * 1024 * 1024
    private const val RAW_ART_CACHE_MAX_ENTRIES = 1024
    private const val ART_L2_DIR = "rhythm_art_l2"
    private const val ART_L2_MAX_BYTES = 32L * 1024 * 1024
    private const val ART_L2_MAX_FILES = 400

    private val rawArtworkCacheLock = Any()
    private var rawArtworkCacheBytes = 0L
    private val rawArtworkCache = object : LinkedHashMap<String, ByteArray>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, ByteArray>): Boolean = false
    }

    private val NO_ARTWORK_SENTINEL = ByteArray(0)

    private val rawArtworkRefCounts = HashMap<ByteArray, Int>()

    private fun acquireRefLocked(value: ByteArray) {
        rawArtworkRefCounts[value] = (rawArtworkRefCounts[value] ?: 0) + 1
    }

    private fun releaseRefLocked(value: ByteArray) {
        val remaining = (rawArtworkRefCounts[value] ?: 1) - 1
        if (remaining <= 0) {
            rawArtworkRefCounts.remove(value)
            rawArtworkCacheBytes -= value.size
        } else {
            rawArtworkRefCounts[value] = remaining
        }
    }

    private fun putRawArtwork(key: String, value: ByteArray) {
        synchronized(rawArtworkCacheLock) {
            val existing = rawArtworkCache[key]
            if (existing != null) {
                if (existing === value) return
                releaseRefLocked(existing)
            }
            rawArtworkCache[key] = value
            if ((rawArtworkRefCounts[value] ?: 0) == 0) {
                rawArtworkCacheBytes += value.size
            }
            acquireRefLocked(value)
            val iterator = rawArtworkCache.entries.iterator()
            while ((rawArtworkCacheBytes > RAW_ART_CACHE_MAX_BYTES || rawArtworkCache.size > RAW_ART_CACHE_MAX_ENTRIES) && iterator.hasNext()) {
                val entry = iterator.next()
                iterator.remove()
                releaseRefLocked(entry.value)
            }
        }
    }

    internal fun getRawArtworkCacheBytesForTesting(): Long = synchronized(rawArtworkCacheLock) { rawArtworkCacheBytes }
    internal fun getRawArtworkCacheSizeForTesting(): Int = synchronized(rawArtworkCacheLock) { rawArtworkCache.size }
    internal fun putRawArtworkForTesting(key: String, value: ByteArray) = putRawArtwork(key, value)

    private const val FOLDER_COVER_BYTES_MAX_ENTRIES = 256
    private const val FOLDER_COVER_BYTES_MAX_BYTES = 12L * 1024 * 1024
    private const val FOLDER_COVER_MAX_ENTRY_BYTES = 4L * 1024 * 1024

    private val folderCoverBytesLock = Any()
    private var folderCoverBytesTotal = 0L
    private val folderCoverBytesCache = object : LinkedHashMap<String, ByteArray>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, ByteArray>): Boolean = false
    }

    private fun folderCoverKey(coverFile: File): String? = try {
        if (!coverFile.isFile) null
        else "${coverFile.canonicalPath}|${coverFile.lastModified()}|${coverFile.length()}"
    } catch (_: Exception) {
        null
    }

    private fun cachedFolderCoverBytes(coverFile: File): ByteArray? {
        val key = folderCoverKey(coverFile) ?: return null
        synchronized(folderCoverBytesLock) {
            return folderCoverBytesCache[key]
        }
    }

    private fun cacheFolderCoverBytes(coverFile: File?, bytes: ByteArray) {
        if (coverFile == null || bytes.isEmpty() || bytes.size > FOLDER_COVER_MAX_ENTRY_BYTES) return
        val key = folderCoverKey(coverFile) ?: return
        synchronized(folderCoverBytesLock) {
            folderCoverBytesCache[key]?.let { folderCoverBytesTotal -= it.size }
            folderCoverBytesCache[key] = bytes
            folderCoverBytesTotal += bytes.size
            val iterator = folderCoverBytesCache.entries.iterator()
            while ((folderCoverBytesTotal > FOLDER_COVER_BYTES_MAX_BYTES || folderCoverBytesCache.size > FOLDER_COVER_BYTES_MAX_ENTRIES) && iterator.hasNext()) {
                val entry = iterator.next()
                iterator.remove()
                folderCoverBytesTotal -= entry.value.size
            }
        }
    }

    private val artL2WriteCounter = AtomicInteger(0)
    private val rawArtInFlight = ConcurrentHashMap<String, CountDownLatch>()
    private val artL2FileNameRegex = Regex("^[0-9a-f]{64}$")

    private fun rawArtworkCacheKey(filePath: String?): String? {
        if (filePath.isNullOrBlank()) return null
        return try {
            val file = File(filePath)
            if (!file.isFile) return null
            "${file.canonicalPath}|${file.lastModified()}|${file.length()}"
        } catch (_: Exception) {
            null
        }
    }

    fun clearRawArtworkCache() {
        synchronized(rawArtworkCacheLock) {
            rawArtworkCache.clear()
            rawArtworkCacheBytes = 0L
            rawArtworkRefCounts.clear()
        }
        synchronized(folderCoverBytesLock) {
            folderCoverBytesCache.clear()
            folderCoverBytesTotal = 0L
        }
        folderCoverCache.clear()
    }

    private fun artworkL2Dir(baseCacheDir: File): File = File(baseCacheDir, ART_L2_DIR)

    private fun sha256Hex(value: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(value.toByteArray(Charsets.UTF_8))
        return digest.joinToString(separator = "") { byte -> "%02x".format(byte.toInt() and 0xFF) }
    }

    private fun l2KeyForFile(cacheKey: String): String = sha256Hex("rhythm_art_l2|$cacheKey")

    private fun readArtworkFromDiskCache(baseCacheDir: File, l2Key: String): ByteArray? {
        return try {
            if (!artL2FileNameRegex.matches(l2Key)) return null
            val file = File(artworkL2Dir(baseCacheDir), l2Key)
            if (!file.isFile) return null
            file.setLastModified(System.currentTimeMillis())
            val bytes = file.readBytes()
            if (bytes.isEmpty()) null else bytes
        } catch (_: Exception) {
            null
        }
    }

    private fun writeArtworkToDiskCache(baseCacheDir: File, l2Key: String, bytes: ByteArray) {
        try {
            if (bytes.isEmpty() || bytes.size > RAW_ART_MAX_ENTRY_BYTES) return
            if (!artL2FileNameRegex.matches(l2Key)) return
            val dir = artworkL2Dir(baseCacheDir)
            if (!dir.exists() && !dir.mkdirs()) return
            val target = File(dir, l2Key)
            if (target.isFile && target.length() == bytes.size.toLong()) return
            val temp = File.createTempFile("art", ".tmp", dir)
            try {
                temp.writeBytes(bytes)
                if (!temp.renameTo(target)) {
                    temp.delete()
                }
            } catch (writeError: Exception) {
                temp.delete()
                throw writeError
            }
            if (artL2WriteCounter.incrementAndGet() % 32 == 0) {
                pruneArtworkDiskCache(baseCacheDir)
            }
        } catch (_: Exception) {
        }
    }

    private fun pruneArtworkDiskCache(baseCacheDir: File) {
        try {
            val dir = artworkL2Dir(baseCacheDir)
            val files = dir.listFiles { file -> file.isFile } ?: return
            val now = System.currentTimeMillis()
            files.filterNot { artL2FileNameRegex.matches(it.name) }
                .filter { now - it.lastModified() > 10 * 60 * 1000L }
                .forEach { it.delete() }
            val known = files.filter { artL2FileNameRegex.matches(it.name) }
            var total = known.sumOf { it.length() }
            val lru = known.sortedBy { it.lastModified() }.toMutableList()
            while ((total > ART_L2_MAX_BYTES || lru.size > ART_L2_MAX_FILES) && lru.isNotEmpty()) {
                val file = lru.removeAt(0)
                val size = file.length()
                if (file.delete()) {
                    total -= size
                }
            }
        } catch (_: Exception) {
        }
    }

    fun clearArtworkDiskCache(baseCacheDir: File) {
        try {
            artworkL2Dir(baseCacheDir).deleteRecursively()
        } catch (_: Exception) {
        }
    }

    fun openArtworkDiskCacheDescriptor(baseCacheDir: File, filePath: String?, recordingId: String): AssetFileDescriptor? {
        val key = rawArtworkCacheKey(filePath)?.let { "$recordingId|$it" } ?: return null
        return try {
            val l2Key = l2KeyForFile(key)
            if (!artL2FileNameRegex.matches(l2Key)) return null
            val file = File(artworkL2Dir(baseCacheDir), l2Key)
            if (!file.isFile || file.length() <= 0L) return null
            file.setLastModified(System.currentTimeMillis())
            AssetFileDescriptor(
                ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY),
                0,
                file.length()
            )
        } catch (_: Exception) {
            null
        }
    }

    internal suspend fun previewArtwork(context: Context, song: Song): Uri? {
        if (!song.isCatalogItem()) return song.artworkUri
        val current = CurrentAsset(context).resolve(song.id) ?: return null
        val uri = current.artworkUri
        if (uri != null && uri.authority != MediaStore.AUTHORITY &&
            (uri.scheme != "file" || uri.path?.let { File(it).isFile } == true)) return uri
        return RhythmAlbumArtProvider.buildSongUri(current.id, current.path, current.albumId, current.uri)
    }

    /**
     * Finds a song in MediaStore that matches the given external file URI.
     * This helps identify if an external file is actually in the user's library,
     * preventing duplicate song entries and ensuring consistent playback.
     *
     * @param context The application context
     * @param uri The URI of the external file
     * @return A Song object from MediaStore if found, null otherwise
     */
    suspend fun findSongInMediaStore(context: Context, uri: Uri): Song? {
        val current = CurrentAsset(context).forUri(uri)
        // A failed catalog lookup must not fall through to an unverified playback request.
        if (uri.authority == MediaStore.AUTHORITY || uri.scheme == "file") {
            requireNotNull(current) { "Unavailable audio asset" }
        }
        return current
    }

    /**
     * Extracts metadata from an external audio file
     * @param context The application context
     * @param uri The URI of the audio file
     * @return A Song object with metadata extracted from the file
     */
    fun extractMetadataFromUri(context: Context, uri: Uri): Song {
        Log.d(TAG, "Extracting metadata from URI: $uri")
        val contentResolver = context.contentResolver
        val retriever = MediaMetadataRetriever()
        var title: String? = null
        var artist: String? = null
        var album: String? = null
        var duration: Long = 0
        var artworkUri: Uri? = null
        var year: Int = 0
        var genre: String? = null
        var trackNumber = 0
        var discNumber = 1

        try {
            // First verify we can access the URI
            try {
                contentResolver.openInputStream(uri)?.use { stream ->
                    // Read a small amount to ensure the file is accessible
                    val buffer = ByteArray(1024)
                    stream.read(buffer)
                    Log.d(TAG, "URI is accessible and readable")
                }
            } catch (e: Exception) {
                Log.e(TAG, "Cannot access URI: $uri", e)
                throw IllegalArgumentException("Cannot access file at $uri", e)
            }

            // Try to get basic info from content resolver (with error handling)
            try {
                contentResolver.query(
                    uri,
                    arrayOf(MediaStore.MediaColumns.DISPLAY_NAME, MediaStore.MediaColumns.TITLE),
                    null,
                    null,
                    null
                )?.use { cursor ->
                    if (cursor.moveToFirst()) {
                        // Try to get file metadata from content resolver
                        val displayNameIndex =
                            cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.DISPLAY_NAME)
                        val titleIndex = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.TITLE)

                        if (displayNameIndex != -1) {
                            val displayName = cursor.getString(displayNameIndex)
                            if (!displayName.isNullOrBlank()) {
                                // Remove extension from display name to use as fallback title
                                title = displayName.substringBeforeLast(".")
                                Log.d(TAG, "Got display name: $displayName")
                            }
                        }

                        if (titleIndex != -1) {
                            val cursorTitle = cursor.getString(titleIndex)
                            if (!cursorTitle.isNullOrBlank()) {
                                title = cursorTitle
                                Log.d(TAG, "Got cursor title: $cursorTitle")
                            }
                        }
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "Could not query content resolver for basic metadata", e)
                // Continue with MediaMetadataRetriever
            }

            // Now use MediaMetadataRetriever for more detailed metadata
            try {
                retriever.setDataSource(context, uri)

                // Extract metadata
                val extractedTitle =
                    retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_TITLE)
                val extractedArtist =
                    retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ARTIST)
                val extractedAlbum =
                    retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ALBUM)
                val extractedDuration =
                    retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                val extractedYear =
                    retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_YEAR)
                        ?: retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DATE)
                val extractedGenre =
                    retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_GENRE)
                val extractedTrack =
                    retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_CD_TRACK_NUMBER)
                val extractedDisc =
                    retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DISC_NUMBER)

                // Use extracted metadata if available, otherwise use fallbacks
                val rawTitleStr = extractedTitle ?: title ?: uri.lastPathSegment?.substringBeforeLast(".") ?: "Unknown"
                title = MetadataHeuristics.normalizeMetadataText(rawTitleStr) ?: rawTitleStr

                val rawArtistStr = extractedArtist ?: "Unknown Artist"
                artist = MetadataHeuristics.normalizeMetadataText(rawArtistStr) ?: rawArtistStr

                val rawAlbumStr = extractedAlbum ?: "Unknown Album"
                album = MetadataHeuristics.normalizeMetadataText(rawAlbumStr) ?: rawAlbumStr

                duration = extractedDuration?.toLongOrNull() ?: 0L
                year = MetadataHeuristics.parseYear(extractedYear)
                genre = MetadataHeuristics.normalizeMetadataText(extractedGenre)

                val rawTrackVal = extractedTrack?.substringBefore('/')?.toIntOrNull() ?: 0
                val parsedTrack = if (rawTrackVal >= 1000) rawTrackVal % 1000 else rawTrackVal
                val parsedDisc = if (rawTrackVal >= 1000) rawTrackVal / 1000 else (extractedDisc?.substringBefore('/')?.toIntOrNull() ?: 1)
                trackNumber = parsedTrack
                discNumber = parsedDisc

                Log.d(
                    TAG,
                    "Metadata extraction successful: Title=$title, Artist=$artist, Duration=$duration, Genre=$genre, Year=$year, Track=$parsedTrack, Disc=$parsedDisc"
                )
            } catch (e: Exception) {
                Log.w(TAG, "MediaMetadataRetriever failed, using fallback values", e)
                // Use basic fallbacks
                title = title ?: uri.lastPathSegment?.substringBeforeLast(".") ?: "Unknown File"
                artist = "Unknown Artist"
                album = "Unknown Album"
                duration = 0L
                year = 0
                genre = null
            }

            // Extract and cache embedded album art with bounded disk usage.
            val embeddedArt = retriever.embeddedPicture
            if (embeddedArt != null && embeddedArt.isNotEmpty()) {
                artworkUri = cacheEmbeddedArtworkBytes(
                    songUri = uri,
                    cacheDir = context.cacheDir,
                    embeddedArt = embeddedArt,
                    lossless = false
                )
            }

            // If we couldn't extract artwork, try to generate a placeholder
            if (artworkUri == null) {
                artworkUri = ImageUtils.generatePlaceholderImage(
                    name = title,
                    size = 500,
                    cacheDir = context.cacheDir
                )
            }

            Log.d(
                TAG,
                "Extracted metadata - Title: $title, Artist: $artist, Album: $album, Duration: $duration"
            )
        } catch (e: Exception) {
            Log.e(TAG, "Error extracting metadata", e)
        } finally {
            try {
                retriever.release()
            } catch (e: Exception) {
                Log.e(TAG, "Error releasing MediaMetadataRetriever", e)
            }
        }

        // Create and return a Song object with the extracted metadata
        return Song(
            id = "external_${java.util.UUID.randomUUID()}",
            dateAdded = 0L,
            dateModified = 0L,
            title = title ?: "Unknown",
            artist = artist ?: "Unknown Artist",
            album = album ?: "Unknown Album",
            duration = duration,
            uri = uri,
            artworkUri = artworkUri,
            trackNumber = trackNumber,
            discNumber = discNumber,
            year = year,
            genre = genre
        )
    }

    /**
     * Gets the mime type of a file from its URI
     * @param context The application context
     * @param uri The URI of the file
     * @return The mime type of the file, or null if it couldn't be determined
     */
    fun getMimeType(context: Context, uri: Uri): String? {
        return when (uri.scheme) {
            ContentResolver.SCHEME_CONTENT -> context.contentResolver.getType(uri)
            ContentResolver.SCHEME_FILE -> {
                val fileExtension = MimeTypeMap.getFileExtensionFromUrl(uri.toString())
                MimeTypeMap.getSingleton().getMimeTypeFromExtension(fileExtension.lowercase())
            }

            else -> null
        }
    }

    fun getMediaMimeType(context: Context, uri: Uri): String? {
        val type = getMimeType(context, uri)
        if (type != null && type != "application/octet-stream") {
            return type
        }
        val path = uri.path ?: uri.toString()
        val extension = path.substringAfterLast('.', "").lowercase()
        return when (extension) {
            "opus", "opa" -> "audio/ogg"
            "ogg", "oga" -> "audio/ogg"
            "mkv", "mka" -> "audio/x-matroska"
            "mp3" -> "audio/mpeg"
            "m4a", "m4b", "mp4" -> "audio/mp4"
            "flac" -> "audio/flac"
            "wav" -> "audio/wav"
            "aac", "adts" -> "audio/aac"
            "ac3" -> "audio/ac3"
            "eac", "eac3" -> "audio/eac3"
            "ac4" -> "audio/ac4"
            "mhm", "mhm1" -> "audio/mhm1"
            "mid", "midi" -> "audio/midi"
            "ape" -> "audio/x-ape"
            "wv" -> "audio/x-wavpack"
            "tta" -> "audio/x-tta"
            "tak" -> "audio/x-tak"
            "aiff", "aif" -> "audio/aiff"
            "dsf", "dff", "dsd" -> "audio/dsd"
            else -> type
        }
    }


    /**
     * Gets extended information about a song including file size, bitrate, sample rate, etc.
     * @param context The application context
     * @param song The song to get extended info for
     * @return ExtendedSongInfo with additional metadata
     */
    fun getExtendedSongInfo(context: Context, song: Song): ExtendedSongInfo {
        val contentResolver = context.contentResolver
        val retriever = MediaMetadataRetriever()

        var fileSize = 0L
        var bitrate = "Unknown"
        var sampleRate = "Unknown"
        var format = "Unknown"
        val dateAdded = song.dateAdded
        var dateModified = 0L
        var filePath = song.path ?: ""
        var composer = ""
        var discNumber = 0
        var totalTracks = 0
        var albumArtist = ""
        var year = 0
        var mimeType = ""
        var channels = "Unknown"
        var hasLyrics = false
        var isBookmark = -1L
        var genre = song.genre // Initialize with existing song genre

        // Use song's built-in audio metadata if available
        if (song.bitrate != null) {
            bitrate = "${song.bitrate / 1000} kbps"
        }
        if (song.sampleRate != null) {
            sampleRate = "${song.sampleRate / 1000} kHz"
        }
        if (song.channels != null) {
            channels = when (song.channels) {
                1 -> "Mono"
                2 -> "Stereo"
                6 -> "5.1 Surround"
                8 -> "7.1 Surround"
                else -> "${song.channels} channels"
            }
        }
        if (song.codec != null) {
            format = song.codec
        }

        try {
            // Query ContentResolver for file information
            val projection = mutableListOf(
                MediaStore.Audio.Media.DATA,
                MediaStore.Audio.Media.SIZE,
                MediaStore.Audio.Media.DATE_ADDED,
                MediaStore.Audio.Media.DATE_MODIFIED,
                MediaStore.Audio.Media.COMPOSER,
                MediaStore.Audio.Media.TRACK,
                MediaStore.Audio.Media.YEAR,
                MediaStore.Audio.Media.MIME_TYPE,
                MediaStore.Audio.Media._ID // Need song ID for genre lookup
            ).apply {
                if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) {
                    add(MediaStore.Audio.Media.DISC_NUMBER)
                    add(MediaStore.Audio.Media.ALBUM_ARTIST)
                }
            }.toTypedArray()

            contentResolver.query(
                song.uri,
                projection,
                null,
                null,
                null
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val dataIndex = cursor.getColumnIndex(MediaStore.Audio.Media.DATA)
                    val sizeIndex = cursor.getColumnIndex(MediaStore.Audio.Media.SIZE)
                    val dateModifiedIndex = cursor.getColumnIndex(MediaStore.Audio.Media.DATE_MODIFIED)
                    val composerIndex = cursor.getColumnIndex(MediaStore.Audio.Media.COMPOSER)
                    val trackIndex = cursor.getColumnIndex(MediaStore.Audio.Media.TRACK)
                    val discNumberIndex = cursor.getColumnIndex(MediaStore.Audio.Media.DISC_NUMBER)
                    val albumArtistIndex = cursor.getColumnIndex(MediaStore.Audio.Media.ALBUM_ARTIST)
                    val yearIndex = cursor.getColumnIndex(MediaStore.Audio.Media.YEAR)
                    val mimeTypeIndex = cursor.getColumnIndex(MediaStore.Audio.Media.MIME_TYPE)
                    val songIdIndex = cursor.getColumnIndex(MediaStore.Audio.Media._ID)

                    if (dataIndex != -1) {
                        val retrievedPath = cursor.getString(dataIndex)
                        if (!retrievedPath.isNullOrBlank()) {
                            filePath = retrievedPath
                        }
                    }
                    if (sizeIndex != -1) {
                        fileSize = cursor.getLong(sizeIndex)
                    }
                    val rawDateModified = if (dateModifiedIndex != -1) cursor.getLong(dateModifiedIndex) else 0L
                    dateModified = if (rawDateModified in 1..99_999_999_999L) rawDateModified * 1000L else rawDateModified
                    composer = if (composerIndex != -1) cursor.getString(composerIndex) ?: "" else ""
                    albumArtist = if (albumArtistIndex != -1) cursor.getString(albumArtistIndex) ?: "" else ""
                    year = if (yearIndex != -1) cursor.getInt(yearIndex) else 0
                    mimeType = if (mimeTypeIndex != -1) cursor.getString(mimeTypeIndex) ?: "" else ""
                    val songId = if (songIdIndex != -1) cursor.getLong(songIdIndex) else null

                    // Use enhanced genre detection with multiple fallbacks
                    if (genre.isNullOrEmpty() && songId != null && songId in 1..Int.MAX_VALUE.toLong()) {
                        genre = getGenreForSong(context, song.uri, songId.toInt())
                    }

                    // isBookmark is not available in all Android versions, so we'll skip it

                    // Extract track and disc numbers from TRACK field
                    val trackInfo = if (trackIndex != -1) cursor.getInt(trackIndex) else 0
                    if (trackInfo > 0) {
                        if (trackInfo >= 1000) {
                            discNumber = trackInfo / 1000
                            totalTracks = trackInfo % 1000
                        } else {
                            totalTracks = trackInfo
                        }
                    }
                    if (discNumberIndex >= 0 && !cursor.isNull(discNumberIndex)) {
                        cursor.getInt(discNumberIndex).takeIf { it > 0 }?.let { discNumber = it }
                    }
                }
            }

            if (fileSize <= 0L && filePath.isNotEmpty()) {
                try {
                    val file = File(filePath)
                    if (file.exists()) {
                        fileSize = file.length()
                    }
                } catch (e: Exception) {
                    // Ignore
                }
            }

            // Use MediaMetadataRetriever for additional audio metadata
            if (filePath.isNotEmpty()) {
                retriever.setDataSource(filePath)

                // Get bitrate
                val bitrateStr =
                    retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_BITRATE)
                if (bitrateStr != null) {
                    val bitrateValue = bitrateStr.toIntOrNull()
                    if (bitrateValue != null) {
                        bitrate = "${bitrateValue / 1000} kbps"
                    }
                }

                // Get sample rate - METADATA_KEY_SAMPLERATE is available since API 31
                val sampleRateStr = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_SAMPLERATE)
                } else {
                    null
                }

                if (sampleRateStr != null) {
                    val sampleRateValue = sampleRateStr.toIntOrNull()
                    if (sampleRateValue != null) {
                        sampleRate = "${sampleRateValue} Hz"
                    }
                }

                // Get number of audio channels using MediaExtractor (correct method)
                // Only extract if song doesn't already have this info
                if (channels == "Unknown") {
                    var extractor: android.media.MediaExtractor? = null
                    try {
                        extractor = android.media.MediaExtractor()
                        extractor.setDataSource(filePath)

                        // Find the audio track
                        for (i in 0 until extractor.trackCount) {
                            val format = extractor.getTrackFormat(i)
                            val mime = format.getString(android.media.MediaFormat.KEY_MIME)

                            if (mime?.startsWith("audio/") == true) {
                                // Get channel count from MediaFormat
                                if (format.containsKey(android.media.MediaFormat.KEY_CHANNEL_COUNT)) {
                                    val channelCount =
                                        format.getInteger(android.media.MediaFormat.KEY_CHANNEL_COUNT)
                                    channels = when (channelCount) {
                                        1 -> "Mono"
                                        2 -> "Stereo"
                                        6 -> "5.1 Surround"
                                        8 -> "7.1 Surround"
                                        else -> "$channelCount channels"
                                    }
                                }
                                break
                            }
                        }
                    } catch (e: Exception) {
                        Log.w(
                            TAG,
                            "Error extracting channel count with MediaExtractor: ${e.message}"
                        )
                        channels = "Stereo" // Default fallback
                    } finally {
                        try {
                            extractor?.release()
                        } catch (e: Exception) {
                            Log.w(TAG, "Error releasing MediaExtractor: ${e.message}")
                        }
                    }
                }

                // Check for lyrics availability (METADATA_KEY_LYRICS not available in all versions)
                // We'll skip lyrics detection for now to maintain compatibility
                hasLyrics = false

                // Fill in missing composer if available from MediaMetadataRetriever
                if (composer.isEmpty()) {
                    val composerStr =
                        retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_COMPOSER)
                    if (!composerStr.isNullOrEmpty()) {
                        composer = composerStr
                    }
                }

                // Fill in missing album artist if available
                if (albumArtist.isEmpty()) {
                    val albumArtistStr =
                        retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ALBUMARTIST)
                    if (!albumArtistStr.isNullOrEmpty()) {
                        albumArtist = albumArtistStr
                    }
                }

                // Fill in missing year if available
                if (year == 0) {
                    val yearStr =
                        retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_YEAR)
                            ?: retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DATE)
                    if (!yearStr.isNullOrEmpty()) {
                        year = MetadataHeuristics.parseYear(yearStr)
                    }
                }

                if (year == 0 && filePath.lowercase().endsWith(".flac")) {
                    try {
                        val flacFile = File(filePath)
                        if (flacFile.exists() && flacFile.canRead()) {
                            ParcelFileDescriptor.open(flacFile, ParcelFileDescriptor.MODE_READ_ONLY).use { fd ->
                                val metadata = TagLib.getMetadata(fd.detachFd())
                                val dateVal = metadata?.propertyMap?.get("DATE")?.firstOrNull() ?: metadata?.propertyMap?.get("YEAR")?.firstOrNull()
                                year = MetadataHeuristics.parseYear(dateVal)
                            }
                        }
                    } catch (_: Exception) {}
                }

                // Fill in missing genre if available from MediaMetadataRetriever
                if (genre.isNullOrEmpty()) {
                    val genreStr =
                        retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_GENRE)
                    if (!genreStr.isNullOrEmpty()) {
                        genre = genreStr
                    }
                }

                composer = MetadataHeuristics.normalizeMetadataText(composer) ?: ""
                albumArtist = MetadataHeuristics.normalizeMetadataText(albumArtist) ?: ""
                genre = MetadataHeuristics.normalizeMetadataText(genre)

                // Determine format from file extension and MIME type
                val file = File(filePath)
                val extension = file.extension.lowercase()

                // Try to detect advanced audio format using AudioFormatDetector
                val audioFormatInfo = try {
                    AudioFormatDetector.detectFormat(context, song.uri)
                } catch (e: Exception) {
                    Log.w(TAG, "AudioFormatDetector failed, using fallback detection", e)
                    null
                }

                // Use detected codec or fall back to extension-based detection
                format = when {
                    audioFormatInfo != null && audioFormatInfo.codec != "Unknown" -> audioFormatInfo.codec
                    mimeType.contains("mp3", ignoreCase = true) || extension == "mp3" -> "MP3"
                    mimeType.contains("flac", ignoreCase = true) || extension == "flac" -> "FLAC"
                    mimeType.contains("ogg", ignoreCase = true) || extension == "ogg" || extension == "oga" -> "OGG"
                    mimeType.contains("alac", ignoreCase = true) || extension == "alac" -> "ALAC"
                    mimeType.contains("opus", ignoreCase = true) || extension == "opus" || extension == "opa" -> "Opus"
                    mimeType.contains("ac3", ignoreCase = true) || mimeType.contains("ac-3", ignoreCase = true) || extension == "ac3" -> "AC-3"
                    mimeType.contains("ac4", ignoreCase = true) || extension == "ac4" -> "AC-4"
                    mimeType.contains("truehd", ignoreCase = true) -> "TrueHD"
                    mimeType.contains("atmos", ignoreCase = true) -> "Dolby Atmos"
                    mimeType.contains("dts-hd", ignoreCase = true) || mimeType.contains("dtshd", ignoreCase = true) -> "DTS-HD MA"
                    mimeType.contains("dts", ignoreCase = true) -> "DTS"
                    mimeType.contains("dsd", ignoreCase = true) -> "DSD"
                    mimeType.contains("midi", ignoreCase = true) || extension == "mid" || extension == "midi" -> "MIDI"
                    extension == "m4a" -> {
                        // M4A can be AAC or ALAC - check with AudioFormatDetector
                        if (AudioFormatDetector.isALAC(context, song.uri)) "ALAC" else "AAC"
                    }

                    mimeType.contains("aac", ignoreCase = true) || extension == "aac" -> "AAC"
                    mimeType.contains("wav", ignoreCase = true) || extension == "wav" -> "WAV"
                    mimeType.contains("wma", ignoreCase = true) || extension == "wma" -> "WMA"
                    extension.isNotEmpty() -> extension.uppercase()
                    mimeType.isNotEmpty() -> mimeType.substringAfter("/").uppercase()
                    else -> "Unknown"
                }
            }

        } catch (e: Exception) {
            Log.e(TAG, "Error getting extended song info", e)
        } finally {
            try {
                retriever.release()
            } catch (e: Exception) {
                Log.e(TAG, "Error releasing MediaMetadataRetriever", e)
            }
        }

        // Detect audio format information for lossless, Dolby, etc.
        // Pass the song object to help with bit depth calculation
        val audioFormatInfo = try {
            AudioFormatDetector.detectFormat(context, song.uri, song)
        } catch (e: Exception) {
            Log.w(TAG, "AudioFormatDetector failed in getExtendedSongInfo", e)
            null
        }

        // Calculate detailed audio quality using AudioQualityDetector
        // Prefer Song's metadata when available as it's more reliable
        val songBitrate = song.bitrate ?: 0
        val songSampleRate = song.sampleRate ?: 0
        val songChannels = song.channels ?: 0

        val bitrateKbps = if (songBitrate > 0) {
            songBitrate / 1000
        } else {
            audioFormatInfo?.bitrateKbps ?: 0
        }

        val sampleRateValue = if (songSampleRate > 0) {
            songSampleRate
        } else {
            audioFormatInfo?.sampleRateHz ?: 0
        }

        val channelCountValue = if (songChannels > 0) {
            songChannels
        } else {
            audioFormatInfo?.channelCount ?: 2
        }

        val codecValue = audioFormatInfo?.codec ?: song.codec ?: format
        val bitDepthValue = audioFormatInfo?.bitDepth ?: 0

        val audioQuality = AudioQualityDetector.detectQuality(
            codec = codecValue,
            sampleRateHz = sampleRateValue,
            bitrateKbps = bitrateKbps,
            bitDepth = bitDepthValue,
            channelCount = channelCountValue
        )

        return ExtendedSongInfo(
            fileSize = fileSize,
            bitrate = bitrate,
            sampleRate = sampleRate,
            format = format,
            dateAdded = dateAdded,
            dateModified = dateModified,
            filePath = filePath,
            composer = composer,
            discNumber = discNumber,
            albumArtist = albumArtist,
            year = year,
            mimeType = mimeType,
            channels = channels,
            hasLyrics = hasLyrics,
            genre = genre ?: "", // Pass the extracted genre
            // Audio quality indicators (legacy)
            isLossless = audioQuality.isLossless,
            isDolby = audioQuality.isDolby,
            isDTS = audioQuality.isDTS,
            isHiRes = audioQuality.isHiRes,
            audioCodec = audioFormatInfo?.codec ?: format,
            formatName = audioFormatInfo?.formatName ?: format,
            // Enhanced quality information
            qualityType = audioQuality.qualityType.name,
            qualityLabel = audioQuality.qualityLabel,
            qualityDescription = audioQuality.qualityDescription,
            bitDepth = audioQuality.bitDepthEstimate,
            qualityCategory = audioQuality.category
        )
    }

    /**
     * Returns true if jaudiotagger can read and write the given file extension.
     * OGG Opus, WebM, MKA, and other non-Vorbis OGG variants are not supported.
     */
    fun isSupportedByJaudiotagger(extension: String): Boolean {
        return when (extension.lowercase()) {
            "mp3", "flac", "ogg", "wav", "wave", "aif", "aiff",
            "mp4", "m4a", "m4p", "m4b", "wma", "dsf", "dff",
            "opus", "opa" -> true
            else -> false
        }
    }

    /**
     * Gets the genre name from MediaStore.Audio.Genres table using the song ID
     * @param contentResolver The ContentResolver to use for queries
     * @param songId The song ID to look up genre for
     * @return The genre name, or null if not found
     */
    private fun getGenreNameFromMediaStore(contentResolver: ContentResolver, songUri: Uri, songId: Int): String? {
        // MediaStore.Audio.Genres table was deprecated in API 29 and is broken/unsupported on Android 11+ (API 30+)
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) return null
        return try {
            // First get the genre ID from the audio_genres_map table
            val genreIdProjection = arrayOf(MediaStore.Audio.Genres.Members.GENRE_ID)
            val genreIdCursor = contentResolver.query(
                MediaStore.Audio.Genres.getContentUriForAudioId(songUri.pathSegments.first(), songId),
                genreIdProjection,
                null,
                null,
                null
            )

            genreIdCursor?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val genreIdIndex =
                        cursor.getColumnIndex(MediaStore.Audio.Genres.Members.GENRE_ID)
                    if (genreIdIndex != -1) {
                        val genreId = cursor.getLong(genreIdIndex)

                        // Now get the genre name from the genres table
                        val genreNameProjection = arrayOf(MediaStore.Audio.Genres.NAME)
                        val genreNameCursor = contentResolver.query(
                            MediaStore.Audio.Genres.getContentUri(songUri.pathSegments.first()),
                            genreNameProjection,
                            "${MediaStore.Audio.Genres._ID} = ?",
                            arrayOf(genreId.toString()),
                            null
                        )

                        genreNameCursor?.use { nameCursor ->
                            if (nameCursor.moveToFirst()) {
                                val nameIndex =
                                    nameCursor.getColumnIndex(MediaStore.Audio.Genres.NAME)
                                if (nameIndex != -1) {
                                    val genreName = nameCursor.getString(nameIndex)
                                    Log.d(TAG, "Found genre name: $genreName for song ID: $songId")
                                    return genreName
                                }
                            }
                        }
                    }
                }
            }

            Log.d(TAG, "No genre found for song ID: $songId")
            null
        } catch (e: Exception) {
            Log.e(TAG, "Error getting genre name from MediaStore", e)
            null
        }
    }

    /**
     * Enhanced genre detection with multiple fallback methods
     * @param context The application context
     * @param songUri The URI of the song file
     * @param songId The song ID for MediaStore queries
     * @return The detected genre name, or null if not found
     */
    fun getGenreForSong(context: Context, songUri: Uri, songId: Int): String? {
        // Method 1: Try MediaStore.Audio.Media.GENRE column (may contain genre ID or name)
        try {
            val genreFromMediaStoreColumn = getGenreFromMediaStoreColumn(context, songUri)
            if (!genreFromMediaStoreColumn.isNullOrBlank()) {
                Log.d(
                    TAG,
                    "Found genre from MediaStore column: $genreFromMediaStoreColumn for song ID: $songId"
                )
                return genreFromMediaStoreColumn
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed to get genre from MediaStore column", e)
        }

        // Method 2: Try MediaStore.Audio.Genres table lookup
        try {
            val genreFromGenresTable = getGenreNameFromMediaStore(context.contentResolver, songUri, songId)
            if (!genreFromGenresTable.isNullOrBlank()) {
                Log.d(
                    TAG,
                    "Found genre from Genres table: $genreFromGenresTable for song ID: $songId"
                )
                return genreFromGenresTable
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed to get genre from Genres table", e)
        }

        // Method 3: Try MediaMetadataRetriever
        try {
            val genreFromRetriever = getGenreFromMediaMetadataRetriever(context, songUri)
            if (!genreFromRetriever.isNullOrBlank()) {
                Log.d(
                    TAG,
                    "Found genre from MediaMetadataRetriever: $genreFromRetriever for song URI: $songUri"
                )
                return genreFromRetriever
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed to get genre from MediaMetadataRetriever", e)
        }

        // Method 4: Try to infer genre from file path or filename patterns
        try {
            val genreFromPath = inferGenreFromPath(songUri)
            if (!genreFromPath.isNullOrBlank()) {
                Log.d(TAG, "Inferred genre from path: $genreFromPath for song URI: $songUri")
                return genreFromPath
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed to infer genre from path", e)
        }

        Log.d(TAG, "No genre found for song ID: $songId, URI: $songUri")
        return null
    }

    /**
     * Gets genre directly from MediaStore.Audio.Media.GENRE column
     * This column may contain either a genre ID or genre name depending on Android version
     */
    private fun getGenreFromMediaStoreColumn(context: Context, songUri: Uri): String? {
        // GENRE column only available on API 30+ (Android 11)
        if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.R) return null
        return try {
            val projection = arrayOf(MediaStore.Audio.Media.GENRE)
            context.contentResolver.query(
                songUri,
                projection,
                null,
                null,
                null
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val genreIndex = cursor.getColumnIndex(MediaStore.Audio.Media.GENRE)
                    if (genreIndex != -1) {
                        val genreValue = cursor.getString(genreIndex)?.trim()
                        if (!genreValue.isNullOrBlank()) {
                            // Check if it's a numeric genre ID or a genre name
                            val genreId = genreValue.toLongOrNull()
                            if (genreId != null && genreId > 0) {
                                // It's a genre ID, try to convert it to name
                                return getGenreNameFromId(context.contentResolver, songUri, genreId)
                            } else {
                                // It's already a genre name
                                return genreValue
                            }
                        }
                    }
                }
            }
            null
        } catch (e: Exception) {
            Log.e(TAG, "Error getting genre from MediaStore column", e)
            null
        }
    }

    /**
     * Converts a genre ID to genre name using the Genres table
     */
    private fun getGenreNameFromId(contentResolver: ContentResolver, songUri: Uri, genreId: Long): String? {
        return try {
            val projection = arrayOf(MediaStore.Audio.Genres.NAME)
            val selection = "${MediaStore.Audio.Genres._ID} = ?"
            val selectionArgs = arrayOf(genreId.toString())

            contentResolver.query(
                MediaStore.Audio.Genres.getContentUri(songUri.pathSegments.first()),
                projection,
                selection,
                selectionArgs,
                null
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val nameIndex = cursor.getColumnIndex(MediaStore.Audio.Genres.NAME)
                    if (nameIndex != -1) {
                        return cursor.getString(nameIndex)?.trim()
                    }
                }
            }
            null
        } catch (e: Exception) {
            Log.e(TAG, "Error converting genre ID to name", e)
            null
        }
    }

    /**
     * Gets genre from MediaMetadataRetriever
     */
    private fun getGenreFromMediaMetadataRetriever(context: Context, songUri: Uri): String? {
        val retriever = android.media.MediaMetadataRetriever()
        return try {
            retriever.setDataSource(context, songUri)
            val genre =
                retriever.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_GENRE)
            genre?.trim()?.takeIf { it.isNotBlank() }
        } catch (e: Exception) {
            Log.e(TAG, "Error getting genre from MediaMetadataRetriever", e)
            null
        } finally {
            try {
                retriever.release()
            } catch (e: Exception) {
                Log.e(TAG, "Error releasing MediaMetadataRetriever", e)
            }
        }
    }

    /**
     * Attempts to infer genre from file path or filename patterns
     */
    private fun inferGenreFromPath(songUri: Uri): String? {
        return try {
            val path = songUri.toString().lowercase()

            // Common genre patterns in file paths
            when {
                path.contains("rock") -> "Rock"
                path.contains("pop") -> "Pop"
                path.contains("hip.hop") || path.contains("hiphop") || path.contains("rap") -> "Hip Hop"
                path.contains("jazz") -> "Jazz"
                path.contains("classical") || path.contains("classic") -> "Classical"
                path.contains("electronic") || path.contains("electro") || path.contains("edm") -> "Electronic"
                path.contains("country") -> "Country"
                path.contains("blues") -> "Blues"
                path.contains("reggae") -> "Reggae"
                path.contains("folk") -> "Folk"
                path.contains("metal") -> "Metal"
                path.contains("punk") -> "Punk"
                path.contains("indie") -> "Indie"
                path.contains("alternative") -> "Alternative"
                path.contains("r&b") || path.contains("rnb") -> "R&B"
                path.contains("soul") -> "Soul"
                path.contains("funk") -> "Funk"
                path.contains("disco") -> "Disco"
                path.contains("dance") -> "Dance"
                path.contains("house") -> "House"
                path.contains("techno") -> "Techno"
                path.contains("trance") -> "Trance"
                path.contains("ambient") -> "Ambient"
                path.contains("soundtrack") || path.contains("ost") -> "Soundtrack"
                path.contains("instrumental") -> "Instrumental"
                path.contains("vocal") -> "Vocal"
                path.contains("christmas") || path.contains("holiday") -> "Holiday"
                path.contains("world") -> "World"
                path.contains("latin") -> "Latin"
                path.contains("african") -> "African"
                path.contains("asian") -> "Asian"
                else -> null
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error inferring genre from path", e)
            null
        }
    }

    /**
     * Extracts embedded album art directly from an audio file.
     * This bypasses the Android MediaStore cache and reads from the file header directly.
     *
     * @param context The application context
     * @param songUri The URI of the song file
     * @param cacheDir The cache directory to save the extracted artwork
     * @param lossless If true, saves raw bytes as PNG without re-compression; if false, compresses to JPEG quality 90
     * @return Uri pointing to the cached artwork file, or null if no embedded art found
     */
    fun extractEmbeddedAlbumArt(
        context: Context,
        songUri: Uri,
        cacheDir: File,
        lossless: Boolean = false,
        filePath: String? = null
    ): Uri? {
        getCachedEmbeddedAlbumArtUri(cacheDir, songUri, lossless, exactMatchOnly = true)?.let {
            return it
        }

        val embeddedArt = extractRawEmbeddedArtworkBytes(context, songUri, filePath)
        if (embeddedArt != null && embeddedArt.isNotEmpty()) {
            return cacheEmbeddedArtworkBytes(songUri, cacheDir, embeddedArt, lossless)
        }
        return null
    }

    /**
     * Resolves the underlying filesystem path for a song URI, or null if unresolvable.
     */
    fun resolveFilePathFromUri(context: Context, songUri: Uri): String? {
        if (songUri == Uri.EMPTY) return null
        return when (songUri.scheme) {
            "file" -> songUri.path
            "content" -> {
                try {
                    val projection = arrayOf(MediaStore.Audio.Media.DATA)
                    context.contentResolver.query(songUri, projection, null, null, null)?.use { cursor ->
                        if (cursor.moveToFirst()) {
                            val dataIndex = cursor.getColumnIndex(MediaStore.Audio.Media.DATA)
                            if (dataIndex != -1) cursor.getString(dataIndex) else null
                        } else null
                    }
                } catch (_: Exception) {
                    null
                }
            }
            else -> null
        }
    }

    /**
     * Extracts raw embedded artwork bytes on-demand without writing loose cache files.
     * Tries TagLib -> MediaMetadataRetriever -> jaudiotagger -> folder cover.
     */
    fun extractRawEmbeddedArtworkBytes(
        context: Context,
        songUri: Uri,
        filePath: String? = null,
        recordingId: String? = null
    ): ByteArray? {
        var embeddedArt: ByteArray? = null
        var fromTag = false

        val resolvedFilePath = if (!filePath.isNullOrBlank()) {
            filePath
        } else {
            resolveFilePathFromUri(context, songUri)
        }

        val cacheKey = rawArtworkCacheKey(resolvedFilePath)?.let { "$recordingId|$it" }
        cacheKey?.let { key ->
            val cached = synchronized(rawArtworkCacheLock) { rawArtworkCache[key] }
            if (cached != null) {
                return if (cached.isEmpty()) null else cached
            }
            readArtworkFromDiskCache(context.cacheDir, l2KeyForFile(key))?.let { disk ->
                putRawArtwork(key, disk)
                return disk
            }
        }

        var myLatch: CountDownLatch? = null
        if (cacheKey != null) {
            while (true) {
                val cached = synchronized(rawArtworkCacheLock) { rawArtworkCache[cacheKey] }
                if (cached != null) {
                    return if (cached.isEmpty()) null else cached
                }
                val candidate = CountDownLatch(1)
                val existing = rawArtInFlight.putIfAbsent(cacheKey, candidate)
                if (existing == null) {
                    myLatch = candidate
                    break
                }
                val completed = try {
                    existing.await(10, TimeUnit.SECONDS)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return null
                }
                if (!completed) {
                    rawArtInFlight.remove(cacheKey, existing)
                }
            }
        }

        try {
            if (resolvedFilePath != null) {
                try {
                    val file = File(resolvedFilePath)
                    if (file.exists() && file.canRead()) {
                        ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY).use { fd ->
                            val metadata = TagLib.getMetadata(fd.detachFd())
                            val pictures = metadata?.pictures
                            if (!pictures.isNullOrEmpty()) {
                                val firstPic = pictures.firstOrNull { it.pictureType.equals("Front Cover", ignoreCase = true) } ?: pictures.first()
                                if (firstPic.data.isNotEmpty()) {
                                    embeddedArt = firstPic.data
                                    fromTag = true
                                }
                            }
                        }
                    }
                } catch (_: Throwable) {
                }
            }

            if (embeddedArt == null || embeddedArt.isEmpty()) {
                var retriever: MediaMetadataRetriever? = null
                try {
                    retriever = MediaMetadataRetriever()
                    retriever.setDataSource(context, songUri)
                    val pic = retriever.embeddedPicture
                    if (pic != null && pic.isNotEmpty()) {
                        embeddedArt = pic
                        fromTag = true
                    }
                } catch (_: Exception) {
                } finally {
                    try {
                        retriever?.release()
                    } catch (_: Exception) {}
                }
            }

            if ((embeddedArt == null || embeddedArt.isEmpty()) && resolvedFilePath != null) {
                try {
                    val file = File(resolvedFilePath)
                    if (file.exists() && isSupportedByJaudiotagger(file.extension)) {
                        val audioFile = AudioFileIO.read(file)
                        val tag = audioFile.tag
                        val artwork = tag?.firstArtwork
                        val artworkBytes = artwork?.binaryData
                        if (artworkBytes != null && artworkBytes.isNotEmpty()) {
                            embeddedArt = artworkBytes
                            fromTag = true
                        }
                    }
                } catch (_: Exception) {
                }
            }

            if ((embeddedArt == null || embeddedArt.isEmpty()) && resolvedFilePath != null) {
                try {
                    val file = File(resolvedFilePath)
                    val parentFolder = file.parentFile
                    if (parentFolder != null && parentFolder.exists() && parentFolder.isDirectory) {
                        val parentPath = parentFolder.absolutePath
                        val coverFile = folderCoverCache.getOrPut(parentPath) {
                            findBestCover(parentFolder) ?: NO_FOLDER_COVER_SENTINEL
                        }
                        if (coverFile !== NO_FOLDER_COVER_SENTINEL && coverFile.exists()) {
                            val coverBytes = cachedFolderCoverBytes(coverFile)
                                ?: coverFile.readBytes().also { cacheFolderCoverBytes(coverFile, it) }
                            if (coverBytes.isNotEmpty()) {
                                embeddedArt = coverBytes
                            }
                        }
                    }
                } catch (_: Exception) {
                }
            }

            if (myLatch != null && cacheKey != null) {
                val art = embeddedArt
                if (art != null && art.isNotEmpty() && art.size <= RAW_ART_MAX_ENTRY_BYTES) {
                    putRawArtwork(cacheKey, art)
                    if (fromTag) {
                        writeArtworkToDiskCache(context.cacheDir, l2KeyForFile(cacheKey), art)
                    }
                } else if (art == null) {
                    putRawArtwork(cacheKey, NO_ARTWORK_SENTINEL)
                }
            }
        } finally {
            if (myLatch != null && cacheKey != null) {
                rawArtInFlight.remove(cacheKey, myLatch)
                myLatch.countDown()
            }
        }

        return embeddedArt
    }

    /**
     * Looks up cached embedded album artwork for a song URI.
     * Supports both the current cache layout and legacy file names.
     */
    fun getCachedEmbeddedAlbumArtUri(
        cacheDir: File,
        songUri: Uri,
        lossless: Boolean = false,
        exactMatchOnly: Boolean = false
    ): Uri? {
        val songKey = buildArtworkCacheKey(songUri)
        val primaryPrefix = if (lossless) "embedded_art_lossless_$songKey" else "embedded_art_$songKey"
        val fallbackPrefix = if (lossless) "embedded_art_$songKey" else "embedded_art_lossless_$songKey"
        val searchPrefixes = if (exactMatchOnly) listOf(primaryPrefix) else listOf(primaryPrefix, fallbackPrefix)

        val directoriesToSearch = mutableListOf(File(cacheDir, EMBEDDED_ARTWORK_CACHE_DIR))
        val parent = cacheDir.parentFile
        if (parent != null && parent.exists()) {
            val altDirName = if (cacheDir.name == "cache") "files" else "cache"
            directoriesToSearch.add(File(File(parent, altDirName), EMBEDDED_ARTWORK_CACHE_DIR))
        }

        val extensions = listOf("jpg", "png", "webp", "gif", "bmp", "img")
        for (dir in directoriesToSearch) {
            val modernCandidate = findFirstExistingArtworkFile(
                directory = dir,
                prefixes = searchPrefixes,
                extensions = extensions
            )
            if (modernCandidate != null) {
                return modernCandidate.toUri()
            }
        }

        val legacyHash = songUri.hashCode()
        val primaryLegacyPrefix = if (lossless) {
            "embedded_art_lossless_$legacyHash"
        } else {
            "embedded_art_$legacyHash"
        }
        val fallbackLegacyPrefix = if (lossless) {
            "embedded_art_$legacyHash"
        } else {
            "embedded_art_lossless_$legacyHash"
        }
        val searchLegacyPrefixes = if (exactMatchOnly) listOf(primaryLegacyPrefix) else listOf(primaryLegacyPrefix, fallbackLegacyPrefix)

        val legacyCandidate = findFirstExistingArtworkFile(
            directory = cacheDir,
            prefixes = searchLegacyPrefixes,
            extensions = extensions
        )
        if (legacyCandidate != null) {
            return legacyCandidate.toUri()
        }

        return null
    }

    private fun findFirstExistingArtworkFile(
        directory: File,
        prefixes: List<String>,
        extensions: List<String>
    ): File? {
        for (prefix in prefixes) {
            for (ext in extensions) {
                val candidate = File(directory, "$prefix.$ext")
                if (candidate.exists() && candidate.length() > 0L) {
                    return candidate
                }
            }
        }
        return null
    }

    private fun cacheEmbeddedArtworkBytes(
        songUri: Uri,
        cacheDir: File,
        embeddedArt: ByteArray,
        lossless: Boolean
    ): Uri? {
        if (embeddedArt.isEmpty()) return null

        getCachedEmbeddedAlbumArtUri(cacheDir, songUri, lossless, exactMatchOnly = true)?.let {
            maybePruneArtworkCache(cacheDir)
            return it
        }

        val artworkCacheDir = File(cacheDir, EMBEDDED_ARTWORK_CACHE_DIR)
        if (!artworkCacheDir.exists() && !artworkCacheDir.mkdirs()) {
            Log.w(TAG, "Could not create artwork cache directory: ${artworkCacheDir.absolutePath}")
            return null
        }

        val songKey = buildArtworkCacheKey(songUri)
        val prefix = if (lossless) "embedded_art_lossless_$songKey" else "embedded_art_$songKey"
        val detectedExtension = detectArtworkExtension(embeddedArt)

        val cachedFile = if (lossless) {
            val target = File(artworkCacheDir, "$prefix.$detectedExtension")
            when {
                target.exists() && target.length() > 0L -> target
                writeBytesAtomically(target, embeddedArt) -> target
                else -> null
            }
        } else {
            val lossyTarget = File(artworkCacheDir, "$prefix.jpg")
            when {
                lossyTarget.exists() && lossyTarget.length() > 0L -> lossyTarget
                writeLossyArtwork(lossyTarget, embeddedArt) -> lossyTarget
                else -> {
                    val fallbackTarget = File(artworkCacheDir, "$prefix.$detectedExtension")
                    when {
                        fallbackTarget.exists() && fallbackTarget.length() > 0L -> fallbackTarget
                        writeBytesAtomically(fallbackTarget, embeddedArt) -> fallbackTarget
                        else -> null
                    }
                }
            }
        }

        cachedFile ?: return null
        maybePruneArtworkCache(cacheDir)
        return cachedFile.toUri()
    }

    private fun writeLossyArtwork(targetFile: File, embeddedArt: ByteArray): Boolean {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(embeddedArt, 0, embeddedArt.size, bounds)

        val decodeOptions = BitmapFactory.Options().apply {
            inSampleSize = calculateInSampleSize(bounds.outWidth, bounds.outHeight, 1200, 1200)
        }

        val bitmap = BitmapFactory.decodeByteArray(embeddedArt, 0, embeddedArt.size, decodeOptions)
            ?: return false

        return try {
            writeBitmapAtomically(targetFile, bitmap, Bitmap.CompressFormat.JPEG, 88)
        } finally {
            bitmap.recycle()
        }
    }

    private fun writeBitmapAtomically(
        targetFile: File,
        bitmap: Bitmap,
        format: Bitmap.CompressFormat,
        quality: Int
    ): Boolean {
        val parent = targetFile.parentFile ?: return false
        if (!parent.exists() && !parent.mkdirs()) {
            return false
        }

        val tempFile = File(parent, "${targetFile.name}.tmp")
        return try {
            if (tempFile.exists()) {
                tempFile.delete()
            }

            var compressed = false
            FileOutputStream(tempFile).use { out ->
                compressed = bitmap.compress(format, quality, out)
                out.flush()
            }

            if (!compressed) {
                tempFile.delete()
                return false
            }

            replaceFile(tempFile, targetFile)
        } catch (e: Exception) {
            Log.w(TAG, "Failed to write bitmap cache file: ${targetFile.absolutePath}", e)
            tempFile.delete()
            false
        }
    }

    private fun writeBytesAtomically(targetFile: File, bytes: ByteArray): Boolean {
        val parent = targetFile.parentFile ?: return false
        if (!parent.exists() && !parent.mkdirs()) {
            return false
        }

        val tempFile = File(parent, "${targetFile.name}.tmp")
        return try {
            if (tempFile.exists()) {
                tempFile.delete()
            }

            FileOutputStream(tempFile).use { out ->
                out.write(bytes)
                out.flush()
            }

            replaceFile(tempFile, targetFile)
        } catch (e: Exception) {
            Log.w(TAG, "Failed to write artwork bytes: ${targetFile.absolutePath}", e)
            tempFile.delete()
            false
        }
    }

    private fun replaceFile(tempFile: File, targetFile: File): Boolean {
        if (targetFile.exists() && !targetFile.delete()) {
            return false
        }

        if (tempFile.renameTo(targetFile)) {
            return true
        }

        return try {
            tempFile.copyTo(targetFile, overwrite = true)
            tempFile.delete()
            true
        } catch (e: Exception) {
            Log.w(TAG, "Failed to move temp artwork file into place", e)
            false
        }
    }

    private fun calculateInSampleSize(
        width: Int,
        height: Int,
        requestedWidth: Int,
        requestedHeight: Int
    ): Int = ArtworkMediaUtils.calculateInSampleSize(width, height, requestedWidth, requestedHeight)

    private fun detectArtworkExtension(data: ByteArray): String {
        if (data.size >= 2 &&
            data[0] == 0xFF.toByte() &&
            data[1] == 0xD8.toByte()
        ) {
            return "jpg"
        }

        if (data.size >= 4 &&
            data[0] == 0x89.toByte() &&
            data[1] == 0x50.toByte() &&
            data[2] == 0x4E.toByte() &&
            data[3] == 0x47.toByte()
        ) {
            return "png"
        }

        if (data.size >= 12 &&
            data[0] == 'R'.code.toByte() &&
            data[1] == 'I'.code.toByte() &&
            data[2] == 'F'.code.toByte() &&
            data[3] == 'F'.code.toByte() &&
            data[8] == 'W'.code.toByte() &&
            data[9] == 'E'.code.toByte() &&
            data[10] == 'B'.code.toByte() &&
            data[11] == 'P'.code.toByte()
        ) {
            return "webp"
        }

        if (data.size >= 4 &&
            data[0] == 'G'.code.toByte() &&
            data[1] == 'I'.code.toByte() &&
            data[2] == 'F'.code.toByte() &&
            data[3] == '8'.code.toByte()
        ) {
            return "gif"
        }

        if (data.size >= 2 &&
            data[0] == 'B'.code.toByte() &&
            data[1] == 'M'.code.toByte()
        ) {
            return "bmp"
        }

        return "img"
    }

    private fun buildArtworkCacheKey(songUri: Uri): String {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(songUri.toString().toByteArray(Charsets.UTF_8))
        return digest.joinToString(separator = "") { byte ->
            "%02x".format(byte.toInt() and 0xFF)
        }
    }

    private fun maybePruneArtworkCache(cacheDir: File) {
        // No-op: On-demand decoding handles artwork via Coil and RhythmAlbumArtProvider.
        // Files are no longer pruned arbitrarily by size to prevent breaking active URIs.
    }

    /*
     * Copyright (C) 2025 nift4 (Gramophone)
     * Modified for Rhythm by Anjishnu Nandi (cromaguy)
     *
     * SPDX-FileCopyrightText: 2025 nift4 <https://github.com/FoedusProgramme/Gramophone>
     * SPDX-FileCopyrightText: 2025-2026 Anjishnu Nandi <https://github.com/cromaguy>
     * SPDX-License-Identifier: GPL-3.0-or-later
     */
    fun deleteCachedEmbeddedArtwork(cacheDir: File, songUri: Uri) {
        try {
            clearRawArtworkCache()
            val songKey = buildArtworkCacheKey(songUri)
            val legacyHash = songUri.hashCode()
            val primaryPrefix = "embedded_art_lossless_$songKey"
            val secondaryPrefix = "embedded_art_$songKey"
            val legacyPrimaryPrefix = "embedded_art_lossless_$legacyHash"
            val legacySecondaryPrefix = "embedded_art_$legacyHash"

            val prefixes = listOf(primaryPrefix, secondaryPrefix, legacyPrimaryPrefix, legacySecondaryPrefix)
            
            // Search both cacheDir and its sibling filesDir (or vice versa)
            val dirsToCheck = mutableListOf(cacheDir)
            cacheDir.parentFile?.let { parent ->
                val altName = if (cacheDir.name == "cache") "files" else "cache"
                dirsToCheck.add(File(parent, altName))
            }

            for (dir in dirsToCheck) {
                val artworkCacheDir = File(dir, EMBEDDED_ARTWORK_CACHE_DIR)
                if (artworkCacheDir.exists() && artworkCacheDir.isDirectory) {
                    artworkCacheDir.listFiles()?.forEach { file ->
                        if (prefixes.any { file.name.startsWith(it) }) {
                            if (file.delete()) {
                                Log.d(TAG, "Deleted cached embedded artwork: ${file.name}")
                            }
                        }
                    }
                }

                dir.listFiles()?.forEach { file ->
                    if (prefixes.any { file.name.startsWith(it) }) {
                        if (file.delete()) {
                            Log.d(TAG, "Deleted legacy cached embedded artwork: ${file.name}")
                        }
                    }
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed to delete cached embedded artwork for $songUri", e)
        }
    }

    fun findBestCover(songFolder: File): File? {
        val allowedExt = listOf("jpg", "png", "jpeg", "bmp", "tiff", "tif", "webp")
        var bestScore = 0
        var bestFile: File? = null
        try {
            val files = songFolder.listFiles() ?: return null
            for (file in files) {
                if (file.extension.lowercase() !in allowedExt)
                    continue
                var score = 1
                when (file.extension.lowercase()) {
                    "jpg" -> score += 3
                    "png" -> score += 2
                    "jpeg" -> score += 1
                }
                if (file.nameWithoutExtension.contentEquals("albumart", true)) score += 24
                else if (file.nameWithoutExtension.contentEquals("cover", true)) score += 20
                else if (file.nameWithoutExtension.startsWith("albumart", true)) score += 16
                else if (file.nameWithoutExtension.startsWith("cover", true)) score += 12
                else if (file.nameWithoutExtension.contains("albumart", true)) score += 8
                else if (file.nameWithoutExtension.contains("cover", true)) score += 4
                if (bestScore < score) {
                    bestScore = score
                    bestFile = file
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error listing files for best cover", e)
        }
        if (bestScore >= 3) {
            return bestFile
        }
        return null
    }

    fun readLyricsViaTagLib(filePath: String): String? {
        return try {
            val file = File(filePath)
            if (!file.exists() || !file.canRead()) return null
            ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY).use { fd ->
                val metadata = TagLib.getMetadata(fd.detachFd())
                val propertyMap = metadata?.propertyMap ?: emptyMap()
                extractLyricsFromPropertyMap(propertyMap)
            }
        } catch (e: Exception) {
            Log.w(TAG, "TAGLIB: Failed to read lyrics", e)
            null
        }
    }

    /**
     * Extracts lyrics from a TagLib property map supporting Vorbis comments, MP4 atoms, ID3, and WMA tags.
     */
    fun extractLyricsFromPropertyMap(propertyMap: Map<String, Array<String>>): String? {
        if (propertyMap.isEmpty()) return null

        val priorityKeys = listOf(
            "LYRICS",
            "UNSYNCEDLYRICS",
            "SYNCEDLYRICS",
            "UNSYNCED LYRICS",
            "SYNCED LYRICS",
            "©lyr",
            "\u00A9lyr",
            "USLT",
            "SYLT",
            "lyr",
            "WM/Lyrics",
            "WM/Lyrics_Synchronised",
            "TEXT"
        )

        for (key in priorityKeys) {
            val values = propertyMap[key]
            if (!values.isNullOrEmpty() && values[0].isNotBlank()) {
                return values[0].trim()
            }
        }

        for (key in priorityKeys) {
            val entry = propertyMap.entries.firstOrNull { it.key.equals(key, ignoreCase = true) }
            val values = entry?.value
            if (!values.isNullOrEmpty() && values[0].isNotBlank()) {
                return values[0].trim()
            }
        }

        val fallbackEntry = propertyMap.entries.firstOrNull { (k, v) ->
            val upperKey = k.uppercase(java.util.Locale.ROOT)
            (upperKey.contains("LYRIC") || upperKey.contains("USLT") || k.contains("lyr")) &&
                !v.isNullOrEmpty() && v[0].isNotBlank()
        }
        return fallbackEntry?.value?.get(0)?.trim()
    }
}

