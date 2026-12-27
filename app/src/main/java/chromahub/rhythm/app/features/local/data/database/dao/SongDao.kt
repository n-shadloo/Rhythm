/*
 * SPDX-FileCopyrightText: 2024-2026 Anjishnu Nandi <https://github.com/cromaguy>
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package chromahub.rhythm.app.features.local.data.database.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import androidx.room.Upsert
import chromahub.rhythm.app.features.local.data.database.entity.SongEntity
import chromahub.rhythm.app.features.local.data.database.entity.toEntity
import chromahub.rhythm.app.shared.data.model.Song

@Dao
interface SongDao {
    // Read legacy projections only for migration, preservation and inventory reconciliation.
    @Query("SELECT * FROM songs")
    suspend fun storedSongs(): List<SongEntity>

    @Query("SELECT * FROM songs WHERE id IN (SELECT id FROM personal_recordings WHERE status='active')")
    suspend fun getAllSongs(): List<SongEntity>

    @Query("SELECT * FROM songs WHERE id IN (SELECT id FROM personal_recordings WHERE status='active')")
    fun getAllSongsFlow(): kotlinx.coroutines.flow.Flow<List<SongEntity>>

    @Query("SELECT * FROM songs WHERE id IN (SELECT id FROM personal_recordings WHERE status='active') AND duration >= :minDurationMs ORDER BY title ASC")
    fun getSongsFilteredFlow(minDurationMs: Long = 0L): kotlinx.coroutines.flow.Flow<List<SongEntity>>

    @Query("SELECT * FROM songs WHERE id IN (SELECT id FROM personal_recordings WHERE status='active') ORDER BY title ASC")
    fun getSongsPagingSource(): androidx.paging.PagingSource<Int, SongEntity>

    @Query("SELECT * FROM songs WHERE id IN (SELECT id FROM personal_recordings WHERE status='active') AND duration >= :minDurationMs AND (title LIKE '%' || :query || '%' OR artist LIKE '%' || :query || '%' OR album LIKE '%' || :query || '%') ORDER BY title ASC")
    fun getSongsPagingSourceSearch(query: String, minDurationMs: Long = 0L): androidx.paging.PagingSource<Int, SongEntity>

    @Query(
        """
        SELECT s.* FROM songs s
        INNER JOIN personal_recordings r ON r.id = s.id AND r.status = 'active'
        INNER JOIN songs_fts fts ON s.rowid = fts.rowid
        WHERE s.duration >= :minDurationMs AND songs_fts MATCH :ftsQuery
        ORDER BY s.title ASC
        LIMIT :limit
        """
    )
    suspend fun searchSongsFts(
        ftsQuery: String,
        minDurationMs: Long = 0L,
        limit: Int = 200
    ): List<SongEntity>

    @Query(
        """
        SELECT s.* FROM songs s
        INNER JOIN personal_recordings r ON r.id = s.id AND r.status = 'active'
        INNER JOIN songs_fts fts ON s.rowid = fts.rowid
        WHERE s.duration >= :minDurationMs AND songs_fts MATCH :ftsQuery
        ORDER BY s.title ASC
        """
    )
    fun getSongsPagingSourceFtsSearch(
        ftsQuery: String,
        minDurationMs: Long = 0L
    ): androidx.paging.PagingSource<Int, SongEntity>

    @Query("SELECT * FROM songs WHERE id = :songId AND id NOT IN (SELECT id FROM personal_recordings WHERE status!='active')")
    suspend fun getSongById(songId: String): SongEntity?

    @Query("SELECT * FROM songs WHERE id IN (:songIdsChunk) AND id NOT IN (SELECT id FROM personal_recordings WHERE status!='active')")
    suspend fun getSongsByIdsChunk(songIdsChunk: List<String>): List<SongEntity>

    suspend fun getSongsByIds(songIds: List<String>): List<SongEntity> {
        if (songIds.isEmpty()) return emptyList()
        return songIds.distinct().chunked(450).flatMap { chunk -> getSongsByIdsChunk(chunk) }
    }

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertAll(songs: List<SongEntity>)

    @Upsert
    suspend fun upsertAll(songs: List<SongEntity>)

    @Query("SELECT id FROM personal_recordings WHERE id IN (:ids)")
    suspend fun reservedIds(ids: List<String>): List<String>

    // Playlists supply the metadata for remote entries only. Even an inactive
    // recording reserves its key against a colliding provider identifier.
    @Transaction
    suspend fun storeStreams(songs: List<Song>) {
        songs.filter { it.uri.scheme in listOf("http", "https", "streaming") }
            .distinctBy { it.id }.chunked(450).forEach { chunk ->
                val reserved = reservedIds(chunk.map { it.id }).toSet()
                upsertAll(chunk.filterNot { it.id in reserved }.map { it.toEntity() })
            }
    }

    @Query("DELETE FROM songs")
    suspend fun deleteAll()

    @Query("DELETE FROM songs WHERE id IN (:songIdsChunk)")
    suspend fun deleteByIdsChunk(songIdsChunk: List<String>)

    suspend fun deleteByIds(songIds: List<String>) {
        if (songIds.isEmpty()) return
        songIds.distinct().chunked(450).forEach { chunk -> deleteByIdsChunk(chunk) }
    }

    @Query("SELECT COUNT(*) FROM songs WHERE id IN (SELECT id FROM personal_recordings WHERE status='active')")
    suspend fun getCount(): Int

    @Query("SELECT COUNT(*) FROM songs WHERE artworkUri LIKE '%embedded_artwork%'")
    suspend fun countSongsWithEmbeddedArtworkUri(): Int

    @Transaction
    suspend fun replaceAll(songs: List<SongEntity>) {
        deleteAll()
        insertAll(songs)
    }
}
