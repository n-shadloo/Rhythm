package chromahub.rhythm.app.network

import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.Request
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

import java.util.concurrent.TimeUnit
import java.util.concurrent.CompletableFuture
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory

class ProviderAccessTest {
    @Test fun localOnlyBlocksDirectArtworkRequests() {
        MockWebServer().use { server ->
            server.start()
            server.enqueue(MockResponse.Builder().body("image").build())
            val request = Request.Builder().url(server.url("/private")).build()
            try {
                NetworkClient.genericHttpClient.newCall(request).execute().close()
            } catch (_: IOException) {
            }
            assertEquals(0, server.requestCount)
        }
    }

    // Rewrite only after the production host, TLS, grant, header and pacing checks.
    private fun MockWebServer.client(gate: ProviderAccess, purpose: Purpose? = Purpose.LYRICS) =
        gate.client(purpose).newBuilder().addInterceptor { chain ->
            chain.proceed(chain.request().newBuilder().url(url("/fixture")).build())
        }.build()

    private fun OkHttpClient.request(url: String = "https://lrclib.net/api/search?q=private") {
        newCall(Request.Builder().url(url).header("Authorization", "private-token")
            .header("Cookie", "private-cookie").build()).execute().use { it.body.string() }
    }

    private fun blocked(reason: Block, action: () -> Unit): ProviderFailure {
        val failure = assertThrows(ProviderFailure::class.java, action)
        assertEquals(reason, failure.reason)
        assertFalse(failure.toString().contains("private"))
        return failure
    }

    @Test fun zeroCallsForDisabledInvalidHostsAndMissingCredentials() {
        MockWebServer().use { server ->
            server.start()
            val gate = ProviderAccess({ null })
            for (use in Purpose.entries) {
                val disabled = server.client(ProviderAccess({ Block.DISABLED }), use)
                blocked(Block.DISABLED) { disabled.request("https://${use.host}/") }
            }
            val client = server.client(gate)
            for (url in listOf("http://lrclib.net/", "https://lrclib.net.invalid/",
                "https://lrclib.net:444/", "https://a:b@lrclib.net/")) {
                blocked(Block.DESTINATION) { client.request(url) }
            }
            blocked(Block.CREDENTIAL) { server.client(gate, Purpose.YOUTUBE_ART).request("https://music.youtube.com/") }
            assertEquals(0, server.requestCount)
            assertFalse(NetworkClient.isArtworkUrl("https://x.dzcdn.net.invalid/a"))
            assertTrue(NetworkClient.isArtworkUrl("https://cdn-images.dzcdn.net/a"))
        }
    }

    @Test fun legacyReleaseArtworkCannotBypassTheRightsGate() {
        MockWebServer().use { server ->
            server.start()
            for ((purpose, path) in listOf(Purpose.DEEZER_ART to "/search/album",
                Purpose.YOUTUBE_ART to "/youtubei/v1/search")) {
                val client = NetworkClient.client(purpose).newBuilder().addInterceptor { chain ->
                    chain.proceed(chain.request().newBuilder().url(server.url("/fixture")).build())
                }.build()
                blocked(Block.RIGHTS) { client.request("https://${purpose.host}$path") }
            }
            assertEquals(0, server.requestCount)
        }
    }

    @Test fun validatedUnmeteredWifiForBulkAndIndependentChargingChoice() {
        val wifi = Connection(true, true, true, true)
        assertNull(wifi.block(true, true, true))
        assertEquals(Block.OFFLINE, wifi.copy(online = false).block(false, false, false))
        assertEquals(Block.CHARGING, wifi.copy(charging = false).block(true, false, true))
        for (network in listOf(wifi.copy(wifi = false), wifi.copy(unmetered = false))) {
            assertEquals(Block.CONNECTION, network.block(true, false, false))
            assertEquals(Block.CONNECTION, network.block(false, true, false))
            assertNull(network.block(false, false, false))
        }
    }

