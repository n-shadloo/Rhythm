package chromahub.rhythm.app.features.discovery

import android.net.TestUri
import chromahub.rhythm.app.core.domain.scan.balanceConflict
import chromahub.rhythm.app.features.local.data.database.HistoryBalance
import chromahub.rhythm.app.features.local.data.database.entity.AssetBinding
import chromahub.rhythm.app.features.local.data.database.entity.AssetEvidence
import chromahub.rhythm.app.features.local.domain.library.DuplicateFinder
import chromahub.rhythm.app.features.local.domain.library.DuplicateFinder.Copy
import chromahub.rhythm.app.network.TagIds
import chromahub.rhythm.app.shared.data.model.Song
import chromahub.rhythm.app.util.AudioQualityDetector
import chromahub.rhythm.app.util.DecodedAudio
import chromahub.rhythm.app.util.PcmAnalysis
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.random.Random
import org.junit.Assert.*
import org.junit.Test

class DuplicateEvidenceTest {
    private fun audio(bits: Int, delay: Int = 0, padding: Int = 0, stray: Boolean = false): DecodedAudio {
        val random = Random(718)
        val pcm = ByteBuffer.allocate(2 * (delay + 12 * 8000 + padding)).order(ByteOrder.LITTLE_ENDIAN)
        repeat(delay) { pcm.putShort(1234) }
        repeat(12 * 8000) {
            val sample = random.nextInt(-20000, 20001) shr (16 - bits) shl (16 - bits)
            pcm.putShort((if (stray && it == 1) sample or 1 else sample).toShort())
        }
        repeat(padding) { pcm.putShort(5678) }
        pcm.flip()
        val meter = PcmAnalysis(8000, 1, delay, padding)
        while (pcm.hasRemaining()) {
            val size = minOf(330, pcm.remaining())
            meter.consume(pcm.slice().apply { limit(size) })
            pcm.position(pcm.position() + size)
        }
        return meter.finish("audio/flac", 120000, true, "print$bits")
    }

    private fun copy(id: String, data: DecodedAudio?): Copy {
        val path = "/music/$id"
        val song = Song(id, id, "Artist", "Album", duration = 12000, dateAdded = 123,
            uri = TestUri("file", path), path = path)
        val asset = AssetEvidence("source", "file", "primary", "epoch", id, "file://$path", path,
            1, 1, 100, 1, 1, "dev:$id", id.repeat(64))
        return Copy(song, 1, AssetBinding(id, 1, asset, 1, null, true), TagIds("performance", "release", "track"), data, confirmedEdition = true)
    }

    @Test fun similarEncodesOfferOnlyAListeningSuggestion() {
        val full = audio(16).copy(clipped = false, narrow = false, fingerprint = "low")
        val low = copy("a", full.copy(codec = "audio/mpeg", bitsPerSecond = 128000))
        val high = copy("b", full.copy(codec = "audio/mpeg", bitsPerSecond = 320000, pcm = "different",
            reduced8 = "other", fingerprint = "high", frames = full.frames + 100))
        fun group(other: Copy) = DuplicateFinder.index(listOf(low,
            other.copy(song = other.song.copy(title = low.song.title)))).single()
        assertEquals(high.id, group(high).listenFirst)
        assertNull(group(high).recommendedKeepId)
        assertFalse(group(high).comparison.equivalent)
        assertEquals(high.id, group(high.copy(audio = high.audio!!.copy(codec = "audio/flac"))).listenFirst)
        assertNull(group(high.copy(audio = high.audio.copy(bitsPerSecond = 129000))).listenFirst)
        assertNull(group(high.copy(audio = high.audio.copy(clipped = true))).listenFirst)
        assertNull(group(high.copy(song = high.song.copy(album = "Live"))).listenFirst)
        assertNull(group(high.copy(audio = high.audio.copy(regions =
            full.regions.map { it.copy(left = 0, right = 0) }))).listenFirst)
    }

    @Test fun fullProgramDerivativesWithPaddingHaveOneDirectWinnerRegardlessOfNominalRate() {
        val source = copy("z", audio(16, 290, 513))
        val a = copy("a", audio(8))
        val b = copy("b", audio(12))
        val full = checkNotNull(source.audio)
        assertEquals(audio(16), full)
        assertEquals(80000L, full.bitsPerSecond)
        for (list in listOf(listOf(a, source), listOf(b, source), listOf(source, b, a), listOf(a, b, source))) {
            val result = DuplicateFinder.index(list).single()
            assertEquals(source.id, result.recommendedKeepId)
            assertEquals(list.size, result.copies.size)
        }
        val stale = source.copy(revision = 2, audio = null)
        assertTrue(DuplicateFinder.index(listOf(a, stale, source)).none { it.recommendedKeepId != null })
    }

