package chromahub.rhythm.app.network

import chromahub.rhythm.app.core.domain.scan.AudioFingerprint
import com.google.gson.GsonBuilder
import com.google.gson.JsonObject
import com.google.gson.Strictness
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.FormBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody
import retrofit2.Retrofit
import retrofit2.http.Field
import retrofit2.http.FormUrlEncoded
import retrofit2.http.POST
import java.util.UUID

private interface AcoustIdApi {
    @FormUrlEncoded
    @POST("v2/lookup")
    suspend fun lookup(
        @Field("fingerprint") fingerprint: String,
        @Field("duration") seconds: Long,
        @Field("meta") meta: String = "recordingids"
    ): ResponseBody
}

private val json = GsonBuilder().setStrictness(Strictness.STRICT).create()
private val fingerprintText = Regex("[A-Za-z0-9_-]{8,16384}")

// Reject other methods, paths, query parameters and payloads before attaching either key.
internal fun Request.isFingerprintLookup(): Boolean {
    val form = body as? FormBody ?: return false
    return method == "POST" && url.toString() == "https://api.acoustid.org/v2/lookup" &&
        form.size == 3 && form.name(0) == "fingerprint" && form.value(0).matches(fingerprintText) &&
        form.name(1) == "duration" && form.value(1).toIntOrNull() in 10..21600 &&
        form.name(2) == "meta" && form.value(2) == "recordingids"
}

internal fun acoustIdError(response: Response): Block {
    val code = runCatching {
        json.fromJson(response.peekBody(4096).string(), JsonObject::class.java).getAsJsonObject("error")["code"].asInt
    }.getOrNull()
    return when (code) {
        4, 6, 17, 21 -> Block.CREDENTIAL
        14 -> Block.QUOTA
        else -> Block.REJECTED
    }
}

// Keep each AcoustID as its own source, including ties, repeated MBIDs and unmapped hits.
@androidx.annotation.Keep
internal data class AcoustIdHit(val trackId: String, val score: Double, val recordingIds: List<String>)
internal class AcoustIdEvidence(val fingerprint: AudioFingerprint, val fetchedAtMs: Long, val hits: List<AcoustIdHit>)

internal class AcoustIdLookup(client: OkHttpClient, private val elapsed: () -> Long = { System.nanoTime() / 1_000_000 }) {
    private val api = Retrofit.Builder().baseUrl("https://api.acoustid.org/").client(client)
        .build().create(AcoustIdApi::class.java)
    private class Entry(val evidence: AcoustIdEvidence, val expires: Long)
    private val cache = LinkedHashMap<String, Entry>()
    private val mutex = Mutex()

    suspend fun lookup(input: AudioFingerprint): AcoustIdEvidence {
        val revision = NetworkClient.revision
        fun checkConsent() {
            if (revision != NetworkClient.revision) throw ProviderFailure(Block.DISABLED)
        }
        return mutex.withLock {
            checkConsent()
            val seconds = input.durationMs / 1000
            val key = "$revision:${input.algorithm}:${input.durationMs}:${input.encoded}"
            cache[key]?.takeIf { it.expires > elapsed() }?.let { return it.evidence }
            val body = api.lookup(input.encoded, seconds).use { it.string() }
            val hits = try {
                val root = json.fromJson(body, JsonObject::class.java)
                require(root["status"].asString == "ok" && !root.has("error"))
                val results = root.getAsJsonArray("results")
                require(results.size() <= 64)
                var count = 0
                results.map { element ->
                    val track = element.asJsonObject
                    val score = track.getAsJsonPrimitive("score")
                    require(score.isNumber && score.asDouble in 0.0..1.0)
                    val ids = track.getAsJsonArray("recordings")?.map {
                        require(++count <= 256)
                        it.asJsonObject.id()
                    }.orEmpty()
                    AcoustIdHit(track.id(), score.asDouble, ids)
                }
            } catch (_: RuntimeException) {
                throw ProviderFailure(Block.MALFORMED)
            }
            currentCoroutineContext().ensureActive()
            checkConsent()
            val evidence = AcoustIdEvidence(input, System.currentTimeMillis(), hits)
            if (cache.size >= 32) cache.remove(cache.keys.first())
            cache[key] = Entry(evidence, elapsed() + if (hits.isEmpty()) 60_000 else 900_000)
            evidence
        }
    }

    private fun JsonObject.id(): String {
        val id = getAsJsonPrimitive("id").asString
        require(id.length == 36 && UUID.fromString(id).toString().equals(id, ignoreCase = true))
        return id
    }
}
