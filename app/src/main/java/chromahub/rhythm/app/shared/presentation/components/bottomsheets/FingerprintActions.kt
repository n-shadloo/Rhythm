package chromahub.rhythm.app.shared.presentation.components.bottomsheets

import androidx.compose.material3.FilledTonalButton
import androidx.compose.ui.Modifier
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import android.provider.MediaStore
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import chromahub.rhythm.app.R
import chromahub.rhythm.app.shared.data.model.AppSettings
import chromahub.rhythm.app.shared.data.model.Song

@Composable
internal fun FingerprintActions(song: Song, settings: AppSettings, updated: (Song) -> Unit) {
    if (song.uri.scheme != "file" && song.uri.authority != MediaStore.AUTHORITY) return
    var expanded by remember(song.id) { mutableStateOf(false) }
    FilledTonalButton(onClick = { expanded = !expanded }, modifier = Modifier.padding(top = 8.dp)) {
        Text(stringResource(R.string.playback_quality_view_full_metadata))
    }
    if (!expanded) return
    key(song.id, song.uri, song.dateModified) {
        androidx.compose.material3.Card(Modifier.fillMaxWidth().padding(top = 8.dp),
            shape = MaterialTheme.shapes.extraLarge) {
            TagActions(song, settings, updated)
            ReleaseReview(song, settings, updated)
        }
    }
}
