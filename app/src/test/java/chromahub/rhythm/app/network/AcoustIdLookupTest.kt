package chromahub.rhythm.app.network

import chromahub.rhythm.app.core.domain.scan.AudioFingerprint
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.FormBody
import okhttp3.Request
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.TimeUnit

class AcoustIdLookupTest {
    private val fingerprint = AudioFingerprint("AQAA_synthetic-1", 183400)
    private val track = "11111111-1111-4111-8111-111111111111"
    private val other = "22222222-2222-4222-8222-222222222222"
    private val a = "aaaaaaaa-aaaa-4aaa-aaaa-aaaaaaaaaaaa"
    private val b = "bbbbbbbb-bbbb-4bbb-abbb-bbbbbbbbbbbb"
    private val empty = """{"status":"ok","results":[]}"""
    private val keys = mapOf(ProviderSettings.ACOUSTID_APP to "test-app", ProviderSettings.ACOUSTID_USER to "test-user")

    private fun MockWebServer.client(gate: ProviderAccess) =
        gate.client(Purpose.ACOUSTID).newBuilder().addInterceptor { chain ->
            val request = chain.request()
            chain.proceed(request.newBuilder().url(url(request.url.encodedPath)).build())
        }.build()

    private fun gate() = ProviderAccess({ null }, { keys.getValue(it) })

    private fun failWith(reason: Block, lookup: AcoustIdLookup): ProviderFailure {
        val failure = assertThrows(ProviderFailure::class.java) { runBlocking { lookup.lookup(fingerprint) } }
        assertEquals(reason, failure.reason)
        assertFalse(failure.toString().contains("synthetic"))
        return failure
    }

    @Test fun exactLookupOnlyAndAllCompetingMappingsKeepTheirSource() {
        MockWebServer().use { server ->
            server.start()
            val lookup = AcoustIdLookup(server.client(gate()))
            server.enqueue(MockResponse.Builder().body("""{"status":"ok","results":[
                {"id":"$track","score":0.99,"recordings":[{"id":"$a"},{"id":"$b"}]},
                {"id":"$other","score":0.99,"recordings":[{"id":"$b"}]},
                {"id":"$a","score":0.5}]}""").build())
            val result = runBlocking {
                val first = async { lookup.lookup(fingerprint) }
                val second = async { lookup.lookup(fingerprint) }
                assertSame(first.await(), second.await())
                first.await()
            }
            assertSame(fingerprint, result.fingerprint)
            assertEquals(listOf(AcoustIdHit(track, 0.99, listOf(a, b)), AcoustIdHit(other, 0.99, listOf(b)),
                AcoustIdHit(a, 0.5, emptyList())), result.hits)
            assertEquals(1, server.requestCount)
            val sent = server.takeRequest()
            assertEquals("POST", sent.method)
            assertEquals("/v2/lookup", sent.url.encodedPath)
            assertNull(sent.url.query)
            assertEquals("test-app", sent.headers["Acoustid-App-Key"])
            assertEquals("test-user", sent.headers["Acoustid-User-Key"])
            assertTrue(sent.headers["User-Agent"]!!.startsWith("RhythmPersonal/"))
            assertNull(sent.headers["Authorization"])
            assertNull(sent.headers["Cookie"])
            assertEquals("fingerprint=AQAA_synthetic-1&duration=183&meta=recordingids", sent.body!!.utf8())
        }
    }

    @Test fun disabledOfflineMissingEitherKeyAndNonLookupPayloadsNeverLeave() {
        MockWebServer().use { server ->
            server.start()
            for (reason in listOf(Block.DISABLED, Block.OFFLINE)) {
                failWith(reason, AcoustIdLookup(server.client(ProviderAccess({ reason }))))
            }
            for (missing in keys.keys) {
                failWith(Block.CREDENTIAL, AcoustIdLookup(server.client(ProviderAccess({ null }, { (keys - missing)[it].orEmpty() }))))
            }
            val client = server.client(gate())
            for (path in listOf("submit", "lookup?title=private", "lookup")) {
                val body = FormBody.Builder().add("fingerprint", fingerprint.encoded).add("duration", "183")
                    .add("meta", "recordingids").apply { if (path == "lookup") add("path", "/private/file") }.build()
                val request = Request.Builder().url("https://api.acoustid.org/v2/$path").post(body).build()
                assertEquals(Block.DESTINATION, assertThrows(ProviderFailure::class.java) {
                    client.newCall(request).execute().close()
                }.reason)
            }
            assertEquals(0, server.requestCount)
        }
    }

    @Test fun retryAfterCoversAllCallsAndOnlyValidEmptyResultsCacheAMiss() {
        MockWebServer().use { server ->
            server.start()
            var now = 0L
            val gate = ProviderAccess({ null }, { keys.getValue(it) }, { now })
            val lookup = AcoustIdLookup(server.client(gate)) { now }
            server.enqueue(MockResponse.Builder().code(429).addHeader("Retry-After", "6").build())
            assertEquals(6000L, failWith(Block.QUOTA, lookup).retryMs)
            now = 5999
            assertEquals(1L, failWith(Block.QUOTA, AcoustIdLookup(server.client(gate))).retryMs)
            assertEquals(1, server.requestCount)
            now++
            server.enqueue(MockResponse.Builder().code(400).body("""{"status":"error","error":{"code":21}}""").build())
            failWith(Block.CREDENTIAL, lookup)
            for (bad in listOf("{}", """{"status":"error","results":[]}""",
                """{"status":"ok","results":[{"score":2,"id":"$a"}]}""",
                """{"status":"ok","results":[{"score":1,"id":"$a","recordings":[{"id":"bad"}]}]}""")) {
                now += 2000
                server.enqueue(MockResponse.Builder().body(bad).build())
                failWith(Block.MALFORMED, lookup)
            }
            now += 2000
            server.enqueue(MockResponse.Builder().body(empty).build())
            runBlocking { repeat(2) { assertTrue(lookup.lookup(fingerprint).hits.isEmpty()) } }
            assertEquals(7, server.requestCount)
            now += 60001
            server.enqueue(MockResponse.Builder().code(403).build())
            failWith(Block.CREDENTIAL, lookup)
            assertEquals(8, server.requestCount)
        }
    }

    @Test fun revocationInvalidatesCachedResultsAndCancellationDoesNotRetry() {
        MockWebServer().use { server ->
            server.start()
            var enabled = true
            val gate = ProviderAccess({ if (enabled) null else Block.DISABLED }, { keys.getValue(it) })
            val lookup = AcoustIdLookup(server.client(gate))
            server.enqueue(MockResponse.Builder().body(empty).build())
            runBlocking { lookup.lookup(fingerprint) }
            enabled = false
            NetworkClient.permissionsChanged()
            failWith(Block.DISABLED, lookup)
            enabled = true
            server.takeRequest()
            server.enqueue(MockResponse.Builder().body(empty).bodyDelay(3, TimeUnit.SECONDS).build())
            runBlocking {
                val pending = async(Dispatchers.IO) { lookup.lookup(fingerprint) }
                assertNotNull(server.takeRequest(4, TimeUnit.SECONDS))
                pending.cancelAndJoin()
                assertTrue(pending.isCancelled)
            }
            assertEquals(2, server.requestCount)
        }
    }
}
