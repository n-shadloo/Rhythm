package chromahub.rhythm.app.shared.presentation.screens

import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Surface
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import chromahub.rhythm.app.R
import chromahub.rhythm.app.shared.data.repository.HistoryComparison
import chromahub.rhythm.app.shared.data.repository.HistoryRepair
import chromahub.rhythm.app.shared.data.repository.HistoryTotal
import com.google.gson.JsonParser
import java.time.Instant
import java.time.ZoneId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun HistoryReview(
    load: suspend () -> List<HistoryComparison>,
    decide: (suspend (HistoryRepair, String) -> Unit)? = null,
    dismiss: () -> Unit
) {
    var reports by remember { mutableStateOf<List<HistoryComparison>?>(null) }
    var failed by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(true) }
    val scope = rememberCoroutineScope()
    suspend fun refresh(change: suspend () -> Unit = {}) {
        try {
            reports = withContext(Dispatchers.IO) {
                change()
                load()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            failed = true
        } finally {
            busy = false
        }
    }
    LaunchedEffect(Unit) { refresh() }
    AlertDialog(
        onDismissRequest = dismiss,
        properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn),
        title = { Text(stringResource(R.string.history_review)) },
        confirmButton = { TextButton(onClick = dismiss) { Text(stringResource(R.string.history_done)) } },
        text = {
            LazyColumn(Modifier.fillMaxWidth().heightIn(max = 520.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                when {
                    failed -> item { Text(stringResource(R.string.history_failed)) }
                    reports == null -> item { Text(stringResource(R.string.restore_checking)) }
                    reports!!.isEmpty() -> item { Text(stringResource(R.string.history_empty)) }
                    else -> {
                        item { Text(stringResource(R.string.history_scope)) }
                        for (report in reports.orEmpty()) {
                            item {
                                Surface(Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.large,
                                    color = MaterialTheme.colorScheme.surfaceContainerHighest) {
                                    Text(report.description(), Modifier.padding(16.dp), style = MaterialTheme.typography.bodyMedium)
                                }
                            }
                            if (decide != null) for (repair in report.repairs) {
                                item {
                                    HorizontalDivider()
                                    Text(stringResource(R.string.history_cause, repair.key, repair.proof.take(12)),
                                        style = MaterialTheme.typography.titleSmall)
                                    Text(stringResource(R.string.history_numbers, repair.before.label(),
                                        repair.proposed.label(), repair.reviewed.label()))
                                }
                                items(repair.missing) { row ->
                                    val data = JsonParser.parseString(row.raw).asJsonObject
                                    val end = data["timestamp"].asLong
                                    val start = end - data["durationMs"].asLong
                                    val zone = ZoneId.of(report.batch.zone)
                                    Text(stringResource(R.string.history_row, row.ordinal,
                                        Instant.ofEpochMilli(start).atZone(zone).toLocalDate(),
                                        Instant.ofEpochMilli(end - 1).atZone(zone).toLocalDate(), end,
                                        data["songTitle"]?.toString() ?: "?", data["genre"]?.toString() ?: "?"))
                                }
                                item {
                                    DecisionButtons(repair, !busy) { action ->
                                        busy = true
                                        scope.launch { refresh { decide(repair, action) } }
                                    }
                                }
                            }
                            items(report.balances) { balance ->
                                Text(stringResource(R.string.history_balance, balance.store, balance.subject,
                                    balance.plays ?: "?", balance.durationMs ?: "?", balance.undatedPlays ?: "?",
                                    balance.undatedMs ?: "?"))
                            }
                            items(report.counters) {
                                Text("${it.store} · ${it.sourceKey}\n${it.raw}", maxLines = 6,
                                    overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                            }
                        }
                    }
                }
            }
        }
    )
}

@Composable
private fun DecisionButtons(repair: HistoryRepair, enabled: Boolean, onClick: (String) -> Unit) {
    val decision = repair.decision?.decision
    if (decision == "approve" || decision == "reject") {
        Column {
            Text(stringResource(if (decision == "approve") R.string.history_approved else R.string.history_rejected))
            TextButton(enabled = enabled, onClick = { onClick("undo") }) { Text(stringResource(R.string.history_undo)) }
        }
    } else {
        Row {
            TextButton(enabled = enabled, onClick = { onClick("reject") }) { Text(stringResource(R.string.history_reject)) }
            TextButton(enabled = enabled, onClick = { onClick("approve") }) { Text(stringResource(R.string.history_approve)) }
        }
    }
}

@Composable
private fun HistoryTotal.label() = stringResource(R.string.history_total, plays, ms)

@Composable
internal fun HistoryComparison.description(): String {
    val source = if (batch.batch == "library") stringResource(R.string.history_library) else batch.batch
    val cutoff = batch.cutoff?.let { Instant.ofEpochMilli(it).toString() } ?: "?"
    val lineage = if (batch.lineage == null) stringResource(R.string.history_unknown) else batch.lineage
    return stringResource(R.string.history_coverage, source, cutoff, batch.zone ?: "?", lineage,
        json.count, json.ms ?: "?", json.uncertain, spans.count, spans.ms ?: "?", spans.uncertain,
        engagements.size, counters.size, mirrors, occurrences.size, roomOnly, unresolved,
        baseline.label(), batch.coverage, jsonOnly)
}
