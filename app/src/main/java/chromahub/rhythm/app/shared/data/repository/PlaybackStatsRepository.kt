/*
 * SPDX-FileCopyrightText: 2025-2027 Anjishnu Nandi <https://github.com/cromaguy>
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package chromahub.rhythm.app.shared.data.repository

import android.content.Context
import chromahub.rhythm.app.RhythmApplication
import chromahub.rhythm.app.features.local.data.database.RhythmDatabase
import chromahub.rhythm.app.features.local.data.database.HistoryBalance
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.withContext
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

/**
 * Time range options for statistics
 */
enum class StatsTimeRange(val displayName: String, val daysBack: Int) {
    TODAY("Today", 1),
    WEEK("Last 7 Days", 7),
    MONTH("Last 30 Days", 30),
    ALL_TIME("All Time", Int.MAX_VALUE);
    
    fun resolveBounds(
        nowMillis: Long,
        zoneId: ZoneId = ZoneId.systemDefault()
    ): Pair<Long?, Long> {
        val now = Instant.ofEpochMilli(nowMillis)
        val endBound = nowMillis
        
        val startBound: Long? = when (this) {
            TODAY -> {
                now.atZone(zoneId).toLocalDate().atStartOfDay(zoneId).toInstant().toEpochMilli()
            }
            WEEK -> {
                now.atZone(zoneId).toLocalDate().minusDays(6).atStartOfDay(zoneId).toInstant().toEpochMilli()
            }
            MONTH -> {
                now.atZone(zoneId).toLocalDate().minusDays(29).atStartOfDay(zoneId).toInstant().toEpochMilli()
            }
            ALL_TIME -> null
        }
        
        return startBound to endBound
    }
}

/** All statistics are snapshots of the verified history and service ledger. */
class PlaybackStatsRepository internal constructor(private val store: StatsStore) {
    companion object {
        @Volatile
        private var instance: PlaybackStatsRepository? = null
        
        fun getInstance(context: Context): PlaybackStatsRepository {
            return instance ?: synchronized(this) {
                instance ?: run {
                    check(RhythmApplication.installed)
                    val app = context.applicationContext
                    val zone = ZoneId.of(RhythmApplication.instance.setup.zone)
                    PlaybackStatsRepository(StatsStore(app, RhythmDatabase.getInstance(app), zone))
                        .also { instance = it }
                }
            }
        }
    }

    val zone: ZoneId get() = store.zone

    internal suspend fun activate() = withContext(Dispatchers.IO) { store.activate() }

    val changes get() = store.db.invalidationTracker.createFlow(
        "personal_listen_deltas", "personal_recordings", "personal_bindings"
    ).onStart { activate() }.map { Unit }.catch { error ->
        // No empty publication or fallback to the old preference counters on a rejected cutover.
        android.util.Log.e("PlaybackStats", "Statistics unavailable", error)
    }

    /**
     * Playback event data class
     */
    data class PlaybackEvent(
        val songId: String,
        val timestamp: Long,
        val durationMs: Long,
        val startTimestamp: Long? = null,
        val endTimestamp: Long? = null,
        val songTitle: String? = null,
        val artistName: String? = null,
        val albumName: String? = null,
        val genre: String? = null
    ) {
        fun startMillis(): Long = startTimestamp ?: (timestamp - durationMs).coerceAtLeast(0L)
        fun endMillis(): Long = endTimestamp ?: timestamp
    }
    
    data class SongPlaybackSummary(
        val songId: String, val title: String, val artist: String, val albumArtUri: String?,
        override val totalDurationMs: Long, override val playCount: Long, val available: Boolean = false,
        val deleted: Boolean = false
    ) : RankedCredit {
        override val key get() = songId
        override val label get() = title
    }

    data class ArtistPlaybackSummary(
        val artist: String, override val totalDurationMs: Long, override val playCount: Long, val uniqueSongs: Int
    ) : RankedCredit {
        override val key get() = artist.lowercase()
        override val label get() = artist
    }

