package chromahub.rhythm.app.shared.presentation.components.bottomsheets

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringArrayResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import chromahub.rhythm.app.R
import chromahub.rhythm.app.core.domain.scan.*
import chromahub.rhythm.app.features.local.data.database.RhythmDatabase
import chromahub.rhythm.app.features.local.data.database.entity.toSong
import chromahub.rhythm.app.network.*
import chromahub.rhythm.app.shared.data.model.AppSettings
import chromahub.rhythm.app.shared.data.model.Song
import chromahub.rhythm.app.shared.data.repository.PlaybackStatsRepository
import coil.compose.AsyncImage
import kotlinx.coroutines.*

@Composable
internal fun ReleaseReview(song: Song, settings: AppSettings, updated: (Song) -> Unit) {
    var open by remember { mutableStateOf(false) }
    TextButton(onClick = { open = true }) { Text(stringResource(R.string.release_review)) }
    if (!open) return
    val context = LocalContext.current
    val resources = LocalResources.current
    val db = remember { RhythmDatabase.getInstance(context) }
    val scope = rememberCoroutineScope()
    var work by remember { mutableStateOf<Job?>(null) }
    var message by remember { mutableStateOf("") }
    var target by remember { mutableStateOf<ReviewTarget?>(null) }
    var review by remember { mutableStateOf<Review?>(null) }
    var front by remember { mutableStateOf<Front?>(null) }
    var history by remember { mutableStateOf("") }

    fun run(action: suspend () -> Unit) {
        if (work != null) return
        work = scope.launch {
            message = ""
            try {
                action()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: ProviderFailure) {
                message = if (failure.retryMs > 0) {
                    val seconds = (failure.retryMs + 999) / 1000
                    resources.getQuantityString(R.plurals.release_retry, seconds.toInt(), seconds)
                } else context.getString(R.string.release_blocked, failure.reason.name)
            } catch (_: Exception) {
                message = context.getString(R.string.release_error)
            } finally {
                work = null
            }
        }
    }

    suspend fun load() {
        val current = checkNotNull(db.reviewTarget(context, song.id))
        val pending = current.state.pending
        val digest = pending?.offers?.find { it.field == Field.FRONT }?.proposed
        front = if (digest == null) null else withContext(Dispatchers.IO) {
            Front(pending.edition.release, checkNotNull(db.recordingDao().front(digest)).bytes(),
                checkNotNull(pending.coverSource))
        }
        target = current
        review = pending
    }

    LaunchedEffect(song.id) {
        run {
            load()
            PlaybackStatsRepository.getInstance(context).getSongPlaybackStats(song.id)?.let {
                history = resources.getQuantityString(R.plurals.release_history, it.playCount.toInt(),
                    it.playCount, it.totalDurationMs)
            }
        }
    }

    suspend fun valid(input: ReviewTarget): Boolean {
        if (input.binding != null && CurrentAsset(context, db).resolve(song.id, input.binding) == input.song.toSong() &&
            db.reviewTarget(context, song.id) == input) return true
        target = null
        message = context.getString(R.string.release_stale)
        return false
    }

    fun close() {
        work?.cancel()
        open = false
    }
    Dialog(onDismissRequest = ::close) {
        Surface(shape = MaterialTheme.shapes.large) {
            Column(Modifier.padding(16.dp)) {
                Text(stringResource(R.string.release_review), Modifier.semantics { heading() },
                    style = MaterialTheme.typography.titleLarge)
                if (work != null) LinearProgressIndicator(Modifier.fillMaxWidth())
                if (message.isNotEmpty()) Text(message, Modifier.semantics { liveRegion = LiveRegionMode.Polite })
                val input = target
                val comparison = review
                key(comparison?.edition?.track, input?.record?.revision) {
                    Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(stringResource(R.string.release_scope))
                        if (history.isNotEmpty()) Text(history)
                        if (input != null) {
                            val fields = stringArrayResource(R.array.release_fields)
                            val locked = input.state.locked + if (input.manualArt) setOf(Field.FRONT) else emptySet()
                            if (locked.isNotEmpty()) Text(stringResource(R.string.release_protected,
                                locked.joinToString { fields[it.ordinal] }))
                            if (input.state.undo != null) TextButton(enabled = work == null, onClick = {
                                run {
                                    if (valid(input)) {
                                        check(db.undoReview(context, settings, input))
                                        load()
                                        updated(checkNotNull(target).song.toSong())
                                        message = context.getString(R.string.release_undone)
                                    }
                                }
                            }) { Text(stringResource(R.string.release_undo)) }
                            if (comparison != null) {
                                EditionLabel(comparison.edition)
                                FieldComparison(comparison, front, work == null) { choices ->
                                    run {
                                        if (valid(input)) {
                                            check(db.decide(context, settings, input, comparison, choices, front))
                                            load()
                                            updated(checkNotNull(target).song.toSong())
                                            message = context.getString(R.string.release_saved)
                                        }
                                    }
                                }
                            }
                        }
                        Text(stringResource(R.string.release_credit), style = MaterialTheme.typography.bodySmall)
                    }
                }
                TextButton(onClick = ::close) { Text(stringResource(R.string.release_close)) }
            }
        }
    }
}

