package chromahub.rhythm.app

import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.room.Room
import androidx.test.platform.app.InstrumentationRegistry
import chromahub.rhythm.app.features.local.data.database.RhythmDatabase
import chromahub.rhythm.app.shared.data.repository.HistoryIndex
import chromahub.rhythm.app.shared.data.repository.HistoryInput
import chromahub.rhythm.app.shared.presentation.screens.HistoryReview
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

class HistoryReviewAndroidTest {
    @get:Rule val compose = createComposeRule()

    @Test fun decisionsChangeOnlyTheDisplayedBatchAndCanBeUndone() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        val db = Room.inMemoryDatabaseBuilder(app, RhythmDatabase::class.java).build()
        try {
            val input = HistoryInput("library")
            input.add("json", """{"songId":"a","timestamp":10000,"durationMs":4000}""")
            input.add("json", """{"songId":"a","timestamp":20000,"durationMs":4000}""")
            input.add("span", """{"songId":"a","id":8,"startedAtMs":6000,"endedAtMs":10000,"durationMs":4000,"completed":false}""", "8")
            input.add("engagement", """{"songId":"a","playCount":1,"totalPlayDurationMs":4000,"lastPlayedAtMs":10000}""", "a")
            val report = input.result("fixture", 30000, "UTC", "fixture")
            val dao = db.historyDao()
            runBlocking {
                dao.insert(report.batch)
                dao.preserve(report.rows)
                dao.indexOccurrences(report.occurrences)
                dao.indexIntervals(report.intervals)
                dao.indexBalances(report.balances)
            }
            val index = HistoryIndex(db)
            compose.setContent { HistoryReview(index::reports, index::decide) {} }
            fun click(id: Int, rows: Int, revision: Int) {
                val text = app.getString(id)
                compose.waitUntil(10000) {
                    compose.onAllNodes(hasScrollToIndexAction()).fetchSemanticsNodes().isNotEmpty() &&
                        compose.onAllNodes(hasText(app.getString(R.string.restore_checking))).fetchSemanticsNodes().isEmpty()
                }
                compose.onNode(hasScrollToIndexAction()).performScrollToNode(hasText(text))
                compose.onNodeWithText(text).performClick()
                compose.waitUntil(10000) { runBlocking { dao.decisions("library").size == revision } }
                compose.waitUntil(10000) { compose.onAllNodes(hasText(text)).fetchSemanticsNodes().isEmpty() }
                val current = runBlocking { index.reports().single() }
                assertEquals(rows, current.reviewedMirror().size)
                assertEquals(report.rows, current.rows)
                assertEquals(report.baseline, current.baseline)
            }
            click(R.string.history_reject, 1, 1)
            click(R.string.history_undo, 1, 2)
            click(R.string.history_approve, 2, 3)
            click(R.string.history_undo, 1, 4)
        } finally {
            db.close()
        }
    }
}
