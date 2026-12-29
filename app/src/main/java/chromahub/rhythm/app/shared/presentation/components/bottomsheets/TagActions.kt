package chromahub.rhythm.app.shared.presentation.components.bottomsheets

import android.app.Activity
import android.net.Uri
import android.os.Environment
import android.provider.DocumentsContract
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import chromahub.rhythm.app.R
import chromahub.rhythm.app.core.domain.scan.MediaScanEngine
import chromahub.rhythm.app.features.local.data.database.RhythmDatabase
import chromahub.rhythm.app.features.local.data.database.entity.toSong
import chromahub.rhythm.app.shared.data.model.AppSettings
import chromahub.rhythm.app.shared.data.model.Song
import chromahub.rhythm.app.util.SongMetadataWriteBack
import chromahub.rhythm.app.util.TagPreview
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.withLock
import java.io.File

@Composable
internal fun TagActions(song: Song, settings: AppSettings, updated: (Song) -> Unit) {
    var show by remember { mutableStateOf(false) }
    TextButton(onClick = { show = true }) { Text(stringResource(R.string.tag_review)) }
    if (!show) return
    val app = LocalContext.current.applicationContext
    val db = remember { RhythmDatabase.getInstance(app) }
    val scope = rememberCoroutineScope()
    val writer = remember { SongMetadataWriteBack(app, db, settings) }
    var input by remember { mutableStateOf<TagPreview?>(null) }
    var selected by remember { mutableStateOf(emptySet<String>()) }
    var directory by remember { mutableStateOf<Uri?>(null) }
    var busy by remember { mutableStateOf(false) }
    var awaitingConsent by remember { mutableStateOf(false) }
    var message by remember { mutableIntStateOf(0) }
    fun run(block: suspend () -> Unit) {
        busy = true
        scope.launch {
            try {
                block()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                input = null
                message = R.string.tag_unavailable
            } finally {
                busy = awaitingConsent
            }
        }
    }

    LaunchedEffect(song.id) {
        run {
            withContext(Dispatchers.IO) { MediaScanEngine.scanLock.withLock { writer.recover() } }
            input = writer.preview(song.id)
            if (input == null) message = R.string.tag_no_fields
        }
    }

    suspend fun finish() {
        val preview = checkNotNull(input)
        when (preview.work?.state) {
            null -> writer.publish(preview, checkNotNull(directory), selected)
            "restored" -> writer.dispose(preview)
            else -> writer.restore(preview, checkNotNull(directory))
        }
        input = null
        message = R.string.tag_verified
        db.recordingDao().recording(song.id)?.let { updated(it.song.toSong()) }
    }

    fun denied() {
        directory = null
        busy = false
        input = null
        message = R.string.tag_denied
    }

    val consent = rememberLauncherForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) {
        val expected = awaitingConsent
        awaitingConsent = false
        if (expected && it.resultCode == Activity.RESULT_OK && input != null && directory != null) run { finish() }
        else denied()
    }
    val folder = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { tree ->
        if (tree == null || input == null) denied() else run {
            directory = tree
            val sender = writer.permission(checkNotNull(input))
            if (sender == null) finish() else {
                consent.launch(IntentSenderRequest.Builder(sender).build())
                awaitingConsent = true
            }
        }
    }
    val preview = input
    val state = preview?.work?.state
    AlertDialog(
        onDismissRequest = { if (!busy) show = false },
        title = { Text(stringResource(R.string.tag_review)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                if (busy) LinearProgressIndicator()
                if (message != 0) Text(stringResource(message))
                if (preview != null) {
                    Text(stringResource(when (state) {
                        null -> R.string.tag_opt_in
                        "restored" -> R.string.tag_disposal
                        else -> R.string.tag_recovery
                    }))
                    Text(File(checkNotNull(preview.live.path)).name)
                    preview.fields.forEach { (field, value) ->
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            if (state == null) Checkbox(field in selected, enabled = !busy,
                                onCheckedChange = { selected = if (it) selected + field else selected - field })
                            Text("$field · $value")
                        }
                    }
                }
            }
        },
        confirmButton = {
            if (preview != null) TextButton(enabled = !busy && (state != null || selected.isNotEmpty()), onClick = {
                if (state == "restored") run { finish() } else {
                    val parent = File(checkNotNull(preview.live.path)).parentFile!!
                    val id = "primary:" + parent.relativeTo(Environment.getExternalStorageDirectory()).invariantSeparatorsPath
                    busy = true
                    folder.launch(DocumentsContract.buildDocumentUri("com.android.externalstorage.documents", id))
                }
            }) {
                Text(stringResource(when (state) {
                    null -> R.string.tag_write
                    "restored" -> R.string.tag_dispose
                    else -> R.string.tag_restore
                }))
            }
        },
        dismissButton = {
            TextButton(enabled = !busy, onClick = { show = false }) { Text(stringResource(R.string.action_cancel)) }
        }
    )
}
