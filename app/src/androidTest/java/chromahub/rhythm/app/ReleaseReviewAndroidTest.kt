package chromahub.rhythm.app

import android.graphics.Bitmap
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.unit.LayoutDirection
import chromahub.rhythm.app.core.domain.scan.Decision
import chromahub.rhythm.app.core.domain.scan.Review
import chromahub.rhythm.app.features.local.data.database.entity.SongEntity
import chromahub.rhythm.app.network.*
import chromahub.rhythm.app.shared.presentation.components.bottomsheets.FieldComparison
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import java.io.ByteArrayOutputStream

private const val release = "20000000-0000-4000-8000-000000000002"
private const val track = "30000000-0000-4000-8000-000000000003"
private const val recording = "40000000-0000-4000-8000-000000000004"
internal val fixtureEdition = Edition(recording, release, null, track, "پیوند", emptyList(),
    listOf(Credit(track, "A", " با همکاری ", emptyList()), Credit(recording, "ب", "", emptyList())),
    "Collection", listOf(Credit(release, "Various Artists", "", emptyList())), "IR", "Mix", "2018-05", "2001",
    2, 3, "03", 180000, listOf("Hip-Hop"), listOf("Recording tag"), 1000)

internal fun fixtureFront(width: Int = 24): Front {
    val data = ByteArrayOutputStream()
    Bitmap.createBitmap(width, 24, Bitmap.Config.ARGB_8888).apply {
        eraseColor(android.graphics.Color.BLUE)
        check(compress(Bitmap.CompressFormat.PNG, 100, data))
        recycle()
    }
    return Front(release, data.toByteArray(), "https://archive.org/download/mbid-$release/mbid-$release-42-500.png")
}

class ReleaseReviewAndroidTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test fun rtlComparisonOffersIndependentAccessibleChoices() {
        val song = SongEntity("key", "Example", "Artist", "Album", "1", 180000, "file:///fixture",
            null, 0, 0, null, 0, 0, null, null, null, null, null)
        val review = Review(fixtureEdition, fixtureEdition.compare(song, listOf(fixtureEdition)), null, song.id, 1, 1)
        var saved = emptyMap<Field, Decision>()
        compose.setContent {
            CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl) {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    FieldComparison(review, null, true) { saved = it }
                }
            }
        }
        compose.onNodeWithText("پیوند").performScrollTo().assertIsDisplayed()
        for (name in listOf("Title · Accept", "Album · Keep", "Genres · Reject")) {
            compose.onNodeWithContentDescription(name).performScrollTo().performClick().assertIsSelected()
        }
        compose.onNodeWithContentDescription("Disc · Defer").assertIsSelected()
        compose.onNodeWithText("Save field choices").performScrollTo().performClick()
        compose.runOnIdle {
            assertEquals(mapOf(Field.TITLE to Decision.ACCEPT, Field.ALBUM to Decision.KEEP,
                Field.GENRE to Decision.REJECT), saved)
        }
    }

    @Test fun confirmedFrontFollowsOnlyPinnedHttpsThumbnailAndRejectsDamagedBytes() {
        val valid = fixtureFront()
        var body = valid.bytes
        val seen = mutableListOf<String>()
        val client = ProviderAccess({ null }).client(Purpose.COVER).newBuilder().addInterceptor { chain ->
            val request = chain.request()
            seen += request.url.toString()
            val response = Response.Builder().request(request).protocol(Protocol.HTTP_1_1).message("fixture")
            if (request.url.host == "coverartarchive.org") response.code(307).header("Location", valid.source)
                .body("".toResponseBody()).build()
            else response.code(200).body(body.toResponseBody("image/png".toMediaType())).build()
        }.build()
        val covers = CoverArchive(client, frontRightsVerified = true)
        fun get() = runBlocking { covers.front(fixtureEdition) }
        assertArrayEquals(body, get().bytes)
        assertEquals(listOf("https://coverartarchive.org/release/$release/front-500", valid.source), seen)
        for (bad in listOf(valid.bytes.dropLast(4).toByteArray(), fixtureFront(501).bytes, ByteArray(MAX_FRONT_BYTES + 1))) {
            body = bad
            val failure = assertThrows(ProviderFailure::class.java) { get() }
            assertEquals(if (bad.size > MAX_FRONT_BYTES) Block.TOO_LARGE else Block.MALFORMED, failure.reason)
        }
    }
}
