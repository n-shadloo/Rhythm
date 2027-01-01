package chromahub.rhythm.app.shared.presentation.screens.settings

import chromahub.rhythm.app.ui.theme.RhythmTheme
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.ui.text.font.FontWeight
import android.content.Context
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedSecureTextField
import androidx.compose.material3.Surface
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import chromahub.rhythm.app.R
import chromahub.rhythm.app.shared.presentation.screens.HistoryReview
import chromahub.rhythm.app.core.domain.backup.RestoreSession
import chromahub.rhythm.app.core.domain.backup.officialGaps
import chromahub.rhythm.app.core.domain.backup.countRecords
import chromahub.rhythm.app.features.local.data.database.RhythmDatabase
import chromahub.rhythm.app.features.local.presentation.viewmodel.MusicViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.UUID
import kotlin.system.exitProcess

@Composable
internal fun RestoreDialog(model: MusicViewModel, dismiss: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    AlertDialog(
        onDismissRequest = { if (!busy) dismiss() },
        title = { Text(stringResource(R.string.restore_review)) },
        text = { Text(stringResource(R.string.restore_close_detail)) },
        confirmButton = {
            Button(enabled = !busy, onClick = {
                busy = true
                scope.launch {
                    if (model.prepareRestore()) exitProcess(0)
                    Toast.makeText(context, R.string.restore_busy, Toast.LENGTH_LONG).show()
                    busy = false
                }
            }) { Text(stringResource(R.string.restore_close)) }
        },
        dismissButton = {
            TextButton(enabled = !busy, onClick = dismiss) { Text(stringResource(R.string.ui_cancel)) }
        }
    )
}

internal suspend fun RestoreSession.summary(context: Context, selectedMessage: Int = R.string.restore_selected): Pair<String, Boolean> {
    val state = state()
    val message = when (state.checkpoint) {
        "legacy" -> R.string.restore_legacy
        "overlap" -> R.string.restore_overlap
        "active" -> selectedMessage
        "original" -> R.string.restore_choose
        else -> R.string.restore_interrupted
    }
    val details = if (state.active == null) "" else selected { scope, db ->
        val songs = db.openHelper.readableDatabase.query("SELECT count(*) FROM songs").use {
            check(it.moveToFirst())
            it.getLong(0)
        }
        val settings = scope.getSharedPreferences("rhythm_preferences", 0).all.size
        val files = scope.filesDir.walkTopDown().count { it.isFile }
        val summary = context.getString(R.string.restore_counts, songs, db.listeningStatsDao().getSpanCount(),
            db.playlistDao().getAllPlaylists().size, settings, files)
        val gaps = db.officialGaps()
        val slots = db.playlistDao().getAllPlaylists().flatMap { db.playlistDao().getSongIdsForPlaylist(it.id) }
        val history = scope.filesDir.resolve("playback_history.json")
        val events = if (history.isFile) countRecords(history.bufferedReader()) else 0L
        summary + context.getString(R.string.restore_history_slots, events, slots.size, slots.count { it in gaps })
    }
    return context.getString(message) + details to (state.active != null)
}

// No player ViewModel, settings singleton, scan, provider session or history
// backfill is constructed here. The imported library stays sealed for setup.
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun RestoreScreen() {
    val context = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    val password = remember { TextFieldState() }
    var message by remember { mutableStateOf("") }
    var ready by remember { mutableStateOf(false) }
    var legacy by remember { mutableStateOf(false) }
    var reviewing by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }

    fun run(exit: Boolean = false, operation: suspend RestoreSession.() -> Unit) {
        busy = true
        ready = false
        scope.launch {
            try {
                val result = withContext(Dispatchers.IO) {
                    RestoreSession(context, RhythmDatabase.getInstance(context)).use {
                        it.operation()
                        if (exit) null else it.summary(context) to (it.state().checkpoint == "legacy")
                    }
                }
                if (result == null) {
                    val directory = RestoreSession.directory(context)
                    check(directory.renameTo(directory.resolveSibling("previous-${UUID.randomUUID()}")))
                    exitProcess(0)
                }
                message = result.first.first
                ready = result.first.second
                legacy = result.second
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                message = context.getString(R.string.snapshot_error)
            } finally {
                busy = false
            }
        }
    }

    LaunchedEffect(Unit) { run {} }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) run { restore(uri, password.text.toString()) }
    }
    val destination = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
        if (uri != null) run {
            export(uri, password.text.toString())
            withContext(Dispatchers.Main) {
                Toast.makeText(context, R.string.settings_backup_created, Toast.LENGTH_LONG).show()
            }
        }
    }
    RhythmTheme {
        Surface(Modifier.fillMaxSize()) {
            Column(
                Modifier.safeDrawingPadding().verticalScroll(rememberScrollState()).padding(24.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp)
            ) {
                Text(stringResource(R.string.restore_review), style = MaterialTheme.typography.headlineLarge, fontWeight = FontWeight.Bold)
                Text(stringResource(R.string.restore_paused))
                Surface(Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.extraLarge,
                    color = MaterialTheme.colorScheme.surfaceContainer) {
                    Text(if (busy) stringResource(R.string.restore_checking) else message, Modifier.padding(20.dp))
                }
                OutlinedSecureTextField(state = password, modifier = Modifier.fillMaxWidth(),
                            shape = MaterialTheme.shapes.large, enabled = !busy,
                    label = { Text(stringResource(R.string.backup_passphrase_label)) })
                Button(modifier = Modifier.fillMaxWidth(), enabled = !busy, onClick = { picker.launch(arrayOf("*/*")) }) {
                    Text(stringResource(R.string.settings_restore_file))
                }
                if (legacy && !busy) {
                    TextButton(onClick = { reviewing = true }) { Text(stringResource(R.string.history_review)) }
                    if (reviewing) HistoryReview(
                        load = { RestoreSession(context, RhythmDatabase.getInstance(context)).use { it.legacyHistory() } },
                        dismiss = { reviewing = false }
                    )
                }
                if (ready) {
                    Button(modifier = Modifier.fillMaxWidth(), enabled = !busy && password.text.isNotBlank(), onClick = {
                        destination.launch("Rhythm-${System.currentTimeMillis()}.rhythm-personal")
                    }) { Text(stringResource(R.string.snapshot_export)) }
                }
                TextButton(enabled = !busy, onClick = { run {} }) { Text(stringResource(R.string.restore_recheck)) }
                TextButton(enabled = !busy, onClick = { run(exit = true) { rollback() } }) {
                    Text(stringResource(R.string.restore_return))
                }
            }
        }
    }
}
