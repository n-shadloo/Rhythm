package chromahub.rhythm.app.shared.presentation.screens

import chromahub.rhythm.app.shared.presentation.components.common.SmallTabAnimation
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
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
        StatsOrder.entries.forEachIndexed { index, item ->
            val title = stringResource(if (item == StatsOrder.DURATION) R.string.stats_duration else R.string.stats_plays)
            SmallTabAnimation(index = index, selectedIndex = order.ordinal, title = title,
                modifier = Modifier.padding(2.dp), unselectedColor = MaterialTheme.colorScheme.surfaceContainer,
                onClick = { select(item) }) {
                Text(title, Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                    style = MaterialTheme.typography.labelLarge)
            }
        }
    }
}

internal data class StatsReport(
    val stats: PlaybackStatsRepository.PlaybackStatsSummary,
    val previous: PlaybackStatsRepository.PlaybackStatsSummary? = null
)

@Composable
internal fun StatsResults(
    repo: PlaybackStatsRepository, period: String, order: StatsOrder,
    compare: Boolean = false, content: @Composable (StatsReport) -> Unit
) {
    var report by remember(repo, period, order) { mutableStateOf<StatsReport?>(null) }
    var failed by remember(repo, period, order) { mutableStateOf(false) }
    LaunchedEffect(repo, period, order) {
        try {
            repo.changes.collectLatest {
                val now = System.currentTimeMillis()
                val preset = StatsTimeRange.entries.find { it.name == period }
                val dates = if (preset == null) calendarDates(period, now.dateIn(repo.zone)) else null
                report = when {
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

// Material pickers represent a calendar date as midnight UTC, independent of the listening time zone.
internal fun customPeriod(start: Long?, end: Long?, today: LocalDate): String? {
    if (start == null || end == null) return null
    val value = "${LocalDate.ofEpochDay(start / 86400000L)}..${LocalDate.ofEpochDay(end / 86400000L)}"
    return value.takeIf { calendarDates(it, today) != null }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun CustomDates(period: String, today: LocalDate, dismiss: () -> Unit, apply: (String) -> Unit) {
    val dates = checkNotNull(calendarDates(period, today))
    val state = rememberDateRangePickerState(
        initialSelectedStartDateMillis = dates.first.toEpochDay() * 86400000L,
        initialSelectedEndDateMillis = dates.second.toEpochDay() * 86400000L,
        yearRange = 1900..today.year,
        selectableDates = remember(today) {
            object : SelectableDates {
                override fun isSelectableDate(utcTimeMillis: Long) = utcTimeMillis <= today.toEpochDay() * 86400000L
            }
        }
    )
    val value = customPeriod(state.selectedStartDateMillis, state.selectedEndDateMillis, today)
    DatePickerDialog(onDismissRequest = dismiss, confirmButton = {
        TextButton(enabled = value != null, onClick = { value?.let(apply) }) { Text(stringResource(android.R.string.ok)) }
    }, dismissButton = {
        TextButton(onClick = dismiss) { Text(stringResource(android.R.string.cancel)) }
    }) { DateRangePicker(state, title = { Text(stringResource(R.string.stats_custom), Modifier.padding(16.dp)) }) }
}
