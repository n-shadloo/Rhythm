package chromahub.rhythm.app.network

import chromahub.rhythm.app.features.local.data.database.entity.SongEntity
import kotlinx.coroutines.runBlocking
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import org.junit.Assert.*
import org.junit.Test

class ReleaseLookupTest {
    private val recording = "10000000-0000-4000-8000-000000000001"
    private val release = "20000000-0000-4000-8000-000000000002"
    private val other = "20000000-0000-4000-8000-000000000003"
    private val track = "30000000-0000-4000-8000-000000000004"
    private val song = SongEntity("private", "می‌روم", "آبی", "Old", "1", 180000, "file:///private",
        null, 1004, 1402, null, 0, 0, null, null, null, null, null)
    private val performer = """{"name":"Abi","joinphrase":"","artist":{"id":"$track"}}"""
    private val master = """{"id":"$recording","title":"Miravam","aliases":[{"name":"مي روم"}],
        "length":180000,"genres":[{"name":"Rock","count":2},{"name":"Pop","count":0}],
        "releases":[{"id":"$release"},{"id":"$other"},{"id":"$track","status":"Pseudo-Release"}]}"""
    private fun album(id: String, trackId: String, name: String, date: String) = """
        {"id":"$id","title":"$name","date":"$date","country":"IR","release-group":{"id":"$track","first-release-date":"2003"},
         "artist-credit":[{"name":"Various Artists","artist":{"id":"$other"}}],
         "media":[{"position":1,"tracks":[{"id":"$release","recording":{"id":"$other","title":"unrelated"}}]},
            {"position":2,"tracks":[{"id":"$trackId","position":4,"title":"Miravam","number":"04",
              "recording":{"id":"$recording"},"artist-credit":[$performer]}]}]}
    """
    private fun MockWebServer.client(purpose: Purpose, denied: Block? = null) =
        ProviderAccess({ denied }).client(purpose).newBuilder().addInterceptor { chain ->
            val request = chain.request()
            chain.proceed(request.newBuilder().url(url(request.url.encodedPath +
                (request.url.encodedQuery?.let { "?$it" } ?: ""))).build())
        }.build()

    private fun MockWebServer.reply(data: String) = enqueue(MockResponse.Builder().body(data).build())

    @Test fun compilationTwoMastersAliasesAndPrecisionUseActualEndpoints() {
        MockWebServer().use { server ->
            server.start()
            server.reply(master)
            server.reply(album(release, track, "Mix", "2019-02"))
            server.reply(album(other, other, "Remaster", "2022-02-29"))
            server.reply("""{"id":"$track","aliases":[{"name":"آبی"}]}""")
            val lookup = ReleaseLookup(server.client(Purpose.MUSICBRAINZ))
            val hits = listOf(AcoustIdHit(other, 0.9, listOf(recording)))
            val found = runBlocking { lookup.lookup(song, TagIds(release = release), hits) }
            assertEquals(2, found.size)
            assertEquals(listOf("Mix", "Remaster"), found.map { it.album })
            assertEquals(listOf("2019-02", null), found.map { it.date })
            val chosen = found.first()
            assertEquals("2003", chosen.firstDate)
            assertEquals(2, chosen.disc)
            assertEquals(4, chosen.position)
            assertEquals("Various Artists", chosen.albumArtists.single().name)
            assertEquals("Abi", chosen.artists.single().name)
            assertEquals(listOf("Rock"), chosen.genres)
            val fields = chosen.compare(song, found).associateBy { it.field }
            assertTrue(fields.getValue(Field.TITLE).preserve)
            assertTrue(fields.getValue(Field.ARTIST).preserve)
            assertFalse(fields.getValue(Field.TITLE).conflicts.contains("Conflicting candidates"))
            assertEquals(listOf("Remaster"), fields.getValue(Field.ALBUM).alternatives)
            assertTrue("Local calendar unknown" in fields.getValue(Field.DATE).conflicts)
            assertNotEquals(fields.getValue(Field.GENRE).score, fields.getValue(Field.ALBUM).score)
            assertFalse(fields.containsKey(Field.FRONT))
            runBlocking { lookup.lookup(song, TagIds(release = release), hits) }
            assertEquals(4, server.requestCount)
            for (path in listOf("recording/$recording", "release/$release", "release/$other", "artist/$track")) {
                val sent = server.takeRequest()
                assertEquals("/ws/2/$path", sent.url.encodedPath)
                assertEquals("json", sent.url.queryParameter("fmt"))
                assertTrue(sent.headers["User-Agent"]!!.contains("n-shadloo/Rhythm"))
                assertFalse(sent.url.toString().contains("private"))
            }
        }
    }