    data class GenrePlaybackSummary(
        val genre: String, override val totalDurationMs: Long, override val playCount: Long, val percentage: Float
    ) : RankedCredit {
        override val key get() = genre.lowercase()
        override val label get() = genre
    }

    data class AlbumPlaybackSummary(
        val album: String, val albumArtUri: String?, override val totalDurationMs: Long,
        override val playCount: Long, val uniqueSongs: Int, override val key: String, val albumArtist: String
    ) : RankedCredit {
        override val label get() = album
    }

    enum class Coverage { MISSING, PARTIAL, COMPLETE }

    data class TimelineEntry(val label: String, val totalDurationMs: Long, val playCount: Long,
        val coverage: Coverage = Coverage.COMPLETE)

    /**
     * Daily listening bucket for hour-by-hour distribution
     */
    data class DailyListeningBucket(
        val startHour: Int,
        val endHour: Int,
        val totalDurationMs: Long
    )
    
    /**
     * Comprehensive playback stats summary
     */
    data class PlaybackStatsSummary(
        val range: StatsTimeRange,
        val startTimestamp: Long?,
        val endTimestamp: Long,
        val totalDurationMs: Long,
        val totalPlayCount: Long,
        val uniqueSongs: Int,
        val uniqueArtists: Int,
        val averageDailyDurationMs: Long,
        val topSongs: List<SongPlaybackSummary>,
        val topArtists: List<ArtistPlaybackSummary>,
        val topAlbums: List<AlbumPlaybackSummary>,
        val topGenres: List<GenrePlaybackSummary>,
        val timeline: List<TimelineEntry>,
        val activeDays: Int,
        val longestStreakDays: Int,
        val currentStreakDays: Int,
        val totalSessions: Long,
        val averageSessionDurationMs: Long,
        val longestSessionDurationMs: Long,
        val averageSessionsPerDay: Float,
        val peakDayOfWeek: String?,
        val peakDayDurationMs: Long,
        val peakHour: Int?,
        val dailyDistribution: List<DailyListeningBucket>,
        val topAlbumArtists: List<ArtistPlaybackSummary>,
        val daily: List<TimelineEntry>,
        val zone: String,
        val revision: String,
        val coverageStartMs: Long,
        val coveredDays: Long,
        val incomplete: Boolean,
        val balances: List<HistoryBalance>,
        val unresolved: Int,
        val releaseYears: Map<Int, Long>
    )
    
    private fun window(range: StatsTimeRange, now: Long) =
        Window(range.resolveBounds(now, zone).first, now, range)

    suspend fun loadSummary(
        range: StatsTimeRange, nowMillis: Long = System.currentTimeMillis(),
        order: StatsOrder = StatsOrder.DURATION
    ): PlaybackStatsSummary = withContext(Dispatchers.IO) {
        val period = window(range, nowMillis)
        store.read(period).reduce(period, nowMillis, order, coroutineContext.job)
    }

    suspend fun guard(range: StatsTimeRange = StatsTimeRange.WEEK, now: Long = System.currentTimeMillis()) =
        withContext(Dispatchers.IO) {
            val period = window(range, now)
            val frame = store.read(period)
            frame.reduce(window(StatsTimeRange.TODAY, now), now) to frame.reduce(period, now)
        }

    suspend fun todayMinutes() = (loadSummary(StatsTimeRange.TODAY).totalDurationMs / 60_000L).toInt()

    suspend fun calendar(
        start: LocalDate, endExclusive: LocalDate, now: Long = System.currentTimeMillis(),
        order: StatsOrder = StatsOrder.DURATION
    ): PlaybackStatsSummary = withContext(Dispatchers.IO) {
        require(start < endExclusive && start <= now.dateIn(zone))
        val period = Window(start.start(zone), minOf(now, endExclusive.start(zone)))
        store.read(period).reduce(period, now, order, coroutineContext.job)
    }

