/*
 * SPDX-FileCopyrightText: 2025-2027 Anjishnu Nandi <https://github.com/cromaguy>
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package chromahub.rhythm.app.features.local.data.database.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import chromahub.rhythm.app.features.local.data.database.entity.ArtistEntity

@Dao
interface ArtistDao {
    @Query("SELECT * FROM artists WHERE groupByAlbumArtist = :groupByAlbumArtist")
    suspend fun getArtists(groupByAlbumArtist: Boolean): List<ArtistEntity>

    @Query("SELECT * FROM artists WHERE groupByAlbumArtist = :groupByAlbumArtist ORDER BY name ASC")
    fun getArtistsFlow(groupByAlbumArtist: Boolean): kotlinx.coroutines.flow.Flow<List<ArtistEntity>>

    @Query("SELECT * FROM artists WHERE groupByAlbumArtist = :groupByAlbumArtist ORDER BY name ASC")
    fun getArtistsPagingSource(groupByAlbumArtist: Boolean): androidx.paging.PagingSource<Int, ArtistEntity>

    @Query("UPDATE artists SET artworkUri = :artworkUri WHERE name = :name")
    suspend fun updateArtworkForArtist(name: String, artworkUri: String?)

    @Query("""SELECT a.* FROM artists a JOIN song_artists s
        ON a.name=s.artistName AND a.groupByAlbumArtist=s.groupByAlbumArtist
        WHERE s.songId=:id AND a.artworkUri IS NOT NULL AND NOT EXISTS
        (SELECT 1 FROM song_artists other WHERE other.artistName=a.name
            AND other.groupByAlbumArtist=a.groupByAlbumArtist AND other.songId!=:id)""")
    suspend fun lastArtwork(id: String): List<ArtistEntity>

    @Query("""UPDATE artists SET artworkUri=:uri WHERE name=:name
        AND groupByAlbumArtist=:album AND artworkUri IS NULL""")
    suspend fun restoreArtwork(name: String, album: Boolean, uri: String)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertAll(artists: List<ArtistEntity>)

    @Query("DELETE FROM artists WHERE groupByAlbumArtist = :groupByAlbumArtist")
    suspend fun deleteByGroupType(groupByAlbumArtist: Boolean)

    @Query("DELETE FROM artists")
    suspend fun deleteAll()

    @Transaction
    suspend fun replaceAll(artists: List<ArtistEntity>, groupByAlbumArtist: Boolean) {
        deleteByGroupType(groupByAlbumArtist)
        insertAll(artists)
    }
}
