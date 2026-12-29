package chromahub.rhythm.app.network

import chromahub.rhythm.app.BuildConfig
import okhttp3.Call
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Response
import java.io.IOException
import java.net.SocketTimeoutException
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.random.Random

internal enum class Purpose(val host: String, val bulk: Boolean = false) {
    LYRICS("lrclib.net"),
    SETUP("lrclib.net", true),
    TTML("lyrics-api.boidu.dev"),
    WORDS("lyrics.paxsenix.org"),
    TRACK_ID("itunes.apple.com"),
    MUSICBRAINZ("musicbrainz.org"),
    COVER("coverartarchive.org", true),
    ACOUSTID("api.acoustid.org"),
    DEEZER_ART("api.deezer.com", true),
    DEEZER_RELEASE_ART("api.deezer.com", true),
    YOUTUBE_ART("music.youtube.com", true),
    SPOTIFY_SEARCH("api.spotify.com"),
    SUMMARY("en.wikipedia.org"),
    CANVAS("amp-api.music.apple.com"),
    NOTES("amp-api.music.apple.com");

    companion object {
        fun artwork(host: String) = when {
            host.endsWith(".dzcdn.net") -> DEEZER_ART
            host in setOf("lh3.googleusercontent.com", "i.ytimg.com", "yt3.ggpht.com", "yt3.googleusercontent.com") -> YOUTUBE_ART
            else -> null
        }
    }
}

internal enum class Block {
    DISABLED, RIGHTS, OFFLINE, CONNECTION, CHARGING, CREDENTIAL, DESTINATION, QUOTA, TEMPORARY,
    TIMEOUT, CANCELLED, MALFORMED, TOO_LARGE, NOT_FOUND, REJECTED
}

internal class ProviderFailure(val reason: Block, val retryMs: Long = 0) : IOException(reason.name)

internal data class Connection(val online: Boolean, val wifi: Boolean, val unmetered: Boolean, val charging: Boolean) {
    fun block(bulk: Boolean, wifiOnly: Boolean, chargingOnly: Boolean): Block? = when {
        !online -> Block.OFFLINE
        (bulk || wifiOnly) && (!wifi || !unmetered) -> Block.CONNECTION
        chargingOnly && !charging -> Block.CHARGING
        else -> null
    }
}