    suspend fun year(year: Int, now: Long = System.currentTimeMillis(), order: StatsOrder = StatsOrder.DURATION) =
        calendar(LocalDate.of(year, 1, 1), LocalDate.of(year + 1, 1, 1), now, order)

    suspend fun comparison(range: StatsTimeRange, now: Long = System.currentTimeMillis(),
        order: StatsOrder = StatsOrder.DURATION) = withContext(Dispatchers.IO) {
        val period = window(range, now)
        val priorNow = if (range == StatsTimeRange.ALL_TIME) null else
            Instant.ofEpochMilli(now).atZone(zone).minusDays(range.daysBack.toLong()).toInstant().toEpochMilli()
        val prior = priorNow?.let { window(range, it) }
        val frame = store.read(period.copy(from = prior?.from), raw = prior != null)
        val current = frame.reduce(period, now, order, coroutineContext.job)
        val previous = if (prior == null || current.incomplete) null else
            frame.reduce(prior, prior.until, order, coroutineContext.job).takeUnless { it.incomplete }
        current to previous
    }

    suspend fun getSongPlaybackStats(songId: String, range: StatsTimeRange = StatsTimeRange.ALL_TIME,
        nowMillis: Long = System.currentTimeMillis()): SongPlaybackSummary? {
        val rows = loadSummary(range, nowMillis = nowMillis).topSongs
        return rows.firstOrNull { it.songId == songId } ?: rows.firstOrNull { it.songId == "external/$songId" }
    }

    data class HistoryPlay(
        val token: String, val songId: String, val start: Long, val durationMs: Long,
        val legacy: Boolean, val qualification: Long?, val intervals: List<ListeningEntry>
    )

    suspend fun history(songId: String, now: Long = System.currentTimeMillis()) = withContext(Dispatchers.IO) {
        val entries = store.read(Window(null, now), raw = true).entries
        val songEntries = entries.filter { it.songId == songId }
            .ifEmpty { entries.filter { it.songId == "external/$songId" } }
        plays(songEntries, Window(null, now))
    }

    internal suspend fun songTimeline(songId: String, period: Window, now: Long) = withContext(Dispatchers.IO) {
        val frame = store.read(period, raw = true, songId = songId)
        val summary = frame.reduce(period, now, job = coroutineContext.job)
        summary to plays(frame.entries, period)
    }

    private suspend fun plays(entries: List<ListeningEntry>, period: Window): List<HistoryPlay> {
        val job = kotlinx.coroutines.currentCoroutineContext().job
        return entries.groupBy {
            job.ensureActive()
            it.token
        }.map { (token, parts) ->
            job.ensureActive()
            val first = parts.first()
            val from = period.from ?: Long.MIN_VALUE
            val intervals = parts.filter { it.start < it.end }.map {
                if (it.start >= from && it.end <= period.until) it
                else it.copy(start = maxOf(from, it.start), end = minOf(period.until, it.end))
            }
            HistoryPlay(token, first.songId, maxOf(first.start, from), intervals.sumOf { it.end - it.start },
                first.legacy, parts.firstNotNullOfOrNull { it.qualification }, intervals)
        }.sortedWith(compareByDescending<HistoryPlay> { it.start }.thenBy { it.token })
    }

    suspend fun loadReRhythm(year: Int = LocalDate.now(zone).year,
        nowMillis: Long = System.currentTimeMillis()): ReRhythm? = withContext(Dispatchers.IO) {
        val start = LocalDate.of(year, 1, 1)
        val end = start.plusYears(1).start(zone)
        if (start.start(zone) >= nowMillis) return@withContext null
        val period = Window(start.start(zone), minOf(end, nowMillis))
        ReRhythmMath.fromSummary(year, nowMillis >= end, store.read(period).reduce(period, nowMillis))
    }

    internal suspend fun dynamic(now: Long = System.currentTimeMillis()) = withContext(Dispatchers.IO) {
        store.read(Window(null, now), recent = true).dynamic(now)
    }
}
