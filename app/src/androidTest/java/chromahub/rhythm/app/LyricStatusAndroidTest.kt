package chromahub.rhythm.app

import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.LayoutDirection
import chromahub.rhythm.app.shared.data.model.LyricOutcome
import chromahub.rhythm.app.shared.data.model.LyricsData
import chromahub.rhythm.app.shared.presentation.components.lyrics.RhythmPlayerLyricsPanel
import chromahub.rhythm.app.shared.presentation.components.lyrics.filterPlainLyricsByPreference
import chromahub.rhythm.app.features.local.presentation.viewmodel.lyricKey
import chromahub.rhythm.app.shared.data.model.AppSettings
import chromahub.rhythm.app.shared.data.model.Song
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

class LyricStatusAndroidTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test fun rtlRetryAndReviewRemainAccessibleAfterActivityRecreation() {
        var retry = 0
        var review = 0
        val data = LyricsData.unavailable(LyricOutcome.THROTTLED)
        repeat(2) { index ->
            if (index > 0) compose.activityRule.scenario.recreate()
            compose.activityRule.scenario.onActivity { activity ->
                activity.setContent {
                    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl) {
                        RhythmPlayerLyricsPanel(data, false, false, 0, null,
                            textSizeMultiplier = 1f, onRetryLyrics = { retry++ },
                            onShowLyricsEditor = { review++ }, showTranslation = false,
                            showRomanization = false, textAlignment = TextAlign.Start)
                    }
                }
            }
            compose.onNodeWithText(compose.activity.getString(R.string.lookup_throttled)).assertIsDisplayed()
            compose.onNodeWithText(compose.activity.getString(R.string.updates_retry)).performClick()
            compose.onNodeWithText(compose.activity.getString(R.string.lyrics_editor_short)).performClick()
            compose.runOnIdle {
                assertEquals(index + 1, retry)
                assertEquals(index + 1, review)
            }
        }
    }

    @Test fun staleCurrentSongCannotPublishAfterTrackEditionOrSourceChange() {
        val settings = AppSettings(compose.activity, setup = true)
        val song = Song("fixture", "آزمون", "کیان", "Album", duration = 60000, uri = android.net.Uri.EMPTY)
        val pending = song.lyricKey(settings)
        for (current in listOf(song.copy(id = "next"), song.copy(artist = "Kian"), song.copy(albumId = "live"),
            song.copy(trackNumber = 2), song.copy(duration = 70000), song.copy(dateModified = song.dateModified + 1),
            song.copy(uri = android.net.Uri.parse("content://fixture/2")))) {
            assertNotEquals(pending, current.lyricKey(settings))
        }
        assertEquals(pending, song.copy(artworkUri = android.net.Uri.EMPTY).lyricKey(settings))
    }

    @Test fun translationAndRomanizationSwitchesPreserveOriginal() {
        val mixed = "آزمون\n(Test)\n[Azmoon]"
        assertEquals("آزمون", filterPlainLyricsByPreference(mixed, false, false))
        assertEquals("آزمون\n[Azmoon]", filterPlainLyricsByPreference(mixed, false, true))
        assertEquals(mixed, filterPlainLyricsByPreference(mixed, true, true))
    }
}
