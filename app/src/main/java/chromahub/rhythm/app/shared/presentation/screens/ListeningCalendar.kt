package chromahub.rhythm.app.shared.presentation.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import chromahub.rhythm.app.R
import chromahub.rhythm.app.shared.data.repository.PlaybackStatsRepository.Coverage
import chromahub.rhythm.app.shared.data.repository.PlaybackStatsRepository.TimelineEntry
import java.time.LocalDate
import java.time.YearMonth
import java.time.temporal.ChronoUnit

@Composable
internal fun ListeningCalendar(days: List<TimelineEntry>) {
    if (days.isEmpty()) return
    val first = LocalDate.parse(days.first().label)
    val last = LocalDate.parse(days.last().label)
    var selected by rememberSaveable { mutableStateOf<String?>(null) }
    var expanded by rememberSaveable { mutableStateOf(false) }
    val month = selected?.let(YearMonth::parse)?.coerceIn(YearMonth.from(first), YearMonth.from(last))
        ?: YearMonth.from(last)
    val start = maxOf(month.atDay(1), first)
    val end = minOf(month.atEndOfMonth(), last)
    val offset = ChronoUnit.DAYS.between(first, start).toInt()
    val visible = days.subList(offset, offset + end.dayOfMonth - start.dayOfMonth + 1)
    val peak = visible.maxOf { it.totalDurationMs }.coerceAtLeast(1)
    val colors = MaterialTheme.colorScheme
    val labels = visible.map { day ->
        val amount = metrics(day.playCount, "${day.totalDurationMs} ms")
        day.label + " · " + when (day.coverage) {
            Coverage.MISSING -> stringResource(R.string.stats_missing)
            Coverage.PARTIAL -> stringResource(R.string.stats_incomplete) + " · " + amount
            Coverage.COMPLETE -> amount
        }
    }

    ElevatedCard(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(stringResource(R.string.stats_trend), style = MaterialTheme.typography.titleMedium)
            Text("$start – $end")
            if (first < start || end < last) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    TextButton(enabled = first < start, onClick = { selected = month.minusMonths(1).toString() }) {
                        Text(stringResource(R.string.stats_earlier))
                    }
                    TextButton(enabled = end < last, onClick = { selected = month.plusMonths(1).toString() }) {
                        Text(stringResource(R.string.stats_later))
                    }
                }
            }
            Row(Modifier.fillMaxWidth().height(88.dp), horizontalArrangement = Arrangement.spacedBy(2.dp),
                verticalAlignment = Alignment.Bottom) {
                visible.forEach { day ->
                    val fraction = day.totalDurationMs.toFloat() / peak
                    val missing = day.coverage == Coverage.MISSING
                    Box(Modifier.weight(1f).height(if (fraction == 0f) 2.dp else maxOf(4.dp, 88.dp * fraction))
                        .background(if (missing) colors.surfaceContainer else if (fraction == 0f) colors.outline else colors.primary))
                }
            }
            Text(stringResource(R.string.stats_heatmap), style = MaterialTheme.typography.titleSmall)
            val leading = start.dayOfWeek.ordinal
            repeat((leading + visible.size + 6) / 7) { week ->
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    repeat(7) { weekday ->
                        val index = week * 7 + weekday - leading
                        val day = visible.getOrNull(index)
                        if (day == null) Spacer(Modifier.weight(1f))
                        else {
                            val missing = day.coverage == Coverage.MISSING
                            val fraction = day.totalDurationMs.toFloat() / peak
                            val color = when {
                                missing -> colors.surfaceContainer
                                fraction == 0f -> colors.surfaceVariant
                                else -> colors.primary.copy(alpha = 0.25f + fraction * 0.75f)
                            }
                            Box(Modifier.weight(1f).clip(RoundedCornerShape(6.dp)).background(color)
                                .semantics { contentDescription = labels[index] }.padding(vertical = 6.dp),
                                contentAlignment = Alignment.Center) {
                                Text(if (missing) "–" else (start.dayOfMonth + index).toString(),
                                    color = if (fraction > 0.45f) colors.onPrimary else colors.onSurface,
                                    style = MaterialTheme.typography.labelSmall)
                            }
                        }
                    }
                }
            }
            Text(stringResource(R.string.stats_legend), style = MaterialTheme.typography.bodySmall)
            TextButton(onClick = { expanded = !expanded }) { Text(stringResource(R.string.stats_values)) }
            if (expanded) labels.forEach { Text(it, style = MaterialTheme.typography.bodySmall) }
        }
    }
}
