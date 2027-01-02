/*
 * SPDX-FileCopyrightText: 2025-2027 Anjishnu Nandi <https://github.com/cromaguy>
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package chromahub.rhythm.app.shared.data.repository

import chromahub.rhythm.app.shared.data.repository.PlaybackStatsRepository.PlaybackEvent
import com.google.gson.Gson
import java.time.LocalDate
import java.time.ZoneId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PlaybackStatsRepositoryTest {
    private val zone = ZoneId.of("Asia/Tehran")
    private val midnight = LocalDate.of(2020, 4, 3).start(zone)
    private val now = midnight + 43_200_000
    private val day = 86_400_000L

    private fun event(id: String, end: Long = now - 1000, duration: Long = 4000) =
        PlaybackEvent(id, end, duration, songTitle = "Title", artistName = "Artist", genre = "Rock")

    private fun report(events: List<PlaybackEvent>) = HistoryInput("cutover").apply {
        val gson = Gson()
        events.forEach { add("json", gson.toJson(it)) }
    }.result("lineage", now, zone.id, "fixture")

    private fun frame(events: List<PlaybackEvent>): StatsProjection {
        val frozen = FrozenStats.verify(report(events))
        return StatsProjection(zone, frozen.digest, frozen.entries.firstOrNull()?.start ?: now,
            frozen.entries, frozen.tags, emptySet())
    }

    @Test fun legacyRanksReachSixthAndStreakUsesReportClock() {
        val week = StatsTimeRange.WEEK
        val summary = frame((6 downTo 1).map { event("$it") })
            .reduce(Window(week.resolveBounds(now, zone).first, now, week), now)
        assertEquals(listOf("1", "2", "3", "4", "5", "6"), summary.topSongs.map { it.songId })
        assertEquals(1, summary.currentStreakDays)
        assertEquals(7, summary.daily.size)
        assertEquals(1L, summary.coveredDays)
        assertTrue(summary.incomplete)
    }

    @Test fun recapAndSummaryAgreeOnLegacyOverlap() {
        val stats = frame(listOf(event("a"), event("b"))).reduce(Window(null, now), now)
        assertEquals(4000L, stats.totalDurationMs)
        assertEquals(4000L, ReRhythmMath.fromSummary(2020, true, stats)!!.totalListenedMs)
        assertEquals(8000L, stats.topSongs.sumOf { it.totalDurationMs })
    }

    @Test fun dayCountsMatchPinnedIntersectionsEvenWhenGloballyOverlapped() {
        val events = listOf(event("a", midnight + 2000), event("b", midnight + 1000))
        val stats = frame(events).reduce(Window(null, now), now)
        val expected = report(events).daily().values
        assertEquals(expected.map { it.plays }, stats.daily.map { it.playCount })
        assertEquals(expected.map { it.ms }, stats.daily.map { it.totalDurationMs })
        assertEquals(2L, stats.totalPlayCount)
    }

    @Test fun damagedMembershipCannotReplaceTheFrozenBaseline() {
        val source = report(listOf(event("old")))
        assertTrue(runCatching { FrozenStats.verify(source.copy(segments = emptyList())) }.isFailure)
        assertEquals(1, FrozenStats.verify(source).entries.size)
    }

    @Test fun undatedCountersStayLongAndDoNotBecomeEvents() {
        val source = HistoryInput("cutover").apply {
            add("preferences", """{"value":{"a":5000000000}}""", "song_play_counts")
            add("preferences", """{"value":6000000000}""", "listening_time")
        }.result(null, now, zone.id, "old")
        val old = FrozenStats.verify(source)
        assertTrue(old.entries.isEmpty())
        assertTrue(old.incomplete)
        assertEquals(5000000000L, old.balances.single { it.subject == "a" }.undatedPlays)
        assertEquals(6000000000L, old.balances.single { it.subject == "all" }.undatedMs)
    }

    @Test fun oldSongsRemainRankedOutsideRecentsAndCanBeForgotten() {
        val old = (91..94).map { event("then", now - it * day) }
        val frame = frame(old + event("today") + event("yesterday", now - day))
        val lists = frame.dynamic(now)
        assertEquals(listOf("today", "yesterday"), lists.recent)
        assertEquals(listOf("then"), lists.forgotten)
        assertEquals(listOf("then", "today", "yesterday"), lists.mostPlayed)
        assertEquals(4L, lists.counts["then"])
        assertEquals(24000L, lists.duration)
        assertEquals(6L, lists.genres["Rock"])
        assertEquals(2, frame.reduce(Window(null, now), now).currentStreakDays)
    }

    @Test fun repeatsAreDistinctButDuplicateAndTouchingLegacyRowsCoalesce() {
        val a = event("a")
        val frame = frame(listOf(a, a, event("a", a.timestamp - 4000), event("a", a.timestamp - 8001)))
        assertEquals(2L, frame.dynamic(now).counts["a"])
        assertEquals(12000L, frame.dynamic(now).duration)
        assertEquals(listOf("a"), frame.dynamic(now).recent)
    }

    @Test fun unprovenIdentityCannotBorrowTheCurrentLocalLabel() {
        val summary = frame(listOf(event("local_9"))).reduce(Window(null, now), now)
        val song = summary.topSongs.single()
        assertEquals("legacy/local_9", song.songId)
        assertFalse(song.available)
        assertEquals("Title", song.title)
    }

    @Test fun shortSkipAddsTimeWithoutEnteringPlayBasedLists() {
        val source = frame(listOf(event("a")))
        val skip = StatsProjection(zone, "live", midnight, listOf(
            ListeningEntry("new", "a", midnight, midnight + 3000, false)
        ), source.tags, emptySet()).dynamic(now)
        assertEquals(3000L, skip.duration)
        assertEquals(0L, skip.counts["a"])
        assertTrue(skip.recent.isEmpty() && skip.repeat.isEmpty() && skip.mostPlayed.isEmpty())
    }

    @Test fun halfHourClockChangePreservesAllElapsedTime() {
        val island = ZoneId.of("Australia/Lord_Howe")
        val date = LocalDate.of(2024, 4, 7)
        val start = date.start(island)
        val end = date.plusDays(1).start(island)
        val stats = legacyProjection(listOf(event("a", end, end - start)), emptyList(), island, end)
            .reduce(Window(start, end), end)
        assertEquals(end - start, stats.dailyDistribution.sumOf { it.totalDurationMs })
        assertEquals(5400000L, stats.dailyDistribution[1].totalDurationMs)
    }

    @Test fun adjacentRepeatOnePlaysRetainEveryQualifiedOccurrence() {
        val plays = (0L..3L).map { i ->
            val start = midnight + i * 180000
            ListeningEntry("play-$i", "a", start, start + 180000, false, start + 5000)
        }
        val summary = StatsProjection(zone, "live", midnight, plays, frame(listOf(event("a"))).tags, emptySet())
            .reduce(Window(null, now), now)
        assertEquals(4L, summary.totalPlayCount)
        assertEquals(720000L, summary.totalDurationMs)
        assertEquals(4L, summary.topSongs.single().playCount)
    }

    @Test fun crossfadeCountsEachLoopButOnlyTheAudibleWallTime() {
        val plays = (0L..2L).map { i ->
            val start = midnight + i * 175000
            ListeningEntry("play-$i", "a", start, start + (if (i == 2L) 180000 else 175000), false, start + 5000)
        }
        val summary = StatsProjection(zone, "live", midnight, plays, frame(listOf(event("a"))).tags, emptySet())
            .reduce(Window(null, now), now)
        assertEquals(3L, summary.totalPlayCount)
        assertEquals(530000L, summary.totalDurationMs)
    }

    @Test fun duplicateLegacyRecordsOfOnePlayCoalesce() {
        val summary = frame(listOf(event("a", now - 10000, 180000), event("a", now - 9800, 179500)))
            .reduce(Window(null, now), now)
        assertEquals(1L, summary.totalPlayCount)
        assertEquals(1L, summary.topSongs.single().playCount)
    }
}
