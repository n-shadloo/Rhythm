package chromahub.rhythm.app

import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.net.Uri
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.unit.LayoutDirection
import chromahub.rhythm.app.features.local.data.database.entity.SongArtistEntity
import chromahub.rhythm.app.features.local.presentation.screens.QueuePickerContent
import chromahub.rhythm.app.infrastructure.service.player.QueueCatalog
import chromahub.rhythm.app.infrastructure.service.player.QueueFilters
import chromahub.rhythm.app.shared.data.model.Song
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

class TemporaryQueuePickerTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test fun rtlSearchSelectionRotationAndCanceledReplacement() {
        val song = Song("a", "آهنگ", "باران", "آلبوم", duration = 5000, uri = Uri.EMPTY)
        val catalog = QueueCatalog(listOf(song, song.copy(id = "b")),
            listOf("a", "b").map { SongArtistEntity(it, "باران", false) }, setOf("a"), emptySet())
        var draft by mutableStateOf(QueueFilters())
        var applied = 0
        var canceled = false
        fun attach(activity: ComponentActivity) = activity.setContent {
            CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl) {
                QueuePickerContent(catalog, draft, "ARTISTS", false, true, catalog.match(draft),
                    true, { draft = it }, { canceled = true }) { applied++ }
            }
        }
        compose.activityRule.scenario.onActivity { attach(it) }
        compose.onNodeWithText("Play").assertIsNotEnabled()
        compose.onNode(hasSetTextAction()).performTextInput("بار")
        compose.onNodeWithText("باران").performScrollTo().performClick()
        compose.onNodeWithText("Playable 1 · Unavailable 1").assertExists()
        compose.onNodeWithText("Play").performClick()
        compose.onNodeWithText("Replace the current queue?").assertExists()
        compose.onAllNodesWithText("Cancel").onLast().performClick()
        compose.onNodeWithText("Replace the current queue?").assertDoesNotExist()
        val before = compose.activity
        val landscape = before.resources.configuration.orientation != Configuration.ORIENTATION_LANDSCAPE
        compose.runOnUiThread {
            before.requestedOrientation = if (landscape) ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
                else ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
        }
        compose.waitUntil(15000) { before.isDestroyed }
        compose.activityRule.scenario.onActivity { attach(it) }
        compose.onNodeWithText("Playable 1 · Unavailable 1").assertExists()
        compose.onNodeWithText("باران").performScrollTo().assertIsOn()
        compose.onNodeWithText("Cancel").performClick()
        compose.runOnIdle {
            assertTrue(canceled)
            assertEquals(0, applied)
        }
    }
}
