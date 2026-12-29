package chromahub.rhythm.app.shared.presentation.components.bottomsheets

import android.provider.MediaStore
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import chromahub.rhythm.app.R
import chromahub.rhythm.app.core.domain.scan.AudioFingerprint
import chromahub.rhythm.app.core.domain.scan.LocalFingerprints
import chromahub.rhythm.app.network.AcoustIdEvidence
import chromahub.rhythm.app.network.Block
import chromahub.rhythm.app.network.NetworkClient
import chromahub.rhythm.app.network.ProviderFailure
import chromahub.rhythm.app.network.ProviderSettings
import chromahub.rhythm.app.shared.data.model.AppSettings
import chromahub.rhythm.app.shared.data.model.Song
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun FingerprintActions(song: Song, settings: AppSettings, updated: (Song) -> Unit) {
    if (song.uri.scheme != "file" && song.uri.authority != MediaStore.AUTHORITY) return
    val context = LocalContext.current
    val enabled by settings.integrationsEnabled.collectAsState()
    val choices by settings.providers.choices.collectAsState()
    val allowed = enabled && ProviderSettings.ACOUSTID in choices
    key(song.id, song.uri) { TagActions(song, settings, updated) }
    key(song.id, song.uri, song.dateModified) {
        val scope = rememberCoroutineScope()
        var work by remember { mutableStateOf<Job?>(null) }
        var fingerprint by remember { mutableStateOf<AudioFingerprint?>(null) }
        var evidence by remember(allowed) { mutableStateOf<AcoustIdEvidence?>(null) }
        var message by remember(allowed) { mutableStateOf<String?>(null) }

        fun start(online: Boolean) {
            work = scope.launch {
                message = null
                evidence = null
                try {
                    val input = LocalFingerprints.read(context, song)
                    if (input == null || online && input !== fingerprint) {
                        fingerprint = null
                        message = context.getString(R.string.fingerprint_unavailable)
                    } else if (online) {
                        val response = withContext(Dispatchers.IO) { NetworkClient.acoustId.lookup(input) }
                        if (LocalFingerprints.read(context, song) === input) evidence = response
                        else {
                            fingerprint = null
                            message = context.getString(R.string.fingerprint_unavailable)
                        }
                    } else fingerprint = input
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: ProviderFailure) {
                    message = when (failure.reason) {
                        Block.DISABLED -> context.getString(R.string.acoustid_disabled)
                        Block.CREDENTIAL -> context.getString(R.string.acoustid_credentials)
                        Block.QUOTA -> context.getString(R.string.acoustid_quota, (failure.retryMs + 999) / 1000)
                        Block.OFFLINE, Block.CONNECTION, Block.CHARGING -> context.getString(R.string.acoustid_connection)
                        else -> context.getString(R.string.acoustid_failed)
                    }
                } catch (_: Exception) {
                    message = context.getString(if (online) R.string.acoustid_failed else R.string.fingerprint_unavailable)
                } finally {
                    work = null
                }
            }
        }

        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            ReleaseReview(song, settings, evidence, updated)
            fingerprint?.let { Text(stringResource(R.string.fingerprint_ready, it.durationMs / 1000)) }
            when {
                work != null -> {
                    LinearProgressIndicator()
                    TextButton(onClick = { work?.cancel() }) { Text(stringResource(R.string.action_cancel)) }
                }
                fingerprint == null -> TextButton(onClick = { start(false) }) { Text(stringResource(R.string.fingerprint_local)) }
                !allowed -> Text(stringResource(R.string.acoustid_disabled))
                else -> TextButton(onClick = { start(true) }) { Text(stringResource(R.string.acoustid_lookup)) }
            }
            message?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            evidence?.let { result ->
                Text(stringResource(if (result.hits.isEmpty()) R.string.acoustid_empty else R.string.acoustid_candidates))
                for (hit in result.hits) {
                    Text(stringResource(R.string.acoustid_hit, hit.trackId, hit.score.toString()))
                    if (hit.recordingIds.isEmpty()) Text(stringResource(R.string.acoustid_unmapped))
                    for (id in hit.recordingIds) Text(stringResource(R.string.acoustid_recording, id))
                }
            }
        }
    }
}
