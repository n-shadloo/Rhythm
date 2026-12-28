/*
 * SPDX-FileCopyrightText: 2024-2026 Anjishnu Nandi <https://github.com/cromaguy>
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package chromahub.rhythm.app.shared.data.repository

import chromahub.rhythm.app.shared.data.model.Song
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.Month
import java.time.ZoneId
import java.time.temporal.ChronoUnit

enum class ReRhythmPersonality(val title: String, val subtitle: String) {
    EARLY_BIRD("Dawn DJ", "First to hit play while the rest of the world hits snooze."),
    DAYTIME("Midday Cruiser", "Peak sunshine, peak volume—you soundtrack every afternoon."),
    EVENING("Sunset Spinner", "When golden hour lands, your queue takes the wheel."),
    NIGHT_OWL("Night Owl", "Lights down, bass up—your headphones glow after dark.")
}

data class DecadeShare(
    val decade: Int,
    val share: Float
)

data class GenreShare(
    val name: String,
    val share: Float,
    val durationMs: Long
)

data class ReRhythmArtist(
    val name: String,
    val playCount: Long
)

data class ReRhythmAlbum(
    val name: String,
    val artist: String,
    val artworkUri: String?,
    val playCount: Long,
    val listenedMs: Long
)

data class ReRhythm(
    val year: Int,
    val isYearComplete: Boolean,
    val totalListenedMs: Long,
    val totalPlays: Long,
    val activeDays: Int,
    val daysInRange: Int,
    val uniqueArtists: Int,
    val uniqueAlbums: Int,
    val monthlyDurationsMs: List<Long>,
    val hourlyDurationsMs: List<Long>,
    val personality: ReRhythmPersonality,
    val favoriteDayOfWeek: DayOfWeek?,
    val biggestDay: LocalDate?,
    val biggestDayDurationMs: Long,
    val topArtist: String?,
    val topArtistPlayCount: Long,
    val topSongs: List<PlaybackStatsRepository.SongPlaybackSummary>,
    val topArtists: List<ReRhythmArtist>,
    val topAlbums: List<ReRhythmAlbum>,
    val topDecade: DecadeShare?,
    val topReleaseYear: Int? = null,
    val genreShares: List<GenreShare>,
    val longestStreakDays: Int,
    val longestSessionMs: Long,
    val sessionCount: Long,
    val uniqueSongs: Int
) {
    val averageDailyMs: Long
        get() = if (daysInRange > 0) totalListenedMs / daysInRange else 0L
}

/**
 * Pure calendar-year analytics & ReRhythm story math operating on Rhythm [PlaybackEvent] spans.
 */
object ReRhythmMath {

    private const val MIN_TAGGED_SHARE = 0.25f
    private const val MIN_DECADE_SHARE_OF_TAGGED = 0.25f
    private val PLAUSIBLE_YEARS = 1900..2100

    fun isReRhythmSeason(date: LocalDate = LocalDate.now()): Boolean =
        date.month == Month.DECEMBER

    fun shortYearNumber(year: Int): Int = ((year % 100) + 100) % 100

    data class YearBounds(
        val startMillis: Long,
        val endMillis: Long,
        val isYearComplete: Boolean,
        val daysInRange: Int
    )

    fun yearBounds(year: Int, zoneId: ZoneId, nowMillis: Long): YearBounds? {
        if (year !in 1970..9999) return null
        val firstDay = LocalDate.of(year, 1, 1)
        val start = firstDay.atStartOfDay(zoneId).toInstant().toEpochMilli()
        if (start > nowMillis) return null
        val nextYearStart = firstDay.plusYears(1).atStartOfDay(zoneId).toInstant().toEpochMilli()
        val isComplete = nowMillis >= nextYearStart
        val end = if (isComplete) nextYearStart - 1L else nowMillis
        val lastDay = Instant.ofEpochMilli(end).atZone(zoneId).toLocalDate()
        return YearBounds(
            startMillis = start,
            endMillis = end,
            isYearComplete = isComplete,
            daysInRange = (ChronoUnit.DAYS.between(firstDay, lastDay) + 1L).toInt()
        )
    }

    /** Slices [events] into 24 local hour buckets, respecting DST transitions cleanly. */
    fun hourlyDurations(
        events: List<PlaybackStatsRepository.PlaybackEvent>,
        zoneId: ZoneId
    ): LongArray {
        val totals = LongArray(24)
        val rules = zoneId.rules
        for (event in events) {
            var cursor = event.startMillis()
            val end = maxOf(cursor, event.endMillis())
            while (cursor < end) {
                val instant = Instant.ofEpochMilli(cursor)
                val zoned = instant.atZone(zoneId)
                val nextHour = zoned.toLocalDateTime()
                    .truncatedTo(ChronoUnit.HOURS)
                    .plusHours(1)
                    .toInstant(zoned.offset)
                    .toEpochMilli()
                val nextTransition = rules.nextTransition(instant)?.instant?.toEpochMilli() ?: Long.MAX_VALUE
                val sliceEnd = minOf(end, nextHour, nextTransition)
                if (sliceEnd <= cursor) break
                totals[zoned.hour] += (sliceEnd - cursor)
                cursor = sliceEnd
            }
        }
        return totals
    }

