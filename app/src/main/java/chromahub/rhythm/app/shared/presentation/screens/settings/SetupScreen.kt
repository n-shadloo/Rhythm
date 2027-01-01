package chromahub.rhythm.app.shared.presentation.screens.settings

import chromahub.rhythm.app.ui.theme.RhythmTheme
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.ui.text.font.FontWeight
import android.app.Application
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Settings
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
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedSecureTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import chromahub.rhythm.app.R
import chromahub.rhythm.app.core.domain.scan.RecordingWorker
import chromahub.rhythm.app.core.domain.scan.SetupStopped
import chromahub.rhythm.app.core.domain.backup.RestoreGeneration
import chromahub.rhythm.app.core.domain.backup.RestoreSession
import chromahub.rhythm.app.core.domain.backup.SetupProgress
import chromahub.rhythm.app.core.domain.backup.SetupRun
import chromahub.rhythm.app.core.domain.backup.audioPermission
import chromahub.rhythm.app.core.domain.backup.installedRun
import chromahub.rhythm.app.core.domain.backup.finished
import chromahub.rhythm.app.core.domain.backup.offer
import chromahub.rhythm.app.features.local.data.database.RhythmDatabase
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal data class SetupUi(
    val busy: Boolean = true,
    val message: String = "",
    val imported: Boolean = false,
    val blocked: Boolean = false,
    val running: Boolean = false,
    val progress: SetupProgress? = null,
    val review: Boolean = false,
    val accept: Boolean = false,
    val ready: SetupRun? = null,
    val canPause: Boolean = false
)

internal class SetupModel(application: Application) : AndroidViewModel(application) {
    private val app = application
    val ui = MutableStateFlow(SetupUi())

    private companion object {
        val operations = Mutex()
    }

    init { operate() }

    fun operate(uri: Uri? = null, password: String = "", start: Boolean = false,
                keep: String? = null, reset: Boolean = false,
                deferAnalysis: Boolean = false) {
        ui.value = SetupUi()
        viewModelScope.launch(Dispatchers.IO) {
            operations.withLock {
                try {
                    RestoreSession.directory(app).mkdirs()
                    RecordingWorker.awaitSetup(app, start, keep, deferAnalysis, waiting = {
                        ui.value = ui.value.copy(canPause = true)
                    }) {
                        ui.value = SetupUi(progress = it, running = true, canPause = true)
                    }
                    val original = RhythmDatabase.openLibrary(app)
                    try {
                        RestoreSession(app, original).use { session ->
                            val dao = session.catalog.setup()
                            if (reset) session.rollback()
                            if (uri != null) session.restore(uri, password)
                            val run = dao.run()
                            if (run?.published != null) check(installedRun(app) == run)
                            val state = session.state()
                            val jobs = dao.jobs()
                            val held = jobs.firstOrNull { it.outcome in setOf("review", "offline", "rights") }
                            val done = jobs.count { it.finished }
                            val offer = held?.offer()
                            val message = when {
                                held?.name == "duplicates" -> app.getString(R.string.setup_duplicates, held.detail)
                                offer != null -> app.getString(R.string.setup_offers, offer.edition.album,
                                    offer.offers.joinToString("\n") {
                                        "${it.field} · ${it.current.orEmpty()} → ${it.proposed}" +
                                            if (it.preserve) app.getString(R.string.setup_protected) else ""
                                    })
                                held?.outcome == "rights" -> app.getString(R.string.lookup_rights)
                                held != null -> app.getString(if (held.outcome == "review") R.string.setup_review else R.string.setup_offline)
                                run?.published != null -> app.getString(R.string.setup_complete,
                                    jobs.count { it.outcome == "no-match" }, jobs.count { it.outcome == "kept" },
                                    jobs.count { it.outcome == "unsupported" }) +
                                    if (jobs.any { it.outcome == "deferred" }) "\n" + app.getString(R.string.setup_deferred) else ""
                                run != null -> app.getString(R.string.setup_count, done, jobs.size - done)
                                else -> session.summary(app, R.string.setup_selected).first
                            }
                            ui.value = SetupUi(false, message, state.active != null, state.pending != null,
                                run != null, progress = held?.let {
                                    val id = it.name.substringAfter('/')
                                    val title = if (run?.source == null) original.songDao().getSongById(id)?.title
                                    else RestoreGeneration(
                                        app, RestoreSession.directory(app).resolve(run.id)
                                    ).read { db -> db.songDao().getSongById(id)?.title }
                                    SetupProgress(it.name, done, jobs.size, title)
                                }, review = held != null, accept = offer?.offers?.any { !it.preserve } == true,
                                ready = run?.takeIf { it.published != null })
                        }
                    } finally { original.close() }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    val message = when {
                        e is ClassCastException -> R.string.setup_types
                        uri != null -> R.string.snapshot_error
                        else -> R.string.setup_problem
                    }
                    ui.value = ui.value.copy(busy = false, blocked = true, running = start,
                        message = app.getString(message) + if (e is SetupStopped) "\n[${e.code}]" else "")
                }
            }
        }
    }
}

