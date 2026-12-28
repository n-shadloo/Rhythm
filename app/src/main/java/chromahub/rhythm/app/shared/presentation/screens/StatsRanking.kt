package chromahub.rhythm.app.shared.presentation.screens

import android.net.Uri
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.text.style.TextOverflow
import coil.compose.AsyncImage
import chromahub.rhythm.app.shared.data.model.Song
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.navigation.NavController
import androidx.paging.*
import androidx.paging.compose.collectAsLazyPagingItems
import androidx.paging.compose.itemKey
import chromahub.rhythm.app.R
import chromahub.rhythm.app.shared.data.repository.*
import chromahub.rhythm.app.shared.data.repository.PlaybackStatsRepository.*
import chromahub.rhythm.app.shared.presentation.components.common.CollapsibleHeaderScreen
import chromahub.rhythm.app.ui.LocalMiniPlayerPadding
import java.time.Instant
import java.time.format.DateTimeFormatter

internal enum class CategoryDimension(val title: Int) {
    SONG(R.string.stats_songs), ARTIST(R.string.stats_performers), ALBUM(R.string.stats_albums),
    ALBUM_ARTIST(R.string.stats_album_artists), GENRE(R.string.stats_genres);

    fun rows(stats: PlaybackStatsSummary): List<RankedCredit> = when (this) {
        SONG -> stats.topSongs
        ARTIST -> stats.topArtists
        ALBUM -> stats.topAlbums
        ALBUM_ARTIST -> stats.topAlbumArtists
        GENRE -> stats.topGenres
    }
}

internal const val PREVIEW_SIZE = 5
internal const val STATS_DETAIL = "stats_detail/{category}/{period}/{order}?song={song}"

internal fun NavController.openStats(category: CategoryDimension, period: String, order: StatsOrder, song: String? = null) {
    navigate("stats_detail/$category/$period/$order" + if (song == null) "" else "?song=${Uri.encode(song)}")
}

internal fun PlaybackStatsSummary.previewSongs(library: Map<String, Song>) =
    topSongs.take(PREVIEW_SIZE).mapNotNull { library[it.songId] }

@Composable
internal fun metrics(plays: Long, duration: String): String =
    pluralStringResource(R.plurals.stats_metrics, plays.coerceAtMost(Int.MAX_VALUE.toLong()).toInt(), plays, duration)

@Composable
internal fun CreditRow(
    rank: Int, row: RankedCredit, hours: Boolean, preview: Boolean = false,
    artistArt: Uri? = null, onSong: (String) -> Unit
) {
    val rankText = stringResource(R.string.stats_rank, rank)
    val supporting = when (row) {
        is SongPlaybackSummary -> row.artist + " · " + stringResource(when {
            row.available -> R.string.stats_available
            row.deleted -> R.string.stats_deleted
            else -> R.string.stats_unavailable
        })
        is AlbumPlaybackSummary -> row.albumArtist + " · " + pluralStringResource(R.plurals.stats_tracks, row.uniqueSongs, row.uniqueSongs)
        is ArtistPlaybackSummary -> pluralStringResource(R.plurals.stats_tracks, row.uniqueSongs, row.uniqueSongs)
        is GenrePlaybackSummary -> stringResource(R.string.stats_share, row.percentage * 100)
        else -> ""
    }
    val action = if (row is SongPlaybackSummary)
        Modifier.clickable(onClickLabel = stringResource(R.string.stats_song_history)) { onSong(row.key) }
    else Modifier
    val exact = metrics(row.playCount, "${row.totalDurationMs} ms")
    val art = when (row) {
        is SongPlaybackSummary -> row.albumArtUri
        is AlbumPlaybackSummary -> row.albumArtUri
        else -> artistArt?.toString()
    }
    Row(Modifier.fillMaxWidth().then(action).semantics(mergeDescendants = true) {}.padding(12.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Text("#$rank", Modifier.semantics { contentDescription = rankText },
            style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.primary)
        if (preview && !art.isNullOrBlank()) {
            AsyncImage(art, null, Modifier.size(40.dp).clip(MaterialTheme.shapes.small))
        }
        Column(Modifier.weight(1f)) {
            Text(row.label, fontWeight = FontWeight.SemiBold, maxLines = if (preview) 2 else Int.MAX_VALUE,
                overflow = TextOverflow.Ellipsis)
            Text(supporting, style = MaterialTheme.typography.bodySmall)
            Text(metrics(row.playCount, formatDurationAsMinutes(row.totalDurationMs, hours)),
                Modifier.semantics { contentDescription = exact }, style = MaterialTheme.typography.labelLarge)
        }
    }
}

// Pages always point into one already-ranked revision. A label change replaces the entire source.
internal class StatsPages<T : Any>(private val rows: List<T>) : PagingSource<Int, T>() {
    override fun getRefreshKey(state: PagingState<Int, T>) = state.anchorPosition?.div(STATS_PAGE_SIZE)

    override suspend fun load(params: LoadParams<Int>): LoadResult<Int, T> {
        val page = params.key ?: 0
        val data = rows.page(page)
        val before = page * STATS_PAGE_SIZE
        val after = rows.size - before - data.size
        return LoadResult.Page(data, if (page == 0) null else page - 1,
            if (after == 0) null else page + 1, before, after)
    }
}

@Composable
private fun <T : Any> PagedRows(
    rows: List<T>, state: LazyListState, modifier: Modifier, key: (T) -> String,
    header: (@Composable () -> Unit)? = null, row: @Composable (Int, T) -> Unit
) {
    val pages = remember(rows) {
        val lastPage = rows.lastIndex.coerceAtLeast(0) / STATS_PAGE_SIZE
        Pager(PagingConfig(STATS_PAGE_SIZE, initialLoadSize = STATS_PAGE_SIZE, prefetchDistance = 8,
            maxSize = 3 * STATS_PAGE_SIZE), initialKey = minOf(state.firstVisibleItemIndex / STATS_PAGE_SIZE, lastPage)) {
            StatsPages(rows)
        }.flow
    }.collectAsLazyPagingItems()
    if (rows.isNotEmpty() && pages.itemCount == 0) return
    LazyColumn(modifier.fillMaxSize().testTag("stats-list"), state,
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp,
            bottom = 32.dp + LocalMiniPlayerPadding.current.calculateBottomPadding())) {
        if (header != null) item { header() }
        items(pages.itemCount, key = pages.itemKey(key)) { index ->
            val value = pages[index]
            if (value == null) Spacer(Modifier.height(88.dp)) else row(index, value)
        }
    }
}