    fun classifyPersonality(hourly: LongArray): ReRhythmPersonality {
        require(hourly.size == 24) { "Expected 24 hourly buckets, got ${hourly.size}" }
        fun avg(hours: List<Int>): Double = hours.sumOf { hourly[it] }.toDouble() / hours.size
        val windows = listOf(
            ReRhythmPersonality.EARLY_BIRD to (5..10).toList(),
            ReRhythmPersonality.DAYTIME to (11..16).toList(),
            ReRhythmPersonality.EVENING to (17..21).toList(),
            ReRhythmPersonality.NIGHT_OWL to listOf(22, 23, 0, 1, 2, 3, 4)
        )
        return windows.maxBy { avg(it.second) }.first
    }

    fun dominantDecade(
        listenedMsByReleaseYear: Map<Int, Long>,
        totalMs: Long,
        maxYear: Int = PLAUSIBLE_YEARS.last
    ): DecadeShare? {
        if (totalMs <= 0L) return null
        val upperYear = maxYear.coerceIn(PLAUSIBLE_YEARS.first, PLAUSIBLE_YEARS.last)
        val byDecade = listenedMsByReleaseYear
            .filterKeys { it in PLAUSIBLE_YEARS.first..upperYear }
            .entries
            .groupBy({ (it.key / 10) * 10 }, { it.value })
            .mapValues { (_, list) -> list.sum() }
        val taggedMs = byDecade.values.sum()
        if (taggedMs <= 0L || taggedMs < totalMs * MIN_TAGGED_SHARE) return null
        val best = byDecade.entries.maxWithOrNull(
            compareBy<Map.Entry<Int, Long>> { it.value }.thenBy { it.key }
        ) ?: return null
        if (best.value < taggedMs * MIN_DECADE_SHARE_OF_TAGGED) return null
        return DecadeShare(
            decade = best.key,
            share = (best.value.toDouble() / totalMs).toFloat().coerceIn(0f, 1f)
        )
    }

    fun dominantReleaseYear(
        listenedMsByReleaseYear: Map<Int, Long>,
        recapYear: Int,
        preferredDecade: Int? = null
    ): Int? {
        val valid = listenedMsByReleaseYear.filterKeys { it in 1900..recapYear }
            .filterValues { it > 0L }
        if (valid.isEmpty()) return null
        val scoped = preferredDecade?.let { decade ->
            valid.filterKeys { it in decade..(decade + 9) }.ifEmpty { valid }
        } ?: valid
        return scoped.entries.maxWithOrNull(
            compareBy<Map.Entry<Int, Long>> { it.value }.thenBy { it.key }
        )?.key
    }

    fun listeningAge(recapYear: Int, releaseYear: Int): Int {
        val focusYear = releaseYear.coerceIn(1900, recapYear.coerceAtLeast(1900))
        return (18 + (recapYear - focusYear)).coerceAtLeast(18)
    }

    fun buildReRhythm(
        year: Int,
        events: List<PlaybackStatsRepository.PlaybackEvent>,
        songs: List<Song>,
        zoneId: ZoneId = ZoneId.systemDefault(),
        nowMillis: Long = System.currentTimeMillis()
    ): ReRhythm? {
        val bounds = yearBounds(year, zoneId, nowMillis) ?: return null
        val frame = legacyProjection(events, songs, zoneId, nowMillis)
        val end = if (bounds.isYearComplete) bounds.endMillis + 1 else bounds.endMillis
        return fromSummary(year, bounds.isYearComplete, frame.reduce(Window(bounds.startMillis, end), nowMillis))
    }

    internal fun fromSummary(year: Int, complete: Boolean, stats: PlaybackStatsRepository.PlaybackStatsSummary): ReRhythm? {
        if (stats.totalDurationMs == 0L && stats.totalPlayCount == 0L) return null
        val hours = stats.dailyDistribution.map { it.totalDurationMs }
        val monthly = LongArray(12)
        val byDay = LongArray(7)
        for (bucket in stats.daily) {
            val day = LocalDate.parse(bucket.label)
            monthly[day.monthValue - 1] += bucket.totalDurationMs
            byDay[day.dayOfWeek.ordinal] += bucket.totalDurationMs
        }
        val biggest = stats.daily.maxByOrNull { it.totalDurationMs }?.takeIf { it.totalDurationMs > 0 }
        val decade = dominantDecade(stats.releaseYears, stats.totalDurationMs, year)
        val artist = stats.topArtists.firstOrNull()
        return ReRhythm(
            year, complete, stats.totalDurationMs, stats.totalPlayCount, stats.activeDays,
            stats.coveredDays.toInt(), stats.uniqueArtists, stats.topAlbums.size, monthly.toList(), hours,
            classifyPersonality(hours.toLongArray()),
            DayOfWeek.entries.maxBy { byDay[it.ordinal] }.takeIf { stats.totalDurationMs > 0 },
            biggest?.let { LocalDate.parse(it.label) }, biggest?.totalDurationMs ?: 0L,
            artist?.artist, artist?.playCount ?: 0L, stats.topSongs.take(5),
            stats.topArtists.take(5).map { ReRhythmArtist(it.artist, it.playCount) },
            stats.topAlbums.take(5).map { ReRhythmAlbum(it.album, it.albumArtist, it.albumArtUri, it.playCount, it.totalDurationMs) },
            decade, dominantReleaseYear(stats.releaseYears, year, decade?.decade),
            stats.topGenres.take(5).map { GenreShare(it.genre, it.percentage, it.totalDurationMs) },
            stats.longestStreakDays, stats.longestSessionDurationMs, stats.totalSessions, stats.uniqueSongs
        )
    }
}
