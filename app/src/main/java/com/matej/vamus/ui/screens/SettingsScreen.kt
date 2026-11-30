package com.matej.vamus.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.Canvas
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import com.matej.vamus.MediaPlaybackService
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.matej.vamus.BuildConfig
import com.matej.vamus.UpdateUiState
import com.matej.vamus.data.*
import com.matej.vamus.ui.components.*
import com.matej.vamus.ui.theme.LocalVamusColors
import com.matej.vamus.ui.theme.parseHexColor
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private enum class ColorTarget { PRIMARY, SECONDARY, BACKGROUND, SURFACE }

/** The original settings page: a grid of category cards, each opening its own drawer. */
private enum class SettingsSection(val emoji: String, val title: String, val description: String) {
    APPEARANCE("🎨", "Appearance & Customization", "Themes, custom color pickers, and background wallpapers."),
    PLAYBACK("🎵", "Playback & Audio", "Autoplay and crossfade transition duration."),
    SERVER("🔗", "Server & API URL", "Configure Flask backend endpoint."),
    SYNC("☁️", "Cloud Sync", "Keep playlists, likes and your playhead the same on every device."),
    STORAGE("💾", "Storage & Cache", "See what's cached, and free up space instantly."),
    BACKUP("📦", "Backup & Restore", "Export your library to a JSON file, or import one."),
    DEVELOPER("🛠️", "Developer Options", "Enable on-screen diagnostic logging panel & debug tools."),
    ABOUT("ℹ️", "About Vamus", "Version details and ad-free music streaming info."),
    DANGER("⚠️", "Danger Zone", "Clear saved data, playlists, and app cache.")
}

