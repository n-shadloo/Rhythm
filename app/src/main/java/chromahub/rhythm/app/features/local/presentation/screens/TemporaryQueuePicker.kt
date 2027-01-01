package chromahub.rhythm.app.features.local.presentation.screens

import chromahub.rhythm.app.shared.presentation.components.common.SmallTabAnimation
import chromahub.rhythm.app.shared.presentation.components.bottomsheets.RhythmAdaptiveModalSheet
import chromahub.rhythm.app.shared.presentation.components.bottomsheets.StandardBottomSheetHeader
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import chromahub.rhythm.app.R
import chromahub.rhythm.app.util.windowScreenHeightDp
import chromahub.rhythm.app.core.domain.scan.CurrentAsset
import chromahub.rhythm.app.features.local.data.database.RhythmDatabase
import chromahub.rhythm.app.features.local.presentation.viewmodel.MusicViewModel
import chromahub.rhythm.app.infrastructure.service.player.QueueCatalog
import chromahub.rhythm.app.infrastructure.service.player.QueueFilters
import chromahub.rhythm.app.infrastructure.service.player.QueueMatches
import chromahub.rhythm.app.infrastructure.service.player.Release
import chromahub.rhythm.app.infrastructure.service.player.queueCatalog
import chromahub.rhythm.app.infrastructure.service.player.queueTables
import chromahub.rhythm.app.infrastructure.service.player.readable
import chromahub.rhythm.app.shared.data.model.AppSettings
import chromahub.rhythm.app.shared.presentation.components.icons.Icon
import chromahub.rhythm.app.shared.presentation.components.icons.RhythmIcons
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.withContext

@Composable
internal fun QueuePickerButton(open: () -> Unit) {
    IconButton(onClick = open) {
        Icon(imageVector = RhythmIcons.Queue, contentDescription = stringResource(R.string.temporary_queue))
    }
}

@Composable
internal fun TemporaryQueuePicker(viewModel: MusicViewModel) {
    val holder = viewModel.queueStateHolder
    val exit by holder.exit.collectAsState()
    if (exit != null) QueueConfirmation(R.string.temporary_queue_exit, R.string.temporary_queue_leave,
        { holder.exit.value = null }, viewModel::leaveTemporaryQueue)

    val state by holder.draft.collectAsState()
    val draft = state ?: return
    val context = LocalContext.current.applicationContext
    val settings = remember { AppSettings.getInstance(context) }
    val db = remember { RhythmDatabase.getInstance(context) }
    val local by viewModel.filteredSongs.collectAsState()
    val queue by viewModel.currentQueue.collectAsState()
    val split by settings.artistSeparatorEnabled.collectAsState()
    val catalog by produceState<QueueCatalog?>(null, db, local, split) {
        db.invalidationTracker.createFlow(*queueTables).collectLatest {
            value = db.queueCatalog(settings)
        }
    }
    val library = catalog ?: return
    val matches by key(library, draft.filters, local) {
        produceState<QueueMatches?>(null) {
            value = withContext(Dispatchers.IO) {
                library.match(draft.filters, local.map { it.id }).readable(CurrentAsset(context, db))
            }
        }
    }
    QueuePickerContent(library, draft.filters, draft.tab, draft.editing, split, matches,
        queue.songs.isNotEmpty(), { holder.draft.value = draft.copy(filters = it) },
        { holder.draft.value = null }) { shuffle ->
        matches?.let { viewModel.applyQueueFilters(draft.filters, it.songs, shuffle) }
    }
}

