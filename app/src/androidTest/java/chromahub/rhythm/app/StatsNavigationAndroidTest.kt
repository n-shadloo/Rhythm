package chromahub.rhythm.app

import android.content.pm.ActivityInfo
import android.content.res.Configuration
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.navigation.NavHostController
import androidx.navigation.compose.*
import androidx.room.Room
import androidx.test.platform.app.InstrumentationRegistry
import chromahub.rhythm.app.features.local.data.database.RhythmDatabase
import chromahub.rhythm.app.features.local.presentation.navigation.statsDetail
import chromahub.rhythm.app.shared.data.model.AppSettings
import chromahub.rhythm.app.shared.data.repository.*
import chromahub.rhythm.app.shared.presentation.screens.*
import java.time.LocalDate
import java.time.ZoneOffset
import chromahub.rhythm.app.shared.data.model.Song
import org.junit.Assert.assertEquals
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test

class StatsNavigationAndroidTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val app = InstrumentationRegistry.getInstrumentation().targetContext
    private val db = Room.inMemoryDatabaseBuilder(app, RhythmDatabase::class.java).build()
    private val repo = PlaybackStatsRepository(StatsStore(app, db, ZoneOffset.UTC))
    private val period = "2024-02-28..2024-03-01"
    private lateinit var nav: NavHostController

    @Before fun seed() = runBlocking {
        val input = HistoryInput("cutover")
        for (i in 100..201) {
            val ms = if (i == 201) 9000 else 5000
            input.add("json", """{"songId":"song/$i?&+","timestamp":1709164810000,"durationMs":$ms,
                "songTitle":"Track $i","artistName":"Artist $i","albumName":"Album $i","genre":"Style $i"}""")
        }
        val report = input.result("fixture", 1709251200000, "UTC", "fixture")
        with(db.historyDao()) {
            insert(report.batch)
            preserve(report.rows)
            indexOccurrences(report.occurrences)
            indexIntervals(report.intervals)
        }
    }

    @After fun close() = db.close()

    private fun await(matcher: SemanticsMatcher) {
        compose.waitUntil(15000) { compose.onAllNodes(matcher).fetchSemanticsNodes().size == 1 }
    }

    @Composable
    private fun Fixture() {
        val controller = rememberNavController()
        nav = controller
        NavHost(controller, "overview") {
            composable("overview") {
                var category by rememberSaveable { mutableStateOf(CategoryDimension.SONG) }
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    StatsResults(repo, period, StatsOrder.DURATION) {
                        CategoryMetricsSection(it.stats, category, { next -> category = next }, true,
                            { selected -> controller.openStats(selected, period, StatsOrder.DURATION) })
                    }
                }
            }
            statsDetail(controller, repo, AppSettings.getInstance(app))
        }
    }

    @Test fun originalOverviewKeepsTheMusicAndDropsDiagnosticLabels() {
        assertEquals(StatsTab.TODAY, overviewRanges.first())
        assertEquals(listOf(StatsTab.TODAY, StatsTab.WEEK, StatsTab.MONTH, StatsTab.YEAR, StatsTab.ALL_TIME, StatsTab.CUSTOM), overviewRanges)
        val data = runBlocking { repo.year(2024) }
        compose.setContent {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                ListeningOverviewCard(data, null, true)
                OverviewCategories(data, emptyList(), true) { }
            }
        }
        await(hasText("Track 103"))
        compose.onNodeWithText("Track 104").assertDoesNotExist()
        for (text in listOf("Days covered", "Partial history", " ms", "Available", "See all", "Album artists"))
            compose.onAllNodes(hasText(text, substring = true)).assertCountEquals(0)
        compose.onNodeWithText("Artists").performScrollTo().performClick()
        await(hasText(app.getString(R.string.settings_top_artists)))
        compose.onNodeWithText("Albums").performScrollTo().performClick()
        await(hasText("Top Albums"))
        compose.onAllNodes(hasScrollToIndexAction())[0].performScrollToIndex(3)
        compose.onNodeWithText("Genres").performScrollTo().performClick()
        await(hasText("Top Genres"))
    }

    @Test fun seeMoreFromStandardOverviewKeepsThePeriodAndLoadsTheLastRank() {
        compose.setContent {
            val controller = rememberNavController()
            nav = controller
            NavHost(controller, "overview") {
                composable("overview") {
                    Column(Modifier.verticalScroll(rememberScrollState())) {
                        StatsResults(repo, period, StatsOrder.DURATION) {
                            OverviewCategories(it.stats, emptyList(), true, open = { category ->
                                controller.openStats(category, period, StatsOrder.DURATION)
                            })
                        }
                    }
                }
                statsDetail(controller, repo, AppSettings.getInstance(app))
            }
        }
        await(hasText("Track 103"))
        compose.onNodeWithText("Track 104").assertDoesNotExist()
        compose.onNodeWithText("See more").performScrollTo().performClick()
        await(hasTestTag("stats-list"))
        compose.onNodeWithTag("stats-list").performScrollToIndex(101)
        await(hasContentDescription("Rank 102") and hasText("Track 200"))
        compose.onNodeWithText("Track 200").assertHasNoClickAction()
        compose.onNodeWithText("2024-02-28 – 2024-03-01").assertExists()
        compose.runOnIdle { nav.popBackStack() }
        await(hasText("See more"))
        compose.onNodeWithText("Artists").performScrollTo().performClick()
        await(hasText(app.getString(R.string.settings_top_artists)))
        compose.onNodeWithText("See more").performScrollTo().performClick()
        await(hasTestTag("stats-list"))
        compose.onNodeWithText(app.getString(CategoryDimension.ARTIST.title)).assertExists()
    }

    @Test fun previewOpensAllRanks() {
        fun attach(activity: ComponentActivity) = activity.setContent { Fixture() }
        compose.activityRule.scenario.onActivity { attach(it) }
        await(hasText("Track 103"))
        compose.onNodeWithText("Track 104").assertDoesNotExist()
        compose.onNodeWithText("See all").performClick()
        await(hasTestTag("stats-list"))
        fun rank(number: Int, label: String) {
            compose.onNodeWithTag("stats-list").performScrollToIndex(number - 1)
            await(hasText(label) and hasContentDescription("Rank $number"))
            compose.onNodeWithText(label).assertIsDisplayed()
        }
        rank(6, "Track 104")
        rank(51, "Track 149")
        rank(102, "Track 200")
        compose.onNodeWithText("Plays").performClick()
        await(hasText("Plays") and isSelected())
        rank(51, "Track 149")
        compose.onNodeWithText("Track 149").assertHasNoClickAction().performTouchInput { click() }
        compose.waitForIdle()
        compose.onNodeWithTag("stats-list").assertExists()
        compose.onNodeWithText("2024-02-28 – 2024-03-01").assertExists()
        await(hasText("Track 149") and hasContentDescription("Rank 51"))
        compose.onNodeWithText("Plays").assertIsSelected()
        val before = compose.activity
        val landscape = before.resources.configuration.orientation != Configuration.ORIENTATION_LANDSCAPE
        compose.runOnUiThread {
            before.requestedOrientation = if (landscape) ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
                else ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
        }
        compose.waitUntil(15000) { before.isDestroyed }
        compose.activityRule.scenario.onActivity {
            check((it.resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE) == landscape)
            attach(it)
        }
        compose.waitForIdle()
        await(hasText("Track 149"))
        compose.onNodeWithText("Plays").assertIsSelected()
        compose.runOnIdle { nav.popBackStack() }
        await(hasText("See all"))
    }

    @Test fun allCategoriesOnNarrowRtlScreenWithLargeType() {
        compose.setContent {
            CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl,
                LocalDensity provides Density(LocalDensity.current.density, 1.7f)) {
                Box(Modifier.width(320.dp)) { Fixture() }
            }
        }
        for ((index, category) in CategoryDimension.entries.withIndex()) {
            val label = app.getString(category.title)
            await(hasText("See all"))
            compose.onNode(hasScrollToIndexAction()).performScrollToIndex(index)
            compose.onNodeWithText(label).performClick()
            compose.onNodeWithText("See all").performScrollTo().performClick()
            await(hasTestTag("stats-list"))
            compose.onNodeWithContentDescription("Rank 1").assertIsDisplayed()
            compose.runOnIdle { nav.popBackStack() }
            await(hasText(app.getString(R.string.stats_top_dimension, label)))
        }
    }

    @Test fun rapidFiltersAndCalendarTextDistinguishMissingFromZero() {
        val selection = mutableStateOf(period)
        compose.setContent {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                StatsResults(repo, selection.value, StatsOrder.DURATION) {
                    Text("Total ${it.stats.totalDurationMs}")
                    ListeningCalendar(it.stats.daily)
                }
            }
        }
        await(hasText("Total 9000"))
        for (filter in listOf("2024", "TODAY", "WEEK", "MONTH", "ALL_TIME", "2024-03-01..2024-03-01")) {
            compose.runOnUiThread { selection.value = filter }
            compose.mainClock.advanceTimeByFrame()
        }
        await(hasText("Total 0"))
        compose.onNodeWithText("Listening time by day").assertDoesNotExist()
        compose.onNodeWithText("Daily totals").performScrollTo().performClick()
        await(hasText("2024-03-01 · 0 plays · 0 min"))
        compose.runOnUiThread { selection.value = period }
        await(hasText("Total 9000"))
        compose.onNodeWithText("Earlier").performScrollTo().performClick()
        await(hasContentDescription("2024-02-28 · No coverage"))
        compose.onNodeWithContentDescription("2024-02-29 · Partial · 102 plays · 9 s").assertExists()
    }

    @Test fun saveExcludesUnavailableRowsWithoutFillingFromSixth() = runBlocking {
        val stats = repo.year(2024)
        val library = stats.topSongs.drop(1).associate { row ->
            row.key to Song(row.key, row.title, row.artist, "", duration = 5000, uri = android.net.Uri.EMPTY)
        }
        assertEquals(listOf("Track 100", "Track 101", "Track 102", "Track 103"),
            stats.previewSongs(library).map { it.title })
    }

    @Test fun customDatesPreserveInclusiveUtcDays() {
        val start = LocalDate.of(2024, 2, 29)
        val end = start.plusDays(1)
        val today = end.plusDays(1)
        val early = start.toEpochDay() * 86400000L
        val late = end.toEpochDay() * 86400000L
        assertEquals("$start..$end", customPeriod(early, late, today))
        assertEquals("$start..$start", customPeriod(early, early, today))
        assertEquals(null, customPeriod(late, early, today))
        assertEquals(null, customPeriod(null, late, today))
        assertEquals(null, customPeriod(early, late + 172800000L, today))
    }

    @Test fun invalidCalendarInputCannotBeApplied() {
        compose.setContent {
            var value by remember { mutableStateOf(period) }
            DateSelector(value, LocalDate.of(2024, 3, 1)) { value = it }
        }
        compose.onNodeWithText("2024-02-28 – 2024-03-01").performClick()
        val ok = app.getString(android.R.string.ok)
        val start = compose.onAllNodes(hasSetTextAction())[0]
        start.performTextReplacement("2023-02-29")
        compose.onNodeWithText(ok).assertIsNotEnabled()
        start.performTextReplacement("2024-02-29")
        compose.onNodeWithText(ok).assertIsEnabled().performClick()
        compose.onNodeWithText("2024-02-29 – 2024-03-01").assertExists()
    }
}