    @Test fun redirectsErrorsAndOversizeAreNotNegativeSearches() {
        MockWebServer().use { server ->
            server.start()
            val codes = mapOf(301 to Block.DESTINATION, 307 to Block.DESTINATION, 401 to Block.CREDENTIAL,
                403 to Block.CREDENTIAL, 404 to Block.NOT_FOUND, 429 to Block.QUOTA, 503 to Block.TEMPORARY)
            for ((code, reason) in codes) {
                server.enqueue(MockResponse.Builder().code(code).addHeader("Location", server.url("/leak").toString())
                    .addHeader("Retry-After", "0").build())
                blocked(reason) { server.client(ProviderAccess({ null })).request() }
            }
            assertEquals(codes.size, server.requestCount)
            val sent = server.takeRequest()
            assertNull(sent.headers["Authorization"])
            assertNull(sent.headers["Cookie"])
            assertTrue(sent.headers["User-Agent"]!!.contains("n-shadloo/Rhythm"))
            server.enqueue(MockResponse.Builder().body("a".repeat(2 * 1024 * 1024 + 1)).build())
            blocked(Block.TOO_LARGE) { server.client(ProviderAccess({ null })).request() }
        }
    }

    @Test fun credentialsStayOnApiHostAndRedirectsNeverReachCdn() {
        MockWebServer().use { server ->
            server.start()
            val gate = ProviderAccess({ null }, { "synthetic" })
            server.enqueue(MockResponse.Builder().code(302).addHeader("Location", "https://i.ytimg.com/a").build())
            blocked(Block.DESTINATION) {
                server.client(gate, Purpose.YOUTUBE_ART).request("https://music.youtube.com/youtubei/v1/search")
            }
            assertEquals(1, server.requestCount)
            val api = server.takeRequest()
            assertEquals("synthetic", api.headers["X-Goog-Api-Key"])
            assertNull(api.headers["Authorization"])
            server.enqueue(MockResponse.Builder().body("<html>error</html>").build())
            blocked(Block.MALFORMED) {
                server.client(gate, null).request("https://i.ytimg.com/a")
            }
            val image = server.takeRequest()
            assertNull(image.headers["X-Goog-Api-Key"])
            assertNull(image.headers["Authorization"])
            assertNull(image.headers["Cookie"])
        }
    }

    @Test fun cooldownSharedAcrossPurposesAndNeverShortened() {
        MockWebServer().use { server ->
            server.start()
            var now = 1000L
            val gate = ProviderAccess({ null }, elapsed = { now })
            val a = server.client(gate)
            val b = server.client(gate, Purpose.SETUP)
            server.enqueue(MockResponse.Builder().code(429).addHeader("Retry-After", "120").build())
            assertEquals(120000L, blocked(Block.QUOTA) { a.request() }.retryMs)
            now += 119999L
            assertEquals(1L, blocked(Block.QUOTA) { b.request() }.retryMs)
            assertEquals(1, server.requestCount)
            now++
            val date = java.time.ZonedDateTime.now(java.time.ZoneOffset.UTC).plusMinutes(1)
                .format(java.time.format.DateTimeFormatter.RFC_1123_DATE_TIME)
            server.enqueue(MockResponse.Builder().code(503).addHeader("Retry-After", date).build())
            assertTrue(blocked(Block.TEMPORARY) { b.request() }.retryMs > 55000)
            blocked(Block.QUOTA) { a.request() }
            assertEquals(2, server.requestCount)
        }
    }

