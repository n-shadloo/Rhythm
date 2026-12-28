package chromahub.rhythm.app.infrastructure.service.player

import chromahub.rhythm.app.features.local.data.database.Listen
import chromahub.rhythm.app.features.local.data.database.ListenDelta
import java.time.Instant
import java.time.ZoneId
import java.util.TimeZone
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ListeningMeterTest {
    private val a = ListeningItem("first", "local", "same", 1)
    private val b = a.copy(slot = "second")
    private val zone = ZoneId.of("America/New_York")
    private val meter = ListeningMeter("here", zone)
    private val listens = linkedMapOf<String, Listen>()
    private val deltas = mutableListOf<ListenDelta>()
    private val start = Instant.parse("2026-03-08T04:59:57Z").toEpochMilli()

    private fun event(ms: Long, item: ListeningItem? = a, playing: Boolean = true,
        repeat: Boolean = false, generation: Long = 1, wall: Long = start + ms) {
        for (change in meter.sample(generation, item, playing, ms, wall, repeat)) {
            listens[change.listen.token] = change.listen
            deltas += change.deltas
        }
    }

    // Independent oracle: enumerate each heard millisecond in the scripted half-open ranges.
    private fun compare(vararg ranges: List<LongRange>) {
        assertEquals(ranges.size, listens.size)
        for ((i, listen) in listens.values.withIndex()) {
            val heard = ranges[i].flatten()
            val facts = deltas.filter { it.token == listen.token }
            assertEquals(heard.size.toLong(), listen.durationMs)
            assertEquals(heard.getOrNull(4999)?.plus(1), listen.qualifiedMs)
            assertEquals(heard.getOrNull(4999)?.plus(1)?.let { day(it) }, listen.qualifiedDay)
            assertEquals(heard.groupingBy { day(it) }.eachCount(),
                facts.filter { it.durationMs != 0L }.groupBy { it.day }.mapValues { it.value.sumOf { d -> d.durationMs }.toInt() })
            assertEquals((1L..listen.sequence).toList(), facts.map { it.sequence })
        }
    }

    private fun day(ms: Long) = Instant.ofEpochMilli(ms).atZone(zone).toLocalDate().toString()
    private fun range(from: Long, until: Long) = start + from until start + until

    @Test fun reportStartAndStopRemainSeparateFromFiveSecondQualification() {
        event(0)
        assertTrue(listens.values.single().shouldReport())
        event(2999, repeat = true)
        assertFalse(listens.values.first().shouldReport())
        event(5999, repeat = true)
        assertTrue(listens.values.elementAt(1).shouldReport())
        assertNull(listens.values.elementAt(1).qualifiedMs)
        event(10999)
        assertFalse(listens.values.last().shouldReport())
        event(11000, null, false)
        assertTrue(listens.values.last().shouldReport())
    }

    @Test fun thresholdsAndShortSkip() {
        event(0)
        event(4999, repeat = true)
        event(9999, repeat = true)
        event(15000, repeat = true)
        event(18000, null, false)
        compare(listOf(range(0, 4999)), listOf(range(4999, 9999)), listOf(range(9999, 15000)), listOf(range(15000, 18000)))
    }

    @Test fun sameSlotRepeatsAndAdjacentDuplicatesDoNotFuse() {
        event(0)
        event(4000, repeat = true)
        event(8000, b)
        event(48000, b, repeat = true)
        event(88000, null, false)
        compare(listOf(range(0, 4000)), listOf(range(4000, 8000)), listOf(range(8000, 48000)), listOf(range(48000, 88000)))
    }

    @Test fun pauseSeekBufferSpeedRebindAndFocusOnlyAdvanceWhilePlaying() {
        event(0)
        event(1000) // seek ahead 150 seconds
        event(2000, a.copy(title = "edit"))
        event(3000, playing = false)
        assertNull(meter.untilCheckpoint)
        event(63000)
        assertEquals(2000L, meter.untilCheckpoint)
        event(64000, a.copy(binding = 2), playing = false)
        event(64500, a.copy(binding = 2))
        event(65500, a.copy(binding = 2), playing = false)
        event(67500)
        event(70500, null, false)
        compare(listOf(range(0, 3000), range(63000, 64000), range(64500, 65500), range(67500, 70500)))
        assertEquals(1000L, deltas.filter { it.binding == 2L }.sumOf { it.durationMs })
    }

    @Test fun handoffRejectsRetiredDeckAndCountsOneClock() {
        event(0)
        event(3000, b, generation = 2, repeat = true)
        event(7000, playing = false)
        event(8000, b, generation = 2)
        event(8001, a, generation = 2)
        event(9000, null, false, generation = 2)
        compare(listOf(range(0, 3000)), listOf(range(3000, 8001)), listOf(range(8001, 9000)))
    }

    @Test fun midnightTravelAndQualificationAtTheDayBoundary() {
        val device = TimeZone.getDefault()
        try {
            event(0)
            TimeZone.setDefault(TimeZone.getTimeZone("Asia/Tokyo"))
            event(5000, null, false)
            compare(listOf(range(0, 5000)))
            assertEquals(listOf(3000L, 2000L), deltas.drop(1).map { it.durationMs })
            assertEquals("2026-03-08", listens.values.single().qualifiedDay)
            val exact = ListeningMeter("here", zone)
            exact.sample(1, a, true, 0, start - 2000)
            assertEquals("2026-03-08", exact.sample(1, null, false, 5000, start + 3000).single().listen.qualifiedDay)
        } finally {
            TimeZone.setDefault(device)
        }
    }

    @Test fun bothDstBoundariesAndLongListening() {
        for ((iso, hours) in listOf("2026-03-08T05:00:00Z" to 23, "2026-11-01T04:00:00Z" to 25)) {
            val midnight = Instant.parse(iso).toEpochMilli()
            val length = hours * 3600000L
            val clock = ListeningMeter("here", zone)
            clock.sample(1, a, true, 0, midnight - 1)
            val end = clock.sample(1, null, false, length + 2, midnight + length + 1).single()
            assertEquals(listOf(1L, length, 1L), end.deltas.map { it.durationMs })
            assertEquals(midnight + 4999, end.listen.qualifiedMs)
        }
    }

    @Test fun jumpsKeepMonotonicDurationAndNewWallAnchor() {
        event(0)
        event(2500, wall = start - 50000)
        event(5000, wall = start + 80000)
        event(7000, null, false, wall = start + 82000)
        compare(listOf(range(0, 2500), range(-50000, -47500), range(80000, 82000)))
        assertEquals(listOf(0L, -52500L, 127500L, 0L), deltas.map { it.clockShiftMs })
    }

    @Test fun onlyProvenContinuationUsesDurableTimeAfterReboot() {
        event(0)
        event(3000)
        val saved = listens.values.single().copy(playing = false, incomplete = true)
        val reopened = ListeningMeter("here", zone)
        reopened.restore(b, saved)
        assertNull(reopened.token)
        reopened.restore(a, saved.copy(installation = "other"))
        assertNull(reopened.token)
        reopened.restore(a, saved)
        reopened.sample(1, a, true, 1, start + 600000)
        val end = reopened.sample(1, null, false, 2001, start + 602000).single().listen
        assertEquals(saved.token, end.token)
        assertTrue(end.ended && end.incomplete)
        assertFalse(end.playing)
        assertEquals(5000L, end.durationMs)
        assertEquals(start + 602000, end.qualifiedMs)
    }
}