private fun phase(job: String) = when (job.substringBefore('/')) {
    "source" -> R.string.setup_source
    "scan" -> R.string.setup_scan
    "quality", "identify", "duplicates" -> R.string.setup_quality
    "export" -> R.string.setup_documents
    "queue", "effects" -> R.string.setup_references
    "lookups" -> R.string.setup_lookups
    "cover" -> R.string.setup_art
    "audio" -> R.string.setup_audio_job
    "art" -> R.string.setup_art
    "review" -> R.string.release_review
    "lyrics" -> R.string.setup_lyrics
    "artists" -> R.string.setup_artists
    "history" -> R.string.setup_history
    "playlists" -> R.string.setup_playlists
    "references" -> R.string.setup_references
    "preferences" -> R.string.setup_preferences
    else -> R.string.setup_verify
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun SetupScreen(open: (SetupRun) -> Unit) {
    val context = LocalContext.current
    val model = viewModel<SetupModel>()
    val ui by model.ui.collectAsState()
    val password = remember { TextFieldState() }
    var access by remember { mutableStateOf(false) }
    LifecycleResumeEffect(Unit) {
        access = context.checkSelfPermission(audioPermission) == PackageManager.PERMISSION_GRANTED
        onPauseOrDispose {}
    }
    val grant = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { access = it }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) model.operate(uri, password.text.toString())
    }
    RhythmTheme {
        Surface(Modifier.fillMaxSize()) {
            Column(Modifier.safeDrawingPadding().verticalScroll(rememberScrollState()).padding(24.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp)) {
                Text(stringResource(R.string.setup_heading), Modifier.semantics { heading() },
                    style = MaterialTheme.typography.headlineLarge, fontWeight = FontWeight.Bold)
                Surface(Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.extraLarge,
                    color = MaterialTheme.colorScheme.surfaceContainer) {
                    Column(Modifier.padding(20.dp).semantics { liveRegion = LiveRegionMode.Polite },
                        verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        ui.progress?.let {
                            Text(stringResource(phase(it.job)), style = MaterialTheme.typography.titleMedium)
                            if (it.total > 0) androidx.compose.material3.LinearProgressIndicator(
                                progress = { it.done.toFloat() / it.total }, modifier = Modifier.fillMaxWidth())
                            it.title?.let { title -> Text(title) }
                            Text(stringResource(R.string.setup_count, it.done, it.total - it.done))
                        }
                        if (ui.message.isNotEmpty()) Text(ui.message)
                        else if (ui.progress == null) Text(stringResource(R.string.restore_checking))
                    }
                }
                val ready = ui.ready
                if (ready != null) {
                    Button(modifier = Modifier.fillMaxWidth(), onClick = { open(ready) }) { Text(stringResource(R.string.setup_open)) }
                } else if (ui.busy && ui.canPause) {
                    TextButton(onClick = { RecordingWorker.pauseSetup(context) }) {
                        Text(stringResource(R.string.setup_pause))
                    }
                } else if (!ui.busy) {
                    if (!access) {
                        Text(stringResource(R.string.setup_access))
                        Button(modifier = Modifier.fillMaxWidth(), onClick = { grant.launch(audioPermission) }) { Text(stringResource(R.string.setup_audio)) }
                        TextButton(onClick = {
                            context.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                                Uri.fromParts("package", context.packageName, null)))
                        }) { Text(stringResource(R.string.setup_settings)) }
                    }
                    if (!ui.running) {
                        Text(stringResource(R.string.setup_local))
                        Text(stringResource(R.string.setup_local_only))
                    }
                    if (!ui.blocked || ui.running) {
                        Button(modifier = Modifier.fillMaxWidth(), enabled = access, onClick = { model.operate(start = true) }) {
                            Text(stringResource(when {
                                ui.running -> R.string.setup_resume
                                ui.imported -> R.string.setup_import
                                else -> R.string.setup_fresh
                            }))
                        }
                    }
                    if (ui.imported && !ui.running && !ui.blocked) {
                        Text(stringResource(R.string.setup_defer_detail))
                        Button(modifier = Modifier.fillMaxWidth(), enabled = access, onClick = { model.operate(start = true, deferAnalysis = true) }) {
                            Text(stringResource(R.string.setup_defer))
                        }
                    }
                    if (ui.accept) {
                        Button(modifier = Modifier.fillMaxWidth(), enabled = access, onClick = {
                            model.operate(start = true, keep = "accept/${ui.progress?.job}")
                        }) { Text(stringResource(R.string.setup_accept)) }
                    }
                    if (ui.review) {
                        Button(modifier = Modifier.fillMaxWidth(), enabled = access, onClick = {
                            model.operate(start = true, keep = ui.progress?.job)
                        }) { Text(stringResource(when (ui.progress?.job?.substringBefore('/')) {
                            "duplicates" -> R.string.setup_separate
                            "review" -> R.string.setup_keep_tags
                            else -> R.string.setup_keep
                        })) }
                    }
                    if (!ui.running && !ui.imported) {
                        OutlinedSecureTextField(state = password, modifier = Modifier.fillMaxWidth(),
                            shape = MaterialTheme.shapes.large,
                            label = { Text(stringResource(R.string.backup_passphrase_label)) })
                        Button(modifier = Modifier.fillMaxWidth(), onClick = { picker.launch(arrayOf("*/*")) }) {
                            Text(stringResource(R.string.settings_restore_file))
                        }
                    }
                    if (ui.blocked || ui.imported || ui.running) {
                        TextButton(onClick = {
                            password.edit { replace(0, length, "") }
                            model.operate(reset = true)
                        }) {
                            Text(stringResource(R.string.setup_reset))
                        }
                    }
                }
            }
        }
    }
}
