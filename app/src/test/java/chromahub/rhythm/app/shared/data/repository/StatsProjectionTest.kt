package chromahub.rhythm.app.shared.data.repository

import chromahub.rhythm.app.features.local.data.database.Credits
import chromahub.rhythm.app.shared.presentation.screens.formatDurationAsMinutes
import androidx.paging.PagingSource
import chromahub.rhythm.app.shared.data.repository.PlaybackStatsRepository.Coverage
import chromahub.rhythm.app.shared.presentation.screens.CategoryDimension
import chromahub.rhythm.app.shared.presentation.screens.StatsPages
import chromahub.rhythm.app.shared.presentation.screens.calendarDates
import kotlinx.coroutines.runBlocking
import java.time.LocalDate
import java.time.ZoneId
import java.util.TimeZone
import kotlin.random.Random
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class StatsProjectionTest {
    private val zone = ZoneId.of("America/New_York")
    private val tags = Credits("Track", "B; A; b", "Same", "first", "Group; C", "Rock, rock; Pop", 2001, "art")
    private val library = mapOf("a" to tags, "b" to tags.copy(albumId = "second", genre = null))

    @Test fun independentDonorsCrossingMidnightStayTwoPlaysAfterAttribution() {
        val midnight = LocalDate.of(2026, 3, 4).start(zone)
        val entries = listOf("a", "b").map { ListeningEntry(it, "a", midnight - 1000, midnight + 3000, true) }
        val frame = StatsProjection(zone, "merged", midnight - 1000, entries, library, emptySet())
        val both = frame.reduce(Window(null, midnight + 5000), midnight + 5000)
        assertEquals(2L, both.totalPlayCount)
        assertEquals(4000L, both.totalDurationMs)
        assertEquals(8000L, both.topSongs.single().totalDurationMs)
        assertEquals(listOf(2L, 2L), both.daily.map { it.playCount })
    }

    @Test fun dstTravelMidnightAndZeroDays() {
        val prior = TimeZone.getDefault()
        try {
            TimeZone.setDefault(TimeZone.getTimeZone("Asia/Tehran"))
            for ((date, hours) in listOf("2024-03-10" to 23L, "2024-11-03" to 25L)) {
                val day = LocalDate.parse(date)
                val start = day.start(zone)
                val end = day.plusDays(1).start(zone)
                val now = day.plusDays(3).start(zone) + 1
                val frame = StatsProjection(zone, "v", start, listOf(
                    ListeningEntry("x", "a", start, end, false, start + 5000),
                    ListeningEntry("y", "b", end - 5000, end, false, end)
                ), library, emptySet())
                val today = frame.reduce(Window(start, end), now)
                assertEquals(hours * 3600000L + 5000, today.totalDurationMs)
                assertEquals(today.totalDurationMs, today.dailyDistribution.sumOf { it.totalDurationMs })
                assertEquals(1L, today.totalPlayCount)
                val rest = frame.reduce(Window(end, now), now)
                assertEquals(1L, rest.totalPlayCount)
                assertEquals(0L, rest.totalDurationMs)
                val all = frame.reduce(Window(null, now), now)
                assertEquals(listOf(1L, 1L, 0L, 0L), all.daily.map { it.playCount })
                assertEquals(0, all.currentStreakDays)
                assertEquals(1, all.longestStreakDays)
                assertEquals(all.totalDurationMs / 4, all.averageDailyDurationMs)
            }
        } finally { TimeZone.setDefault(prior) }
    }

    @Test fun sessionGapIsStrictAndCategoryFanOutIsIndependentOfUnion() {
        val entries = listOf(
            ListeningEntry("1", "a", 0, 4000, true),
            ListeningEntry("2", "b", 1000, 5000, true),
            ListeningEntry("3", "a", 1805000, 1808000, false),
            ListeningEntry("4", "b", 3608001, 3613001, false, 3613001)
        )
        val stats = StatsProjection(zone, "r", 0, entries, library, setOf("a")).reduce(Window(null, 4000000), 4000000)
        assertEquals(13000L, stats.totalDurationMs)
        assertEquals(3L, stats.totalPlayCount)
        assertEquals(2L, stats.totalSessions)
        assertEquals(8000L, stats.longestSessionDurationMs)
        assertEquals(6500L, stats.averageSessionDurationMs)
        assertEquals(setOf("A", "B"), stats.topArtists.map { it.artist }.toSet())
        assertTrue(stats.topArtists.all { it.playCount == 3L && it.totalDurationMs == 16000L })
        assertEquals(setOf("Group", "C"), stats.topAlbumArtists.map { it.artist }.toSet())
        assertEquals(2, stats.topAlbums.distinctBy { it.key }.size)
        assertEquals(0.25f, stats.topGenres.single { it.genre == "Rock" }.percentage)
        assertEquals(0.50f, stats.topGenres.single { it.genre == "Unknown Genre" }.percentage)
        assertEquals(2L, ReRhythmMath.fromSummary(1970, true, stats)!!.sessionCount)
    }

    @Test fun stablePagesAndBothOrders() {
        val labels = (1..102).associate { it.toString() to tags }
        val entries = labels.keys.map { ListeningEntry(it, it, 0, if (it == "7") 4000 else 1, it != "7") }
        for (order in StatsOrder.entries) {
            val songs = StatsProjection(zone, "v", 0, entries.shuffled(), labels, emptySet())
                .reduce(Window(null, 5000), 5000, order).topSongs
            val expected = (labels.keys - "7").sorted()
            assertEquals(if (order == StatsOrder.DURATION) listOf("7") + expected else expected + "7",
                (0..3).flatMap { songs.page(it) }.map { it.key })
            assertEquals(2, songs.page(2).size)
        }
    }

    @Test fun independentMillisecondOracleAcrossRandomLegacyOverlaps() {
        val random = Random(7)
        repeat(100) {
            val entries = List(50) { i ->
                val at = random.nextLong(900)
                ListeningEntry("$i", if (i % 2 == 0) "a" else "b", at, at + random.nextLong(1, 100), true)
            }.sortedBy { it.start }
            val summary = StatsProjection(zone, "v", 0, entries, library, emptySet()).reduce(Window(100, 800), 900)
            val covered = (100L until 800L).count { ms -> entries.any { ms >= it.start && ms < it.end } }
            assertEquals(covered.toLong(), summary.totalDurationMs)
            assertEquals(entries.count { it.start < 800 && it.end > 100 }.toLong(), summary.totalPlayCount)
        }
    }

    @Test fun zeroTimeAndSubMinuteSkipsAreNotDisplayedAsOneMinute() {
        assertEquals("0 min", formatDurationAsMinutes(0, true))
        assertEquals("3 s", formatDurationAsMinutes(3000, false))
        assertEquals("60 min", formatDurationAsMinutes(3600000, false))
    }

    @Test fun independentlyCountLiveInstantsAlongsideTheLegacyUnion() {
        val midnight = LocalDate.of(2024, 11, 3).start(zone)
        val entries = listOf(
            ListeningEntry("old", "a", midnight - 4000, midnight + 2000, true),
            ListeningEntry("other", "b", midnight - 3000, midnight + 3000, true),
            ListeningEntry("skip", "a", midnight + 3000, midnight + 6000, false),
            ListeningEntry("play", "b", midnight + 6000, midnight + 11000, false, midnight + 11000)
        )
        val now = midnight + 12000
        for (start in listOf(midnight - 5000, midnight, midnight + 5000)) {
            for (end in listOf(midnight + 11000, now)) {
                val window = Window(start, end)
                val legacy = entries.filter { it.legacy }
                val live = entries.filterNot { it.legacy }
                val ms = (start until end).sumOf { t ->
                    (if (legacy.any { t >= it.start && t < it.end }) 1L else 0L) +
                        live.count { t >= it.start && t < it.end }
                }
                val count = legacy.count { it.start < end && it.end > start } +
                    live.count { it.qualification != null && it.qualification in start until end }
                val summary = StatsProjection(zone, "cold", start, entries, library, emptySet()).reduce(window, now)
                assertEquals(ms, summary.totalDurationMs)
                assertEquals(count.toLong(), summary.totalPlayCount)
                assertEquals(ms, summary.daily.sumOf { it.totalDurationMs })
                assertEquals(ms, summary.longestSessionDurationMs)
            }
        }
    }

    @Test fun millionIntervalsHaveExactLongTotals() {
        val rows = object : AbstractList<ListeningEntry>() {
            override val size = 1_000_000
            override fun get(index: Int): ListeningEntry {
                val at = index * 6000L
                return ListeningEntry(index.toString(), "a", at, at + 5000, false, at + 5000)
            }
        }
        val now = 6_000_000_000L
        val stats = StatsProjection(ZoneId.of("UTC"), "v", 0, rows, library, emptySet()).reduce(Window(null, now), now)
        assertEquals(5_000_000_000L, stats.totalDurationMs)
        assertEquals(1_000_000L, stats.totalPlayCount)
        assertEquals(stats.totalDurationMs, stats.daily.sumOf { it.totalDurationMs })
        assertEquals(stats.totalPlayCount, stats.daily.sumOf { it.playCount })
        // 14,400 six-second slots fit exactly in a UTC day.
        assertEquals(70, stats.daily.size)
        stats.daily.forEachIndexed { index, bucket ->
            val count = if (index < 69) 14400L else 6400L
            assertEquals(LocalDate.ofEpochDay(index.toLong()).toString(), bucket.label)
            assertEquals(count, bucket.playCount)
            assertEquals(count * 5000, bucket.totalDurationMs)
        }
    }

    @Test fun calendarValidationLeapYearAndCoverage() {
        val today = LocalDate.of(2025, 1, 1)
        for (invalid in listOf("", "0000", "2026", "2023-02-29..2024-02-29",
            "2024-03-01..2024-02-29", "2024-03-01..2025-01-02", "2024-01-01")) {
            assertEquals(null, calendarDates(invalid, today))
        }
        val leap = LocalDate.of(2024, 2, 29)
        assertEquals(leap to leap, calendarDates("2024-02-29..2024-02-29", today))
        val (first, last) = checkNotNull(calendarDates("2024", today))
        val now = today.start(zone)
        val summary = StatsProjection(zone, "empty", leap.start(zone) + 1, emptyList(), emptyMap(), emptySet())
            .reduce(Window(first.start(zone), last.plusDays(1).start(zone)), now)
        assertTrue(summary.topSongs.isEmpty())
        assertEquals(366, summary.daily.size)
        assertEquals(307L, summary.coveredDays)
        summary.daily.forEachIndexed { i, bucket ->
            assertEquals(first.plusDays(i.toLong()).toString(), bucket.label)
            assertEquals(0L, bucket.totalDurationMs)
            assertEquals(0L, bucket.playCount)
            assertEquals(when {
                i < 59 -> Coverage.MISSING
                i == 59 -> Coverage.PARTIAL
                else -> Coverage.COMPLETE
            }, bucket.coverage)
        }
    }

    @Test fun pagingReachesEveryKeyOnceAcrossCategoriesAndRevisions() = runBlocking {
        val keys = (100..251).map { "$it" }
        val rows = keys.map { ListeningEntry(it, it, 0, if (it == "251") 4000 else 1, it != "251") }
        for (rename in listOf(false, true)) {
            val labels = keys.associateWith {
                val name = if (rename && it == "150") "First" else "Track $it"
                Credits(name, name, name, it, name, name, 0, null)
            }
            for (order in StatsOrder.entries) {
                val stats = StatsProjection(zone, "v", 0, rows.reversed(), labels, emptySet())
                    .reduce(Window(null, 5000), 5000, order)
                val tied = (keys - "251").map { labels.getValue(it).title }.sorted()
                val expected = if (order == StatsOrder.PLAYS) tied + "Track 251" else listOf("Track 251") + tied
                for (category in CategoryDimension.entries) {
                    val source = StatsPages(category.rows(stats))
                    val loaded = mutableListOf<RankedCredit>()
                    var next: Int? = 0
                    while (next != null) {
                        val result = source.load(PagingSource.LoadParams.Append(next, 50, true))
                            as PagingSource.LoadResult.Page
                        assertEquals(loaded.size, result.itemsBefore)
                        assertEquals(minOf(50, keys.size - loaded.size), result.data.size)
                        loaded.addAll(result.data)
                        next = result.nextKey
                    }
                    assertEquals(expected, loaded.map { it.label })
                    assertEquals(keys.size, loaded.distinctBy { it.key }.size)
                    for (rank in listOf(6, 51, keys.size)) {
                        assertEquals(1, loaded.count { it.label == expected[rank - 1] })
                    }
                }
            }
        }
    }
}