@Composable
fun SettingsScreen(
    userState: UserDataState,
    cloudSyncState: CloudSyncUiState,
    cacheStats: CacheStats?,
    updateState: UpdateUiState,
    debugLogs: List<String>,
    onBack: () -> Unit,
    onUpdateTheme: ((ThemeConfig) -> ThemeConfig) -> Unit,
    onPickWallpaper: () -> Unit,
    onSetAutoplay: (Boolean) -> Unit,
    onSetCrossfade: (Boolean) -> Unit,
    onSetCrossfadeDuration: (Int) -> Unit,
    onSetCrossfadeCurve: (CrossfadeCurve) -> Unit,
    onSetCrossfadeOnSkip: (Boolean) -> Unit,
    onSaveServerUrl: (String) -> Unit,
    onConnectCloudSync: (String, String, String) -> Unit,
    onImportPairing: (String) -> Boolean,
    onSyncCloudNow: () -> Unit,
    onDisconnectCloudSync: () -> Unit,
    onRefreshCacheStats: () -> Unit,
    onClearMetadataCache: () -> Unit,
    onClearAudioCache: () -> Unit,
    onSetDevMode: (Boolean) -> Unit,
    onStartDebugPolling: () -> Unit,
    onStopDebugPolling: () -> Unit,
    onClearDebugLogs: () -> Unit,
    onCheckUpdates: () -> Unit,
    onExportBackup: () -> Unit,
    onImportBackup: () -> Unit,
    onClearAllData: () -> Unit,
    onShowToast: (String) -> Unit,
    bottomPadding: PaddingValues
) {
    val colors = LocalVamusColors.current
    val settings = userState.settings
    var openSection by remember { mutableStateOf<SettingsSection?>(null) }

    DisposableEffect(settings.devModeEnabled) {
        if (settings.devModeEnabled) onStartDebugPolling()
        onDispose { onStopDebugPolling() }
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(
            start = 14.dp,
            end = 14.dp,
            top = 16.dp,
            bottom = bottomPadding.calculateBottomPadding() + 16.dp
        ),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        item(key = "set_header") {
            Row(
                modifier = Modifier
                    .statusBarsPadding()
                    .padding(top = 8.dp, bottom = 8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                CircleIconButton(Icons.AutoMirrored.Rounded.ArrowBack, "Go back", onClick = onBack)
                Spacer(Modifier.width(12.dp))
                Column {
                    Text("Settings", fontSize = 28.8.sp, fontWeight = FontWeight.Bold, letterSpacing = (-0.5).sp, color = colors.textPrimary)
                    Spacer(Modifier.height(2.dp))
                    Text(
                        "Customize app appearance, audio preferences, and API connections.",
                        fontSize = 14.sp,
                        color = colors.textSecondary
                    )
                }
            }
        }

        items(SettingsSection.entries, key = { it.name }) { section ->
            SettingsMenuCard(section) { openSection = section }
        }
    }

    when (openSection) {
        SettingsSection.APPEARANCE -> AppearanceDrawer(userState.theme, onUpdateTheme, onPickWallpaper) { openSection = null }
        SettingsSection.PLAYBACK -> VamusDrawer(onDismiss = { openSection = null }, title = "Playback & Audio") {
            SwitchRow(
                title = "Autoplay",
                subtitle = "Keep playing similar songs when the queue ends",
                checked = settings.autoplayEnabled,
                onCheckedChange = onSetAutoplay
            )
            SwitchRow(
                title = "Crossfade",
                subtitle = "Smoothly blend between consecutive tracks",
                checked = settings.crossfadeEnabled,
                onCheckedChange = onSetCrossfade
            )
            if (settings.crossfadeEnabled) {
                LabeledSlider(
                    label = "Crossfade duration",
                    valueLabel = "${settings.crossfadeDurationSec}s",
                    value = settings.crossfadeDurationSec.toFloat(),
                    range = 1f..12f,
                    steps = 10,
                    onChange = { onSetCrossfadeDuration(Math.round(it)) }
                )
                Spacer(Modifier.height(12.dp))
                DrawerLabel("Fade style")
                Spacer(Modifier.height(8.dp))
                Row(
                    modifier = Modifier.horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    CrossfadeCurve.entries.forEach { curve ->
                        VamusChip(
                            text = curve.label,
                            selected = settings.crossfadeCurve == curve,
                            onClick = { onSetCrossfadeCurve(curve) }
                        )
                    }
                }
                CrossfadeCurvePreview(settings.crossfadeCurve, settings.crossfadeDurationSec)
                DrawerHint(settings.crossfadeCurve.description)
                SwitchRow(
                    title = "Crossfade when skipping",
                    subtitle = "Blend quickly (up to 3s) when you tap Next",
                    checked = settings.crossfadeOnSkip,
                    onCheckedChange = onSetCrossfadeOnSkip
                )
            }
        }
        SettingsSection.SERVER -> ServerDrawer(settings.serverUrl, onSaveServerUrl) { openSection = null }
        SettingsSection.SYNC -> CloudSyncDrawer(cloudSyncState, onConnectCloudSync, onImportPairing, onSyncCloudNow, onDisconnectCloudSync, onShowToast) { openSection = null }
        SettingsSection.STORAGE -> VamusDrawer(onDismiss = { openSection = null }, title = "Storage & Cache") {
            LaunchedEffect(Unit) { onRefreshCacheStats() }
            val stats = cacheStats
            val totalEntries = stats?.caches?.sumOf { it.entries } ?: 0
            val totalHits = stats?.caches?.sumOf { it.hits } ?: 0
            StatLine("Audio cache", "${formatBytes(stats?.audioCacheBytes ?: -1L)} / ${formatBytes(stats?.audioCacheMaxBytes ?: 250L * 1024 * 1024)}")
            StatLine("Offline downloads", "${stats?.downloadedTracks ?: userState.downloadedTracks.size} songs • ${formatBytes(stats?.downloadedBytes ?: 0L)}")
            StatLine("Metadata cache", "$totalEntries entries • $totalHits hits")
            StatLine("Stream URLs", "${stats?.streamUrlEntries ?: 0}")
            Spacer(Modifier.height(16.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                PillButton("Clear Metadata", onClick = onClearMetadataCache, style = PillStyle.Secondary, modifier = Modifier.weight(1f))
                PillButton("Clear Audio Cache", onClick = onClearAudioCache, style = PillStyle.Secondary, modifier = Modifier.weight(1f))
            }
            Spacer(Modifier.height(8.dp))
            TextButton(onClick = onRefreshCacheStats) { Text("Refresh stats", color = colors.textSecondary) }
        }
        SettingsSection.BACKUP -> VamusDrawer(onDismiss = { openSection = null }, title = "Backup & Restore") {
            DrawerHint("Save your liked songs, playlists and theme to a JSON file, or restore them from one.")
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                PillButton("Export JSON", icon = Icons.Rounded.Upload, onClick = onExportBackup, style = PillStyle.Secondary, modifier = Modifier.weight(1f))
                PillButton("Import JSON", icon = Icons.Rounded.Download, onClick = onImportBackup, style = PillStyle.Secondary, modifier = Modifier.weight(1f))
            }
        }
        SettingsSection.DEVELOPER -> VamusDrawer(onDismiss = { openSection = null }, title = "Developer Options") {
            SwitchRow(
                title = "Debug logging",
                subtitle = "Stream native & Python playback diagnostics",
                checked = settings.devModeEnabled,
                onCheckedChange = onSetDevMode
            )
            if (settings.devModeEnabled) DebugLogPanel(debugLogs, onClearDebugLogs, onShowToast)
        }
        SettingsSection.ABOUT -> VamusDrawer(onDismiss = { openSection = null }, title = "About Vamus") {
            Text("Vamus v${BuildConfig.VERSION_NAME} (build ${BuildConfig.VERSION_CODE})", fontSize = 15.sp, fontWeight = FontWeight.SemiBold, color = colors.textPrimary)
            Spacer(Modifier.height(4.dp))
            DrawerHint("Ad-free music streaming. Native Android player with a local audio engine.")
            PillButton(
                if (updateState.isChecking) "Checking..." else "Check for Updates",
                icon = Icons.Rounded.SystemUpdate,
                onClick = onCheckUpdates,
                enabled = !updateState.isChecking
            )
        }
        SettingsSection.DANGER -> DangerZoneDrawer(onClearAllData) { openSection = null }
        null -> Unit
    }
}

/** .settings-menu-card */
@Composable
private fun SettingsMenuCard(section: SettingsSection, onClick: () -> Unit) {
    val colors = LocalVamusColors.current
    val danger = section == SettingsSection.DANGER
    val shape = RoundedCornerShape(12.dp)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(colors.surface)
            .border(1.dp, if (danger) colors.danger.copy(alpha = 0.3f) else colors.glassBorder, shape)
            .clickable(onClick = onClick)
            .padding(20.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            modifier = Modifier
                .size(48.dp)
                .clip(RoundedCornerShape(12.dp))
                .background(if (danger) colors.danger.copy(alpha = 0.1f) else Color.White.copy(alpha = 0.06f)),
            contentAlignment = Alignment.Center
        ) {
            Text(section.emoji, fontSize = 22.sp)
        }
        Spacer(Modifier.width(16.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                section.title,
                fontSize = 16.sp,
                fontWeight = FontWeight.SemiBold,
                color = if (danger) colors.danger else colors.textPrimary
            )
            Spacer(Modifier.height(4.dp))
            Text(section.description, fontSize = 13.sp, lineHeight = 17.sp, color = colors.textSecondary)
        }
    }
}