    @Test fun strongerMixedQueryDisplacesWrongNonemptyFirstPage() {
        MockWebServer().use { server ->
            server.start()
            val weak = (1..5).map { "50000000-0000-4000-8000-00000000000$it" }
            val first = weak.joinToString { """{"id":"$it","title":"Miravam (Live)","length":190000}""" }
            server.reply("""{"recordings":[$first]}""")
            server.reply("""{"recordings":[{"id":"$recording","title":"می‌روم","length":180000,
                "artist-credit":[$performer]}]}""")
            server.reply(master)
            weak.take(2).forEach { server.reply("""{"id":"$it","title":"Live","releases":[]}""") }
            server.reply(album(release, track, "Mix", "2019-02"))
            server.reply(album(other, other, "Remaster", "2021"))
            server.reply("""{"id":"$track","aliases":[{"name":"آبی"}]}""")
            val found = runBlocking {
                ReleaseLookup(server.client(Purpose.MUSICBRAINZ)).lookup(song, artists = listOf("Abi"))
            }
            assertEquals(2, found.size)
            assertTrue(found.all { it.recording == recording && it.sources == listOf("Text search") })
            assertEquals(8, server.requestCount)
        }
    }

    @Test fun loneTrackIdResolvesOnlyItsOwnEditionEvenWithoutTitleOrArtist() {
        MockWebServer().use { server ->
            server.start()
            server.reply("""{"recordings":[{"id":"$recording"}]}""")
            server.reply(master)
            server.reply(album(release, track, "Mix", "2019-02"))
            server.reply(album(other, other, "Remaster", "2021"))
            val found = runBlocking {
                ReleaseLookup(server.client(Purpose.MUSICBRAINZ)).lookup(
                    song.copy(title = "", artist = ""), TagIds(track = track))
            }
            assertEquals(listOf(track), found.map { it.track })
            assertEquals(release, found.single().release)
            assertTrue("Track tag" in found.single().sources)
            assertEquals("tid:$track", server.takeRequest().url.queryParameter("query"))
        }
    }

    @Test fun missingTagsBoundedMixedQueriesAndWrongEntity() {
        MockWebServer().use { server ->
            server.start()
            val lookup = ReleaseLookup(server.client(Purpose.MUSICBRAINZ))
            runBlocking { assertTrue(lookup.lookup(song.copy(title = "", artist = "")).isEmpty()) }
            assertEquals(0, server.requestCount)
            repeat(3) { server.reply("""{"recordings":[]}""") }
            runBlocking { assertTrue(lookup.lookup(song, titles = listOf("Miravam"), artists = listOf("Abi")).isEmpty()) }
            val queries = List(3) { server.takeRequest().url.queryParameter("query")!! }
            assertTrue(queries[1].contains("می‌روم") && queries[1].contains("Abi"))
            assertTrue(queries[2].contains("Miravam"))
            assertTrue(queries.all { it.contains("dur:[178000 TO 182000]") })
            server.reply(master.replace(recording, other))
            assertEquals(Block.MALFORMED, assertThrows(ProviderFailure::class.java) {
                runBlocking { lookup.lookup(song, TagIds(recording)) }
            }.reason)
        }
    }

    @Test fun releaseSelectionDoesNotAuthorizeArtworkBytes() {
        MockWebServer().use { server ->
            server.start()
            server.enqueue(MockResponse.Builder().code(404).build())
            val credit = Credit(track, "Abi", "", emptyList())
            val edition = Edition(recording, release, null, track, "می‌روم", emptyList(), listOf(credit),
                "Mix", listOf(credit), null, null, null, null, 1, 1, "01", 180000,
                emptyList(), listOf("Track tag"), 1)
            val covers = CoverArchive(server.client(Purpose.COVER))
            assertEquals(Block.RIGHTS, assertThrows(ProviderFailure::class.java) {
                runBlocking { covers.front(edition) }
            }.reason)
            assertEquals(0, server.requestCount)
        }
    }

    @Test fun disabledAndWrongReleaseRedirectCannotFetchAnImage() {
        MockWebServer().use { server ->
            server.start()
            val disabled = ReleaseLookup(server.client(Purpose.MUSICBRAINZ, Block.DISABLED))
            assertEquals(Block.DISABLED, assertThrows(ProviderFailure::class.java) {
                runBlocking { disabled.lookup(song) }
            }.reason)
            assertEquals(0, server.requestCount)
            server.reply(album(release, track, "Mix", "2019"))
            server.reply("""{"id":"$track","aliases":[{"name":"آبی"}]}""")
            val edition = runBlocking {
                ReleaseLookup(server.client(Purpose.MUSICBRAINZ)).lookup(song, TagIds(release = release, track = track)).single()
            }
            val covers = CoverArchive(server.client(Purpose.COVER), frontRightsVerified = true)
            server.enqueue(MockResponse.Builder().code(307).addHeader("Location",
                "https://archive.org/download/mbid-$other/mbid-$other-42-500.jpg").build())
            assertEquals(Block.DESTINATION, assertThrows(ProviderFailure::class.java) {
                runBlocking { covers.front(edition) }
            }.reason)
            assertEquals(3, server.requestCount)
            server.takeRequest()
            server.takeRequest()
            assertEquals("/release/$release/front-500", server.takeRequest().url.encodedPath)
            server.reply("""{"release":"https://musicbrainz.org/release/$other"}""")
            assertEquals(other, runBlocking { covers.groupLead(edition.group!!) })
            assertEquals(4, server.requestCount)
        }
    }
}
