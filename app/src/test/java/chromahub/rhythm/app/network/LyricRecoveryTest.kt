package chromahub.rhythm.app.network

import chromahub.rhythm.app.shared.data.model.LyricOutcome
import chromahub.rhythm.app.shared.data.model.LyricsApiPriority
import chromahub.rhythm.app.shared.data.model.LyricsData
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class LyricRecoveryTest {
    private val original = LrcLibLyrics(1, trackName = "می‌روم", artistName = "کیان",
        albumName = "آزمون", duration = 60.0, plainLyrics = "متن آزمایشی", syncedLyrics = null)

    @Test fun translationAndShiftCannotBeatOriginalPlain() {
        for (bad in listOf("[00:01.00]English test", "[offset:90000]\n[00:01.00]آزمون",
            "[00:10.00]آزمون\n[00:01.00]آزمون")) {
            val wrong = original.copy(id = 2, plainLyrics = null, syncedLyrics = bad)
            assertEquals(original, RecordingComparison.lyrics("کیان", "می‌روم", listOf(wrong, original)))
        }
    }

    @Test fun plainFirstDoesNotHideTimedVariant() = runBlocking {
        val timed = original.copy(syncedLyrics = "[00:01.00]متن آزمایشی")
        val key = LyricSearch.Key(listOf(1), "کیان", "می‌روم")
        assertEquals(timed, LyricSearch().lookup(key, false) { _, name ->
            listOf(if (name == "میروم") timed else original)
        })
    }

    private val key = LyricSearch.Key(listOf("a", 1), original.artistName!!, original.trackName!!,
        "fa", album = original.albumName, durationMs = 60_000, titles = listOf("Miravam"), artists = listOf("Kian"))

    @Test fun preciseThenCrossScriptEvenAfterWrongNonemptyResults() = runBlocking {
        val calls = mutableListOf<String>()
        val fake = object : LRCLibApiService {
            override suspend fun getLyricsById(id: Int) = error("unrequested")
            override suspend fun precise(title: String, artist: String, album: String?, seconds: Int): LrcLibLyrics {
                assertEquals("آزمون", album)
                assertEquals(60, seconds)
                calls.add("precise")
                return original.copy(duration = 63.0)
            }
            override suspend fun searchLyrics(query: String?, trackName: String?, artistName: String?,
                                               albumName: String?, duration: Int?): List<LrcLibLyrics> {
                calls.add("$trackName/$artistName")
                return if (trackName == "Miravam" && artistName == "Kian")
                    listOf(original.copy(artistName = "Kian", trackName = "Miravam", syncedLyrics = "[00:01.00]آزمون"))
                else listOf(original.copy(trackName = "می‌روم (اجرای زنده)"), original.copy(albumName = "other"),
                    original.copy(artistName = "کیان با همکاری سارا"), original.copy(plainLyrics = "Test translation"))
            }
        }
        val hit = LyricSearch().lrclib(key, false, fake)
        assertEquals("[00:01.00]آزمون", hit?.syncedLyrics)
        assertEquals(listOf("precise", "می‌روم/کیان", "Miravam/Kian"), calls)
    }

    @Test fun abstainsOnAmbiguityAndOnlyConfirmsConsistentInstrumentals() = runBlocking {
        val silent = original.copy(instrumental = true, plainLyrics = null)
        assertEquals(silent, LyricSearch().lookup(key, false) { _, _ -> listOf(silent) })
        for (bad in listOf(silent.copy(plainLyrics = "آزمون"), original.copy(artistName = "کی"),
            original.copy(duration = Double.NaN), original.copy(albumName = null),
            original.copy(duration = 57.0), original.copy(plainLyrics = "Test translation"))) {
            val failure = runCatching { LyricSearch().lookup(key, false) { _, _ -> listOf(bad) } }.exceptionOrNull()
            assertEquals(Block.REJECTED, (failure as ProviderFailure).reason)
        }
        val offset = original.copy(syncedLyrics = "[01:01.00]آزمون", duration = 61.0)
        assertNull(LyricSearch().lookup(key, false) { _, _ -> listOf(offset) }?.syncedLyrics)
        assertTrue(runCatching { key.copy(artist = " ").queries() }.isFailure)
    }

    @Test fun alternateSpellingCannotChangeEditionOrDropACredit() {
        assertFalse(key.copy(titles = listOf("Miravam (live)")).matches(original.copy(trackName = "Miravam (live)")))
        assertFalse(key.copy(artist = "کیان با همکاری سارا").matches(original.copy(artistName = "Kian")))
    }

    @Test fun emptyPayloadIsNotAConfirmedMiss() = runBlocking {
        assertEquals(LyricOutcome.ERROR, resolveLyrics(lyricOrder(null, true), NetworkClient.revision,
            { null }) { LyricsData(" ", null) }.outcome)
    }

    @Test fun orderRightsDenialAndOnlyCompletedMiss() = runBlocking {
        val better = LyricsApiPriority.BETTERLYRICS_FIRST
        val order = lyricOrder(better, true)
        assertEquals(listOf(better), lyricOrder(better, false))
        val hits = mutableListOf<LyricsApiPriority>()
        suspend fun resolve(block: Block?) = resolveLyrics(order, NetworkClient.revision, { block }) {
            hits.add(it)
            null
        }
        for ((denied, reason) in mapOf(Block.DISABLED to LyricOutcome.DISABLED, Block.RIGHTS to LyricOutcome.RIGHTS,
            Block.OFFLINE to LyricOutcome.OFFLINE, Block.CREDENTIAL to LyricOutcome.ACCESS,
            Block.QUOTA to LyricOutcome.THROTTLED, Block.MALFORMED to LyricOutcome.ERROR)) {
            assertEquals(reason, resolve(denied).outcome)
        }
        assertTrue(hits.isEmpty())
        assertEquals(LyricOutcome.MISS, resolve(null).outcome)
        assertEquals(order, hits)
        assertEquals(LyricOutcome.TIMED, resolveLyrics(order, NetworkClient.revision, { null }) {
            when (it) {
                better -> throw ProviderFailure(Block.REJECTED)
                LyricsApiPriority.LRCLIB_FIRST -> LyricsData("آزمون", null)
                else -> LyricsData("آزمون", "[00:02.00]آزمون")
            }
        }.outcome)
        assertEquals(LyricOutcome.THROTTLED, resolveLyrics(order, NetworkClient.revision, { null }) {
            if (it == better) throw ProviderFailure(Block.QUOTA)
            null
        }.outcome)
        assertEquals(LyricOutcome.DISABLED, resolveLyrics(order, NetworkClient.revision, { null }) {
            NetworkClient.permissionsChanged()
            LyricsData("test", null)
        }.outcome)
    }
}
