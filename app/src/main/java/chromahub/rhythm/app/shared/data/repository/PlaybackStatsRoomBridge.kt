/*
 * SPDX-FileCopyrightText: 2024-2026 Anjishnu Nandi <https://github.com/cromaguy>
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package chromahub.rhythm.app.shared.data.repository

import chromahub.rhythm.app.features.local.data.database.entity.ListeningSpanEntity
import chromahub.rhythm.app.features.local.data.database.entity.SongEngagementEntity

/** Reproduce the retired mirror for evidence comparison only. */
internal object PlaybackStatsRoomBridge {
    internal data class MappedStats(
        val spans: List<ListeningSpanEntity>,
        val engagements: List<SongEngagementEntity>
    )

    internal fun mapEventsToEntities(events: List<PlaybackStatsRepository.PlaybackEvent>): MappedStats {
        if (events.isEmpty()) return MappedStats(emptyList(), emptyList())

        val spans = ArrayList<ListeningSpanEntity>(events.size)
        val counts = HashMap<String, Long>()
        val durations = HashMap<String, Long>()
        val lastPlayed = HashMap<String, Long>()

        for (event in events) {
            if (event.songId.isBlank() || event.durationMs <= 0L) continue
            val started = event.startMillis()
            val ended = event.endMillis()
            // A missing primitive timestamp decodes to zero. Retain it as undated evidence only.
            if (started < 0 || ended <= started) continue
            spans.add(
                ListeningSpanEntity(
                    songId = event.songId,
                    songTitle = event.songTitle,
                    artist = event.artistName,
                    album = event.albumName,
                    genre = event.genre,
                    startedAtMs = started,
                    endedAtMs = ended,
                    durationMs = event.durationMs,
                    completed = event.durationMs >= 30_000L
                )
            )
            counts[event.songId] = (counts[event.songId] ?: 0L) + 1L
            durations[event.songId] = (durations[event.songId] ?: 0L) + event.durationMs
            val prevLast = lastPlayed[event.songId] ?: 0L
            if (ended > prevLast) lastPlayed[event.songId] = ended
        }

        val engagements = counts.keys.map { songId ->
            SongEngagementEntity(
                songId = songId,
                playCount = counts[songId] ?: 0L,
                totalPlayDurationMs = durations[songId] ?: 0L,
                lastPlayedAtMs = lastPlayed[songId] ?: 0L,
                skipCount = 0L
            )
        }
        return MappedStats(spans = spans, engagements = engagements)
    }
}