    @Test fun aliasesRemastersExcerptsTiesAndSuspectUpgradesNeverWin() {
        val full = audio(16)
        val a = copy("a", audio(12))
        val b = copy("b", full)
        fun compare(other: Copy) = AudioQualityDetector.compare(listOf(a, other))
        val variants = listOf(
            b.copy(audio = null), b.copy(confirmedEdition = false), b.copy(tags = TagIds("performance")),
            b.copy(tags = b.tags.copy(release = "remastered")),
            b.copy(song = b.song.copy(title = "Song (Remaster)")),
            b.copy(song = b.song.copy(title = "Radio edit")),
            b.copy(song = b.song.copy(album = "Live")),
            b.copy(audio = full.copy(channels = 2)), b.copy(audio = full.copy(frames = full.frames - 1)),
            b.copy(audio = full.copy(frames = 70000)), b.copy(audio = full.copy(seekable = false)),
            b.copy(audio = full.copy(narrow = true)), b.copy(audio = full.copy(precision = 14)),
            b.copy(audio = full.copy(clipped = true)), b.copy(audio = full.copy(codec = "audio/mp4a-latm")),
            b.copy(audio = full.copy(regions = full.regions.dropLast(1) + full.regions.last().copy(peak = 1))),
            b.copy(audio = full.copy(reduced12 = "different", bitsPerSecond = 9_000_000L))
        )
        for ((index, variant) in variants.withIndex()) {
            assertFalse("case $index", compare(variant).equivalent)
            assertNull("case $index", compare(variant).winner)
        }
        val tie = compare(b.copy(audio = a.audio))
        assertTrue(tie.equivalent)
        assertNull(tie.winner)
        for (alias in listOf(b.copy(song = b.song.copy(uri = a.song.uri)),
                b.copy(song = b.song.copy(path = a.song.path)),
                b.copy(binding = b.binding!!.copy(asset = b.binding.asset.copy(fileKey = "dev:a"))))) {
            assertFalse(DuplicateFinder.index(listOf(a, alias)).single().comparison.equivalent)
        }
    }

    @Test fun oneStrayLowBitCannotTurnPaddedAudioIntoAnUpgrade() {
        val padded = copy("a", audio(12))
        val altered = copy("b", audio(12, stray = true))
        assertNull(DuplicateFinder.index(listOf(padded, altered)).single().recommendedKeepId)
    }

    @Test fun nontransitiveEdgesNeverAuthorizeTheThirdRecording() {
        val full = audio(16)
        val a = copy("a", full)
        val b = copy("b", audio(12))
        val c = copy("c", audio(8).copy(pcm = "different"))
        val group = DuplicateFinder.index(listOf(a, b, c)).single()
        assertFalse(group.comparison.equivalent)
        assertNull(group.recommendedKeepId)
        // Weak edges from different indexes, without a common direct proof.
        val x = b.copy(audio = b.audio!!.copy(reduced8 = "unknown", pcm = "other", fingerprint = full.fingerprint))
        val y = c.copy(audio = c.audio!!.copy(reduced8 = "another"), tags = TagIds())
        assertTrue(DuplicateFinder.index(listOf(a, x, y)).none { it.comparison.equivalent })
    }

    @Test fun onlyExplainedCountersWithinTheFrozenLineageCanFollowAnIdentity() {
        val a = HistoryBalance("cutover", "preferences", 1, "a", 100, null, 0, null)
        val mirror = a.copy(store = "engagement", durationMs = 7200000, undatedMs = 0)
        assertFalse(balanceConflict("installation", listOf(a, mirror)))
        assertTrue(balanceConflict(null, listOf(a)))
        assertTrue(balanceConflict("installation", listOf(a, mirror.copy(plays = 99))))
        assertTrue(balanceConflict("installation", listOf(a.copy(undatedPlays = 1))))
        assertTrue(balanceConflict("installation", listOf(a, mirror.copy(batch = "another"))))
    }
}
