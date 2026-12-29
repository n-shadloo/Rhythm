package chromahub.rhythm.app.network

import android.graphics.BitmapFactory
import com.google.gson.GsonBuilder
import com.google.gson.JsonObject
import com.google.gson.Strictness
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.ResponseBody
import retrofit2.Response
import retrofit2.Retrofit
import retrofit2.http.GET
import retrofit2.http.Url

internal const val MAX_FRONT_BYTES = 384 * 1024
internal fun HttpUrl.archiveHost() = host == "archive.org" || host == "s3.us.archive.org" ||
    host.matches(Regex("""ia[0-9]+\.[a-z0-9]+\.archive\.org"""))

private interface ArchiveApi {
    @GET suspend fun get(@Url url: String): Response<ResponseBody>
}

internal class Front(val release: String, val bytes: ByteArray, val source: String)

internal fun validateFront(bytes: ByteArray) {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
    val intact = when (bounds.outMimeType) {
        "image/jpeg" -> bytes.takeLast(2) == listOf((-1).toByte(), (-39).toByte())
        "image/png" -> bytes.takeLast(8).toByteArray().contentEquals(byteArrayOf(73, 69, 78, 68, -82, 66, 96, -126))
        else -> false
    }
    if (!intact || bytes.size > MAX_FRONT_BYTES || bounds.outWidth !in 1..500 || bounds.outHeight !in 1..500)
        throw ProviderFailure(Block.MALFORMED)
    val decoded = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: throw ProviderFailure(Block.MALFORMED)
    decoded.recycle()
}

/** A group entry is just a pointer to another edition. It can never supply bytes for this recording. */
internal class CoverArchive(client: OkHttpClient, private val frontRightsVerified: Boolean = false) {
    private val api = Retrofit.Builder().baseUrl("https://coverartarchive.org/").client(client)
        .build().create(ArchiveApi::class.java)

    suspend fun front(confirmed: Edition): Front {
        // A confirmed release and network consent do not grant rights to its image.
        if (!frontRightsVerified) throw ProviderFailure(Block.RIGHTS)
        val (source, body) = fetch(confirmed.release, group = false)
        val bytes = body.use {
            if (it.contentType()?.toString()?.substringBefore(';') !in setOf("image/jpeg", "image/png"))
                throw ProviderFailure(Block.MALFORMED)
            it.bytes()
        }
        validateFront(bytes)
        return Front(confirmed.release, bytes, source)
    }

    suspend fun groupLead(group: String): String? {
        val raw = fetch(group, group = true).second.use { it.string() }
        return try {
            val data = GsonBuilder().setStrictness(Strictness.STRICT).create().fromJson(raw, JsonObject::class.java)
            val release = data["release"]?.asString ?: return null
            release.substringAfterLast('/').takeIf { it.matches(mbid) &&
                release.substringAfter("://") == "musicbrainz.org/release/$it" }
        } catch (_: RuntimeException) {
            throw ProviderFailure(Block.MALFORMED)
        }
    }

    private suspend fun fetch(id: String, group: Boolean): Pair<String, ResponseBody> {
        require(id.matches(mbid))
        val generation = NetworkClient.revision
        val path = if (group) "release-group/$id" else "release/$id/front-500"
        var url = "https://coverartarchive.org/$path".toHttpUrl()
        var image: String? = null
        repeat(4) {
            currentCoroutineContext().ensureActive()
            if (generation != NetworkClient.revision) throw ProviderFailure(Block.DISABLED)
            val response = api.get(url.toString())
            if (response.isSuccessful) {
                val body = response.body() ?: throw ProviderFailure(Block.MALFORMED)
                if (generation == NetworkClient.revision) return url.toString() to body
                body.close()
                throw ProviderFailure(Block.DISABLED)
            }
            response.errorBody()?.close()
            val next = response.headers()["Location"]?.let(url::resolve) ?: throw ProviderFailure(Block.DESTINATION)
            val name = next.pathSegments.last()
            val valid = if (group) name == "index.json" else name.matches(Regex("mbid-$id-[0-9]+-500[.](jpg|png)"))
            if (!next.isHttps || !next.archiveHost() || next.query != null || next.fragment != null ||
                next.pathSegments.dropLast(1).lastOrNull() != "mbid-$id" || !valid ||
                (image != null && image != name)) throw ProviderFailure(Block.DESTINATION)
            image = name
            url = next
        }
        throw ProviderFailure(Block.DESTINATION)
    }
}
