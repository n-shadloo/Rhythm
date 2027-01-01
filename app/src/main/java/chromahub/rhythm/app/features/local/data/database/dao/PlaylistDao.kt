/*
 * SPDX-FileCopyrightText: 2025-2027 Anjishnu Nandi <https://github.com/cromaguy>
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package chromahub.rhythm.app.features.local.data.database.dao

import androidx.room.Dao
import androidx.room.Upsert
import androidx.room.Insert
import androidx.room.Query
import androidx.room.Transaction
import chromahub.rhythm.app.features.local.data.database.entity.PlaylistEntity
import chromahub.rhythm.app.features.local.data.database.entity.PlaylistSongEntity

@Dao
interface PlaylistDao {
    @Query("SELECT * FROM playlists ORDER BY dateCreated DESC")
    suspend fun getAllPlaylists(): List<PlaylistEntity>

    @Query("SELECT * FROM playlists WHERE id = :playlistId")
    suspend fun getPlaylistById(playlistId: String): PlaylistEntity?

    @Upsert
    suspend fun insertPlaylist(playlist: PlaylistEntity)

    @Query("DELETE FROM playlists WHERE id = :playlistId")
    suspend fun deletePlaylistById(playlistId: String)

    // Playlist songs relationships
    @Insert
    suspend fun insertPlaylistSongs(playlistSongs: List<PlaylistSongEntity>)

    @Query("DELETE FROM playlist_songs WHERE playlistId = :playlistId")
    suspend fun deleteSongsFromPlaylist(playlistId: String)

    @Query("SELECT * FROM playlist_songs WHERE songId=:songId ORDER BY playlistId")
    suspend fun linksTo(songId: String): List<PlaylistSongEntity>

    @Query("SELECT * FROM playlist_songs WHERE playlistId=:id ORDER BY orderIndex,songId")
    suspend fun members(id: String): List<PlaylistSongEntity>

    // Get all song IDs inside a playlist
    @Query("SELECT songId FROM playlist_songs WHERE playlistId = :playlistId ORDER BY orderIndex,songId")
    suspend fun getSongIdsForPlaylist(playlistId: String): List<String>

    @Transaction
    suspend fun updatePlaylistSongs(playlistId: String, playlistSongs: List<PlaylistSongEntity>) {
        deleteSongsFromPlaylist(playlistId)
        insertPlaylistSongs(playlistSongs)
    }
}