@Composable
internal fun StatsDetail(
    nav: NavController, repo: PlaybackStatsRepository, category: CategoryDimension, period: String,
    initialOrder: StatsOrder, song: String?, hours: Boolean
) {
    var order by rememberSaveable { mutableStateOf(initialOrder) }
    val state = key(order) { rememberLazyListState() }
    val range = StatsTab.entries.firstOrNull { it.name == period }
    CollapsibleHeaderScreen(
        title = stringResource(if (song == null) category.title else R.string.stats_song_history),
        showBackButton = true, onBackClick = { nav.popBackStack() }, alwaysCollapsed = true,
        headerContent = {
            Column(Modifier.padding(horizontal = 16.dp)) {
                Text((if (range == null) period.replace("..", " – ") else stringResource(range.title)) + " · ${repo.zone}")
                if (song == null) OrderChips(order) { order = it }
            }
        }
    ) { modifier ->
        StatsResults(repo, period, order, song) { result ->
            val stats = result.stats
            if (song == null) {
                val rows = category.rows(stats)
                if (rows.isEmpty()) Text(stringResource(R.string.rhythmstatsscreen_no_stats_available_yet), modifier)
                else PagedRows(rows, state, modifier, { it.key }) { index, item ->
                    CreditRow(index + 1, item, hours) { nav.openStats(category, period, order, it) }
                }
            } else {
                val formatter = remember(repo.zone) {
                    DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm:ss.SSS XXX").withZone(repo.zone)
                }
                PagedRows(result.history, state, modifier, { it.token }, header = {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        val track = stats.topSongs.singleOrNull()
                        if (track != null) {
                            Text(track.title, style = MaterialTheme.typography.headlineSmall)
                            Text(track.artist)
                            Text(metrics(track.playCount, "${track.totalDurationMs} ms"))
                        } else Text(stringResource(R.string.rhythmstatsscreen_no_stats_available_yet))
                        Text(stringResource(if (stats.incomplete) R.string.stats_partial else R.string.stats_coverage,
                            stats.coveredDays, stats.zone))
                        stats.balances.forEach {
                            Text(stringResource(R.string.stats_balance, it.store, it.undatedPlays?.toString() ?: "—",
                                it.undatedMs?.toString() ?: "—"))
                        }
                        ListeningCalendar(stats.daily)
                    }
                }) { _, play ->
                    val label = stringResource(when {
                        play.legacy -> R.string.stats_legacy
                        play.qualification != null -> R.string.stats_credited
                        else -> R.string.stats_uncredited
                    })
                    ListItem(supportingContent = { Text("$label · ${play.durationMs} ms") }) {
                        Text(formatter.format(Instant.ofEpochMilli(play.start)))
                    }
                }
            }
        }
    }
}