@Composable
private fun AppearanceDrawer(
    theme: ThemeConfig,
    onUpdateTheme: ((ThemeConfig) -> ThemeConfig) -> Unit,
    onPickWallpaper: () -> Unit,
    onDismiss: () -> Unit
) {
    val colors = LocalVamusColors.current
    var colorTarget by remember { mutableStateOf<ColorTarget?>(null) }

    VamusDrawer(onDismiss = onDismiss, title = "Appearance & Customization") {
        DrawerLabel("Color Theme Presets")
        // .theme-preset-grid
        Column(verticalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.padding(top = 12.dp, bottom = 20.dp)) {
            THEME_PRESETS.chunked(2).forEach { row ->
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    row.forEach { preset ->
                        PresetCard(
                            preset = preset,
                            selected = theme.preset == preset.id,
                            modifier = Modifier.weight(1f)
                        ) {
                            onUpdateTheme {
                                it.copy(
                                    preset = preset.id,
                                    primaryHex = preset.primaryHex,
                                    secondaryHex = preset.secondaryHex,
                                    bgHex = preset.bgHex,
                                    surfaceHex = preset.surfaceHex
                                )
                            }
                        }
                    }
                    if (row.size == 1) Spacer(Modifier.weight(1f))
                }
            }
        }

        DrawerLabel("Custom Colors")
        DrawerHint("Tap a swatch to open the color wheel.")
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            ColorSwatchButton("Accent", theme.primaryHex) { colorTarget = ColorTarget.PRIMARY }
            ColorSwatchButton("Hover", theme.secondaryHex) { colorTarget = ColorTarget.SECONDARY }
            ColorSwatchButton("Background", theme.bgHex) { colorTarget = ColorTarget.BACKGROUND }
            ColorSwatchButton("Surface", theme.surfaceHex) { colorTarget = ColorTarget.SURFACE }
        }

        Spacer(Modifier.height(20.dp))
        DrawerLabel("Background Wallpaper")
        Spacer(Modifier.height(10.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            PillButton(
                if (theme.wallpaperUri.isBlank()) "Pick Wallpaper" else "Change Wallpaper",
                icon = Icons.Rounded.Wallpaper,
                onClick = onPickWallpaper,
                style = PillStyle.Secondary,
                modifier = Modifier.weight(1f)
            )
            if (theme.wallpaperUri.isNotBlank()) {
                PillButton("Remove", onClick = { onUpdateTheme { it.copy(wallpaperUri = "") } }, style = PillStyle.Danger)
            }
        }
        if (theme.wallpaperUri.isNotBlank()) {
            Spacer(Modifier.height(8.dp))
            LabeledSlider(
                label = "Wallpaper blur",
                valueLabel = "${theme.wallpaperBlur.toInt()}",
                value = theme.wallpaperBlur,
                range = 0f..28f,
                onChange = { v -> onUpdateTheme { it.copy(wallpaperBlur = v) } }
            )
            LabeledSlider(
                label = "Wallpaper dim",
                valueLabel = "${(theme.wallpaperDim * 100).toInt()}%",
                value = theme.wallpaperDim,
                range = 0.1f..0.9f,
                onChange = { v -> onUpdateTheme { it.copy(wallpaperDim = v) } }
            )
        }
        LabeledSlider(
            label = "Player & nav bar opacity",
            valueLabel = "${(theme.glassOpacity * 100).toInt()}%",
            value = theme.glassOpacity,
            range = 0.35f..0.95f,
            onChange = { v -> onUpdateTheme { it.copy(glassOpacity = v) } }
        )
    }

    colorTarget?.let { target ->
        val (title, initial) = when (target) {
            ColorTarget.PRIMARY -> "Primary Accent" to theme.primaryHex
            ColorTarget.SECONDARY -> "Accent Hover" to theme.secondaryHex
            ColorTarget.BACKGROUND -> "App Background" to theme.bgHex
            ColorTarget.SURFACE -> "Card Surface" to theme.surfaceHex
        }
        ColorWheelDialog(
            title = title,
            initialHex = initial,
            onDismiss = { colorTarget = null },
            onColorSelected = { hex ->
                onUpdateTheme {
                    when (target) {
                        ColorTarget.PRIMARY -> it.copy(preset = "custom", primaryHex = hex)
                        ColorTarget.SECONDARY -> it.copy(preset = "custom", secondaryHex = hex)
                        ColorTarget.BACKGROUND -> it.copy(preset = "custom", bgHex = hex)
                        ColorTarget.SURFACE -> it.copy(preset = "custom", surfaceHex = hex)
                    }
                }
                colorTarget = null
            }
        )
    }
}