    @Test fun timeoutAndWithdrawalCancelInFlightAndQueuedWork() {
        MockWebServer().use { server ->
            server.start()
            val enabled = AtomicBoolean(true)
            val gate = ProviderAccess({ if (enabled.get()) null else Block.DISABLED })
            server.enqueue(MockResponse.Builder().headersDelay(300, TimeUnit.MILLISECONDS).body("[]").build())
            blocked(Block.TIMEOUT) {
                server.client(gate).newBuilder().readTimeout(80, TimeUnit.MILLISECONDS).build().request()
            }
            server.takeRequest()
            server.enqueue(MockResponse.Builder().bodyDelay(2, TimeUnit.SECONDS).body("[]").build())
            val client = server.client(gate)
            fun launch() = CompletableFuture.supplyAsync { runCatching { client.request() }.exceptionOrNull() }
            val running = launch()
            assertNotNull(server.takeRequest(4, TimeUnit.SECONDS))
            val waiting = launch()
            enabled.set(false)
            gate.revoke()
            for (future in listOf(running, waiting)) {
                val error = future.get(1, TimeUnit.SECONDS)
                assertTrue(error is IOException)
            }
            assertEquals(2, server.requestCount)
        }
    }

    @Test fun strictResponsesAndOnlyCompletedEmptySearchCachesMiss() {
        MockWebServer().use { server ->
            server.start()
            val cache = LyricSearch()
            val key = LyricSearch.Key(listOf("a"), "credit", "track")
            fun fetch() = runBlocking {
                val api = Retrofit.Builder().baseUrl("https://lrclib.net/")
                    .client(server.client(ProviderAccess({ null })))
                    .addConverterFactory(GsonConverterFactory.create()).build().create(LRCLibApiService::class.java)
                cache.lookup(key, false) { artist, title -> api.searchLyrics(trackName = title, artistName = artist) }
            }
            for (bad in listOf("{", "null", "[{}]", "[null]", """[{"id":1,"artistName":"other","trackName":"track","plainLyrics":"x"}]""")) {
                server.enqueue(MockResponse.Builder().body(bad).build())
                assertThrows(Exception::class.java) { fetch() }
            }
            server.enqueue(MockResponse.Builder().code(404).build())
            blocked(Block.NOT_FOUND) { fetch() }
            server.enqueue(MockResponse.Builder().body("[]").build())
            assertNull(fetch())
            assertNull(fetch())
            assertEquals(7, server.requestCount)
        }
    }

    @Test fun wrongNonemptyResultDoesNotEndVariantSearchAndRevocationDropsLateReplies() = runBlocking {
        val cache = LyricSearch()
        val key = LyricSearch.Key(listOf(1), "کیان", "می‌روم")
        val hit = LrcLibLyrics(1, trackName = "میروم", artistName = "کیان", duration = 60.0,
            albumName = "test", plainLyrics = "ok", syncedLyrics = null)
        var calls = 0
        val result = cache.lookup(key, false) { _, title ->
            calls++
            listOf(if (title == "میروم") hit else hit.copy(trackName = "می روم (اجرای زنده)"))
        }
        assertEquals(hit, result)
        assertEquals(3, calls)
        val late = runCatching {
            cache.lookup(key, true) { _, _ ->
                NetworkClient.permissionsChanged()
                listOf(hit)
            }
        }.exceptionOrNull()
        assertEquals(Block.DISABLED, (late as ProviderFailure).reason)
    }

    @Test fun cacheSeparatesLanguageAlgorithmRecordingAndExpiresMissesFirst() = runBlocking {
        var now = 0L
        val cache = LyricSearch { now }
        val key = LyricSearch.Key(listOf(1, 1), "credit", "track", "fa")
        var calls = 0
        suspend fun search(k: LyricSearch.Key, force: Boolean = false) = cache.lookup(k, force) { artist, title ->
            calls++
            if (k == key) emptyList() else listOf(LrcLibLyrics(1, trackName = title, artistName = artist,
                duration = 10.0, albumName = null, plainLyrics = if (k.language == "fa") "آزمون" else "ok", syncedLyrics = null))
        }
        val other = key.copy(language = "en")
        repeat(2) {
            assertNull(search(key))
            assertNotNull(search(other))
            assertNotNull(search(key.copy(version = 2)))
            assertNotNull(search(key.copy(recording = listOf(1, 2))))
        }
        assertEquals(4, calls)
        now += 61000
        search(key)
        search(other)
        assertEquals(5, calls)
        search(other, true)
        assertEquals(6, calls)
    }
}
