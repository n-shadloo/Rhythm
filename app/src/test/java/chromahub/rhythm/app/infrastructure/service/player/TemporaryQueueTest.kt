package chromahub.rhythm.app.infrastructure.service.player

import android.net.TestUri
import chromahub.rhythm.app.features.local.data.database.entity.SongArtistEntity
import chromahub.rhythm.app.features.local.presentation.viewmodel.QueueStateHolder
import chromahub.rhythm.app.shared.data.model.Song
import org.junit.Assert.*
import org.junit.Test

class TemporaryQueueTest {
    private val a = Song("a", "A", "The Weeknd", "Record", "7", duration = 5000,
        uri = TestUri("content", "media/7"), year = 2021, genre = "Pop; ROCK\u0000Rap")
    private val b = a.copy(id = "b", title = "B", artist = "NF", genre = "Classic Rock")
    private val c = a.copy(id = "c", title = "C", artist = "The Weeknd; NF",
        albumArtist = "Various Artists", genre = "rock,Pop")
    private val edition = a.copy(id = "d", year = 2025)
    private val songs = listOf(a, b, c, edition)
    private val catalog = QueueCatalog(songs + c, listOf(
        SongArtistEntity("a", "The Weeknd", false), SongArtistEntity("b", "NF", false),
        SongArtistEntity("c", "NF", false), SongArtistEntity("c", "The Weeknd", false),
        SongArtistEntity("c", "Various Artists", true), SongArtistEntity("b", "NF", true)
    ), setOf("a","b","c","d"), setOf("a","b","d"))

    @Test fun performersAreIndexedByModeAndRecording() {
        val solo = QueueFilters(setOf("nf"))
        assertEquals(listOf(b, c), catalog.match(solo).songs)
        assertEquals(listOf(c, a, b), catalog.match(QueueFilters(setOf("the weeknd", "nf")),
            listOf("c", "a", "b")).songs)
        assertEquals(listOf(b), catalog.match(solo.copy(albumArtists = true)).songs)
        assertEquals(listOf(c), catalog.match(QueueFilters(setOf("various artists"), true)).songs)
        assertTrue(catalog.match(QueueFilters(setOf("week"))).songs.isEmpty())
        assertTrue(catalog.match(QueueFilters()).songs.isEmpty())
    }

    @Test fun featuredCreditsRespectLiteralModeAndNeverUseTitles() {
        val row = a.copy(artist = "The Weeknd feat. NF", title = "A feat. B")
        fun library(enabled: Boolean) = QueueCatalog(listOf(row), listOf(
            SongArtistEntity(row.id, row.artist, false)), setOf(row.id), emptySet(), includeFeatures = enabled)
        assertEquals(listOf(row), library(true).match(QueueFilters(setOf("nf"))).songs)
        assertTrue(library(true).match(QueueFilters(setOf("b"))).songs.isEmpty())
        assertTrue(library(false).match(QueueFilters(setOf("nf"))).songs.isEmpty())
        assertEquals(listOf(row), library(false).match(QueueFilters(setOf(row.artist.lowercase()))).songs)
    }

    @Test fun conflictingReleaseEvidenceNeedsAnExplicitChoice() {
        val one = a.copy(trackNumber = 1001)
        val two = one.copy(id = "two", trackNumber = 1)
        val library = QueueCatalog(listOf(one, two), emptyList(), setOf(one.id, two.id), emptySet())
        assertTrue(library.match(QueueFilters(albums = listOf(Release.of(one)))).songs.isEmpty())
        val release = library.albums.keys.single { it.unresolved == one.id }
        assertEquals(listOf(one), library.match(QueueFilters(albums = listOf(release))).songs)
    }

    @Test fun editionsAreSeparate() {
        val album = Release.of(a)
        assertNotEquals(album, Release.of(edition))
        assertNotEquals(album, Release.of(b))
        assertNotEquals(album, Release.of(a.copy(albumId = "8")))
        assertNotEquals(album, Release.of(a.copy(path = "/Music/Live/a.wav")))
        assertEquals(listOf(a), catalog.match(QueueFilters(albums = listOf(album))).songs)
    }

    @Test fun exactGenresAndFavoritesIntersectTheUnionOfSelectedAlbums() {
        val rock = QueueFilters(genres = setOf("rock"))
        assertEquals(listOf(a, c, edition), catalog.match(rock).songs)
        assertEquals(listOf(a, b, edition), catalog.match(QueueFilters(favorites = true)).songs)
        val choices = rock.copy(albums = listOf(Release.of(a), Release.of(b)), favorites = true)
        assertEquals(listOf(a), catalog.match(choices).songs)
        assertTrue(catalog.match(choices.copy(artists = setOf("nf"))).songs.isEmpty())
        assertEquals(listOf(a, edition), catalog.match(QueueFilters(genres = setOf("rap"))).songs)
    }

    @Test fun compilationsAndDiscOrderFollowSelection() {
        val end = c.copy(trackNumber = 2001, path = "/Music/Set/CD2/C.wav")
        val first = end.copy(id = "x", artist = "One", trackNumber = 1, path = "/Music/Set/CD1/X.wav")
        val second = first.copy(id = "y", artist = "Two", trackNumber = 2)
        val last = second.copy(id = "z", discNumber = 2)
        val input = listOf(a, end, last, second, first)
        val library = QueueCatalog(input, emptyList(), input.map { it.id }.toSet(), emptySet())
        val order = QueueFilters(albums = listOf(Release.of(first), Release.of(a)))
        assertEquals(listOf(first, second, end, last, a), library.match(order).songs)
        assertEquals(listOf(a, first, second, end, last), library.match(order.copy(albums = order.albums.reversed())).songs)
    }

    @Test fun noOutsiderOnRefill() {
        val holder = QueueStateHolder()
        TemporaryQueue.active.value = QueueFilters(favorites = true)
        try {
            assertFalse(holder.allowLibraryRefill())
            assertTrue(holder.warnOnExit { fail("needs confirmation") })
            holder.exit.value = null
            assertFalse(holder.allowLibraryRefill())
        } finally {
            TemporaryQueue.active.value = null
        }
        assertTrue(holder.allowLibraryRefill())
    }

    @Test fun filtersSurviveReplay() {
        val saved = SavedQueue.import(listOf("a", "b"), listOf("b", "a"), 0, 424, "Local", true, 2)!!
        assertNull(SavedQueue.decode(saved.encode()).filters)
        val filter = QueueFilters(setOf("nf"), true, listOf(Release.of(b), Release.of(a)), setOf("rock"), true)
        val active = saved.copy(filters = filter, listenToken = "play", traversal = saved.original)
        assertEquals(active, SavedQueue.decode(active.encode()))
        val remaining = active.playable(setOf("b"))!!
        assertEquals(listOf(saved.slots[1]), remaining.slots)
        assertEquals(0L, remaining.position)
        assertNull(remaining.listenToken)
        assertEquals(remaining, remaining.retainMissing(active, setOf(active.slots.first().token)))
        assertThrows(IllegalArgumentException::class.java) { active.copy(filters = QueueFilters()).encode() }
    }
}
