package chromahub.rhythm.app.shared.presentation.screens

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import chromahub.rhythm.app.R
import chromahub.rhythm.app.shared.data.repository.*
import java.time.LocalDate
import java.time.format.DateTimeParseException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.collectLatest

internal enum class StatsTab(val title: Int) {
    TODAY(R.string.stats_today), WEEK(R.string.stats_last_seven), MONTH(R.string.stats_last_thirty),
    YEAR(R.string.stats_year), ALL_TIME(R.string.stats_all_time), CUSTOM(R.string.stats_custom)
}

// The route carries a rolling preset, a four-digit year or two inclusive ISO dates.
internal fun calendarDates(value: String, today: LocalDate): Pair<LocalDate, LocalDate>? {
    return try {
        if (value.length == 4 && value.all { it.isDigit() }) {
            val year = value.toIntOrNull()?.takeIf { it in 1..today.year } ?: return null
            LocalDate.of(year, 1, 1) to LocalDate.of(year, 12, 31)
        } else {
            val from = LocalDate.parse(value.substringBefore(".."))
            val through = LocalDate.parse(value.substringAfter("..", ""))
            if (from.year < 1 || from > through || through > today) null else from to through
        }
    } catch (_: DateTimeParseException) {
        null
    }
}

@Composable
internal fun DateSelector(value: String, today: LocalDate, onApply: (String) -> Unit) {
    var editing by rememberSaveable { mutableStateOf(false) }
    OutlinedButton(onClick = { editing = true }) { Text(value.replace("..", " – ")) }
    if (!editing) return
    val year = value.length == 4
    var start by rememberSaveable { mutableStateOf(value.substringBefore("..")) }
    var end by rememberSaveable { mutableStateOf(value.substringAfter("..")) }
    val input = if (year) start else "$start..$end"
    val valid = (if (year) start.length == 4 else start.length == 10 && end.length == 10) &&
        calendarDates(input, today) != null
    AlertDialog(
        onDismissRequest = { editing = false },
        title = { Text(stringResource(if (year) R.string.stats_year else R.string.stats_custom)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                OutlinedTextField(start, { start = it }, singleLine = true,
                    label = { Text(stringResource(if (year) R.string.stats_year else R.string.stats_start)) })
                if (!year) OutlinedTextField(end, { end = it }, singleLine = true,
                    label = { Text(stringResource(R.string.stats_end)) })
                if (!valid) Text(stringResource(R.string.stats_invalid, today), color = MaterialTheme.colorScheme.error)
            }
        },
        confirmButton = {
            TextButton(enabled = valid, onClick = { editing = false; onApply(input) }) {
                Text(stringResource(android.R.string.ok))
            }
        },
        dismissButton = {
            TextButton(onClick = { editing = false }) { Text(stringResource(android.R.string.cancel)) }
        }
    )
}

@Composable
internal fun OrderChips(order: StatsOrder, select: (StatsOrder) -> Unit) {
    Row {
        FilterChip(order == StatsOrder.DURATION, { select(StatsOrder.DURATION) },
            label = { Text(stringResource(R.string.stats_duration)) })
        Spacer(Modifier.width(8.dp))
        FilterChip(order == StatsOrder.PLAYS, { select(StatsOrder.PLAYS) },
            label = { Text(stringResource(R.string.stats_plays)) })
    }
}

internal data class StatsReport(
    val stats: PlaybackStatsRepository.PlaybackStatsSummary,
    val previous: PlaybackStatsRepository.PlaybackStatsSummary? = null,
    val history: List<PlaybackStatsRepository.HistoryPlay> = emptyList()
)

@Composable
internal fun StatsResults(
    repo: PlaybackStatsRepository, period: String, order: StatsOrder,
    song: String? = null, compare: Boolean = false, content: @Composable (StatsReport) -> Unit
) {
    var report by remember(repo, period, order, song) { mutableStateOf<StatsReport?>(null) }
    var failed by remember(repo, period, order, song) { mutableStateOf(false) }
    LaunchedEffect(repo, period, order, song) {
        try {
            repo.changes.collectLatest {
                val now = System.currentTimeMillis()
                val preset = StatsTimeRange.entries.find { it.name == period }
                val dates = if (preset == null) calendarDates(period, now.dateIn(repo.zone)) else null
                report = when {
                    song != null -> {
                        val window = if (dates != null) Window(dates.first.start(repo.zone),
                            minOf(now, dates.second.plusDays(1).start(repo.zone)))
                        else Window(requireNotNull(preset).resolveBounds(now, repo.zone).first, now, preset)
                        val (stats, history) = repo.songTimeline(song, window, now)
                        StatsReport(stats, history = history)
                    }
                    dates != null -> StatsReport(repo.calendar(dates.first, dates.second.plusDays(1), now, order))
                    compare -> {
                        val (stats, previous) = repo.comparison(requireNotNull(preset), now, order)
                        StatsReport(stats, previous)
                    }
                    else -> StatsReport(repo.loadSummary(requireNotNull(preset), now, order))
                }
            }
            failed = true
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            android.util.Log.e("PlaybackStats", "Unable to read history", error)
            failed = true
        }
    }
    val result = report
    when {
        failed -> Text(stringResource(R.string.history_failed))
        result == null -> CircularProgressIndicator()
        else -> content(result)
    }
}
