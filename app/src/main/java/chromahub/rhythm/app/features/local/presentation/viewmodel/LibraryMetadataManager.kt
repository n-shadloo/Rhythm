/*
 * SPDX-FileCopyrightText: 2024-2026 Anjishnu Nandi <https://github.com/cromaguy>
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package chromahub.rhythm.app.features.local.presentation.viewmodel

import android.app.Application
import android.content.Context
import android.net.Uri
import android.util.Log
import androidx.core.net.toUri
import chromahub.rhythm.app.core.domain.backup.snapshotSourceId
import chromahub.rhythm.app.core.domain.scan.RecordingJournal
import chromahub.rhythm.app.features.local.data.database.RhythmDatabase
import chromahub.rhythm.app.features.local.data.database.entity.toEntity
import chromahub.rhythm.app.network.NetworkClient
import chromahub.rhythm.app.shared.data.model.AppSettings
import chromahub.rhythm.app.shared.data.model.Song
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.Request
import java.io.File

class LibraryMetadataManager(
    private val context: Application,
    private val scope: CoroutineScope,
    private val updateCurrentSongMetadata: (Song) -> Unit,
    private val bulkUpdateSongs: (Map<String, Song>) -> Unit
) {
    private companion object {
        const val TAG = "LibraryMetadataManager"
    }

    private suspend fun save(before: Song, next: Song, artwork: Uri?, remove: Boolean) = withContext(Dispatchers.IO) {
        val uri = when {
            remove -> null
            artwork != null -> checkNotNull(saveArtworkToCache(context, artwork))
            else -> before.artworkUri
        }
        val updated = next.copy(artworkUri = uri)
        val journal = RecordingJournal(RhythmDatabase.getInstance(context), snapshotSourceId(context))
        journal.catalog(AppSettings.getInstance(context), before.toEntity(), updated.toEntity())
        updated
    }

    fun saveMetadataChanges(
        song: Song, title: String, artist: String, album: String, genre: String, year: Int, trackNumber: Int,
        artworkUri: Uri?, removeArtwork: Boolean, albumArtist: String?, discNumber: Int,
        onSuccess: () -> Unit, onError: (String) -> Unit
    ) {
        scope.launch {
            val updated = try {
                save(song, song.copy(title = title, artist = artist, album = album,
                    genre = if (genre == song.genre.orEmpty()) song.genre else genre.ifBlank { null },
                    year = year, trackNumber = trackNumber,
                    albumArtist = if (albumArtist == song.albumArtist) albumArtist else albumArtist?.ifBlank { null },
                    discNumber = discNumber), artworkUri, removeArtwork)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                onError("Could not save this library edit. Refresh and check the current song.")
                return@launch
            }
            updateCurrentSongMetadata(updated)
            onSuccess()
        }
    }

    fun batchEditMetadata(
        songs: List<Song>, artist: String?, album: String?, genre: String?, year: Int?,
        artworkUri: Uri?, removeArtwork: Boolean, onProgress: (Int, Int) -> Unit,
        onComplete: (successCount: Int, failCount: Int) -> Unit
    ) {
        scope.launch {
            val saved = mutableMapOf<String, Song>()
            songs.forEachIndexed { index, song ->
                try {
                    saved[song.id] = save(song, song.copy(artist = artist ?: song.artist, album = album ?: song.album,
                        genre = genre ?: song.genre, year = year ?: song.year), artworkUri, removeArtwork)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    Log.w(TAG, "Skipped unavailable or changed catalog entry")
                }
                onProgress(index + 1, songs.size)
            }
            bulkUpdateSongs(saved)
            onComplete(saved.size, songs.size - saved.size)
        }
    }

    fun saveArtworkToLibraryOnly(song: Song, artworkUri: Uri, onSuccess: () -> Unit, onError: (String) -> Unit) {
        scope.launch {
            val updated = try {
                save(song, song, artworkUri, false)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                onError("Could not save artwork")
                return@launch
            }
            updateCurrentSongMetadata(updated)
            onSuccess()
        }
    }

    private suspend fun saveArtworkToCache(context: Context, artworkUri: Uri): Uri? = withContext(Dispatchers.IO) {
        try {
            val artworkDir = File(context.filesDir, "custom_artwork").apply {
                if (!exists()) mkdirs()
            }
            val artworkFile = File.createTempFile("artwork_", ".jpg", artworkDir)

            val inputStream = if (artworkUri.scheme == "http" || artworkUri.scheme == "https") {
                val request = Request.Builder().url(artworkUri.toString()).build()
                val response = NetworkClient.genericHttpClient.newCall(request).execute()
                if (!response.isSuccessful) return@withContext null
                response.body.byteStream()
            } else {
                context.contentResolver.openInputStream(artworkUri)
            }

            inputStream?.use { input ->
                artworkFile.outputStream().use { output ->
                    input.copyTo(output)
                }
                artworkFile.toUri()
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed to cache artwork")
            null
        }
    }
}