/** .theme-preset-card — three dots (background, surface, accent) and a name. */
@Composable
private fun PresetCard(preset: ThemePreset, selected: Boolean, modifier: Modifier = Modifier, onClick: () -> Unit) {
    val colors = LocalVamusColors.current
    val shape = RoundedCornerShape(8.dp)
    Column(
        modifier = modifier
            .clip(shape)
            .background(colors.surface)
            .border(2.dp, if (selected) colors.primary else Color.White.copy(alpha = 0.08f), shape)
            .clickable(onClick = onClick)
            .padding(12.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            listOf(preset.bgHex, preset.surfaceHex, preset.primaryHex).forEach { hex ->
                Box(
                    modifier = Modifier
                        .size(16.dp)
                        .clip(CircleShape)
                        .background(parseHexColor(hex, Color.Black))
                        .border(1.dp, Color.White.copy(alpha = 0.2f), CircleShape)
                )
            }
        }
        Spacer(Modifier.height(8.dp))
        Text(preset.name, fontSize = 12.8.sp, fontWeight = FontWeight.SemiBold, color = colors.textPrimary, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
private fun ServerDrawer(currentUrl: String, onSave: (String) -> Unit, onDismiss: () -> Unit) {
    var serverInput by remember(currentUrl) { mutableStateOf(currentUrl) }
    VamusDrawer(onDismiss = onDismiss, title = "Server & API URL") {
        DrawerHint("The backend Vamus talks to for search, streams and lyrics.")
        OutlinedTextField(
            value = serverInput,
            onValueChange = { serverInput = it },
            label = { Text("Backend URL") },
            singleLine = true,
            colors = vamusTextFieldColors(),
            modifier = Modifier.fillMaxWidth()
        )
        Spacer(Modifier.height(16.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp, Alignment.End), modifier = Modifier.fillMaxWidth()) {
            ModalButton("Reset to Local", primary = false) {
                serverInput = "http://127.0.0.1:5000"
                onSave("http://127.0.0.1:5000")
            }
            ModalButton("Save", primary = true) { onSave(serverInput) }
        }
    }
}

@Composable
private fun CloudSyncDrawer(
    cloudSyncState: CloudSyncUiState,
    onConnect: (String, String, String) -> Unit,
    onImportPairing: (String) -> Boolean,
    onSyncNow: () -> Unit,
    onDisconnect: () -> Unit,
    onShowToast: (String) -> Unit,
    onDismiss: () -> Unit
) {
    val colors = LocalVamusColors.current
    val clipboard = LocalClipboardManager.current
    var supaUrl by remember(cloudSyncState.config.supabaseUrl) { mutableStateOf(cloudSyncState.config.supabaseUrl) }
    var supaKey by remember(cloudSyncState.config.anonKey) { mutableStateOf(cloudSyncState.config.anonKey) }
    var syncCode by remember(cloudSyncState.config.syncCode) { mutableStateOf(cloudSyncState.config.syncCode) }
    var pairingInput by remember { mutableStateOf("") }
    val lastSyncedLabel = remember(cloudSyncState.lastSyncedAt) {
        if (cloudSyncState.lastSyncedAt > 0) {
            SimpleDateFormat("MMM d, HH:mm", Locale.getDefault()).format(Date(cloudSyncState.lastSyncedAt))
        } else "Never"
    }

    VamusDrawer(onDismiss = onDismiss, title = "Cloud Sync") {
        DrawerHint("Status: ${cloudSyncState.status} • Last sync: $lastSyncedLabel")

        DrawerLabel("Quick pair")
        Spacer(Modifier.height(8.dp))
        OutlinedTextField(
            value = pairingInput,
            onValueChange = { pairingInput = it },
            placeholder = { Text("vamus1:...") },
            singleLine = true,
            colors = vamusTextFieldColors(),
            modifier = Modifier.fillMaxWidth()
        )
        Spacer(Modifier.height(10.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            PillButton(
                "Import Pair",
                onClick = {
                    if (onImportPairing(pairingInput)) pairingInput = "" else onShowToast("Invalid vamus1: pairing string")
                },
                enabled = pairingInput.isNotBlank(),
                style = PillStyle.Secondary,
                compact = true
            )
            if (cloudSyncState.config.isConfigured) {
                PillButton(
                    "Copy Pair",
                    onClick = {
                        clipboard.setText(AnnotatedString(CloudSyncLogic.encodePairing(cloudSyncState.config)))
                        onShowToast("Pairing string copied to clipboard")
                    },
                    style = PillStyle.Secondary,
                    compact = true
                )
            }
        }

        HorizontalDivider(modifier = Modifier.padding(vertical = 20.dp), color = colors.glassBorder)

        DrawerLabel("Supabase connection")
        Spacer(Modifier.height(8.dp))
        OutlinedTextField(
            value = supaUrl,
            onValueChange = { supaUrl = it },
            label = { Text("Project URL") },
            singleLine = true,
            colors = vamusTextFieldColors(),
            modifier = Modifier.fillMaxWidth()
        )
        Spacer(Modifier.height(8.dp))
        OutlinedTextField(
            value = supaKey,
            onValueChange = { supaKey = it },
            label = { Text("Anon key") },
            visualTransformation = PasswordVisualTransformation(),
            singleLine = true,
            colors = vamusTextFieldColors(),
            modifier = Modifier.fillMaxWidth()
        )
        Spacer(Modifier.height(8.dp))
        OutlinedTextField(
            value = syncCode,
            onValueChange = { syncCode = it },
            label = { Text("Sync passphrase") },
            singleLine = true,
            colors = vamusTextFieldColors(),
            modifier = Modifier.fillMaxWidth()
        )
        Spacer(Modifier.height(16.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            PillButton(
                "Connect & Sync",
                onClick = { onConnect(supaUrl, supaKey, syncCode) },
                enabled = supaUrl.isNotBlank() && supaKey.isNotBlank() && syncCode.isNotBlank() && !cloudSyncState.isSyncing
            )
            if (cloudSyncState.config.isConfigured) {
                PillButton(
                    if (cloudSyncState.isSyncing) "Syncing..." else "Sync Now",
                    onClick = onSyncNow,
                    enabled = !cloudSyncState.isSyncing,
                    style = PillStyle.Secondary
                )
            }
        }
        if (cloudSyncState.config.isConfigured) {
            Spacer(Modifier.height(8.dp))
            TextButton(onClick = onDisconnect) { Text("Disconnect", color = colors.danger) }
        }
    }
}

@Composable
private fun DebugLogPanel(debugLogs: List<String>, onClearDebugLogs: () -> Unit, onShowToast: (String) -> Unit) {
    val colors = LocalVamusColors.current
    val clipboard = LocalClipboardManager.current
    val logScroll = rememberScrollState()
    val logText = remember(debugLogs) {
        if (debugLogs.isEmpty()) "Waiting for log events..." else debugLogs.takeLast(80).joinToString("\n")
    }
    LaunchedEffect(debugLogs.size) { logScroll.animateScrollTo(logScroll.maxValue) }

    Spacer(Modifier.height(12.dp))
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text("Live logs (${debugLogs.size})", fontSize = 13.sp, color = colors.textSecondary)
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            PillButton(
                "Copy",
                onClick = {
                    clipboard.setText(AnnotatedString(logText))
                    onShowToast("Debug logs copied")
                },
                enabled = debugLogs.isNotEmpty(),
                style = PillStyle.Secondary,
                compact = true
            )
            PillButton("Clear", onClick = onClearDebugLogs, style = PillStyle.Secondary, compact = true)
        }
    }
    Spacer(Modifier.height(8.dp))
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(200.dp)
            .clip(RoundedCornerShape(8.dp))
            .background(Color.Black.copy(alpha = 0.55f))
            .border(1.dp, colors.glassBorder, RoundedCornerShape(8.dp))
            .verticalScroll(logScroll)
            .padding(10.dp)
    ) {
        Text(logText, fontFamily = FontFamily.Monospace, fontSize = 11.sp, lineHeight = 15.sp, color = Color(0xFF86EFAC))
    }
}

@Composable
private fun DangerZoneDrawer(onClearAllData: () -> Unit, onDismiss: () -> Unit) {
    val colors = LocalVamusColors.current
    var confirm by remember { mutableStateOf(false) }
    VamusDrawer(onDismiss = onDismiss, title = "Danger Zone") {
        DrawerHint("Clears liked songs, playlists, history, and resets your theme. Offline downloads stay on the device.")
        if (!confirm) {
            PillButton("Clear All Data", icon = Icons.Rounded.DeleteForever, onClick = { confirm = true }, style = PillStyle.Danger, modifier = Modifier.fillMaxWidth())
        } else {
            Text("This can't be undone. Clear everything?", fontSize = 14.sp, fontWeight = FontWeight.SemiBold, color = colors.danger)
            Spacer(Modifier.height(12.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp, Alignment.End), modifier = Modifier.fillMaxWidth()) {
                ModalButton("Cancel", primary = false) { confirm = false }
                PillButton(
                    "Clear Everything",
                    style = PillStyle.Danger,
                    compact = true,
                    onClick = {
                        onClearAllData()
                        onDismiss()
                    }
                )
            }
        }
    }
}

@Composable
private fun DrawerLabel(text: String) {
    Text(text, fontSize = 15.sp, fontWeight = FontWeight.SemiBold, color = LocalVamusColors.current.textPrimary)
}

@Composable
private fun DrawerHint(text: String) {
    Text(
        text,
        fontSize = 13.sp,
        lineHeight = 18.sp,
        color = LocalVamusColors.current.textSecondary,
        modifier = Modifier.padding(top = 4.dp, bottom = 12.dp)
    )
}

@Composable
private fun StatLine(label: String, value: String) {
    val colors = LocalVamusColors.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 6.dp),
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Text(label, fontSize = 14.sp, color = colors.textSecondary)
        Text(value, fontSize = 14.sp, fontWeight = FontWeight.Medium, color = colors.textPrimary)
    }
}

