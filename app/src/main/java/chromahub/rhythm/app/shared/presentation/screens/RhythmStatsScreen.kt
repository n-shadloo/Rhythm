/*
 * SPDX-FileCopyrightText: 2024-2026 Anjishnu Nandi <https://github.com/cromaguy>
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package chromahub.rhythm.app.shared.presentation.screens

import kotlinx.coroutines.flow.collectLatest
import chromahub.rhythm.app.shared.presentation.components.icons.RhythmIcons
import chromahub.rhythm.app.shared.presentation.components.icons.MaterialSymbolIcon
import android.widget.Toast
import chromahub.rhythm.app.shared.presentation.components.icons.Icon
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.style.TextOverflow
import coil.compose.AsyncImage
import coil.request.ImageRequest
import chromahub.rhythm.app.shared.data.model.Artist
import chromahub.rhythm.app.shared.presentation.components.common.ExpressiveShapeTarget
import chromahub.rhythm.app.shared.presentation.components.common.rememberExpressiveShapeFor
import chromahub.rhythm.app.util.M3ImageUtils

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import chromahub.rhythm.app.ui.LocalMiniPlayerPadding
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.navigation.NavController
import chromahub.rhythm.app.R
import chromahub.rhythm.app.features.local.presentation.navigation.Screen
import chromahub.rhythm.app.features.local.presentation.viewmodel.MusicViewModel
import chromahub.rhythm.app.shared.presentation.viewmodel.rememberMusicViewModel
import androidx.compose.runtime.saveable.rememberSaveable
import chromahub.rhythm.app.shared.data.repository.StatsOrder
import java.time.LocalDate
import chromahub.rhythm.app.shared.data.repository.PlaybackStatsRepository
import chromahub.rhythm.app.shared.data.repository.StatsTimeRange
import chromahub.rhythm.app.shared.data.repository.HistoryIndex
import chromahub.rhythm.app.features.local.data.database.RhythmDatabase
import chromahub.rhythm.app.shared.presentation.components.Material3SettingsGroup
import chromahub.rhythm.app.shared.presentation.components.Material3SettingsItem
import chromahub.rhythm.app.shared.presentation.components.SettingsPalettes
import chromahub.rhythm.app.shared.presentation.components.common.ExpressiveCookieEmptyState
import chromahub.rhythm.app.shared.presentation.components.common.CollapsibleHeaderScreen
import chromahub.rhythm.app.shared.presentation.components.common.TabAnimation
import chromahub.rhythm.app.shared.presentation.components.common.SmallTabAnimation
import chromahub.rhythm.app.shared.presentation.components.common.horizontalEdgeBlend
import chromahub.rhythm.app.util.HapticUtils
import chromahub.rhythm.app.util.HapticType
import chromahub.rhythm.app.util.safeGetQuantityString
import kotlinx.coroutines.launch
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import chromahub.rhythm.app.util.windowScreenWidthDp

internal val overviewRanges = StatsTab.entries

@Composable
fun RhythmStatsScreen(
    navController: NavController,
    viewModel: MusicViewModel = rememberMusicViewModel()
) {
    var details by rememberSaveable { mutableStateOf<StatsTab?>(null) }
    androidx.activity.compose.BackHandler(enabled = details != null) { details = null }
    androidx.compose.runtime.saveable.rememberSaveableStateHolder().SaveableStateProvider(details?.name ?: "overview") {
        StatsBody(navController, viewModel, details) { details = it }
    }
}

@OptIn(ExperimentalFoundationApi::class, ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
private fun StatsBody(
    navController: NavController,
    viewModel: MusicViewModel,
    initial: StatsTab?,
    onDetails: (StatsTab?) -> Unit
) {
    val detailed = initial != null
    val context = LocalContext.current
    val hapticFeedback = LocalHapticFeedback.current
    val songs by viewModel.songs.collectAsState()
    val ranges = overviewRanges
    val repo = viewModel.getPlaybackStatsRepository()
    var order by rememberSaveable { mutableStateOf(StatsOrder.DURATION) }

    val pagerState = rememberPagerState(
        initialPage = ranges.indexOf(initial ?: ranges.first()),
        pageCount = { ranges.size }
    )
    val tabRowState = rememberLazyListState()
    val coroutineScope = rememberCoroutineScope()

    val appSettings = remember { chromahub.rhythm.app.shared.data.model.AppSettings.getInstance(context) }
    val useHoursFormat by appSettings.useHoursInTimeFormat.collectAsState()

    LaunchedEffect(pagerState.currentPage) {
        val index = pagerState.currentPage
        tabRowState.animateScrollToItem(index)
    }

    val today = LocalDate.now(repo.zone)
    var custom by rememberSaveable { mutableStateOf("${today.minusDays(6)}..$today") }
    var picking by rememberSaveable { mutableStateOf(false) }
    if (picking) CustomDates(custom, today, { picking = false }) {
        custom = it
        picking = false
        coroutineScope.launch { pagerState.animateScrollToPage(ranges.indexOf(StatsTab.CUSTOM)) }
    }

    var reviewing by remember { mutableStateOf(false) }
    if (reviewing) {
        val app = context.applicationContext
        val index = remember { HistoryIndex(RhythmDatabase.getInstance(app)) }
        HistoryReview(
            load = { index.review(viewModel.getPlaybackStatsRepository()) },
            decide = index::decide,
            dismiss = { reviewing = false }
        )
    }
    CollapsibleHeaderScreen(
        title = context.getString(R.string.stats_title),
        actions = {
            if (detailed) TextButton(onClick = { reviewing = true }) { Text(stringResource(R.string.history_review)) }
        },
        showBackButton = true,
        onBackClick = {
            HapticUtils.performHapticFeedback(context, hapticFeedback, HapticType.HEAVY)
            if (detailed) onDetails(null) else navController.popBackStack()
        },
        headerContent = {
            RhythmTimeRangeTabs(
                ranges = ranges,
                onDetails = if (detailed) null else onDetails,
                selectedRange = ranges[pagerState.currentPage],
                onRangeSelected = { range ->
                    HapticUtils.performHapticFeedback(context, hapticFeedback, HapticType.LIGHT)
                    if (!detailed && range == StatsTab.CUSTOM) picking = true
                    else coroutineScope.launch { pagerState.animateScrollToPage(ranges.indexOf(range)) }
                },
                tabRowState = tabRowState
            )
        }
    ) { modifier ->
        Column(
            modifier = modifier
                .fillMaxSize()
                .padding(top = 16.dp),
            verticalArrangement = Arrangement.spacedBy(24.dp)
        ) {
            HorizontalPager(
                state = pagerState,
                modifier = Modifier.fillMaxSize()
            ) { page ->
                val tab = ranges[page]
                var selectedPeriod by rememberSaveable {
                    mutableStateOf(when (tab) {
                        StatsTab.YEAR -> today.year.toString()
                        StatsTab.CUSTOM -> "${today.minusDays(6)}..$today"
                        else -> tab.name
                    })
                }
                val period = when {
                    detailed -> selectedPeriod
                    tab == StatsTab.CUSTOM -> custom
                    tab == StatsTab.YEAR -> today.year.toString()
                    else -> tab.name
                }
                StatsPageContent(
                    detailed = detailed,
                    period = period,
                    order = order,
                    controls = {
                        if (detailed) {
                            if (tab == StatsTab.YEAR || tab == StatsTab.CUSTOM)
                                DateSelector(period, today) { selectedPeriod = it }
                            OrderChips(order) { order = it }
                        } else if (tab == StatsTab.CUSTOM) {
                            FilledTonalButton(onClick = { picking = true }) { Text(period.replace("..", " – ")) }
                        }
                    },
                    open = { category -> navController.openStats(category, period, order) },
                    songs = songs,
                    viewModel = viewModel,
                    useHoursFormat = useHoursFormat,
                    onOpenReRhythm = { navController.navigate(Screen.ReRhythm.route) }
                )
            }
        }
    }
}

// ---------------------------------------------------------------------------
// Page Content Composable 
// ---------------------------------------------------------------------------

@Composable
private fun StatsPageContent(
    detailed: Boolean,
    period: String,
    order: StatsOrder,
    controls: @Composable () -> Unit,
    open: (CategoryDimension) -> Unit,
    songs: List<chromahub.rhythm.app.shared.data.model.Song>,
    viewModel: MusicViewModel,
    useHoursFormat: Boolean,
    onOpenReRhythm: () -> Unit
) {
    val repo = viewModel.getPlaybackStatsRepository()
    val context = LocalContext.current
    val resources = LocalResources.current
    val artists by viewModel.artists.collectAsState()
    val artistMap = remember(artists) { artists.associateBy { it.name } }
    val songMap = remember(songs) { songs.associateBy { it.id } }
    val pageScrollState = rememberScrollState()
    var category by rememberSaveable { mutableStateOf(CategoryDimension.SONG) }
    var activeReRhythm by remember { mutableStateOf<chromahub.rhythm.app.shared.data.repository.ReRhythm?>(null) }
    var showDuplicatesSheet by remember { mutableStateOf(false) }

    LaunchedEffect(repo) {
        repo.changes.collectLatest {
            val today = java.time.LocalDate.now(repo.zone)
            activeReRhythm = if (chromahub.rhythm.app.shared.data.repository.ReRhythmMath.isReRhythmSeason(today))
                repo.loadReRhythm(today.year) else null
        }
    }

    val tablet = windowScreenWidthDp() >= 600
    StatsResults(repo, period, order, compare = true) { result ->
        Column(Modifier.fillMaxSize().verticalScroll(pageScrollState)
            .padding(horizontal = if (tablet) 24.dp else 20.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(24.dp)) {
            controls()
            val stats = result.stats
            val matched = stats.previewSongs(songMap)
            val save: (() -> Unit)? = if (matched.isEmpty()) null else {
                {
                    val rangeName = StatsTimeRange.entries.find { it.name == period }?.displayName ?: period
                    val name = "Top Songs ($rangeName)"
                    viewModel.createPlaylist(name, matched)
                    Toast.makeText(context, resources.safeGetQuantityString(R.plurals.settings_saved_top_songs_playlist,
                        matched.size, name, matched.size), Toast.LENGTH_SHORT).show()
                }
            }
            val rankings = @Composable {
                if (stats.topSongs.isNotEmpty()) {
                    if (!detailed) OverviewCategories(stats, artists, useHoursFormat, save, open)
                    else CategoryMetricsSection(stats, category, { category = it }, useHoursFormat, open, save, artistMap)
                } else if (stats.coveredDays > 0) EmptyStatsView()
            }
            val discovery = @Composable {
                DiscoveryToolsCard(activeReRhythm != null, onOpenReRhythm) { showDuplicatesSheet = true }
            }
            if (!detailed && stats.topSongs.isEmpty() && stats.totalDurationMs == 0L) {
                EmptyStatsView()
            } else if (tablet) {
                Row(horizontalArrangement = Arrangement.spacedBy(28.dp)) {
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(24.dp)) {
                        ListeningOverviewCard(stats, result.previous, useHoursFormat)
                        if (detailed && stats.daily.size > 1) ListeningCalendar(stats.daily)
                        if (stats.topSongs.isNotEmpty()) ListeningHabitsCard(stats, useHoursFormat)
                    }
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(24.dp)) {
                        rankings()
                        discovery()
                    }
                }
            } else {
                ListeningOverviewCard(stats, result.previous, useHoursFormat)
                rankings()
                if (detailed && stats.daily.size > 1) ListeningCalendar(stats.daily)
                if (stats.topSongs.isNotEmpty()) ListeningHabitsCard(stats, useHoursFormat)
                discovery()
            }
            Spacer(Modifier.height(32.dp + LocalMiniPlayerPadding.current.calculateBottomPadding()))
        }
    }

    if (showDuplicatesSheet) {
        chromahub.rhythm.app.shared.presentation.components.bottomsheets.DuplicateTracksSheet(
            songs = songs,
            onPlaySong = { viewModel.playSong(it) },
            onDismiss = { showDuplicatesSheet = false }
        )
    }
}

@Composable
private fun DiscoveryToolsCard(
    reRhythmAvailable: Boolean,
    onOpenReRhythm: () -> Unit,
    onOpenDuplicates: () -> Unit
) {
    val items = buildList {
        if (reRhythmAvailable) {
            add(
                Material3SettingsItem(
                    icon = MaterialSymbolIcon("auto_stories", filled = true),
                    palette = SettingsPalettes.Purple,
                    isHighlighted = true,
                    title = { Text(stringResource(R.string.stats_recap), fontWeight = FontWeight.SemiBold) },
                    description = { Text(stringResource(R.string.stats_recap_desc)) },
                    onClick = onOpenReRhythm
                )
            )
        }
        add(
            Material3SettingsItem(
                icon = MaterialSymbolIcon("content_copy"),
                palette = SettingsPalettes.Amber,
                title = { Text(stringResource(R.string.stats_find_duplicates)) },
                description = { Text(stringResource(R.string.stats_find_duplicates_desc)) },
                onClick = onOpenDuplicates
            )
        )
    }

    Material3SettingsGroup(
        items = items,
        containerColor = MaterialTheme.colorScheme.surfaceContainer
    )
}

// ---------------------------------------------------------------------------
// Tabs & Hero Section
// ---------------------------------------------------------------------------

@Composable
private fun RhythmTimeRangeTabs(
    ranges: List<StatsTab>,
    onDetails: ((StatsTab) -> Unit)?,
    selectedRange: StatsTab,
    onRangeSelected: (StatsTab) -> Unit,
    tabRowState: androidx.compose.foundation.lazy.LazyListState
) {
    LazyRow(
        state = tabRowState,
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp)
            .horizontalEdgeBlend(lazyListState = tabRowState, fadeWidth = 12.dp),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
        contentPadding = PaddingValues(horizontal = 4.dp)
    ) {
        itemsIndexed(ranges, key = { _, range -> "tab_${range.name}" }) { index, range ->
            val isSelected = range == selectedRange
            val title = stringResource(when {
                onDetails != null && range == StatsTab.WEEK -> R.string.widget_stats_range_week
                onDetails != null && range == StatsTab.MONTH -> R.string.widget_stats_range_month
                onDetails != null && range == StatsTab.YEAR -> R.string.stats_this_year
                onDetails != null && range == StatsTab.CUSTOM -> R.string.settings_custom
                else -> range.title
            })

            TabAnimation(
                index = index,
                selectedIndex = ranges.indexOf(selectedRange),
                title = title,
                selectedColor = MaterialTheme.colorScheme.primary,
                onSelectedColor = MaterialTheme.colorScheme.onPrimary,
                unselectedColor = MaterialTheme.colorScheme.surfaceContainer,
                onUnselectedColor = MaterialTheme.colorScheme.onSurface,
                onClick = { onRangeSelected(range) },
                onLongClick = onDetails?.let { open -> { open(range) } },
                modifier = Modifier.padding(all = 2.dp),
                content = {
                    Text(
                        text = title,
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Medium
                    )
                }
            )
        }
    }
}

@Composable
internal fun ListeningOverviewCard(
    stats: PlaybackStatsRepository.PlaybackStatsSummary,
    previousStats: PlaybackStatsRepository.PlaybackStatsSummary?,
    useHoursFormat: Boolean
) {
    val timeline = remember(stats.timeline) {
        stats.timeline.filter { it.playCount > 0 }.sortedByDescending { it.playCount }.take(3).map {
            if (stats.range == StatsTimeRange.TODAY) it else {
                val pattern = if (stats.range == StatsTimeRange.WEEK) "EEE" else "MMM d"
                it.copy(label = LocalDate.parse(it.label).format(java.time.format.DateTimeFormatter.ofPattern(pattern)))
            }
        }
    }
    val durationText = formatDurationAsMinutes(stats.totalDurationMs, useHoursFormat)

    val comparisonText = remember(stats.totalDurationMs, previousStats?.totalDurationMs, stats.range, useHoursFormat) {
        val currentMs = stats.totalDurationMs
        val previousMs = previousStats?.totalDurationMs ?: 0L
        
        if (stats.range == StatsTimeRange.ALL_TIME || previousStats == null) {
            null
        } else {
            val diffMs = currentMs - previousMs
            val absDiffMs = kotlin.math.abs(diffMs)
            
            val seconds = absDiffMs / 1000
            val hours = seconds / 3600
            val minutes = (seconds % 3600) / 60
            
            val timeStr = if (useHoursFormat && hours > 0) {
                if (minutes > 0) "${hours}h ${minutes}m" else "${hours}h"
            } else {
                val totalMinutes = seconds / 60
                if (totalMinutes > 0) "$totalMinutes min" else "less than a minute"
            }
            
            val relation = if (diffMs >= 0) "longer than" else "shorter than"
            val period = when (stats.range) {
                StatsTimeRange.TODAY -> "yesterday"
                StatsTimeRange.WEEK -> "last week"
                StatsTimeRange.MONTH -> "last month"
                StatsTimeRange.ALL_TIME -> ""
            }
            
            if (diffMs == 0L) {
                "Same as $period"
            } else {
                "$timeStr $relation $period"
            }
        }
    }

    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        Column(
            modifier = Modifier.fillMaxWidth(),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            Box(
                modifier = Modifier.fillMaxWidth(),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = durationText,
                    style = MaterialTheme.typography.displayMedium,
                    fontWeight = FontWeight.ExtraBold,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    textAlign = TextAlign.Center
                )
            }

            if (comparisonText != null) Text(
                text = comparisonText,
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center
            )
        }

        if (timeline.isNotEmpty()) {
            val segmentColors = listOf(
                MaterialTheme.colorScheme.primary,
                MaterialTheme.colorScheme.tertiary,
                MaterialTheme.colorScheme.secondary
            )
            val maxPlays = timeline.maxOf { it.playCount }.coerceAtLeast(1)

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(48.dp),
                horizontalArrangement = Arrangement.spacedBy(3.dp)
            ) {
                timeline.forEachIndexed { index, entry ->
                    val progress = (entry.playCount.toFloat() / maxPlays).coerceIn(0.28f, 1f)
                    Surface(
                        shape = if (timeline.size == 1) RoundedCornerShape(18.dp) else when (index) {
                            0 -> RoundedCornerShape(topStart = 18.dp, bottomStart = 18.dp, topEnd = 4.dp, bottomEnd = 4.dp)
                            timeline.lastIndex -> RoundedCornerShape(topStart = 4.dp, bottomStart = 4.dp, topEnd = 18.dp, bottomEnd = 18.dp)
                            else -> RoundedCornerShape(4.dp)
                        },
                        color = segmentColors[index % segmentColors.size],
                        modifier = Modifier
                            .weight(progress)
                            .fillMaxHeight()
                    ) {}
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    text = stringResource(R.string.stats_most_active_at, timeline.first().label),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                timeline.drop(1).forEach { entry ->
                    Text(
                        text = entry.label,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }
    }
}

// ---------------------------------------------------------------------------
// Top Songs & Artists
// ---------------------------------------------------------------------------

@Composable
private fun TopSongsList(
    stats: PlaybackStatsRepository.PlaybackStatsSummary,
    useHoursFormat: Boolean,
    onSaveAsPlaylist: (() -> Unit)? = null
) {
    if (stats.topSongs.isEmpty()) return

    val items = stats.topSongs.take(5).mapIndexed { index, song ->
        val isTop = index == 0
        val songArtShape = rememberExpressiveShapeFor(
            ExpressiveShapeTarget.SONG_ART,
            fallbackShape = RoundedCornerShape(16.dp)
        )

        Material3SettingsItem(
            isHighlighted = isTop,
            leadingContent = {
                Surface(
                    shape = songArtShape,
                    color = if (isTop) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceContainerHighest,
                    contentColor = if (isTop) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurfaceVariant
                ) {
                    Box(
                        modifier = Modifier.size(40.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        if (song.albumArtUri != null) {
                            AsyncImage(
                                model = ImageRequest.Builder(LocalContext.current)
                                    .data(song.albumArtUri)
                                    .crossfade(true)
                                    .build(),
                                contentDescription = null,
                                modifier = Modifier.fillMaxSize()
                            )
                        } else {
                            Text(
                                text = (index + 1).toString(),
                                style = MaterialTheme.typography.labelLarge,
                                fontWeight = FontWeight.Bold
                            )
                        }
                    }
                }
            },
            title = {
                Text(
                    text = song.title,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            },
            description = {
                Text(
                    text = song.artist,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            },
            trailingContent = {
                Column(
                    horizontalAlignment = Alignment.End,
                    verticalArrangement = Arrangement.spacedBy(2.dp)
                ) {
                    Text(
                        text = formatDuration(song.totalDurationMs, useHoursFormat),
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.Bold,
                        color = if (isTop) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface
                    )
                    Text(
                        text = pluralStringResource(R.plurals.stats_play_count, song.playCount.coerceAtMost(Int.MAX_VALUE.toLong()).toInt(), song.playCount),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        )
    }

    Column(
        modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = stringResource(R.string.rhythmstatsscreen_top_songs),
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.onSurface
            )
            if (onSaveAsPlaylist != null) {
                FilledTonalButton(
                    onClick = onSaveAsPlaylist,
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
                ) {
                    Icon(
                        imageVector = RhythmIcons.Add,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp)
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(
                        text = stringResource(R.string.settings_save_top_songs_as_playlist),
                        style = MaterialTheme.typography.labelMedium
                    )
                }
            }
        }

        Material3SettingsGroup(
            items = items,
            containerColor = MaterialTheme.colorScheme.surfaceContainer
        )
    }
}

@Composable
private fun TopArtistsList(
    stats: PlaybackStatsRepository.PlaybackStatsSummary,
    artists: List<Artist>
) {
    if (stats.topArtists.isEmpty()) return

    val artistByName = remember(artists) { artists.associateBy { it.name } }
    val artistArtShape = rememberExpressiveShapeFor(
        ExpressiveShapeTarget.ARTIST_ART,
        fallbackShape = RoundedCornerShape(16.dp)
    )

    Column(
        modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        Text(
            text = stringResource(R.string.settings_top_artists),
            style = MaterialTheme.typography.titleLarge,
            fontWeight = FontWeight.Bold,
            color = MaterialTheme.colorScheme.onSurface
        )

        val topArtistsListState = rememberLazyListState()
        LazyRow(
            state = topArtistsListState,
            modifier = Modifier
                .fillMaxWidth()
                .horizontalEdgeBlend(lazyListState = topArtistsListState, fadeWidth = 16.dp),
            horizontalArrangement = Arrangement.spacedBy(16.dp),
            contentPadding = PaddingValues(horizontal = 0.dp)
        ) {
            items(stats.topArtists.take(5), key = { it.artist }) { artist ->
                val libraryArtist = artistByName[artist.artist]

                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Surface(
                        shape = artistArtShape,
                        color = MaterialTheme.colorScheme.surfaceContainerHigh,
                        modifier = Modifier.size(84.dp)
                    ) {
                        M3ImageUtils.ArtistImage(
                            imageUrl = libraryArtist?.artworkUri,
                            artistName = artist.artist,
                            modifier = Modifier.fillMaxSize(),
                            applyExpressiveShape = false
                        )
                    }
                    Text(
                        text = artist.artist,
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.Medium,
                        color = MaterialTheme.colorScheme.onSurface,
                        textAlign = TextAlign.Center,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.width(80.dp)
                    )
                }
            }
        }
    }
}

// ---------------------------------------------------------------------------
// Category Metrics Section
// ---------------------------------------------------------------------------

private enum class OverviewDimension(val displayName: String, val category: CategoryDimension) {
    SONG("Songs", CategoryDimension.SONG),
    ARTIST("Artists", CategoryDimension.ARTIST),
    ALBUM("Albums", CategoryDimension.ALBUM),
    GENRE("Genres", CategoryDimension.GENRE)
}

private data class CategoryMetricEntry(
    val label: String,
    val durationMs: Long,
    val plays: Long,
    val supporting: String
)

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun OverviewCategories(
    stats: PlaybackStatsRepository.PlaybackStatsSummary,
    artists: List<Artist>,
    useHoursFormat: Boolean,
    onSaveTopSongsAsPlaylist: (() -> Unit)? = null,
    open: (CategoryDimension) -> Unit
) {
    var selectedDimension by rememberSaveable { mutableStateOf(OverviewDimension.SONG) }

    Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
        val categoryTabsListState = rememberLazyListState()
        LazyRow(
            state = categoryTabsListState,
            modifier = Modifier
                .fillMaxWidth()
                .horizontalEdgeBlend(lazyListState = categoryTabsListState, fadeWidth = 16.dp),
            horizontalArrangement = Arrangement.Center,
            contentPadding = PaddingValues(horizontal = 16.dp)
        ) {
            itemsIndexed(OverviewDimension.entries, key = { _, dimension -> "dim_${dimension.name}" }) { index, dimension ->
                val isSelected = dimension == selectedDimension
                val title = dimension.displayName

                SmallTabAnimation(
                    index = index,
                    selectedIndex = OverviewDimension.entries.indexOf(selectedDimension),
                    title = title,
                    selectedColor = MaterialTheme.colorScheme.primary,
                    onSelectedColor = MaterialTheme.colorScheme.onPrimary,
                    unselectedColor = MaterialTheme.colorScheme.surfaceContainer,
                    onUnselectedColor = MaterialTheme.colorScheme.onSurface,
                    onClick = { selectedDimension = dimension },
                    modifier = Modifier.padding(all = 2.dp),
                    content = {
                        Text(
                            text = title,
                            style = MaterialTheme.typography.labelLarge,
                            fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Medium,
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp)
                        )
                    }
                )
            }
        }

        AnimatedContent(
            targetState = selectedDimension,
            transitionSpec = {
                fadeIn(animationSpec = tween(300)) togetherWith fadeOut(animationSpec = tween(300))
            },
            label = "categorySectionTransition"
        ) { targetDimension ->
            when (targetDimension) {
                OverviewDimension.SONG -> TopSongsList(
                    stats = stats,
                    useHoursFormat = useHoursFormat,
                    onSaveAsPlaylist = onSaveTopSongsAsPlaylist
                )
                OverviewDimension.ARTIST -> TopArtistsList(stats = stats, artists = artists)
                else -> {
                    val entries = when (targetDimension) {
                        OverviewDimension.ALBUM -> stats.topAlbums.take(5).map {
                            CategoryMetricEntry(it.album, it.totalDurationMs, it.playCount, "${it.uniqueSongs} tracks")
                        }
                        OverviewDimension.GENRE -> stats.topGenres.take(5).map {
                            CategoryMetricEntry(it.genre, 0L, it.playCount, "Top Genre")
                        }
                    }.filter { it.plays > 0 || it.durationMs > 0 }

                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 8.dp)
                            .animateContentSize(),
                        verticalArrangement = Arrangement.spacedBy(16.dp)
                    ) {
                        Text(
                            text = stringResource(R.string.stats_top_dimension, targetDimension.displayName),
                            style = MaterialTheme.typography.titleLarge,
                            fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.onSurface
                        )

                        if (entries.isEmpty()) {
                            Text(
                                "No data available for this category yet.",
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        } else {
                            val maxVal = entries.maxOf { if (it.durationMs > 0) it.durationMs.toFloat() else it.plays.toFloat() }.coerceAtLeast(1f)

                            val settingsItems = entries.take(8).mapIndexed { index, entry ->
                                val isTop = index == 0
                                val rawVal = if (entry.durationMs > 0) entry.durationMs.toFloat() else entry.plays.toFloat()
                                val progress = (rawVal / maxVal).coerceIn(0f, 1f)

                                Material3SettingsItem(
                                    isHighlighted = isTop,
                                    leadingContent = {
                                        CategoryRankBadge(
                                            rank = index + 1,
                                            isTop = isTop
                                        )
                                    },
                                    title = {
                                        Text(
                                            text = entry.label,
                                            style = MaterialTheme.typography.titleSmall,
                                            color = MaterialTheme.colorScheme.onSurface,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    },
                                    description = {
                                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                            Text(
                                                text = entry.supporting,
                                                style = MaterialTheme.typography.bodySmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis
                                            )
                                            LinearProgressIndicator(
                                                progress = { progress },
                                                modifier = Modifier
                                                    .fillMaxWidth()
                                                    .height(6.dp)
                                                    .clip(CircleShape),
                                                color = if (isTop) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.secondary,
                                                trackColor = MaterialTheme.colorScheme.surfaceContainerHighest
                                            )
                                        }
                                    },
                                    trailingContent = {
                                        Column(horizontalAlignment = Alignment.End) {
                                            if (entry.durationMs > 0) {
                                                Text(
                                                    text = formatDuration(entry.durationMs, useHoursFormat),
                                                    style = MaterialTheme.typography.labelMedium,
                                                    fontWeight = FontWeight.Bold,
                                                    color = if (isTop) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface
                                                )
                                            }
                                            Text(
                                                text = pluralStringResource(R.plurals.stats_play_count, entry.plays.coerceAtMost(Int.MAX_VALUE.toLong()).toInt(), entry.plays),
                                                style = MaterialTheme.typography.labelSmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant
                                            )
                                        }
                                    }
                                )
                            }

                            Material3SettingsGroup(
                                items = settingsItems,
                                containerColor = MaterialTheme.colorScheme.surfaceContainer
                            )
                        }
                    }
                }
            }
        }
        val category = selectedDimension.category
        if (category.rows(stats).size > PREVIEW_SIZE) {
            FilledTonalButton(onClick = { open(category) }, modifier = Modifier.align(Alignment.CenterHorizontally)) {
                Text(stringResource(R.string.stats_see_more))
            }
        }
    }
}

@Composable
private fun CategoryRankBadge(rank: Int, isTop: Boolean) {
    val containerColor = if (isTop) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surfaceContainerHighest
    val contentColor = if (isTop) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurfaceVariant

    Surface(
        shape = RoundedCornerShape(12.dp),
        color = containerColor,
        contentColor = contentColor,
        modifier = Modifier.defaultMinSize(minWidth = 32.dp, minHeight = 32.dp)
    ) {
        Box(contentAlignment = Alignment.Center) {
            Text(
                text = rank.toString(),
                style = MaterialTheme.typography.labelLarge,
                fontWeight = FontWeight.Bold
            )
        }
    }
}

// ---------------------------------------------------------------------------
// Listening Habits & Timeline
// ---------------------------------------------------------------------------

@Composable
internal fun CategoryMetricsSection(
    stats: PlaybackStatsRepository.PlaybackStatsSummary,
    selectedDimension: CategoryDimension,
    select: (CategoryDimension) -> Unit,
    useHoursFormat: Boolean,
    open: (CategoryDimension) -> Unit,
    onSaveTopSongsAsPlaylist: (() -> Unit)? = null,
    artists: Map<String, chromahub.rhythm.app.shared.data.model.Artist> = emptyMap()
) {
    Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
        val categoryTabsListState = rememberLazyListState()
        LazyRow(
            state = categoryTabsListState,
            modifier = Modifier
                .fillMaxWidth()
                .horizontalEdgeBlend(lazyListState = categoryTabsListState, fadeWidth = 16.dp),
            horizontalArrangement = Arrangement.Center,
            contentPadding = PaddingValues(horizontal = 16.dp)
        ) {
            itemsIndexed(CategoryDimension.entries, key = { _, dimension -> "dim_${dimension.name}" }) { index, dimension ->
                val isSelected = dimension == selectedDimension
                val title = stringResource(dimension.title)

                SmallTabAnimation(
                    index = index,
                    selectedIndex = CategoryDimension.entries.indexOf(selectedDimension),
                    title = title,
                    selectedColor = MaterialTheme.colorScheme.primary,
                    onSelectedColor = MaterialTheme.colorScheme.onPrimary,
                    unselectedColor = MaterialTheme.colorScheme.surfaceContainer,
                    onUnselectedColor = MaterialTheme.colorScheme.onSurface,
                    onClick = { select(dimension) },
                    modifier = Modifier.padding(all = 2.dp),
                    content = {
                        Text(
                            text = title,
                            style = MaterialTheme.typography.labelLarge,
                            fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Medium,
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp)
                        )
                    }
                )
            }
        }

        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            val heading = if (selectedDimension == CategoryDimension.SONG) stringResource(R.string.rhythmstatsscreen_top_songs)
                else stringResource(R.string.stats_top_dimension, stringResource(selectedDimension.title))
            Text(heading,
                Modifier.weight(1f), style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
            TextButton(onClick = { open(selectedDimension) }) { Text(stringResource(R.string.stats_see_all)) }
        }
        Surface(Modifier.fillMaxWidth(), shape = RoundedCornerShape(24.dp), color = MaterialTheme.colorScheme.surfaceContainer) {
            Column {
                selectedDimension.rows(stats).take(PREVIEW_SIZE).forEachIndexed { index, entry ->
                    val art = if (entry is PlaybackStatsRepository.ArtistPlaybackSummary) artists[entry.label]?.artworkUri else null
                    CreditRow(index + 1, entry, useHoursFormat, preview = true, artistArt = art)
                }
            }
        }
        if (selectedDimension == CategoryDimension.SONG && onSaveTopSongsAsPlaylist != null) {
            FilledTonalButton(onClick = onSaveTopSongsAsPlaylist) {
                Text(stringResource(R.string.settings_save_top_songs_as_playlist))
            }
        }
    }
}

@Composable
private fun ListeningHabitsCard(
    stats: PlaybackStatsRepository.PlaybackStatsSummary,
    useHoursFormat: Boolean
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 8.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        Text(
            text = stringResource(R.string.rhythmstatsscreen_listening_habits),
            style = MaterialTheme.typography.titleLarge,
            fontWeight = FontWeight.Bold,
            color = MaterialTheme.colorScheme.onSurface
        )

        val items = buildList {
            add(
                Material3SettingsItem(
                    icon = MaterialSymbolIcon("event_available"),
                    palette = SettingsPalettes.Emerald,
                    title = {
                        Text(
                            text = stringResource(R.string.stats_active_days),
                            style = MaterialTheme.typography.bodyLarge,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                    },
                    trailingContent = {
                        Text(
                            text = pluralStringResource(R.plurals.stats_day_count, stats.activeDays, stats.activeDays),
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                    }
                )
            )

            add(
                Material3SettingsItem(
                    icon = MaterialSymbolIcon("local_fire_department"),
                    palette = SettingsPalettes.Coral,
                    title = {
                        Text(
                            text = stringResource(R.string.stats_longest_streak),
                            style = MaterialTheme.typography.bodyLarge,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                    },
                    trailingContent = {
                        Text(
                            text = pluralStringResource(R.plurals.stats_day_count, stats.longestStreakDays, stats.longestStreakDays),
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                    }
                )
            )

            add(
                Material3SettingsItem(
                    icon = MaterialSymbolIcon("history"),
                    palette = SettingsPalettes.SkyBlue,
                    title = {
                        Text(
                            text = stringResource(R.string.stats_total_sessions),
                            style = MaterialTheme.typography.bodyLarge,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                    },
                    trailingContent = {
                        Text(
                            text = "${stats.totalSessions}",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                    }
                )
            )

            add(
                Material3SettingsItem(
                    icon = MaterialSymbolIcon("hourglass_empty"),
                    palette = SettingsPalettes.Amber,
                    title = {
                        Text(
                            text = stringResource(R.string.stats_avg_session),
                            style = MaterialTheme.typography.bodyLarge,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                    },
                    trailingContent = {
                        Text(
                            text = formatDuration(stats.averageSessionDurationMs, useHoursFormat),
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                    }
                )
            )

            stats.peakDayOfWeek?.let { peakDay ->
                add(
                    Material3SettingsItem(
                        icon = MaterialSymbolIcon("whatshot"),
                        palette = SettingsPalettes.Purple,
                        isHighlighted = true,
                        title = {
                            Text(
                                text = stringResource(R.string.stats_peak_day),
                                style = MaterialTheme.typography.bodyLarge,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                        },
                        trailingContent = {
                            Text(
                                text = peakDay,
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.Bold,
                                color = MaterialTheme.colorScheme.primary
                            )
                        }
                    )
                )
            }
        }

        Material3SettingsGroup(
            items = items,
            containerColor = MaterialTheme.colorScheme.surfaceContainer
        )
    }
}

// ---------------------------------------------------------------------------

@Composable
private fun EmptyStatsView() {
    ExpressiveCookieEmptyState(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 48.dp),
        title = stringResource(R.string.rhythmstatsscreen_no_stats_available_yet),
        subtitle = stringResource(R.string.rhythmstatsscreen_keep_listening_to_build),
        mainIcon = RhythmIcons.BarChart,
        accentIcon = RhythmIcons.TrendingUp,
        cornerIcon = RhythmIcons.MusicNote,
        containerColor = MaterialTheme.colorScheme.primaryContainer,
        contentColor = MaterialTheme.colorScheme.onPrimaryContainer
    )
}

internal fun formatDuration(ms: Long, useHoursFormat: Boolean): String {
    val seconds = ms / 1000
    val hours = seconds / 3600
    val minutes = (seconds % 3600) / 60

    return when {
        useHoursFormat && hours > 0 -> "${hours}h ${minutes}m"
        else -> {
            val totalMinutes = seconds / 60
            if (totalMinutes > 0) "${totalMinutes}m" else "< 1m"
        }
    }
}

internal fun formatDurationAsMinutes(ms: Long, useHoursFormat: Boolean): String {
    val seconds = ms / 1000
    val totalMinutes = seconds / 60
    val hours = totalMinutes / 60
    val minutes = totalMinutes % 60

    return if (useHoursFormat && hours > 0) {
        if (minutes > 0) "${hours}h ${minutes}m" else "${hours}h"
    } else {
        when {
            ms == 0L -> "0 min"
            seconds == 0L -> "< 1 s"
            totalMinutes == 0L -> "$seconds s"
            else -> "$totalMinutes min"
        }
    }
}
