/*
 * SPDX-FileCopyrightText: 2024-2026 Anjishnu Nandi <https://github.com/cromaguy>
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

@file:OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)

package chromahub.rhythm.app.shared.presentation.components.bottomsheets

import android.app.Activity
import android.content.Intent
import android.os.SystemClock
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import chromahub.rhythm.app.R
import chromahub.rhythm.app.core.domain.scan.AudioChoice
import chromahub.rhythm.app.core.domain.scan.AudioUpgrades
import chromahub.rhythm.app.core.domain.scan.Retirement
import chromahub.rhythm.app.core.domain.scan.DuplicateReview
import chromahub.rhythm.app.features.local.data.database.entity.RecordingWork
import chromahub.rhythm.app.features.local.data.database.entity.WorkEffect
import chromahub.rhythm.app.core.domain.scan.DuplicateScan
import chromahub.rhythm.app.core.domain.scan.MergePreview
import chromahub.rhythm.app.features.local.data.database.RhythmDatabase
import chromahub.rhythm.app.features.local.domain.library.DuplicateFinder
import chromahub.rhythm.app.shared.data.model.AppSettings
import chromahub.rhythm.app.shared.data.model.Song
import chromahub.rhythm.app.shared.data.repository.PlaybackStatsRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
fun DuplicateTracksSheet(songs: List<Song>, onPlaySong: (Song) -> Unit, onDismiss: () -> Unit) {
    val context = LocalContext.current.applicationContext
    val db = remember { RhythmDatabase.getInstance(context) }
    val scan = remember { DuplicateScan(context, db) }
    val review = remember { DuplicateReview(context, db, AppSettings.getInstance(context),
        PlaybackStatsRepository.getInstance(context).zone) }
    val upgrades = remember { AudioUpgrades(context, db, AppSettings.getInstance(context)) }
    val scope = rememberCoroutineScope()
    var operations by remember { mutableStateOf<List<RecordingWork>>(emptyList()) }
    var targets by remember { mutableStateOf<Map<String, List<Pair<WorkEffect, String>>>>(emptyMap()) }
    var choice by remember { mutableStateOf<AudioChoice?>(null) }
    var request by remember { mutableStateOf<Retirement?>(null) }
    var dispose by remember { mutableStateOf<String?>(null) }
    val sheetState = rememberBottomSheetState(initialValue = SheetValue.Hidden,
        enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded))
    var groups by remember { mutableStateOf<List<DuplicateFinder.DuplicateGroup>>(emptyList()) }
    var applied by remember { mutableStateOf<Map<String, String>>(emptyMap()) }
    var preview by remember { mutableStateOf<MergePreview?>(null) }
    var progress by remember { mutableStateOf("") }
    var result by remember { mutableStateOf("") }
    var refresh by remember { mutableIntStateOf(0) }
    var busy by remember { mutableStateOf(false) }

    fun runReview(action: suspend () -> MergePreview?) {
        if (busy) return
        busy = true
        result = ""
        scope.launch {
            try {
                preview = withContext(Dispatchers.IO) { action() }
                if (preview == null) {
                    result = "Library updated. All files kept."
                    refresh++
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                preview = null
                result = "Review paused. Check for changed files, history or lists and remove loaded copies from playback."
                refresh++
            } finally {
                busy = false
            }
        }
    }

    fun changeAudio(action: suspend () -> Unit) {
        if (busy) return
        busy = true
        scope.launch {
            try {
                action()
                result = "Audio status updated."
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                result = "Audio change paused. Check folder access, both copies, listening history and synced playlists, then Refresh."
            } finally {
                busy = false
                refresh++
            }
        }
    }

    val folder = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        val selected = choice
        choice = null
        if (uri != null && selected != null) changeAudio {
            context.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            upgrades.activate(selected, uri)
        }
    }
    val consent = rememberLauncherForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { answer ->
        val sent = request
        request = null
        if (sent != null) changeAudio {
            upgrades.result(sent.operation, sent.subject, sent.attempt, answer.resultCode == Activity.RESULT_OK)
        }
    }
    dispose?.let { op ->
        AlertDialog(onDismissRequest = { dispose = null }, title = { Text("Discard recovery copies?") },
            text = { Text("This permanently removes the private backup of the restored audio and its sidecars.") },
            confirmButton = {
                TextButton(onClick = { dispose = null; changeAudio { upgrades.dispose(op) } }) { Text("Discard copies") }
            }, dismissButton = { TextButton(onClick = { dispose = null }) { Text("Cancel") } })
    }
    LaunchedEffect(Unit) { sheetState.expand() }
    LaunchedEffect(songs, refresh) {
        groups = emptyList()
        try {
            applied = review.applied()
            operations = upgrades.pending()
            targets = operations.associate { op ->
                val subjects = db.workDao().subjects(op.id).associateBy { it.subject }
                op.id to db.workDao().children(op.id).filter { it.name.startsWith("retire/") }.map { effect ->
                    val key = effect.name.removePrefix("retire/")
                    val asset = db.recordingDao().historicalBinding(key, subjects.getValue(key).binding)?.asset
                    effect to (asset?.path ?: "Unknown original")
                }
            }
            val ids = songs.mapTo(hashSetOf()) { it.id }
            groups = scan.scan(ids) { progress = "Checking audio · $it of ${ids.size}" }
            progress = if (groups.isEmpty()) "No candidate groups found" else "${groups.size} candidate groups"
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            progress = "Could not verify the library. Try again after Refresh."
        }
    }

    RhythmAdaptiveModalSheet(
        adaptiveType = SheetAdaptiveType.AUTO_DIALOG,
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        dragHandle = {
            BottomSheetDefaults.DragHandle(color = MaterialTheme.colorScheme.primary)
        },
        shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp),
        containerColor = MaterialTheme.colorScheme.surfaceContainer,
        modifier = Modifier
            .widthIn(max = 640.dp)
            .fillMaxWidth()
    ) {
        StandardBottomSheetHeader(
            title = stringResource(R.string.duplicate_tracks_title),
            subtitle = progress,
            visible = true
        )

        if (result.isNotBlank()) Text(result, Modifier.padding(horizontal = 24.dp))
        val list = rememberLazyListState()
        val current = preview
        AdaptiveSheetScrollContainer(lazyListState = list, modifier = Modifier.fillMaxWidth()) { end ->
            LazyColumn(state = list, modifier = Modifier.fillMaxWidth().heightIn(min = 120.dp, max = 470.dp),
                contentPadding = PaddingValues(start = 24.dp, end = 24.dp + end, bottom = 12.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)) {
                if (current != null) {
                    item {
                        MergeChoices(current, busy, onCancel = {
                            current.cancel()
                            preview = null
                        }) { preferred, slots ->
                            runReview {
                                review.approve(current, preferred, slots, keepIncumbentDetails = true)
                                null
                            }
                        }
                    }
                } else {
                    items(operations, key = { it.id }) { op ->
                        Card(Modifier.fillMaxWidth(), shape = RoundedCornerShape(24.dp)) {
                            Column(Modifier.padding(16.dp)) {
                                Text(when (op.state) {
                                    "active" -> "Preferred audio active · originals backed up"
                                    "restored" -> "Original audio restored"
                                    "interrupted" -> "Audio unchanged · backup kept. Check the original folder before discarding."
                                    else -> "Audio change pending · Refresh to check"
                                })
                                for ((effect, path) in targets[op.id].orEmpty()) {
                                    Text(path, style = MaterialTheme.typography.bodySmall)
                                    if (op.state == "active") when (effect.state) {
                                        "intent" -> Text("Waiting for Android. Refresh to check the result.")
                                        "retired" -> Text("Original removed · recovery copy kept")
                                        else -> {
                                            if (effect.state == "declined") Text("Removal declined · file kept")
                                            TextButton(enabled = !busy && request == null, onClick = {
                                                changeAudio {
                                                    val sent = upgrades.request(op.id, effect.name.removePrefix("retire/"))
                                                    request = sent
                                                    consent.launch(IntentSenderRequest.Builder(sent.sender).build())
                                                }
                                            }) { Text("Ask Android to delete this file") }
                                        }
                                    }
                                }
                                if (op.state == "active") TextButton(enabled = !busy && request == null, onClick = {
                                    changeAudio { upgrades.undo(op.id) }
                                }) { Text("Restore original audio") }
                                if (op.state in setOf("restored", "interrupted")) TextButton(enabled = !busy, onClick = {
                                    dispose = op.id
                                }) { Text("Discard recovery copies…") }
                            }
                        }
                    }
                    items(applied.entries.toList(), key = { it.key }) { (operation, title) ->
                        val incumbent by produceState<String?>(null, operation) {
                            value = db.workDao().work(operation)?.generation
                        }
                        if (incumbent == null || operations.any { it.generation == incumbent && it.state != "restored" }) return@items
                        Text("Choose the original folder to back up the files. Removal requires a separate decision.")
                        TextButton(enabled = !busy, onClick = {
                            changeAudio {
                                choice = upgrades.preferred(operation)
                                folder.launch(null)
                            }
                        }) { Text("Use preferred audio · $title") }
                        TextButton(enabled = !busy, onClick = {
                            runReview {
                                review.undo(operation)
                                null
                            }
                        }) {
                            Text("Undo history merge · $title")
                        }
                    }
                    items(groups, key = { it.copies.first().id }) { group ->
                        Card(Modifier.fillMaxWidth(), shape = RoundedCornerShape(24.dp)) {
                            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                Text(if (group.listenFirst != null) "Similar audio · compare both before deciding"
                                else group.comparison.reason, style = MaterialTheme.typography.titleSmall)
                                group.copies.forEach { copy ->
                                    val audio = copy.audio
                                    Text("${copy.song.artist} — ${copy.song.title}", style = MaterialTheme.typography.titleMedium)
                                    Text(copy.song.path ?: copy.song.uri.toString(), style = MaterialTheme.typography.bodySmall)
                                    if (audio != null) Text("${audio.codec} · ${audio.rate} Hz · ${audio.channels} ch · " +
                                        "${audio.bitsPerSecond / 1000} kbps measured" +
                                        if (audio.lossless && (audio.narrow || audio.precision < 16))
                                            " · Possible limited bandwidth or padded bits" else "")
                                    if (group.recommendedKeepId == copy.id) Text("Verified improvement")
                                    if (group.listenFirst == copy.id) Text(
                                        if (audio?.lossless == true) "Listen first · lossless format"
                                        else "Listen first · higher measured bitrate",
                                        color = MaterialTheme.colorScheme.primary)
                                    TextButton(enabled = !busy, onClick = { onPlaySong(copy.song) }) { Text("Listen") }
                                }
                                val arrival = runCatching { AudioChoice.arrival(group) }.getOrNull()
                                if (arrival != null) {
                                    Text("For a new copy without history, choose the original folder to back it up and switch audio. Both files stay on the device.")
                                    TextButton(enabled = !busy, onClick = {
                                        choice = arrival
                                        folder.launch(null)
                                    }) { Text("Use verified upgrade") }
                                }
                                if (group.comparison.equivalent) TextButton(enabled = !busy,
                                    onClick = { runReview { review.preview(group) } }) { Text("Review histories") }
                                TextButton(enabled = !busy, onClick = { groups = groups - group }) { Text("Keep separate") }
                            }
                        }
                    }
                }
            }
        }
        TextButton(enabled = !busy, onClick = onDismiss, modifier = Modifier.fillMaxWidth()) { Text("Close") }
    }
}

@Composable
internal fun MergeChoices(
    preview: MergePreview, busy: Boolean, onCancel: () -> Unit,
    onConfirm: (String, Map<String, String>) -> Unit
) {
    val impact = preview.impact
    val group = preview.group
    val incumbent = group.copies.first()
    var slots by remember(preview) { mutableStateOf(emptyMap<String, String>()) }
    var preferred by remember(preview) { mutableStateOf(group.recommendedKeepId) }
    var accept by remember(preview) { mutableStateOf(false) }
    var expired by remember(preview) { mutableStateOf(false) }
    LaunchedEffect(preview) {
        delay((preview.expires - SystemClock.elapsedRealtime()).coerceAtLeast(0))
        expired = true
    }
    DisposableEffect(preview) { onDispose { preview.cancel() } }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("Combine listening histories?", style = MaterialTheme.typography.titleMedium)
        group.copies.forEachIndexed { i, copy ->
            val (plays, ms) = impact.counts.getValue(copy.id)
            val song = copy.song
            Text("${i + 1}. ${song.title} · ${song.artist} · ${song.album} · ${song.genre.orEmpty()}")
            Text(song.path ?: song.uri.toString(), style = MaterialTheme.typography.bodySmall)
            if (song.year > 0 || !song.albumArtist.isNullOrBlank()) {
                Text(listOfNotNull(song.albumArtist, song.year.takeIf { it > 0 }).joinToString(" · "))
            }
            val added = if (song.dateAdded > 0) java.util.Date(song.dateAdded).toString() else "unknown"
            Text("$plays plays · $ms ms · Added $added" + if (copy.id in impact.favorites) " · Favorite" else "")
            impact.details.getValue(copy.id).takeIf { it.isNotEmpty() }?.let { Text(it) }
            if (group.recommendedKeepId == copy.id) Text("Preferred file · verified improvement")
            if (group.recommendedKeepId == null) TextButton(onClick = { preferred = copy.id }) {
                Text(if (preferred == copy.id) "Preferred copy ✓" else "Prefer copy ${i + 1}")
            }
        }
        Text("After · ${incumbent.song.title} · ${impact.counts.values.sumOf { it.first }} plays · " +
            "${impact.counts.values.sumOf { it.second }} ms" +
            if (impact.favorites.any { it in impact.ids }) " · Favorite" else "")
        Text("Library unchanged · ${impact.libraryPlays} plays · ${impact.libraryMs} ms. " +
            "Listening dates and ${impact.occurrences.size} queue occurrences stay in order.")
        for ((id, playlist) in impact.playlists) {
            Text(playlist.name, style = MaterialTheme.typography.titleSmall)
            playlist.members.forEachIndexed { index, key ->
                if (key in impact.ids) {
                    val number = group.copies.indexOfFirst { it.id == key } + 1
                    if (id in impact.shared) {
                        TextButton(onClick = { slots = slots + (id to key) }) {
                            Text("Keep position ${index + 1} · copy $number" + if (slots[id] == key) " ✓" else "")
                        }
                    } else Text("Position ${index + 1} · copy $number")
                }
            }
        }
        Text("Copy 1 stays active with its added date, credits, artwork and settings. " +
            "Other edits and attachments stay with their original copies for undo. " +
            "A preferred file requires a separate switch. No files will be removed.")
        TextButton(onClick = { accept = !accept }) {
            Text(if (accept) "Keep copy 1’s details ✓" else "Accept copy 1’s details")
        }
        val conflict = impact.conflict
        Text(conflict ?: if (expired) "Review expired. Reopen to check again."
            else "Approval expires in five minutes or when the reviewed data changes.")
        Button(enabled = !busy && !expired && conflict == null && accept && preferred != null &&
            slots.keys == impact.shared.keys, onClick = { onConfirm(checkNotNull(preferred), slots) }) {
            Text("Approve history merge")
        }
        TextButton(enabled = !busy, onClick = onCancel) { Text("Cancel and keep separate") }
    }
}