// A lane is shared by all purposes and clients of one provider, including setup and CDN downloads.
// Surface long cooldowns to callers instead of tying up a dispatcher or silently resending requests.
internal class ProviderAccess(
    private val authorize: (Purpose) -> Block?,
    private val credential: (String) -> String = { "" },
    private val elapsed: () -> Long = { System.nanoTime() / 1_000_000 }
) {
    private class Lane {
        val lock = ReentrantLock(true)
        var next = 0L
        var blockedUntil = 0L
        var failures = 0
    }

    private val lanes = ConcurrentHashMap<String, Lane>()
    private val active = ConcurrentHashMap.newKeySet<Call>()

    fun revoke() = active.forEach { it.cancel() }

    fun client(purpose: Purpose?, bulkAccess: (() -> Block?)? = null) = OkHttpClient.Builder()
        .followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false)
        .callTimeout(30, TimeUnit.SECONDS)
        .addInterceptor(interceptor(purpose, bulkAccess))
        // Prevent OkHttp's own immediate 503 follow-up from bypassing the lane.
        .addNetworkInterceptor { chain ->
            val response = chain.proceed(chain.request())
            if (response.code == 503 && response.header("Retry-After")?.toLongOrNull() == 0L)
                response.newBuilder().header("Retry-After", "1").build() else response
        }.build()

    private fun interceptor(purpose: Purpose?, bulkAccess: (() -> Block?)?) = Interceptor { chain ->
        val url = chain.request().url
        val use = when {
            purpose == Purpose.DEEZER_ART && url.encodedPath != "/search/artist" -> Purpose.DEEZER_RELEASE_ART
            else -> purpose ?: Purpose.artwork(url.host) ?: throw ProviderFailure(Block.DESTINATION)
        }
        if (!url.isHttps || url.port != 443 || url.username.isNotEmpty() || url.password.isNotEmpty() ||
            (purpose != null && url.host != use.host && !(use == Purpose.COVER && url.archiveHost()))) throw ProviderFailure(Block.DESTINATION)
        val call = chain.call()
        fun checkAccess() {
            if (call.isCanceled()) throw ProviderFailure(Block.CANCELLED)
            bulkAccess?.invoke()?.let { throw ProviderFailure(it) }
            authorize(use)?.let { throw ProviderFailure(it) }
        }
        active.add(call)
        try {
            checkAccess()
            val lane = lanes.computeIfAbsent(use.host) { Lane() }
            while (!lane.lock.tryLock(50, TimeUnit.MILLISECONDS)) checkAccess()
            try {
                checkAccess()
                val remaining = lane.blockedUntil - elapsed()
                if (remaining > 0) throw ProviderFailure(Block.QUOTA, remaining)
                while (lane.next > elapsed()) {
                    Thread.sleep((lane.next - elapsed()).coerceIn(1, 50))
                    checkAccess()
                }
                val builder = chain.request().newBuilder()
                    .removeHeader("Cookie").removeHeader("Proxy-Authorization").removeHeader("X-Goog-Api-Key")
                if (purpose != Purpose.SPOTIFY_SEARCH) builder.removeHeader("Authorization")
                fun key(name: String): String {
                    val value = credential(name)
                    if (value.isBlank() || value.any { it.code !in 33..126 }) throw ProviderFailure(Block.CREDENTIAL)
                    return value
                }
                when (purpose) {
                    Purpose.YOUTUBE_ART -> builder.header("X-Goog-Api-Key", key(ProviderSettings.YOUTUBE_KEY))
                    Purpose.CANVAS, Purpose.NOTES -> builder.header("Authorization", "Bearer ${key(ProviderSettings.APPLE_KEY)}")
                    Purpose.ACOUSTID -> {
                        if (!chain.request().isFingerprintLookup()) throw ProviderFailure(Block.DESTINATION)
                        builder.headers(okhttp3.Headers.Builder().build())
                        builder.header("Acoustid-App-Key", key(ProviderSettings.ACOUSTID_APP))
                        builder.header("Acoustid-User-Key", key(ProviderSettings.ACOUSTID_USER))
                    }
                    else -> Unit
                }
                val agent = "RhythmPersonal/${BuildConfig.VERSION_NAME} (https://github.com/n-shadloo/Rhythm)"
                builder.header("User-Agent", agent)
                if (use.host == Purpose.LYRICS.host) builder.header("Lrclib-Client", agent)
                checkAccess()
                lane.next = elapsed() + if (use == Purpose.TRACK_ID) 3200 else 1100
                val response = chain.proceed(builder.build())
                try {
                    checkAccess()
                    val code = response.code
                    // Only the archive adapter can follow a redirect, rechecking the release and
                    // passing each hop through the same authorization, pacing and size limits.
                    if (purpose == Purpose.COVER && code in setOf(301, 302, 303, 307, 308)) {
                        if (response.body.source().request(4097)) throw ProviderFailure(Block.TOO_LARGE)
                        return@Interceptor response
                    }
                    val reason = when (code) {
                        200 -> null
                        400 -> if (use == Purpose.ACOUSTID) acoustIdError(response) else Block.REJECTED
                        401, 403 -> Block.CREDENTIAL
                        404 -> Block.NOT_FOUND
                        429 -> Block.QUOTA
                        408, in 500..599 -> Block.TEMPORARY
                        in 300..399 -> Block.DESTINATION
                        else -> Block.REJECTED
                    }
                    if (reason == Block.QUOTA || reason == Block.TEMPORARY) {
                        val backoff = (1000L shl lane.failures.coerceAtMost(6)) + Random.nextLong(500)
                        lane.failures++
                        val delay = maxOf(backoff, retryAfter(response.header("Retry-After")))
                        lane.blockedUntil = elapsed() + delay
                        throw ProviderFailure(reason, delay)
                    }
                    if (reason != null) throw ProviderFailure(reason)
                    val limit = when (purpose) {
                        null -> 8L * 1024 * 1024
                        Purpose.COVER -> MAX_FRONT_BYTES.toLong()
                        else -> 2L * 1024 * 1024
                    }
                    if (response.body.source().request(limit + 1)) throw ProviderFailure(Block.TOO_LARGE)
                    if (response.body.source().exhausted()) throw ProviderFailure(Block.MALFORMED)
                    if (purpose == null) {
                        val type = response.body.contentType()
                        if (type?.type != "image" || type.subtype !in setOf("jpeg", "png", "webp", "avif")) {
                            throw ProviderFailure(Block.MALFORMED)
                        }
                    }
                    checkAccess()
                    lane.failures = 0
                    response
                } catch (error: Exception) {
                    response.close()
                    throw error
                }
            } finally {
                lane.lock.unlock()
            }
        } catch (failure: ProviderFailure) {
            throw failure
        } catch (_: InterruptedException) {
            throw ProviderFailure(Block.CANCELLED)
        } catch (_: SocketTimeoutException) {
            throw ProviderFailure(Block.TIMEOUT)
        } catch (_: IOException) {
            throw ProviderFailure(if (call.isCanceled()) Block.CANCELLED else Block.TEMPORARY)
        } finally {
            active.remove(call)
        }
    }

    private fun retryAfter(value: String?): Long {
        if (value == null) return 0
        if (value.all(Char::isDigit) && value.isNotEmpty()) {
            return (value.toLongOrNull() ?: Long.MAX_VALUE).coerceAtMost(Long.MAX_VALUE / 2000) * 1000
        }
        return runCatching {
            ZonedDateTime.parse(value, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant().toEpochMilli() -
                System.currentTimeMillis()
        }.getOrDefault(0)
    }
}