@Composable
private fun SwitchRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit
) {
    val colors = LocalVamusColors.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(title, fontSize = 15.sp, fontWeight = FontWeight.SemiBold, color = colors.textPrimary)
            Text(subtitle, fontSize = 13.sp, color = colors.textSecondary)
        }
        Spacer(Modifier.width(16.dp))
        Switch(checked = checked, onCheckedChange = onCheckedChange, colors = vamusSwitchColors())
    }
}

@Composable
private fun LabeledSlider(
    label: String,
    valueLabel: String,
    value: Float,
    range: ClosedFloatingPointRange<Float>,
    steps: Int = 0,
    onChange: (Float) -> Unit
) {
    val colors = LocalVamusColors.current
    Column(modifier = Modifier.fillMaxWidth().padding(top = 8.dp)) {
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text(label, fontSize = 14.sp, color = colors.textPrimary)
            Text(valueLabel, fontSize = 14.sp, fontWeight = FontWeight.SemiBold, color = colors.primary)
        }
        Slider(
            value = value.coerceIn(range.start, range.endInclusive),
            onValueChange = onChange,
            valueRange = range,
            steps = steps,
            colors = vamusSliderColors()
        )
    }
}

/** Draws how the outgoing (dim) and incoming (accent) song volumes overlap. */
@Composable
private fun CrossfadeCurvePreview(curve: CrossfadeCurve, durationSec: Int) {
    val colors = LocalVamusColors.current
    val outColor = colors.textSecondary
    val inColor = colors.primary
    Column(modifier = Modifier.fillMaxWidth().padding(top = 12.dp)) {
        Canvas(
            modifier = Modifier
                .fillMaxWidth()
                .height(64.dp)
                .clip(RoundedCornerShape(10.dp))
                .background(colors.glassBorder.copy(alpha = 0.25f))
        ) {
            val stroke = Stroke(width = 2.5.dp.toPx())
            fun curvePath(gain: (Float) -> Float) = Path().apply {
                val n = 48
                for (i in 0..n) {
                    val p = i / n.toFloat()
                    val x = p * size.width
                    val y = size.height - gain(p) * size.height * 0.86f - size.height * 0.07f
                    if (i == 0) moveTo(x, y) else lineTo(x, y)
                }
            }
            drawPath(curvePath { MediaPlaybackService.fadeOutGain(curve.wire, it) }, outColor, style = stroke)
            drawPath(curvePath { MediaPlaybackService.fadeInGain(curve.wire, it) }, inColor, style = stroke)
        }
        Row(modifier = Modifier.fillMaxWidth().padding(top = 4.dp), horizontalArrangement = Arrangement.SpaceBetween) {
            Text("Current song", fontSize = 12.sp, color = outColor)
            Text("${durationSec}s", fontSize = 12.sp, color = colors.textSecondary)
            Text("Next song", fontSize = 12.sp, color = inColor)
        }
    }
}

@Composable
private fun ColorSwatchButton(label: String, hex: String, onClick: () -> Unit) {
    val colors = LocalVamusColors.current
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        modifier = Modifier
            .clip(RoundedCornerShape(8.dp))
            .clickable(onClick = onClick)
            .padding(6.dp)
    ) {
        Box(
            modifier = Modifier
                .size(36.dp)
                .clip(CircleShape)
                .background(parseHexColor(hex, colors.primary))
                .border(2.dp, Color.White.copy(alpha = 0.35f), CircleShape)
        )
        Spacer(Modifier.height(6.dp))
        Text(label, fontSize = 12.sp, color = colors.textSecondary)
    }
}
