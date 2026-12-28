/*
 * SPDX-FileCopyrightText: 2024-2026 Anjishnu Nandi <https://github.com/cromaguy>
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package chromahub.rhythm.app.shared.presentation.screens

import kotlinx.coroutines.flow.collectLatest
import chromahub.rhythm.app.shared.presentation.components.icons.RhythmIcons
import chromahub.rhythm.app.shared.presentation.components.icons.MaterialSymbolIcon
import android.widget.Toast

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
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
import androidx.compose.ui.res.stringResource
import chromahub.rhythm.app.util.windowScreenWidthDp

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class, ExperimentalFoundationApi::class)
@Composable
fun RhythmStatsScreen(
    navController: NavController,
    viewModel: MusicViewModel = rememberMusicViewModel()
) {
    val context = LocalContext.current
    val hapticFeedback = LocalHapticFeedback.current
    val songs by viewModel.songs.collectAsState()
    val ranges = StatsTab.entries
    val repo = viewModel.getPlaybackStatsRepository()
    var order by rememberSaveable { mutableStateOf(StatsOrder.DURATION) }

    val pagerState = rememberPagerState(
        initialPage = 1, // Default to WEEK (index 1)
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
            TextButton(onClick = { reviewing = true }) { Text(stringResource(R.string.history_review)) }
        },
        showBackButton = true,
        onBackClick = {
            HapticUtils.performHapticFeedback(context, hapticFeedback, HapticType.HEAVY)
            navController.popBackStack()
        },
        headerContent = {
            RhythmTimeRangeTabs(
                selectedRange = ranges[pagerState.currentPage],
                onRangeSelected = { range ->
                    HapticUtils.performHapticFeedback(context, hapticFeedback, HapticType.LIGHT)
                    val index = ranges.indexOf(range).coerceAtLeast(0)
                    coroutineScope.launch {
                        pagerState.animateScrollToPage(index)
                    }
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
                val today = LocalDate.now(repo.zone)
                var period by rememberSaveable {
                    mutableStateOf(when (tab) {
                        StatsTab.YEAR -> today.year.toString()
                        StatsTab.CUSTOM -> "${today.minusDays(6)}..$today"
                        else -> tab.name
                    })
                }
                if (page == pagerState.currentPage) StatsPageContent(
                    period = period,
                    order = order,
                    controls = {
                        if (tab == StatsTab.YEAR || tab == StatsTab.CUSTOM)
                            DateSelector(period, today) { period = it }
                        OrderChips(order) { order = it }
                    },
                    open = { category, song -> navController.openStats(category, period, order, song) },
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
    period: String,
    order: StatsOrder,
    controls: @Composable () -> Unit,
    open: (CategoryDimension, String?) -> Unit,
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
            verticalArrangement = Arrangement.spacedBy(16.dp)) {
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
                    CategoryMetricsSection(stats, category, { category = it }, useHoursFormat, open, save, artistMap)
                } else if (stats.coveredDays > 0) EmptyStatsView()
            }
            val discovery = @Composable {
                DiscoveryToolsCard(activeReRhythm != null, onOpenReRhythm) { showDuplicatesSheet = true }
            }
            if (tablet) {
                Row(horizontalArrangement = Arrangement.spacedBy(28.dp)) {
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(24.dp)) {
                        ListeningOverviewCard(stats, result.previous, useHoursFormat)
                        ListeningCalendar(stats.daily)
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
                ListeningCalendar(stats.daily)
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
            onDeleteSong = { viewModel.deleteSong(it) },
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
        itemsIndexed(StatsTab.entries, key = { _, range -> "tab_${range.name}" }) { index, range ->
            val isSelected = range == selectedRange
            val title = stringResource(range.title)

            TabAnimation(
                index = index,
                selectedIndex = StatsTab.entries.indexOf(selectedRange),
                title = title,
                selectedColor = MaterialTheme.colorScheme.primary,
                onSelectedColor = MaterialTheme.colorScheme.onPrimary,
                unselectedColor = MaterialTheme.colorScheme.surfaceContainer,
                onUnselectedColor = MaterialTheme.colorScheme.onSurface,
                onClick = { onRangeSelected(range) },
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
private fun ListeningOverviewCard(
    stats: PlaybackStatsRepository.PlaybackStatsSummary,
    previousStats: PlaybackStatsRepository.PlaybackStatsSummary?,
    useHoursFormat: Boolean
) {
    val durationText = if (stats.coveredDays == 0L) stringResource(R.string.stats_missing)
        else formatDurationAsMinutes(stats.totalDurationMs, useHoursFormat)

    val coverage = stringResource(if (stats.incomplete) R.string.stats_partial else R.string.stats_coverage,
        stats.coveredDays, stats.zone)
    val comparisonText = remember(stats.totalDurationMs, previousStats?.totalDurationMs, stats.range, useHoursFormat, coverage) {
        val currentMs = stats.totalDurationMs
        val previousMs = previousStats?.totalDurationMs ?: 0L
        
        if (stats.range == StatsTimeRange.ALL_TIME || previousStats == null) {
            coverage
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
                StatsTimeRange.WEEK -> "the previous 7 days"
                StatsTimeRange.MONTH -> "the previous 30 days"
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
                    textAlign = TextAlign.Center
                )
            }

            Text(
                text = if (previousStats == null) comparisonText else "$comparisonText\n$coverage",
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center
            )
        }

        if (stats.coveredDays > 0) Text(metrics(stats.totalPlayCount, "${stats.totalDurationMs} ms"))
        if (stats.range == StatsTimeRange.TODAY && stats.peakHour != null) {
            Text(stringResource(R.string.stats_most_active_at, stats.timeline[stats.peakHour].label))
        }
        if (stats.incomplete && stats.balances.isNotEmpty()) Text(stringResource(R.string.stats_undated))
    }
}

@Composable
internal fun CategoryMetricsSection(
    stats: PlaybackStatsRepository.PlaybackStatsSummary,
    selectedDimension: CategoryDimension,
    select: (CategoryDimension) -> Unit,
    useHoursFormat: Boolean,
    open: (CategoryDimension, String?) -> Unit,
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
            TextButton(onClick = { open(selectedDimension, null) }) { Text(stringResource(R.string.stats_see_all)) }
        }
        Card(Modifier.fillMaxWidth()) {
            selectedDimension.rows(stats).take(PREVIEW_SIZE).forEachIndexed { index, entry ->
                val art = if (entry is PlaybackStatsRepository.ArtistPlaybackSummary) artists[entry.label]?.artworkUri else null
                CreditRow(index + 1, entry, useHoursFormat, preview = true, artistArt = art) {
                    open(CategoryDimension.SONG, it)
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
                            text = "${stats.activeDays} days",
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
                            text = "${stats.longestStreakDays} days",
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

private fun formatDuration(ms: Long, useHoursFormat: Boolean): String {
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
