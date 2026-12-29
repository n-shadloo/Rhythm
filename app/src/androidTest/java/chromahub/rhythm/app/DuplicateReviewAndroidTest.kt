package chromahub.rhythm.app

import android.net.Uri
import android.os.SystemClock
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import chromahub.rhythm.app.core.domain.scan.MergeImpact
import chromahub.rhythm.app.core.domain.scan.MergeList
import chromahub.rhythm.app.core.domain.scan.MergePreview
import chromahub.rhythm.app.features.local.data.database.PlaybackCheckpoint
import chromahub.rhythm.app.features.local.domain.library.DuplicateFinder.Copy
import chromahub.rhythm.app.features.local.domain.library.DuplicateFinder.DuplicateGroup
import chromahub.rhythm.app.shared.data.model.Song
import chromahub.rhythm.app.shared.presentation.components.bottomsheets.MergeChoices
import chromahub.rhythm.app.util.AudioQualityDetector.Comparison
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

class DuplicateReviewAndroidTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test fun approvalNeedsAnExplicitSlotAndDetailsChoice() {
        val first = Song("a", "Song", "Artist", "Album", duration = 60000, uri = Uri.EMPTY)
        val copies = listOf(Copy(first), Copy(first.copy(id = "b", title = "Other label")))
        val group = DuplicateGroup(copies, Comparison("same audio", true))
        val playlist = MergeList("Both", 4, listOf("a", "other", "b"), listOf(0, 1, 2))
        val impact = MergeImpact(mapOf("a" to (100L to 500000L), "b" to (30L to 150000L)),
            130, 650000, "proof", mapOf("list" to playlist), listOf("b"),
            PlaybackCheckpoint(1, 0, 1, null), mapOf("a" to "", "b" to "Lyrics"), null)
        val preview = MergePreview(group, impact, SystemClock.elapsedRealtime() + 300000)
        var picked = emptyMap<String, String>()
        compose.setContent {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                MergeChoices(preview, false, {}) { _, slots -> picked = slots }
            }
        }
        fun click(label: String) = compose.onNodeWithText(label).performScrollTo().performClick()
        compose.onNodeWithText("After · Song · 130 plays · 650000 ms · Favorite").performScrollTo().assertIsDisplayed()
        val approve = compose.onNodeWithText("Approve history merge")
        approve.assertIsNotEnabled()
        click("Prefer copy 2")
        click("Accept copy 1’s details")
        approve.assertIsNotEnabled()
        click("Keep position 1 · copy 1")
        approve.assertIsEnabled()
        click("Keep position 3 · copy 2")
        approve.performScrollTo().performClick()
        compose.runOnIdle { assertEquals(mapOf("list" to "b"), picked) }
    }
}