@Composable
private fun QueueConfirmation(title: Int, action: Int, cancel: () -> Unit, confirm: () -> Unit) {
    AlertDialog(onDismissRequest = cancel, title = { Text(stringResource(title)) },
        dismissButton = { TextButton(onClick = cancel) { Text(stringResource(R.string.action_cancel)) } },
        confirmButton = { Button(onClick = confirm) { Text(stringResource(action)) } })
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun QueuePickerContent(
    catalog: QueueCatalog, filters: QueueFilters, initialTab: String, editing: Boolean,
    split: Boolean, matches: QueueMatches?, replacing: Boolean,
    change: (QueueFilters) -> Unit, cancel: () -> Unit, apply: (Boolean?) -> Unit
) {
    var tab by rememberSaveable { mutableIntStateOf(when (initialTab) {
        "ALBUMS" -> 1
        "EDIT" -> if (filters.albums.isNotEmpty()) 1 else if (filters.genres.isNotEmpty()) 2 else 0
        else -> 0
    }) }
    var query by rememberSaveable { mutableStateOf("") }
    var confirm by rememberSaveable(filters) { mutableStateOf<Boolean?>(null) }
    val ready = !filters.empty && matches?.songs?.isNotEmpty() == true
    fun start(shuffle: Boolean) {
        if (replacing) confirm = shuffle else apply(shuffle)
    }
    confirm?.let { shuffle ->
        if (ready) QueueConfirmation(R.string.temporary_queue_replace,
            if (shuffle) R.string.action_shuffle else R.string.action_play, { confirm = null }) {
            confirm = null
            apply(shuffle)
        }
    }

    val names = catalog.names[filters.albumArtists].orEmpty()
    val mode = stringResource(if (filters.albumArtists) R.string.settings_tab_album_artists else R.string.settings_tab_artists)
    val review = stringResource(R.string.temporary_queue_review)
    fun label(album: Release): String {
        val song = catalog.albums[album]?.firstOrNull()
        val folder = album.group.takeIf { it.startsWith("folder_") }?.substringBeforeLast('|')
            ?.removePrefix("folder_")
        return listOfNotNull(song?.album ?: album.title, song?.albumArtist ?: album.artist,
            album.year.takeIf { it > 0 }, album.edition.ifBlank { null }, folder,
            if (song == null || album.unresolved != null) "$review · ${song?.title ?: album.unresolved.orEmpty()}" else null)
            .joinToString(" · ")
    }
    val albumOptions = remember(catalog, review) {
        catalog.albums.keys.map { it to label(it) }.sortedBy { it.second.lowercase() }
    }
    val compact = windowScreenHeightDp() < 500
    RhythmAdaptiveModalSheet(onDismissRequest = cancel, showCloseButton = !compact) {
        if (!compact) StandardBottomSheetHeader(title = stringResource(R.string.temporary_queue))
        Column(Modifier.fillMaxWidth().fillMaxHeight(if (compact) 1f else 0.9f).padding(horizontal = 20.dp)) {
            val filterControls = @Composable {
                LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    item {
                        FilterChip(filters.favorites, { change(filters.copy(favorites = !filters.favorites)) },
                            { Text(stringResource(R.string.temporary_queue_favorites)) })
                    }
                    items(filters.artists.toList()) { id ->
                        InputChip(true, { change(filters.copy(artists = filters.artists - id)) },
                            { Text("$mode · ${names[id] ?: id} ×") })
                    }
                    itemsIndexed(filters.albums) { i, release ->
                        InputChip(true, { change(filters.copy(albums = filters.albums - release)) },
                            { Text("${i + 1} · ${label(release)} ×") })
                    }
                    items(filters.genres.toList()) { id ->
                        InputChip(true, { change(filters.copy(genres = filters.genres - id)) },
                            { Text("${catalog.genres[id] ?: id} ×") })
                    }
                }
                Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf(mode, stringResource(R.string.settings_tab_albums),
                        stringResource(R.string.temporary_queue_genres)).forEachIndexed { index, name ->
                        SmallTabAnimation(index = index, selectedIndex = tab, title = name,
                            unselectedColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                            onClick = { tab = index; query = "" }) {
                            Text(name, Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                                style = MaterialTheme.typography.labelLarge)
                        }
                    }
                }
                if (tab == 0) {
                    Choice(stringResource(R.string.settings_tab_album_artists), filters.albumArtists) {
                        change(filters.copy(albumArtists = !filters.albumArtists))
                    }
                    if (!split) Text(stringResource(R.string.temporary_queue_literal))
                }
            }
            Row(Modifier.weight(1f), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                if (compact) {
                    Column(Modifier.weight(1f).verticalScroll(rememberScrollState())) {
                        Text(stringResource(R.string.temporary_queue), style = MaterialTheme.typography.titleLarge)
                        filterControls()
                    }
                }
                LazyColumn(Modifier.weight(1f)) {
                    item {
                        if (!compact) filterControls()
                        OutlinedTextField(query, { query = it }, singleLine = true, modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp),
                            shape = MaterialTheme.shapes.extraLarge,
                            label = { Text(stringResource(R.string.search)) })
                    }
                    if (tab == 1) {
                        items(albumOptions.filter { it.second.contains(query.trim(), true) }) { (album, text) ->
                            val selected = album in filters.albums
                            Choice(text, selected) {
                                change(filters.copy(albums = if (selected) filters.albums - album else filters.albums + album))
                            }
                        }
                    } else {
                        val values = if (tab == 0) names else catalog.genres
                        val selected = if (tab == 0) filters.artists else filters.genres
                        items(values.keys.filter { it.contains(query.trim(), true) }.sorted()) { id ->
                            Choice(values.getValue(id), id in selected) {
                                val next = if (id in selected) selected - id else selected + id
                                change(if (tab == 0) filters.copy(artists = next) else filters.copy(genres = next))
                            }
                        }
                    }
                }
            }
            if (matches == null) LinearProgressIndicator(Modifier.fillMaxWidth())
            else Text(stringResource(R.string.temporary_queue_counts, matches.songs.size, matches.unavailable),
                style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically) {
                TextButton(onClick = cancel) { Text(stringResource(R.string.action_cancel)) }
                if (editing) {
                    Button({ apply(null) }, enabled = ready) { Text(stringResource(R.string.temporary_queue_regenerate)) }
                } else {
                    OutlinedButton({ start(true) }, enabled = ready) { Text(stringResource(R.string.action_shuffle)) }
                    Button({ start(false) }, enabled = ready) { Text(stringResource(R.string.action_play)) }
                }
            }
        }
    }
}

@Composable
private fun Choice(label: String, checked: Boolean, click: () -> Unit) {
    Row(Modifier.fillMaxWidth().toggleable(checked, role = Role.Checkbox) { click() }
        .padding(vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
        Checkbox(checked, onCheckedChange = null)
        Text(label, Modifier.padding(start = 12.dp))
    }
}
