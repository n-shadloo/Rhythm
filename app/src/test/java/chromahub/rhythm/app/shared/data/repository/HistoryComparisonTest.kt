package chromahub.rhythm.app.shared.data.repository

import chromahub.rhythm.app.core.domain.backup.BackupInspection
import chromahub.rhythm.app.features.local.data.database.HistoryDecision
import chromahub.rhythm.app.features.local.data.database.entity.Recording
import chromahub.rhythm.app.features.local.data.database.entity.SongEntity
import chromahub.rhythm.app.shared.data.repository.PlaybackStatsRepository.PlaybackEvent
import com.google.gson.Gson
import java.time.Instant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class HistoryComparisonTest {
    private val gson = Gson()
    private val noon = Instant.parse("2021-01-02T12:00:00Z").toEpochMilli()
    private fun event(n: Int, key: String = "gone") =
        PlaybackEvent(key, noon + n * 10_000L, 4_000, songTitle = "شب", artistName = "A", genre = "Old")

    private fun input(json: List<PlaybackEvent>, room: List<PlaybackEvent>) = HistoryInput("library").apply {
        json.forEach { add("json", gson.toJson(it)) }
        val mapped = PlaybackStatsRoomBridge.mapEventsToEntities(room)
        mapped.spans.forEachIndexed { index, span ->
            add("span", gson.toJson(span.copy(id = index + 1L)), (index + 1).toString())
        }
        mapped.engagements.forEach { add("engagement", gson.toJson(it), it.songId) }
    }

    private fun HistoryInput.freeze(lineage: String? = "here") =
        result(lineage, noon + 365L * 86400000, "UTC", "fixture")

    @Test fun exactCrosswalkRequiresLineageMetadataAndOneUnusedCounterpart() {
        val events = List(100) { event(it) }
        val spans = events.take(95) + List(35) { event(it + 95).copy(genre = "Other") }
        val source = input(events, spans)
        val report = source.freeze()
        assertEquals(135, report.occurrences.size)
        assertEquals(95, report.mirrors)
        assertEquals(35, report.roomOnly)
        assertEquals(135, report.unresolved)
        assertEquals(HistoryTotal(100, 400000), report.summary())
        assertTrue(report.repairs.isEmpty())
        assertEquals(230, source.freeze(null).occurrences.size)
        val same = input(List(3) { event(0) }, List(2) { event(0) }).freeze()
        assertEquals(2, same.mirrors)
        assertEquals(3, same.occurrences.map { it.token }.distinct().size)
        assertEquals(1L, same.summary().plays)
        assertTrue(same.repairs.isEmpty())
    }

    @Test fun legacyTotalsKeepUndatedGapsAndExactLongsWithoutThresholdOrDateTruncation() {
        val events = List(700) { event(it) }
        val input = input(events, emptyList())
        input.add("preferences", """{"value":{"gone":1000,"missing":9007199254740993}}""", "song_play_counts")
        input.add("engagement", """{"songId":"gone","playCount":1000,"totalPlayDurationMs":9007199254740993}""", "gone")
        val report = input.freeze()
        val songs = report.balances.filter { it.store == "preferences" }.associateBy { it.subject }
        assertEquals(1000L, songs.getValue("gone").plays)
        assertEquals(300L, songs.getValue("gone").undatedPlays)
        assertEquals(9007199254740993L, songs.getValue("missing").undatedPlays)
        assertEquals(9007199254740993L, report.balances.first().durationMs)
        assertEquals(700, report.intervals.size)
        assertEquals(HistoryTotal(700, 2800000), report.summary())
        assertTrue(report.repairs.isEmpty())
    }

    @Test fun touchingRepeatsKeepIndependentIdsAndClipBeforeGroupingByOriginalKey() {
        val midnight = noon + 43200000
        val a = event(0).copy(timestamp = midnight + 2000)
        val b = a.copy(timestamp = midnight + 6000)
        val c = a.copy(songId = "other", timestamp = midnight + 3000)
        val result = input(listOf(a, b, c), listOf(a)).freeze()
        assertEquals(3, result.occurrences.size)
        assertEquals(2, result.occurrences.map { it.segment }.distinct().size)
        assertEquals(HistoryTotal(2, 8000), result.summary())
        assertEquals(HistoryTotal(2, 2000), result.summary(midnight - 2000, midnight))
        assertEquals(listOf(HistoryTotal(2, 2000), HistoryTotal(2, 6000)), result.daily().values.toList())
        assertEquals(result.daily(), compareHistory(result.batch, result.rows).daily())
        assertTrue(input(emptyList(), listOf(a, b)).freeze().let {
            it.roomOnly == 2 && it.summary().plays == 0L && it.repairs.isEmpty()
        })
    }

    @Test fun historicalAliasesNeverRegroupSegmentsOrAssignReusedNumericIds() {
        val plays = List(40) { event(it, "local_a").copy(timestamp = noon + it * 200000L, durationMs = 180000) }
        val source = input(plays + event(0, "42"), emptyList())
        for (id in listOf("local_a", "42")) {
            source.add("binding", """{"installation":"here","validFrom":0,"version":7,"metadataRevision":2}""", id)
        }
        val report = source.freeze()
        assertEquals(40, report.occurrences.count { it.binding == 7L && it.metadataRevision == 2L })
        assertNull(report.occurrences.last().recordingId)
        assertEquals(41, report.segments.size)
        assertEquals(7200000L, report.summary().ms)
        assertEquals(plays.map { it.timestamp }, report.occurrences.take(40).map { it.timestamp })
    }

    @Test fun revisionsRetainExactCreditsAfterDeletionAndDonorReassignment() {
        val plays = List(40) { event(it, if (it < 20) "local_a" else "local_b")
            .copy(timestamp = noon + it * 200000L, durationMs = 180000, genre = "Unknown") }
        val source = input(plays, plays)
        for (id in listOf("local_a", "local_b")) {
            source.add("binding", """{"installation":"here","validFrom":0,"version":7,"metadataRevision":2}""", id)
        }
        val result = source.freeze()
        val old = SongEntity("local_a", "Title", "A", "Album", "id", 180000, "content://fixture", null,
            1, 2000, "Unknown", 1, 2, "Group", null, null, null, null)
        val original = Recording(old, 1, 1, "fixture", "active", 2, 2)
        val corrected = original.copy(song = old.copy(title = "New", artist = "A & B", album = "New Album",
            albumArtist = "New Group", year = 2020, artworkUri = "content://art", genre = "Hip-Hop"),
            status = "deleted", metadataRevision = 3)
        val before = mapOf("local_a" to original, "local_b" to original.copy(song = old.copy(id = "local_b")))
        val after = before.mapValues { corrected }
        fun credits(catalog: Map<String, Recording>, genre: String): HistoryTotal {
            val segments = result.attributed(catalog).filterValues { it?.song?.genre == genre }.keys
            return HistoryTotal(segments.size.toLong(), segments.sumOf { it.end - it.start })
        }
        assertEquals(HistoryTotal(40, 7200000), credits(before, "Unknown"))
        assertEquals(HistoryTotal(0, 0), credits(after, "Unknown"))
        assertEquals(HistoryTotal(40, 7200000), credits(after, "Hip-Hop"))
        assertTrue(result.attributed(after).values.all { it == corrected })
        assertEquals(HistoryTotal(40, 7200000), credits(before, "Unknown"))
        assertEquals(40, result.occurrences.distinctBy { it.token }.size)
        assertEquals(plays.map { it.timestamp }, result.intervals.map { it.endMs })
        assertEquals(result.baseline, result.daily().values.single())
        assertEquals(20L, result.daily("local_b").values.single().plays)
        assertTrue(result.rows.filter { it.store == "json" }.all { it.raw.contains("Unknown") })
    }

    @Test fun unknownTimesAndLegacyArchiveLineageRemainExplicit() {
        val raw = """{"backup_version":5,"preferences":{"songs_played":1000},
            "playback_history":[{"songId":"a","timestamp":null,"durationMs":4000,"other":2}],
            "listening_spans_data":[{"songId":"a","id":99,"startedAtMs":10,"endedAtMs":4010,"durationMs":4000}]}"""
        val report = BackupInspection.inspect(raw.byteInputStream()).history()
        assertNull(report.batch.lineage)
        assertNull(report.occurrences.first().timestamp)
        assertNull(report.intervals.first().startMs)
        assertEquals(2, report.occurrences.size)
        assertEquals(0L, report.summary().plays)
        assertTrue(report.rows.single { it.store == "json" }.raw.contains("other"))
        assertEquals("99", report.rows.single { it.store == "span" }.sourceKey)
        assertTrue(report.repairs.isEmpty())
    }

    @Test fun proofsAreScopedToOneKeyAndExactImmutableEvidence() {
        val original = listOf(event(0), event(0, "b"))
        val report = input(original + event(1) + event(1, "b"), original).freeze()
        val first = report.repairs.first()
        val yes = HistoryDecision(first.batch, first.proof, 1, "approve", noon)
        val reviewed = compareHistory(report.batch, report.rows, listOf(yes))
        assertEquals(listOf(2L, 1L), reviewed.repairs.map { it.reviewed.plays })
        assertEquals(report.summary(), reviewed.summary())
        assertThrows(IllegalArgumentException::class.java) {
            compareHistory(report.batch, report.rows.drop(1), listOf(yes))
        }
        assertThrows(IllegalArgumentException::class.java) {
            compareHistory(report.batch, report.rows, listOf(yes.copy(proof = "other")))
        }
    }
}
