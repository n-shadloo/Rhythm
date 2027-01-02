/*
 * SPDX-FileCopyrightText: 2025-2027 Anjishnu Nandi <https://github.com/cromaguy>
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package chromahub.rhythm.app.core.domain.scan

import chromahub.rhythm.app.util.SongMetadataWriteBack
import android.content.Context
import chromahub.rhythm.app.RhythmApplication
import chromahub.rhythm.app.util.OrphanedLyricsCleaner
import android.net.Uri
import android.util.AtomicFile
import chromahub.rhythm.app.core.domain.backup.hex
import chromahub.rhythm.app.features.local.data.database.entity.AssetBinding
import android.os.Build
import android.provider.MediaStore
import chromahub.rhythm.app.core.domain.backup.snapshotSourceId
import chromahub.rhythm.app.features.local.data.database.entity.AssetEvidence
import chromahub.rhythm.app.features.local.data.database.entity.toSong
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import chromahub.rhythm.app.features.local.data.database.RhythmDatabase
import chromahub.rhythm.app.features.local.data.database.entity.SongEntity
import chromahub.rhythm.app.shared.data.model.AppSettings
import chromahub.rhythm.app.shared.data.model.MediaScanMode
import chromahub.rhythm.app.shared.data.model.ScanPhase
import chromahub.rhythm.app.shared.data.model.ScanProgress
import chromahub.rhythm.app.shared.data.model.Song
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.yield
import kotlinx.coroutines.withContext
import java.io.File
import androidx.core.net.toUri
import androidx.core.content.edit
import chromahub.rhythm.app.infrastructure.provider.RhythmAlbumArtProvider
import chromahub.rhythm.app.util.StoragePathUtils
import java.util.Locale

class MediaScanEngine internal constructor(
    private val context: Context,
    private val database: RhythmDatabase,
    private val appSettings: AppSettings,
    private val inventory: MediaInventory = MediaInventory(context),
    private val upgradeFiles: UpgradeFiles = UpgradeFiles(context, appSettings, inventory)
) {
    companion object {
        internal val scanLock = Mutex()
    }

    // The cache contains only digests of already verified bindings. Setup, playback
    // resolution, writes and deletion always use their independent verification.
    private class ScanCache(context: Context, val bindings: Map<String, AssetBinding>,
                            val songs: Map<String, SongEntity>) {
        val file = AtomicFile(File(context.noBackupFilesDir, "scan-stamps-v1"))
        val known = try {
            file.openRead().bufferedReader().useLines { it.toHashSet() }
        } catch (_: java.io.IOException) { emptySet<String>() }
        val next = mutableSetOf<String>()

        fun token(asset: AssetEvidence, stamp: String) =
            java.security.MessageDigest.getInstance("SHA-256").digest("$asset/$stamp".toByteArray()).hex()

        fun save() {
            if (known == next) return
            try {
                val stream = file.startWrite()
                try {
                    stream.write(next.joinToString("\n").toByteArray())
                    file.finishWrite(stream)
                } catch (e: java.io.IOException) {
                    file.failWrite(stream)
                }
            } catch (_: java.io.IOException) {
                // A failed cache write only makes the next scan slower.
            }
        }
    }

    private val _report = MutableStateFlow<ScanReport?>(null)
    val report = _report.asStateFlow()
    private val _scanProgress = MutableStateFlow(ScanProgress(0, 0, ScanPhase.Idle))
    val scanProgress: StateFlow<ScanProgress> = _scanProgress.asStateFlow()

    private fun scope(formats: Set<String>?, minimum: Long) = with(appSettings) {
        ScanScope(mediaScanMode.value, whitelistedFolders.value, whitelistedSongs.value.toSet(),
            blacklistedFolders.value, blacklistedSongs.value.toSet(), includeHiddenWhitelistedMedia.value,
            formats, minimum)
    }

    suspend fun performScan(
        forceRefresh: Boolean = false,
        allowedFormats: Set<String>? = null,
        minimumDuration: Long = 0L,
        setup: Boolean = false,
        generation: String = "refresh"
    ): List<Song> = scan(allowedFormats, minimumDuration, setup, generation).first

    internal suspend fun scan(
        allowedFormats: Set<String>?, minimumDuration: Long, setup: Boolean = false, generation: String = "refresh",
        awaitCompletion: Boolean = false
    ): Pair<List<Song>, ScanReport> = withContext(Dispatchers.IO) {
        scanLock.withLock {
            check(generation != "import" || !appSettings.manualLibraryScanOnly.value)
            val start = System.currentTimeMillis()
            val filter = scope(allowedFormats, minimumDuration)
            val initialFormats = appSettings.allowedFormats.value
            val initialMinimum = appSettings.minimumDuration.value
            val rows = mutableListOf<MediaObservation>()
            var volumes = emptyList<VolumeStamp>()
            _scanProgress.value = ScanProgress(0, 0, ScanPhase.Songs, 0)
            try {
                val source = snapshotSourceId(context)
                val batch = if (awaitCompletion) "$generation/$source/${java.util.UUID.randomUUID()}" else generation
                if (!setup) SongMetadataWriteBack(context, database, appSettings).recover()
                if (!setup) AudioUpgrades(context, database, appSettings, inventory, upgradeFiles).recover()
                OrphanedLyricsCleaner.preserve(context.filesDir.resolve("lyrics"),
                    database, source, batch)
                RecordingWorker.drain(context, database, inventory)
                if (!setup) DeviceDeletion(context, database, appSettings, inventory).recover()
                val previous = database.songDao().storedSongs().associateBy { it.id }
                val baseline = database.recordingDao().inventory()
                volumes = inventory.volumes()
                val names = volumes.map { it.volume }
                check(names.isNotEmpty() && names.containsAll(baseline.map { it.volume })) { "Missing volume" }
                val candidates = mutableListOf<Candidate>()
                val paths = mutableSetOf<Pair<String, String>>()
                val cache = if (setup) null else ScanCache(context, database.recordingDao().latest()
                    .filter { it.active == true }.associateBy { it.asset.locator }, previous)
                for (stamp in volumes) {
                    scanVolume(stamp, source, filter, paths, rows, candidates, cache)
                }
                if (filter.mode == MediaScanMode.WHITELIST) {
                    scanFolders(volumes, source, filter, paths, rows, candidates)
                }
                check(rows.distinctBy { it.locator }.size == rows.size)
                check(scope(allowedFormats, minimumDuration) == filter && inventory.volumes() == volumes)
                check(initialFormats == appSettings.allowedFormats.value && initialMinimum == appSettings.minimumDuration.value)
                _scanProgress.value = ScanProgress(rows.size, rows.size, ScanPhase.SavingDb, 0)
                val complete = ScanReport(filter, volumes, rows, true)
                val result = database.publishInventory(appSettings, previous, complete, candidates, setup, batch,
                    restored = context is chromahub.rhythm.app.core.domain.backup.RestoreGeneration,
                    retags = if (setup) emptyMap() else inventory.retags)
                if (awaitCompletion) {
                    try {
                        check(result.report.unresolved.isEmpty())
                        RecordingWorker.drain(context, database, inventory)
                        check(database.workDao().unfinished(batch) == 0)
                        if (setup || context.applicationContext !is RhythmApplication)
                            LibraryLookups(context, database, appSettings).complete()
                    } finally {
                        if (context.applicationContext is RhythmApplication) {
                            if (database.workDao().pending(source).isNotEmpty()) RecordingWorker.schedule(context)
                            else database.lookups().next()?.let { RecordingWorker.schedule(context, it) }
                        }
                    }
                } else if (!setup && context.applicationContext is RhythmApplication) {
                    if (database.workDao().pending(source).isNotEmpty() || database.lookups().next() != null)
                        RecordingWorker.schedule(context)
                } else {
                    RecordingWorker.drain(context, database, inventory)
                    if (setup) check(database.workDao().unfinished(batch) == 0)
                }
                val completed = if (awaitCompletion) result.copy(songs = database.songDao().getAllSongs(),
                    report = result.report.copy(catalogRevision = database.recordingDao().revision())) else result
                cache?.save()
                _report.value = completed.report
                context.getSharedPreferences("library_scan_metadata", Context.MODE_PRIVATE).edit {
                    putInt("last_scan_mediastore_count", rows.count { it.source == "media" })
                }
                appSettings.setLastScanTimestamp(start)
                _scanProgress.value = ScanProgress(rows.size, rows.size, ScanPhase.Complete,
                    System.currentTimeMillis() - start)
                completed.songs.map { it.toSong() } to completed.report
            } catch (e: Exception) {
                _report.value = ScanReport(filter, volumes, rows, false)
                val phase = if (e is SecurityException) ScanPhase.PermissionDenied else ScanPhase.Error
                _scanProgress.value = ScanProgress(rows.size, rows.size, phase, 0)
                throw e
            }
        }
    }

    private fun ScanScope.accepts(path: String?, duration: Long): Boolean {
        if (duration < minimumDuration) return false
        val ext = path?.substringAfterLast('.', "")?.lowercase(Locale.ROOT)
        if (formats != null && !ext.isNullOrBlank() && ext !in formats) return false
        return if (mode == MediaScanMode.WHITELIST) {
            includedSongs.isNotEmpty() || StoragePathUtils.isPathInFolders(path, includedFolders)
        } else !StoragePathUtils.isPathInFolders(path, excludedFolders)
    }

    private suspend fun scanVolume(
        stamp: VolumeStamp, installation: String, filter: ScanScope,
        paths: MutableSet<Pair<String, String>>, rows: MutableList<MediaObservation>, candidates: MutableList<Candidate>,
        cache: ScanCache?
    ) {
        val collection = MediaStore.Audio.Media.getContentUri(stamp.volume)
        val projection = mutableListOf(
            MediaStore.Audio.Media._ID,
            MediaStore.Audio.Media.TITLE,
            MediaStore.MediaColumns.DISPLAY_NAME,
            MediaStore.Audio.Media.ARTIST,
            MediaStore.Audio.Media.ALBUM,
            MediaStore.Audio.Media.ALBUM_ID,
            MediaStore.Audio.Media.DURATION,
            MediaStore.Audio.Media.TRACK,
            MediaStore.Audio.Media.YEAR,
            MediaStore.Audio.Media.DATE_ADDED,
            MediaStore.Audio.Media.DATE_MODIFIED,
            MediaStore.Audio.Media.SIZE,
            MediaStore.Audio.Media.MIME_TYPE,
            MediaStore.Audio.Media.IS_MUSIC,
            MediaStore.Audio.Media.DATA
        ).apply {
            if (Build.VERSION.SDK_INT >= 29) add(MediaStore.MediaColumns.RELATIVE_PATH)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                add(MediaStore.MediaColumns.GENERATION_ADDED)
                add(MediaStore.MediaColumns.GENERATION_MODIFIED)
                add(MediaStore.Audio.Media.GENRE)
                add(MediaStore.Audio.Media.ALBUM_ARTIST)
                add(MediaStore.Audio.Media.DISC_NUMBER)
                add(MediaStore.Audio.Media.CD_TRACK_NUMBER)
            }
        }.toTypedArray()

        checkNotNull(inventory.query(stamp.volume, projection)).use { cursor ->
            val total = cursor.count
            var processed = 0
            val colId = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media._ID)
            val colTitle = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.TITLE)
            val colArtist = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.ARTIST)
            val colAlbum = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.ALBUM)
            val colAlbumId = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.ALBUM_ID)
            val colDuration = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.DURATION)
            val colTrack = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.TRACK)
            val colYear = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.YEAR)
            val colDateAdded = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.DATE_ADDED)
            val colDateModified = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.DATE_MODIFIED)
            val colData = cursor.getColumnIndex(MediaStore.Audio.Media.DATA)
            val relative = if (Build.VERSION.SDK_INT >= 29) cursor.getColumnIndex(MediaStore.MediaColumns.RELATIVE_PATH) else -1
            val display = cursor.getColumnIndex(MediaStore.MediaColumns.DISPLAY_NAME)
            val root by lazy {
                if (stamp.volume == MediaStore.VOLUME_EXTERNAL_PRIMARY) {
                    android.os.Environment.getExternalStorageDirectory()
                } else File(StoragePathUtils.resolveRemovableStoragePath(context, stamp.volume))
            }
            val colGenre = cursor.getColumnIndex("genre") // MediaStore.Audio.AudioColumns.GENRE (API 30+)
            val colAlbumArtist = cursor.getColumnIndex(MediaStore.Audio.Media.ALBUM_ARTIST)
            val colDiscNumber = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) cursor.getColumnIndex(MediaStore.Audio.Media.DISC_NUMBER) else -1
            val colCdTrackNumber = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) cursor.getColumnIndex(MediaStore.Audio.Media.CD_TRACK_NUMBER) else -1
            val sizeColumn = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.SIZE)
            val mimeColumn = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.MIME_TYPE)
            val musicColumn = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.IS_MUSIC)
            val addedColumn = cursor.getColumnIndex("generation_added")
            val modifiedColumn = cursor.getColumnIndex("generation_modified")
            fun optionalLong(column: Int) = if (column < 0 || cursor.isNull(column)) null else cursor.getLong(column)
            while (cursor.moveToNext()) {
                processed++
                _scanProgress.value = ScanProgress(processed, total, ScanPhase.Songs, 0)
                yield()
                val id = checkNotNull(optionalLong(colId)).toString()
                val contentUri = Uri.withAppendedPath(collection, id).toString()
                val path = (if (colData >= 0) cursor.getString(colData) else null)?.takeIf { it.isNotBlank() }
                    ?: if (relative >= 0 && display >= 0) {
                        val folder = cursor.getString(relative)
                        val name = cursor.getString(display)
                        if (!folder.isNullOrBlank() && ".." !in folder.split('/') &&
                            !name.isNullOrBlank() && '/' !in name) {
                            File(File(root, folder), name).takeIf { it.isFile && it.canRead() }?.absolutePath
                        } else null
                    } else null
                if (path != null) check(paths.add(stamp.volume to path)) { "Conflicting provider paths" }
                val duration = cursor.getLong(colDuration)
                val rawDateModified = cursor.getLong(colDateModified)
                val dateModified = if (rawDateModified in 1..99_999_999_999L) rawDateModified * 1000 else rawDateModified
                val mime = cursor.getString(mimeColumn).orEmpty()
                val audio = cursor.getInt(musicColumn) == 1 || mime.startsWith("audio/") ||
                    mime in setOf("video/mp4", "video/x-matroska", "application/x-matroska")
                val row = MediaObservation("media", stamp.volume, contentUri, path,
                    optionalLong(addedColumn), optionalLong(modifiedColumn), cursor.getLong(sizeColumn),
                    dateModified, audio && filter.accepts(path, duration))
                rows.add(row)
                if (!row.eligible) continue
                val rawAdded = optionalLong(colDateAdded)
                val version = if (cache == null) null else inventory.fileStamp(row)
                var reused: AssetEvidence? = null
                if (cache != null && version != null) {
                    val binding = cache.bindings[contentUri]
                    val old = binding?.asset
                    val saved = binding?.let { cache.songs[it.recordingId] }
                    if (old != null && saved != null && old.installation == installation && old.namespace == row.source &&
                        old.epoch == stamp.epoch && old.volume == stamp.volume && old.alias == id && old.path == path &&
                        old.fileKey == version.substringBefore('/') && old.size == row.size && old.modifiedMs == dateModified &&
                        old.rawAdded == rawAdded && old.generationAdded == row.generationAdded &&
                        old.generationModified == row.generationModified && saved.duration == duration) {
                        val token = cache.token(old, version)
                        if (token in cache.known) {
                            cache.next.add(token)
                            // Reuse only the verified bytes. The saved album ID can refer
                            // to an accepted release, not the MediaStore artwork source.
                            reused = old
                        }
                    }
                }
                val evidence = reused ?: evidence(row, stamp, installation, id, rawAdded)
                if (reused == null && cache != null && version != null && evidence.fileKey == version.substringBefore('/') &&
                    inventory.fileStamp(row) == version) cache.next.add(cache.token(evidence, version))
                val preferSongArtwork = appSettings.preferSongArtwork.value
                val losslessArtwork = appSettings.isLosslessArtworkActive.value
                val rawTitle = cursor.getString(colTitle) ?: "Unknown Title"
                val rawArtist = cursor.getString(colArtist) ?: "<unknown>"
                val rawAlbum = cursor.getString(colAlbum) ?: "Unknown Album"
                val albumId = cursor.getLong(colAlbumId).toString()
                val rawTrack = cursor.getInt(colTrack)
                val cdTrack = if (colCdTrackNumber >= 0) cursor.getInt(colCdTrackNumber) else 0
                val discFromStore = if (colDiscNumber >= 0) cursor.getInt(colDiscNumber) else 0
                val rawYear = cursor.getInt(colYear)
                val rawGenre = if (colGenre >= 0) cursor.getString(colGenre) else null
                val rawAlbumArtist = if (colAlbumArtist >= 0) cursor.getString(colAlbumArtist) else null

                var title = chromahub.rhythm.app.util.MetadataHeuristics.normalizeMetadataText(rawTitle) ?: rawTitle
                var artist = chromahub.rhythm.app.util.MetadataHeuristics.normalizeMetadataText(rawArtist) ?: rawArtist
                var album = chromahub.rhythm.app.util.MetadataHeuristics.normalizeMetadataText(rawAlbum) ?: rawAlbum
                var genre = rawGenre?.let { chromahub.rhythm.app.util.MetadataHeuristics.normalizeMetadataText(it) }
                var albumArtist = rawAlbumArtist?.let { chromahub.rhythm.app.util.MetadataHeuristics.normalizeMetadataText(it) }

                var discNumber = when {
                    discFromStore > 0 -> discFromStore
                    rawTrack >= 1000 -> rawTrack / 1000
                    else -> 1
                }

                var trackNumber = when {
                    rawTrack >= 1000 -> rawTrack % 1000
                    rawTrack > 0 -> rawTrack
                    cdTrack > 0 -> cdTrack
                    else -> 0
                }

                var year = rawYear

                // Fallback tag extraction for missing year or FLAC/audio files where MediaStore failed
                if (reused == null && (year == 0 || trackNumber == 0 || albumArtist.isNullOrBlank() || path?.lowercase()?.endsWith(".flac") == true) && !path.isNullOrBlank()) {
                    try {
                        val file = File(path)
                        if (file.exists() && file.canRead()) {
                            android.os.ParcelFileDescriptor.open(file, android.os.ParcelFileDescriptor.MODE_READ_ONLY).use { fd ->
                                val metadata = com.kyant.taglib.TagLib.getMetadata(fd.detachFd())
                                val propertyMap = metadata?.propertyMap ?: emptyMap()
                                if (year == 0) {
                                    val dateValues = propertyMap["DATE"] ?: propertyMap["YEAR"]
                                    if (!dateValues.isNullOrEmpty() && dateValues[0].isNotBlank()) {
                                        year = chromahub.rhythm.app.util.MetadataHeuristics.parseYear(dateValues[0])
                                    }
                                }
                                if (trackNumber == 0) {
                                    val trackValues = propertyMap["TRACKNUMBER"]
                                    if (!trackValues.isNullOrEmpty() && trackValues[0].isNotBlank()) {
                                        val parsedTrackStr = trackValues[0].substringBefore('/')
                                        val parsedInt = parsedTrackStr.toIntOrNull() ?: 0
                                        if (parsedInt >= 1000) {
                                            discNumber = parsedInt / 1000
                                            trackNumber = parsedInt % 1000
                                        } else if (parsedInt > 0) {
                                            trackNumber = parsedInt
                                        }
                                    }
                                }
                                if (discNumber <= 1) {
                                    val discValues = propertyMap["DISCNUMBER"]
                                    if (!discValues.isNullOrEmpty() && discValues[0].isNotBlank()) {
                                        val parsedDisc = discValues[0].substringBefore('/').toIntOrNull() ?: 1
                                        if (parsedDisc > 0) discNumber = parsedDisc
                                    }
                                }
                                val tagTitle = propertyMap["TITLE"]?.firstOrNull()?.trim()
                                if (!tagTitle.isNullOrBlank() && (title == "Unknown Title" || chromahub.rhythm.app.util.MetadataHeuristics.isLikelyCorruptedMetadata(title))) {
                                    title = chromahub.rhythm.app.util.MetadataHeuristics.normalizeMetadataText(tagTitle) ?: tagTitle
                                }
                                val tagArtist = propertyMap["ARTIST"]?.firstOrNull()?.trim()
                                if (!tagArtist.isNullOrBlank() && (artist == "<unknown>" || chromahub.rhythm.app.util.MetadataHeuristics.isLikelyCorruptedMetadata(artist))) {
                                    artist = chromahub.rhythm.app.util.MetadataHeuristics.normalizeMetadataText(tagArtist) ?: tagArtist
                                }
                                val tagAlbum = propertyMap["ALBUM"]?.firstOrNull()?.trim()
                                if (!tagAlbum.isNullOrBlank() && (album == "Unknown Album" || chromahub.rhythm.app.util.MetadataHeuristics.isLikelyCorruptedMetadata(album))) {
                                    album = chromahub.rhythm.app.util.MetadataHeuristics.normalizeMetadataText(tagAlbum) ?: tagAlbum
                                }
                                val tagAlbumArtist = (propertyMap["ALBUMARTIST"] ?: propertyMap["ALBUM ARTIST"] ?: propertyMap["ALBUM_ARTIST"])?.firstOrNull()?.trim()
                                if (!tagAlbumArtist.isNullOrBlank() && (albumArtist.isNullOrBlank() || chromahub.rhythm.app.util.MetadataHeuristics.isLikelyCorruptedMetadata(albumArtist))) {
                                    albumArtist = chromahub.rhythm.app.util.MetadataHeuristics.normalizeMetadataText(tagAlbumArtist) ?: tagAlbumArtist
                                }
                                val tagGenre = propertyMap["GENRE"]?.firstOrNull()?.trim()
                                if (!tagGenre.isNullOrBlank() && (genre.isNullOrBlank() || chromahub.rhythm.app.util.MetadataHeuristics.isLikelyCorruptedMetadata(genre))) {
                                    genre = chromahub.rhythm.app.util.MetadataHeuristics.normalizeMetadataText(tagGenre) ?: tagGenre
                                }
                            }
                        }
                    } catch (_: Throwable) {
                        // TagLib fallback non-fatal
                    }
                }

                val defaultArtworkUri = Uri.withAppendedPath(
                    "content://media/${stamp.volume}/audio/albumart".toUri(),
                    albumId
                ).toString()

                val initialArtworkUri = if (preferSongArtwork) {
                    RhythmAlbumArtProvider.buildSongUri(
                        id = id,
                        source = contentUri.toUri(),
                        path = path,
                        albumId = albumId,
                        lossless = losslessArtwork
                    ).toString()
                } else {
                    defaultArtworkUri
                }

                val dateAdded = evidence.rawAdded?.takeIf { it in 1..System.currentTimeMillis() / 1000 }
                    ?.times(1000) ?: 0L
                val entity = SongEntity(
                    id = id,
                    title = title,
                    artist = artist,
                    album = album,
                    albumId = albumId,
                    duration = duration,
                    uri = contentUri,
                    artworkUri = initialArtworkUri,
                    trackNumber = trackNumber,
                    year = year,
                    genre = genre,
                    dateAdded = dateAdded,
                    dateModified = dateModified,
                    albumArtist = albumArtist,
                    bitrate = null,
                    sampleRate = null,
                    channels = null,
                    codec = null,
                    discNumber = discNumber,
                    path = path
                )
                candidates.add(Candidate(entity, evidence))
            }
            check(processed == total) { "Incomplete provider result" }
        }
    }

    private suspend fun evidence(
        row: MediaObservation, stamp: VolumeStamp, installation: String, alias: String, rawAdded: Long?
    ): AssetEvidence {
        val (digest, key) = inventory.fingerprint(row.locator.toUri(), row.size)
        return AssetEvidence(installation, row.source, row.volume, stamp.epoch, alias, row.locator,
            row.path, row.generationAdded, row.generationModified, row.size, row.modifiedMs, rawAdded, key, digest)
    }

    private suspend fun scanFolders(
        volumes: List<VolumeStamp>, installation: String, filter: ScanScope,
        paths: MutableSet<Pair<String, String>>, rows: MutableList<MediaObservation>, candidates: MutableList<Candidate>
    ) {
        val defaultAudioExtensions = setOf(
            "mp3", "m4a", "flac", "ogg", "opus", "opa", "wav", "aac", "alac", "aiff", "aif", "wma", "mka",
            "ac3", "ac4", "oga", "mid", "midi", "adts", "m4b"
        )
        val preferSongArtwork = appSettings.preferSongArtwork.value
        val losslessArtwork = appSettings.isLosslessArtworkActive.value
        val storage = context.getSystemService(android.os.storage.StorageManager::class.java)
        var inspected = rows.size
        for (folder in filter.includedFolders) {
            val root = File(folder)
            check(root.isDirectory && root.canRead())
            for (file in root.walkTopDown().onFail { _, error -> throw error }
                .onEnter { filter.hidden || !it.name.startsWith(".") }) {
                if (++inspected % 32 == 0) {
                    yield()
                    _scanProgress.value = ScanProgress(inspected, 0, ScanPhase.Songs, 0)
                }
                if (!file.isFile || (!filter.hidden && file.name.startsWith("."))) continue
                if (file.extension.lowercase(Locale.ROOT) !in (filter.formats ?: defaultAudioExtensions)) continue
                val path = file.absolutePath
                val volume = checkNotNull(storage.getStorageVolume(file))
                val stamp = if (Build.VERSION.SDK_INT < 29) volumes.single() else volumes.single {
                    it.volume == if (volume.isPrimary) MediaStore.VOLUME_EXTERNAL_PRIMARY else volume.uuid?.lowercase()
                }
                if (!paths.add(stamp.volume to path)) continue
                val uri = Uri.fromFile(file).toString()
                val entity = createSongEntityFromFile(file, StableDateAddedResolver.sha256(path),
                    preferSongArtwork, losslessArtwork, filter.minimumDuration)
                val row = MediaObservation("file", stamp.volume, uri, path, null, null, file.length(),
                    file.lastModified(), entity != null && filter.accepts(path, entity.duration))
                rows.add(row)
                if (row.eligible) candidates.add(Candidate(checkNotNull(entity),
                    evidence(row, stamp, installation, path, null)))
            }
        }
    }

    private fun createSongEntityFromFile(
        file: File,
        id: String,
        preferSongArtwork: Boolean,
        losslessArtwork: Boolean,
        minimumDuration: Long
    ): SongEntity? {
        var title = file.nameWithoutExtension
        var artist = "Unknown Artist"
        var album = "Unknown Album"
        var albumArtist: String? = null
        var genre: String? = null
        var duration = 0L
        var year = 0
        var trackNumber = 0
        var discNumber = 1

        try {
            android.os.ParcelFileDescriptor.open(file, android.os.ParcelFileDescriptor.MODE_READ_ONLY).use { fd ->
                val metadata = com.kyant.taglib.TagLib.getMetadata(fd.detachFd())
                val propertyMap = metadata?.propertyMap ?: emptyMap()

                propertyMap["TITLE"]?.firstOrNull()?.trim()?.takeIf { it.isNotBlank() }?.let {
                    title = chromahub.rhythm.app.util.MetadataHeuristics.normalizeMetadataText(it) ?: it
                }
                propertyMap["ARTIST"]?.firstOrNull()?.trim()?.takeIf { it.isNotBlank() }?.let {
                    artist = chromahub.rhythm.app.util.MetadataHeuristics.normalizeMetadataText(it) ?: it
                }
                propertyMap["ALBUM"]?.firstOrNull()?.trim()?.takeIf { it.isNotBlank() }?.let {
                    album = chromahub.rhythm.app.util.MetadataHeuristics.normalizeMetadataText(it) ?: it
                }
                (propertyMap["ALBUMARTIST"] ?: propertyMap["ALBUM ARTIST"] ?: propertyMap["ALBUM_ARTIST"])?.firstOrNull()?.trim()?.takeIf { it.isNotBlank() }?.let {
                    albumArtist = chromahub.rhythm.app.util.MetadataHeuristics.normalizeMetadataText(it) ?: it
                }
                propertyMap["GENRE"]?.firstOrNull()?.trim()?.takeIf { it.isNotBlank() }?.let {
                    genre = chromahub.rhythm.app.util.MetadataHeuristics.normalizeMetadataText(it) ?: it
                }
                val dateValues = propertyMap["DATE"] ?: propertyMap["YEAR"]
                if (!dateValues.isNullOrEmpty() && dateValues[0].isNotBlank()) {
                    year = chromahub.rhythm.app.util.MetadataHeuristics.parseYear(dateValues[0])
                }
                val trackValues = propertyMap["TRACKNUMBER"]
                if (!trackValues.isNullOrEmpty() && trackValues[0].isNotBlank()) {
                    val parsed = trackValues[0].substringBefore('/').toIntOrNull() ?: 0
                    if (parsed >= 1000) {
                        discNumber = parsed / 1000
                        trackNumber = parsed % 1000
                    } else if (parsed > 0) {
                        trackNumber = parsed
                    }
                }
                val discValues = propertyMap["DISCNUMBER"]
                if (!discValues.isNullOrEmpty() && discValues[0].isNotBlank()) {
                    val parsedDisc = discValues[0].substringBefore('/').toIntOrNull() ?: 1
                    if (parsedDisc > 0) discNumber = parsedDisc
                }
            }
        } catch (_: Throwable) {}

        try {
            val retriever = android.media.MediaMetadataRetriever()
            retriever.setDataSource(file.absolutePath)
            try {
                if (duration <= 0L) {
                    duration = retriever.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
                }
                if (title == file.nameWithoutExtension) {
                    retriever.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_TITLE)?.trim()?.let {
                        if (it.isNotBlank()) title = chromahub.rhythm.app.util.MetadataHeuristics.normalizeMetadataText(it) ?: it
                    }
                }
                if (artist == "Unknown Artist") {
                    retriever.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_ARTIST)?.trim()?.let {
                        if (it.isNotBlank()) artist = chromahub.rhythm.app.util.MetadataHeuristics.normalizeMetadataText(it) ?: it
                    }
                }
                if (album == "Unknown Album") {
                    retriever.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_ALBUM)?.trim()?.let {
                        if (it.isNotBlank()) album = chromahub.rhythm.app.util.MetadataHeuristics.normalizeMetadataText(it) ?: it
                    }
                }
                if (albumArtist.isNullOrBlank()) {
                    retriever.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_ALBUMARTIST)?.trim()?.let {
                        if (it.isNotBlank()) albumArtist = chromahub.rhythm.app.util.MetadataHeuristics.normalizeMetadataText(it) ?: it
                    }
                }
                if (genre.isNullOrBlank()) {
                    retriever.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_GENRE)?.trim()?.let {
                        if (it.isNotBlank()) genre = chromahub.rhythm.app.util.MetadataHeuristics.normalizeMetadataText(it) ?: it
                    }
                }
                if (year == 0) {
                    year = retriever.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_YEAR)?.toIntOrNull() ?: 0
                }
            } finally {
                try { retriever.release() } catch (_: Exception) {}
            }
        } catch (_: Exception) {}

        if (minimumDuration > 0 && duration < minimumDuration) return null
        if (duration <= 0L) {
            duration = 180_000L
        }

        val fileUri = Uri.fromFile(file).toString()
        val artworkUri = if (preferSongArtwork) {
            RhythmAlbumArtProvider.buildSongUri(
                id = id,
                path = file.absolutePath,
                albumId = "album_$id",
                lossless = losslessArtwork
            ).toString()
        } else {
            null
        }

        val dateAdded = 0L
        val dateModified = file.lastModified()

        return SongEntity(
            id = id,
            title = title,
            artist = artist,
            album = album,
            albumId = "album_$id",
            duration = duration,
            uri = fileUri,
            artworkUri = artworkUri,
            trackNumber = trackNumber,
            year = year,
            genre = genre,
            dateAdded = dateAdded,
            dateModified = dateModified,
            albumArtist = albumArtist,
            bitrate = null,
            sampleRate = null,
            channels = null,
            codec = file.extension.uppercase(Locale.ROOT),
            discNumber = discNumber,
            path = file.absolutePath
        )
    }
}
