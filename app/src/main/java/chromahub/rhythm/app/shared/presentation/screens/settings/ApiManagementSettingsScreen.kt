/*
 * SPDX-FileCopyrightText: 2025-2027 Anjishnu Nandi <https://github.com/cromaguy>
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

@file:OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)

package chromahub.rhythm.app.shared.presentation.screens.settings




import chromahub.rhythm.app.ui.LocalMiniPlayerPadding
import chromahub.rhythm.app.ui.theme.rememberSettingsMasterCardShape
import androidx.compose.foundation.layout.PaddingValues
import chromahub.rhythm.app.shared.presentation.components.icons.RhythmIcons
import chromahub.rhythm.app.shared.presentation.components.icons.MaterialSymbolIcon
import chromahub.rhythm.app.shared.presentation.components.icons.Icon

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.DocumentsContract
import android.util.Log
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.*
import androidx.compose.animation.core.*
import androidx.compose.animation.core.Spring
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ExperimentalFoundationApi
import chromahub.rhythm.app.R
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.border
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import chromahub.rhythm.app.network.ProviderSettings
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.material3.*
import androidx.compose.material3.CircularWavyProgressIndicator
import androidx.compose.material3.LinearWavyProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Slider
import androidx.compose.material3.TabRowDefaults.tabIndicatorOffset
import androidx.compose.runtime.*
import androidx.compose.ui.unit.dp
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.rememberVectorPainter
import androidx.compose.ui.hapticfeedback.HapticFeedback
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.sp
import androidx.lifecycle.viewmodel.compose.viewModel
import chromahub.rhythm.app.BuildConfig
import chromahub.rhythm.app.shared.data.model.AppSettings
import chromahub.rhythm.app.shared.data.model.Playlist
import chromahub.rhythm.app.shared.data.model.Song
import chromahub.rhythm.app.shared.data.repository.PlaybackStatsRepository
import chromahub.rhythm.app.shared.data.repository.StatsTimeRange
import chromahub.rhythm.app.util.GsonUtils
import chromahub.rhythm.app.util.HapticUtils
import chromahub.rhythm.app.util.HapticType
import coil.compose.AsyncImage
import coil.compose.rememberAsyncImagePainter
import coil.request.ImageRequest
import kotlin.system.exitProcess
import chromahub.rhythm.app.shared.presentation.components.common.CollapsibleHeaderScreen
import chromahub.rhythm.app.shared.presentation.components.common.ButtonGroupStyle
import chromahub.rhythm.app.shared.presentation.components.common.ExpressiveScrollBar
import chromahub.rhythm.app.shared.presentation.components.common.ExpressiveButtonGroup
import chromahub.rhythm.app.shared.presentation.components.common.ExpressiveGroupButton
import chromahub.rhythm.app.shared.presentation.components.bottomsheets.StandardBottomSheetHeader
import chromahub.rhythm.app.shared.presentation.components.common.StyledProgressBar
import chromahub.rhythm.app.shared.presentation.components.common.ProgressStyle
import chromahub.rhythm.app.shared.presentation.components.common.ThumbStyle
import chromahub.rhythm.app.shared.presentation.components.bottomsheets.LicensesBottomSheet
import chromahub.rhythm.app.shared.presentation.components.bottomsheets.UpdateBottomSheet
import chromahub.rhythm.app.ui.utils.LazyListStateSaver
import chromahub.rhythm.app.features.local.presentation.viewmodel.MusicViewModel
import chromahub.rhythm.app.shared.presentation.components.common.ExpressiveShapeProvider
import chromahub.rhythm.app.shared.presentation.components.common.ExpressiveShapes
import chromahub.rhythm.app.shared.presentation.components.common.buildSplashBackdropShapes
import chromahub.rhythm.app.shared.presentation.components.common.SplashBackgroundOrbs
import chromahub.rhythm.app.shared.presentation.viewmodel.AppUpdaterViewModel
import chromahub.rhythm.app.shared.presentation.viewmodel.AppVersion
import chromahub.rhythm.app.ui.theme.getFontPreviewStyle
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.MainScope
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.io.File
import chromahub.rhythm.app.utils.FontLoader
import chromahub.rhythm.app.ui.theme.parseCustomColorScheme
import androidx.compose.ui.viewinterop.AndroidView
import android.widget.TextView
import androidx.compose.foundation.Image
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.core.text.HtmlCompat
import chromahub.rhythm.app.shared.presentation.components.common.M3FourColorCircularLoader
import chromahub.rhythm.app.shared.presentation.components.player.PlayingEqIcon
import chromahub.rhythm.app.shared.presentation.components.dialogs.CreatePlaylistDialog
import chromahub.rhythm.app.shared.presentation.components.dialogs.BulkPlaylistExportDialog
import chromahub.rhythm.app.shared.presentation.components.dialogs.PlaylistImportDialog
import chromahub.rhythm.app.shared.presentation.components.common.rememberExpressiveShape
import chromahub.rhythm.app.shared.presentation.components.dialogs.PlaylistOperationProgressDialog
import chromahub.rhythm.app.shared.presentation.components.dialogs.PlaylistOperationResultDialog
import chromahub.rhythm.app.shared.presentation.components.dialogs.AppRestartDialog
import chromahub.rhythm.app.features.local.presentation.components.settings.HomeSectionOrderBottomSheet
import chromahub.rhythm.app.features.local.presentation.components.settings.LibraryTabOrderBottomSheet
import chromahub.rhythm.app.shared.presentation.components.Material3SettingsGroup

import chromahub.rhythm.app.shared.presentation.screens.settings.TunerSettingRow
import chromahub.rhythm.app.shared.presentation.screens.settings.TunerAnimatedSwitch
import chromahub.rhythm.app.shared.presentation.screens.settings.TunerSettingCard
import chromahub.rhythm.app.shared.presentation.screens.settings.SettingItem
import chromahub.rhythm.app.shared.presentation.screens.settings.SettingGroup


// API Management Screen
@Composable
fun ApiManagementSettingsScreen(onBackClick: () -> Unit) {
    val context = LocalContext.current
    val hapticFeedback = LocalHapticFeedback.current
    val appSettings = AppSettings.getInstance(context)

    // API states
    val integrationsEnabled by appSettings.integrationsEnabled.collectAsState()
    val liteModeState by appSettings.liteModeState.collectAsState()
    val deezerApiEnabled by appSettings.deezerApiEnabled.collectAsState()
    val lrclibApiEnabled by appSettings.lrclibApiEnabled.collectAsState()
    val betterLyricsApiEnabled by appSettings.betterLyricsApiEnabled.collectAsState()
    val options by appSettings.providers.choices.collectAsState()
    val lyricallyApiEnabled by appSettings.lyricallyApiEnabled.collectAsState()
    val wikipediaApiEnabled by appSettings.wikipediaApiEnabled.collectAsState()
    val appleCanvasEnabled by appSettings.appleCanvasEnabled.collectAsState()
    val appleCanvasNetworkMode by appSettings.appleCanvasNetworkMode.collectAsState()
    var showCanvasNetworkModeDialog by remember { mutableStateOf(false) }

    CollapsibleHeaderScreen(
        title = context.getString(R.string.settings_api_management),
        showBackButton = true,
        onBackClick = {
            HapticUtils.performHapticFeedback(context, hapticFeedback, HapticType.HEAVY)
            onBackClick()
        },
        headerContent = {
            Card(
                colors = CardDefaults.cardColors(
                    containerColor = if (integrationsEnabled)
                        MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.3f)
                    else
                        MaterialTheme.colorScheme.surfaceContainer
                ),
                shape = rememberSettingsMasterCardShape(integrationsEnabled),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 24.dp)
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 20.dp, vertical = 12.dp)
                ) {
                    Icon(
                        imageVector = MaterialSymbolIcon("hub"),
                        contentDescription = null,
                        tint = if (integrationsEnabled) {
                            MaterialTheme.colorScheme.primary
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        },
                        modifier = Modifier.size(35.dp)
                    )
                    Spacer(modifier = Modifier.width(16.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = stringResource(if (integrationsEnabled) R.string.status_active else R.string.provider_local),
                            style = MaterialTheme.typography.titleLarge,
                            fontWeight = FontWeight.Bold
                        )
                    }
                    TunerAnimatedSwitch(
                        checked = integrationsEnabled,
                        onCheckedChange = { enabled ->
                            HapticUtils.performHapticFeedback(context, hapticFeedback, HapticType.HEAVY)
                            appSettings.setIntegrationsEnabled(enabled)
                        }
                    )
                }
            }
        }
    ) { modifier ->
        LazyColumn(
            contentPadding = PaddingValues(bottom = 24.dp + LocalMiniPlayerPadding.current.calculateBottomPadding()),
            modifier = modifier
                .fillMaxSize()
                .background(MaterialTheme.colorScheme.background)
                .padding(horizontal = 24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            item { Spacer(modifier = Modifier.height(8.dp)) }


            item {
                Text(stringResource(R.string.provider_privacy), style = MaterialTheme.typography.bodyMedium)
            }

            item {
                Text(
                    text = stringResource(R.string.lyrics_settings_title),
                    style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.padding(start = 16.dp, bottom = 8.dp)
                )
                val items = buildList {
                    if (chromahub.rhythm.app.BuildConfig.ENABLE_LRCLIB) {
                        add(
                            toMaterial3SettingsItem(
                                context = context,
                                hapticFeedback = hapticFeedback,
                                item = SettingItem(
                                    icon = null,
                                    title = stringResource(R.string.onboarding_integration_lrclib),
                                    description = context.getString(R.string.api_lrclib_desc),
                                    enabled = integrationsEnabled,
                                    toggleState = lrclibApiEnabled,
                                    onToggleChange = { enabled -> appSettings.setLrcLibApiEnabled(enabled) }
                                )
                            )
                        )
                    }

                    if (chromahub.rhythm.app.BuildConfig.ENABLE_BETTERLYRICS) {
                        add(
                            toMaterial3SettingsItem(
                                context = context,
                                hapticFeedback = hapticFeedback,
                                item = SettingItem(
                                    icon = null,
                                    title = stringResource(R.string.onboarding_integration_betterlyrics),
                                    description = context.getString(R.string.api_betterlyrics_desc),
                                    enabled = integrationsEnabled,
                                    toggleState = betterLyricsApiEnabled,
                                    onToggleChange = { enabled -> appSettings.setBetterLyricsApiEnabled(enabled) }
                                )
                            )
                        )
                    }

                    if (chromahub.rhythm.app.BuildConfig.ENABLE_LYRICALLY_API) {
                        add(
                            toMaterial3SettingsItem(
                                context = context,
                                hapticFeedback = hapticFeedback,
                                item = SettingItem(
                                    icon = null,
                                    title = stringResource(R.string.apimanagementsettingsscreen_lyrically),
                                    description = context.getString(R.string.lyrically_track_ids),
                                    enabled = integrationsEnabled,
                                    toggleState = lyricallyApiEnabled,
                                    onToggleChange = { enabled -> appSettings.setLyricallyApiEnabled(enabled) }
                                )
                            )
                        )
                    }
                }
                Material3SettingsGroup(items = items, containerColor = MaterialTheme.colorScheme.surfaceContainer)
            }

            item {
                Text(
                    text = stringResource(R.string.external_services),
                    style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.padding(start = 16.dp, bottom = 8.dp)
                )
                val items = buildList {
                    if (chromahub.rhythm.app.BuildConfig.ENABLE_DEEZER) {
                        add(
                            toMaterial3SettingsItem(
                                context = context,
                                hapticFeedback = hapticFeedback,
                                item = SettingItem(
                                    icon = null,
                                    title = stringResource(R.string.onboarding_integration_deezer),
                                    description = context.getString(R.string.api_deezer_desc),
                                    enabled = integrationsEnabled,
                                    toggleState = deezerApiEnabled,
                                    onToggleChange = { enabled -> appSettings.setDeezerApiEnabled(enabled) }
                                )
                            )
                        )
                    }
                    if (chromahub.rhythm.app.BuildConfig.ENABLE_WIKIPEDIA) {
                        add(
                            toMaterial3SettingsItem(
                                context = context,
                                hapticFeedback = hapticFeedback,
                                item = SettingItem(
                                    icon = null,
                                    title = stringResource(R.string.onboarding_integration_wikipedia),
                                    description = stringResource(R.string.onboarding_integration_wikipedia_desc),
                                    enabled = integrationsEnabled,
                                    toggleState = wikipediaApiEnabled,
                                    onToggleChange = { enabled -> appSettings.setWikipediaApiEnabled(enabled) }
                                )
                            )
                        )
                    }
                }
                Material3SettingsGroup(items = items, containerColor = MaterialTheme.colorScheme.surfaceContainer)
            }

            item {
                Text(
                    text = stringResource(R.string.gosettingsscreen_network),
                    style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.padding(start = 16.dp, bottom = 8.dp)
                )
                val items = buildList {
                    for ((option, title) in listOf(
                        ProviderSettings.BULK to R.string.lookup_bulk,
                        ProviderSettings.MOBILE to R.string.provider_mobile,
                        ProviderSettings.CHARGING to R.string.provider_charging
                    )) {
                        add(toMaterial3SettingsItem(context, hapticFeedback = hapticFeedback, item = SettingItem(
                            icon = null,
                            title = stringResource(title),
                            description = null,
                            enabled = integrationsEnabled,
                            toggleState = option in options,
                            onToggleChange = { appSettings.providers.set(option, it) }
                        )))
                    }
                }
                Material3SettingsGroup(items = items, containerColor = MaterialTheme.colorScheme.surfaceContainer)
            }

            item {
                Text(
                    text = stringResource(R.string.settings_section_advanced),
                    style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.padding(start = 16.dp, bottom = 8.dp)
                )
                val items = buildList {
                    add(
                        toMaterial3SettingsItem(
                            context = context,
                            hapticFeedback = hapticFeedback,
                            item = SettingItem(
                                icon = null,
                                title = context.getString(R.string.api_apple_motion_canvas),
                                description = buildString {
                                    append(
                                        context.getString(
                                            R.string.api_apple_motion_canvas_desc,
                                            when (appleCanvasNetworkMode) {
                                                chromahub.rhythm.app.shared.data.model.CanvasNetworkMode.WIFI_ONLY -> context.getString(R.string.api_apple_canvas_wifi)
                                                chromahub.rhythm.app.shared.data.model.CanvasNetworkMode.BOTH -> context.getString(R.string.api_apple_canvas_both)
                                            }
                                        )
                                    )
                                    if (!liteModeState.allowsHeavyVisuals || !liteModeState.allowsBackgroundMediaNetwork) {
                                        append(" • Paused in Lite Mode")
                                    }
                                },
                                enabled = integrationsEnabled,
                                toggleState = appleCanvasEnabled,
                                onToggleChange = { enabled -> appSettings.setAppleCanvasEnabled(enabled) },
                                onClick = {
                                    if (appleCanvasEnabled) {
                                        HapticUtils.performHapticFeedback(context, hapticFeedback, HapticType.LIGHT)
                                        showCanvasNetworkModeDialog = true
                                    }
                                }
                            )
                        )
                    )
                }
                Material3SettingsGroup(items = items, containerColor = MaterialTheme.colorScheme.surfaceContainer)
            }

            if (appleCanvasEnabled || appSettings.providers.prefs.contains(ProviderSettings.APPLE_KEY)) {
                item { ProviderKey(appSettings.providers, ProviderSettings.APPLE_KEY, R.string.provider_apple_key) }
            }
            // Removed services must still let existing users erase stored credentials.
            for ((key, label) in listOf(
                ProviderSettings.YOUTUBE_KEY to R.string.provider_youtube_key,
                ProviderSettings.ACOUSTID_APP to R.string.acoustid_app_key,
                ProviderSettings.ACOUSTID_USER to R.string.acoustid_user_key
            )) {
                if (appSettings.providers.prefs.contains(key)) {
                    item(key = key) { ProviderKey(appSettings.providers, key, label, removalOnly = true) }
                }
            }
            item { Spacer(modifier = Modifier.height(16.dp)) }
        }

        if (showCanvasNetworkModeDialog) {
            CanvasNetworkModeDialog(
                onDismiss = { showCanvasNetworkModeDialog = false },
                appSettings = appSettings,
                context = context,
                haptic = hapticFeedback
            )
        }
    }
}

@Composable
private fun ProviderKey(settings: ProviderSettings, name: String, label: Int, removalOnly: Boolean = false) {
    // Never put the input or a decrypted key in saved state.
    val value = remember { TextFieldState() }
    var stored by remember { mutableStateOf(settings.prefs.contains(name)) }
    var failed by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    fun save(secret: String) {
        busy = true
        scope.launch {
            failed = !kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                settings.saveCredential(name, secret)
            }
            if (!failed) {
                value.edit { replace(0, length, "") }
                stored = secret.isNotEmpty()
            }
            busy = false
        }
    }
    if (removalOnly && !stored) return
    Column {
        if (removalOnly) Text(stringResource(label))
        else OutlinedSecureTextField(
            state = value, enabled = !busy,
            label = { Text(stringResource(label)) },
            modifier = Modifier.fillMaxWidth()
        )
        if (failed) Text(stringResource(R.string.provider_failed), color = MaterialTheme.colorScheme.error)
        else if (stored) Text(stringResource(R.string.provider_stored))
        Row {
            if (!removalOnly) TextButton(onClick = { save(value.text.toString()) }, enabled = !busy && value.text.isNotBlank()) {
                Text(stringResource(R.string.provider_save))
            }
            if (stored) TextButton(onClick = { save("") }, enabled = !busy) {
                Text(stringResource(R.string.provider_forget))
            }
        }
    }
}
