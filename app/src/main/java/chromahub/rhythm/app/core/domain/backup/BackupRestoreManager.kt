/*
 * SPDX-FileCopyrightText: 2025-2027 Anjishnu Nandi <https://github.com/cromaguy>
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package chromahub.rhythm.app.core.domain.backup

import chromahub.rhythm.app.shared.data.repository.HistoryIndex
import android.content.Context
import android.net.Uri
import android.util.Log
import androidx.core.net.toUri
import chromahub.rhythm.app.features.local.data.database.RhythmDatabase
import chromahub.rhythm.app.features.local.data.database.entity.toSong
import chromahub.rhythm.app.shared.data.model.AppSettings
import chromahub.rhythm.app.shared.data.model.AppSettings.BackupRestoreSections
import chromahub.rhythm.app.shared.data.model.Playlist
import chromahub.rhythm.app.shared.data.model.Song
import chromahub.rhythm.app.shared.data.repository.PlaybackStatsRepository
import com.google.gson.JsonObject
import chromahub.rhythm.app.util.GsonUtils
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File

/** Exports Personal and legacy archives. Legacy imports are evidence only. */
class BackupRestoreManager(
    private val context: Context,
    private val appSettings: AppSettings,
    private val database: RhythmDatabase
) {
    companion object {
        private const val TAG = "BackupRestoreManager"
        private const val BACKUP_VERSION = 5
        private const val ROLLBACK_DIR = "backup_rollback"
        private const val ROLLBACK_FILE = "pre_restore_snapshot.json"
        private const val MAX_SPAN_BACKUP_ROWS = 5000
        private val snapshotLock = Mutex()
    }

    private fun rollbackSnapshotFile(): File =
        File(File(context.filesDir, ROLLBACK_DIR), ROLLBACK_FILE)

    fun hasSafetySnapshot(): Boolean = rollbackSnapshotFile().let { it.isFile && it.length() > 0L }

    /** A new encrypted generation, independent of v5 selection and rotation. */
    internal suspend fun exportSnapshot(
        directory: File,
        passphrase: String,
        playback: PlaybackStatsRepository?,
        boundary: suspend () -> JsonObject?
    ): ForkArchive.Published = withContext(Dispatchers.IO) {
        snapshotLock.withLock {
            ForkArchive.publish(directory, passphrase) { writer ->
                SnapshotCapture(context, database).capture(writer, playback, boundary)
            }
        }
    }

    internal suspend fun exportSnapshot(
        destination: Uri,
        passphrase: String,
        playback: PlaybackStatsRepository,
        boundary: suspend () -> JsonObject?
    ): ForkArchive.Report = withContext(Dispatchers.IO) {
        publishDocument(context, destination, passphrase, exportSnapshot(context.cacheDir, passphrase, playback, boundary))
    }

    suspend fun createBackupPayload(
        sections: BackupRestoreSections = BackupRestoreSections(),
        passphrase: String? = null
    ): String = buildPayload(sections, passphrase, separateImages = false).json

    suspend fun createArchivePayload(
        sections: BackupRestoreSections = BackupRestoreSections(),
        passphrase: String? = null
    ): BackupPayload = buildPayload(sections, passphrase, separateImages = true)

    private suspend fun buildPayload(
        sections: BackupRestoreSections, passphrase: String?, separateImages: Boolean
    ): BackupPayload = withContext(Dispatchers.IO) {
        val backupData = mutableMapOf<String, Any?>()
        val preferencesTypes = mutableMapOf<String, String>()

        val effectiveSections = if (sections.hasAtLeastOneSectionSelected) sections else BackupRestoreSections()
        val allPrefs = appSettings.prefs.all

        val filteredPrefs = allPrefs.filterKeys { key ->
            appSettings.shouldIncludeKeyInBackupSections(key, effectiveSections)
        }

        filteredPrefs.forEach { (key, value) ->
            preferencesTypes[key] = inferPreferenceType(value)
        }

        backupData["preferences"] = filteredPrefs
        backupData["preferences_types"] = preferencesTypes
        backupData["timestamp"] = System.currentTimeMillis()
        backupData["app_version"] = "1.0.0"
        backupData["backup_version"] = BACKUP_VERSION
        backupData["selected_sections"] = mapOf(
            "general_settings" to effectiveSections.includeGeneralSettings,
            "library_data" to effectiveSections.includeLibraryData,
            "stats_rhythm_guard" to effectiveSections.includeStatsAndRhythmGuard
        )

        val images = if (separateImages && effectiveSections.includeLibraryData)
            BackupImages.collect(context.filesDir) else emptyMap()
        val imageKey = if (passphrase.isNullOrBlank() || images.isEmpty()) null else BackupCrypto.newImageKey()
        if (images.isNotEmpty()) {
            backupData["image_files"] = BackupImages.index(images)
            imageKey?.let { backupData["image_key"] = java.util.Base64.getEncoder().encodeToString(it) }
        }
        if (effectiveSections.includeLibraryData) {
            try {
                val playlistEntities = database.playlistDao().getAllPlaylists()
                val playlistModels = playlistEntities.map { entity ->
                    val songIds = database.playlistDao().getSongIdsForPlaylist(entity.id)
                    val songsById = database.songDao().getSongsByIds(songIds).associateBy { it.id }
                    val songs = songIds.map { songId ->
                        songsById[songId]?.toSong() ?: placeholderSong(songId)
                    }
                    Playlist(
                        id = entity.id,
                        name = entity.name,
                        songs = songs,
                        dateCreated = entity.dateCreated,
                        dateModified = entity.dateModified,
                        artworkUri = entity.artworkUri?.let { it.toUri() }
                    )
                }
                backupData["playlists_data"] = GsonUtils.gson.toJson(playlistModels)
                if (!separateImages) {
                    backupData["custom_artist_images"] = encodeImageDirectory(File(context.filesDir, "artist_images"))
                    backupData["custom_playlist_images"] = encodeImageDirectory(File(context.filesDir, "playlist_images"))
                }

                runOptionalBackupStep("back up audio bookmarks") {
                    val bookmarks = database.audioBookmarkDao().getAllBookmarks()
                    if (bookmarks.isNotEmpty()) {
                        backupData["audio_bookmarks_data"] = GsonUtils.gson.toJson(bookmarks)
                    }
                }
                runOptionalBackupStep("back up transition rules") {
                    val rules = database.transitionRuleDao().getAllRules()
                    if (rules.isNotEmpty()) {
                        backupData["transition_rules_data"] = GsonUtils.gson.toJson(rules)
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG, "Error generating library snapshot for backup", e)
            }
        }

        if (effectiveSections.includeStatsAndRhythmGuard) {
            val statsData = mutableMapOf<String, Any?>()
            val statsTypes = mutableMapOf<String, String>()
            allPrefs.filterKeys { appSettings.isStatsAndRhythmGuardBackupKey(it) }.forEach { (k, v) ->
                statsData[k] = v
                statsTypes[k] = inferPreferenceType(v)
            }
            backupData["stats_rhythm_guard_data"] = statsData
            backupData["stats_rhythm_guard_types"] = statsTypes

            try {
                val historyFile = File(context.filesDir, "playback_history.json")
                if (historyFile.exists()) {
                    backupData["playback_history"] = historyFile.readText()
                }
            } catch (e: Exception) {
                Log.e(TAG, "Error backing up playback_history.json", e)
            }

            runOptionalBackupStep("back up song engagements") {
                val engagements = database.listeningStatsDao().getAllEngagements()
                if (engagements.isNotEmpty()) {
                    backupData["song_engagements_data"] = GsonUtils.gson.toJson(engagements)
                }
            }
            runOptionalBackupStep("back up listening spans") {
                val spans = database.listeningStatsDao()
                    .getSpansInRange(0L, Long.MAX_VALUE)
                    .take(MAX_SPAN_BACKUP_ROWS)
                if (spans.isNotEmpty()) {
                    backupData["listening_spans_data"] = GsonUtils.gson.toJson(spans)
                }
            }
        }

        val json = GsonUtils.gson.toJson(backupData)
        BackupPayload(
            json = if (!passphrase.isNullOrBlank()) BackupCrypto.encryptPayload(json, passphrase) else json,
            images = images,
            imageKey = imageKey
        )
    }

    suspend fun restoreFromBackupPayload(
        backupJson: String,
        sections: BackupRestoreSections = BackupRestoreSections(),
        passphrase: String? = null
    ): Boolean = withContext(Dispatchers.IO) {
        if (!sections.hasAtLeastOneSectionSelected) return@withContext false
        try {
            val bytes = backupJson.toByteArray()
            val report = BackupInspection.inspect(bytes.inputStream(), passphrase)
            val root = context.noBackupFilesDir.resolve("legacy-v1")
            root.mkdirs()
            val directory = root.resolve(report.sourceSha256)
            directory.mkdirs()
            val source = directory.resolve("source")
            if (source.createNewFile()) source.outputStream().use { it.write(bytes); it.fd.sync() }
            check(source.sha256() == report.sourceSha256)
            quarantineLegacy(directory, report, sections)
            if (sections.includeStatsAndRhythmGuard) HistoryIndex(database).archive(report)
            true
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            false
        }
    }

    suspend fun restoreLastSafetySnapshot(): Boolean = withContext(Dispatchers.IO) {
        val file = rollbackSnapshotFile()
        if (!file.isFile) return@withContext false
        restoreFromBackupPayload(file.inputStream().use { BackupArchive.readPayload(it) })
    }

    private fun inferPreferenceType(value: Any?): String = when (value) {
        is Boolean -> "Boolean"
        is Float -> "Float"
        is Int -> "Int"
        is Long -> "Long"
        is String -> "String"
        is Set<*> -> "StringSet"
        else -> "Unknown"
    }

    private fun encodeImageDirectory(dir: File): Map<String, String> {
        val result = mutableMapOf<String, String>()
        if (!dir.exists() || !dir.isDirectory) return result
        dir.listFiles()?.forEach { file ->
            if (file.isFile && file.name.endsWith(".jpg", ignoreCase = true)) {
                runCatching {
                    val bytes = file.readBytes()
                    result[file.name] = android.util.Base64.encodeToString(bytes, android.util.Base64.NO_WRAP)
                }.onFailure { e ->
                    Log.e(TAG, "Error encoding image ${file.name}", e)
                }
            }
        }
        return result
    }

    private fun placeholderSong(songId: String): Song = Song(
        id = songId,
        title = "Unknown song",
        artist = "<unknown>",
        album = "<unknown>",
        albumId = "",
        duration = 0L,
        uri = android.net.Uri.EMPTY,
        artworkUri = null,
        trackNumber = 0,
        year = 0,
        genre = null,
        dateAdded = 0L,
        dateModified = 0L,
        albumArtist = null,
        bitrate = null,
        sampleRate = null,
        channels = null,
        codec = null,
        discNumber = 1,
        path = null
    )

    private suspend inline fun runOptionalBackupStep(description: String, block: () -> Unit) {
        try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Failed to $description", e)
        }
    }
}

internal fun publishDocument(
    context: Context,
    destination: Uri,
    passphrase: String,
    staged: ForkArchive.Published
): ForkArchive.Report {
    val resolver = context.contentResolver
    try {
        // Only a fresh picker document is eligible. Never truncate an old export.
        require(destination.scheme == "content")
        require(resolver.openInputStream(destination)?.use { it.read() } == -1)
        checkNotNull(resolver.openOutputStream(destination, "w")).use { output ->
            staged.file.inputStream().use { it.copyTo(output) }
        }
        val input = checkNotNull(resolver.openInputStream(destination))
        return ForkArchive.inspect(input, passphrase).also { check(it == staged.report) }
    } finally {
        staged.file.delete()
    }
}
