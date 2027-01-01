/*
 * SPDX-FileCopyrightText: 2025-2027 Anjishnu Nandi <https://github.com/cromaguy>
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package chromahub.rhythm.app.features.local.data.database.dao

import androidx.room.Dao
import androidx.room.Query
import chromahub.rhythm.app.features.local.data.database.entity.ListeningSpanEntity
import chromahub.rhythm.app.features.local.data.database.entity.SongEngagementEntity

@Dao
interface ListeningStatsDao {
    @Query("SELECT * FROM listening_spans ORDER BY id")
    suspend fun allSpans(): List<ListeningSpanEntity>

    @Query("SELECT COUNT(*) FROM listening_spans")
    suspend fun getSpanCount(): Int

    @Query("SELECT * FROM listening_spans WHERE startedAtMs BETWEEN :startMs AND :endMs ORDER BY startedAtMs DESC")
    suspend fun getSpansInRange(startMs: Long, endMs: Long): List<ListeningSpanEntity>

    @Query("SELECT * FROM song_engagements WHERE songId = :songId LIMIT 1")
    suspend fun getEngagement(songId: String): SongEngagementEntity?

    @Query("SELECT * FROM song_engagements ORDER BY totalPlayDurationMs DESC")
    suspend fun getAllEngagements(): List<SongEngagementEntity>
}