@Composable
private fun EditionLabel(edition: Edition) {
    Text(edition.title, style = MaterialTheme.typography.titleMedium)
    Text(edition.artists.joinToString("") { it.name + it.join })
    Text(listOfNotNull(edition.album, edition.edition, edition.country, edition.date).joinToString(" · "))
    Text(stringResource(R.string.release_layout, edition.disc, edition.position))
    edition.firstDate?.let { Text(stringResource(R.string.release_original, it)) }
    Text(edition.release, style = MaterialTheme.typography.bodySmall)
    Text(edition.sources.joinToString(" · "), style = MaterialTheme.typography.bodySmall)
}

@Composable
internal fun FieldComparison(review: Review, front: Front?, enabled: Boolean, save: (Map<Field, Decision>) -> Unit) {
    var choices by remember(review.edition.track) { mutableStateOf(emptyMap<Field, Decision>()) }
    val fields = stringArrayResource(R.array.release_fields)
    val actions = stringArrayResource(R.array.release_actions)
    Text(stringResource(R.string.release_help))
    for (offer in review.offers) {
        val field = offer.field
        val label = fields[field.ordinal]
        HorizontalDivider()
        Text(label, Modifier.semantics { heading() }, style = MaterialTheme.typography.titleMedium)
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            for (old in listOf(true, false)) Column(Modifier.weight(1f)) {
                val side = stringResource(if (old) R.string.release_current else R.string.release_new)
                Text(side, color = MaterialTheme.colorScheme.primary)
                if (field == Field.FRONT) {
                    AsyncImage(if (old) offer.current else front?.bytes, "$label · $side",
                        Modifier.fillMaxWidth().aspectRatio(1f))
                } else Text(if (old) offer.current ?: "—" else offer.proposed)
            }
        }
        Text(offer.source, style = MaterialTheme.typography.bodySmall)
        Text(stringResource(R.string.release_points, offer.score, offer.evidence.joinToString(" · ")))
        if (offer.conflicts.isNotEmpty()) Text(stringResource(R.string.release_conflict,
            offer.conflicts.joinToString(" · ")), color = MaterialTheme.colorScheme.error)
        if (offer.alternatives.isNotEmpty()) Text(stringResource(R.string.release_alternatives,
            offer.alternatives.joinToString(" · ")))
        if (offer.preserve) Text(stringResource(R.string.release_script))
        FlowRow(Modifier.selectableGroup()) {
            for (choice in Decision.entries) {
                if (choice == Decision.ACCEPT && offer.preserve) continue
                val name = actions[choice.ordinal]
                val selected = (choices[field] ?: Decision.DEFER) == choice
                Row(Modifier.heightIn(min = 48.dp).selectable(selected, enabled, Role.RadioButton) {
                    choices = choices + (field to choice)
                }.semantics { contentDescription = "$label · $name" }.padding(end = 12.dp),
                    verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                    RadioButton(selected, null, enabled = enabled)
                    Text(name)
                }
            }
        }
    }
    if (review.offers.isNotEmpty()) Button(enabled = enabled, onClick = { save(choices) }) {
        Text(stringResource(R.string.release_apply))
    }
}
