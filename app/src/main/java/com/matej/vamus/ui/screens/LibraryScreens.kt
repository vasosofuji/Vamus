package com.matej.vamus.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.matej.vamus.VamusRoute
import com.matej.vamus.data.*
import com.matej.vamus.ui.components.*
import com.matej.vamus.ui.theme.LocalVamusColors
import com.matej.vamus.ui.theme.parseHexColor

private val PlaylistGradientStart = Color(0xFF4C1D95)
private val PlaylistGradientEnd = Color(0xFF7C3AED)

@Composable
fun LibraryScreen(
    userState: UserDataState,
    onNavigate: (VamusRoute) -> Unit,
    onCreatePlaylistClick: () -> Unit,
    bottomPadding: PaddingValues
) {
    val colors = LocalVamusColors.current
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(
            start = 14.dp,
            end = 14.dp,
            top = 16.dp,
            bottom = bottomPadding.calculateBottomPadding() + 16.dp
        )
    ) {
        item(key = "lib_header") {
            Text(
                "Your Library",
                style = MaterialTheme.typography.headlineMedium,
                color = colors.textPrimary,
                modifier = Modifier
                    .statusBarsPadding()
                    .padding(top = 8.dp, bottom = 24.dp)
            )
        }

        item(key = "downloads_card") {
            LibraryBannerCard(
                title = "Downloaded Songs",
                subtitle = pluralize(userState.downloadedTracks.size, "song"),
                icon = Icons.Rounded.Download,
                accent = Color(0xFF10B981),
                onClick = { onNavigate(VamusRoute.Downloads) }
            )
        }

        item(key = "liked_card") {
            LibraryBannerCard(
                title = "Liked Songs",
                subtitle = pluralize(userState.likedSongs.size, "song"),
                icon = Icons.Rounded.Favorite,
                accent = Color(0xFF3B82F6),
                onClick = { onNavigate(VamusRoute.Liked) },
                modifier = Modifier.padding(top = 12.dp)
            )
        }

        item(key = "pl_header") {
            SectionTitle(
                text = "Playlists",
                modifier = Modifier.padding(top = 32.dp, bottom = 24.dp),
                trailing = if (userState.playlists.isNotEmpty()) {
                    { PillButton("+ Create Playlist", onClick = onCreatePlaylistClick) }
                } else null
            )
        }

        if (userState.playlists.isEmpty()) {
            item(key = "pl_empty") {
                EmptyState(
                    title = "No playlists yet",
                    subtitle = "Create your first playlist",
                    icon = Icons.Rounded.MusicNote,
                    action = { PillButton("Create Playlist", onClick = onCreatePlaylistClick) }
                )
            }
        } else {
            // .card-grid.playlist-grid — minmax(120px, 1fr), two columns on a phone
            items(userState.playlists.chunked(2), key = { row -> "plrow_${row.first().id}" }) { row ->
                Row(
                    modifier = Modifier.padding(bottom = 12.dp),
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    row.forEach { pl ->
                        PlaylistCard(pl, onClick = { onNavigate(VamusRoute.PlaylistDetail(pl.id)) }, modifier = Modifier.weight(1f))
                    }
                    if (row.size == 1) Spacer(Modifier.weight(1f))
                }
            }
        }
    }
}

/** .settings-menu-card styled as the Library's "Downloaded Songs" banner. */
@Composable
private fun LibraryBannerCard(
    title: String,
    subtitle: String,
    icon: ImageVector,
    accent: Color,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val colors = LocalVamusColors.current
    val shape = RoundedCornerShape(12.dp)
    Row(
        modifier = modifier
            .fillMaxWidth()
            .clip(shape)
            .background(Brush.linearGradient(listOf(accent.copy(alpha = 0.15f), accent.copy(alpha = 0.05f))))
            .border(1.dp, accent.copy(alpha = 0.3f), shape)
            .clickable(onClick = onClick)
            .padding(20.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            modifier = Modifier
                .size(48.dp)
                .clip(RoundedCornerShape(12.dp))
                .background(Color.White.copy(alpha = 0.06f)),
            contentAlignment = Alignment.Center
        ) {
            Icon(icon, contentDescription = null, tint = accent, modifier = Modifier.size(20.dp))
        }
        Spacer(Modifier.width(16.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(title, fontSize = 17.6.sp, fontWeight = FontWeight.Bold, color = colors.textPrimary)
            Spacer(Modifier.height(4.dp))
            Text(subtitle, fontSize = 13.sp, color = colors.textSecondary)
        }
        Text("→", fontSize = 19.sp, color = colors.textMuted)
    }
}

@Composable
private fun PlaylistCard(playlist: Playlist, onClick: () -> Unit, modifier: Modifier = Modifier) {
    val colors = LocalVamusColors.current
    val shape = RoundedCornerShape(8.dp)
    Column(
        modifier = modifier
            .clip(shape)
            .background(colors.surface)
            .border(1.dp, colors.glassBorder, shape)
            .clickable(onClick = onClick)
            .padding(8.dp)
    ) {
        PlaylistCover(
            playlist = playlist,
            modifier = Modifier
                .fillMaxWidth()
                .aspectRatio(1f)
        )
        Spacer(Modifier.height(6.dp))
        Text(
            playlist.name,
            fontSize = 13.sp,
            lineHeight = 16.sp,
            fontWeight = FontWeight.Bold,
            color = colors.textPrimary,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis
        )
        Spacer(Modifier.height(2.dp))
        Text(pluralize(playlist.tracks.size, "song"), fontSize = 11.5.sp, color = colors.textSecondary)
    }
}

@Composable
private fun PlaylistCover(playlist: Playlist, modifier: Modifier = Modifier, corner: Int = 4, iconSize: Int = 22) {
    if (playlist.customCover.isNotBlank()) {
        ArtworkImage(
            primaryUrl = playlist.customCover,
            contentDescription = playlist.name,
            shape = RoundedCornerShape(corner.dp),
            modifier = modifier
        )
    } else {
        Box(
            modifier = modifier
                .clip(RoundedCornerShape(corner.dp))
                .background(
                    Brush.linearGradient(
                        listOf(parseHexColor(playlist.customColor, PlaylistGradientStart), PlaylistGradientEnd)
                    )
                ),
            contentAlignment = Alignment.Center
        ) {
            Icon(Icons.Rounded.MusicNote, contentDescription = null, tint = Color.White, modifier = Modifier.size(iconSize.dp))
        }
    }
}

/** Liked Songs / Downloaded Songs pages: gradient hero, Play All + Shuffle, track list. */
@Composable
fun TrackCollectionScreen(
    title: String,
    tracks: List<Track>,
    heroBackground: Brush,
    iconBackground: Brush,
    icon: ImageVector,
    emptyTitle: String,
    emptySubtitle: String,
    userState: UserDataState,
    playback: PlaybackUiState,
    downloadingIds: Set<String>,
    onPlayTrack: (Track, List<Track>) -> Unit,
    onPlayAll: (List<Track>, Boolean) -> Unit,
    onTrackLongPress: (Track) -> Unit,
    onToggleLike: (Track) -> Unit,
    onSwipeToQueue: (Track) -> Unit,
    onOpenArtist: (String, String) -> Unit,
    bottomPadding: PaddingValues,
    onRemoveTrack: ((Track) -> Unit)? = null
) {
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(
            start = 14.dp,
            end = 14.dp,
            top = 16.dp,
            bottom = bottomPadding.calculateBottomPadding() + 16.dp
        )
    ) {
        item(key = "col_header") {
            CollectionHero(
                title = title,
                meta = pluralize(tracks.size, "song"),
                background = heroBackground,
                modifier = Modifier.statusBarsPadding()
            ) {
                HeroIconBox(icon = icon, background = iconBackground)
            }
        }

        if (tracks.isEmpty()) {
            item(key = "col_empty") {
                EmptyState(title = emptyTitle, subtitle = emptySubtitle, icon = icon, modifier = Modifier.padding(top = 24.dp))
            }
        } else {
            item(key = "col_actions") {
                Row(
                    modifier = Modifier.padding(vertical = 24.dp),
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    PillButton("Play All", icon = Icons.Rounded.PlayArrow, onClick = { onPlayAll(tracks, false) })
                    PillButton("Shuffle", icon = Icons.Rounded.Shuffle, style = PillStyle.Secondary, onClick = { onPlayAll(tracks, true) })
                }
            }
            itemsIndexed(tracks, key = { idx, t -> "col_${idx}_${t.id}" }) { _, track ->
                TrackRow(
                    track = track,
                    isCurrent = playback.currentTrack?.id == track.id,
                    isLiked = userState.likedIds.contains(track.id),
                    isDownloaded = userState.downloadedIds.contains(track.id),
                    isDownloading = downloadingIds.contains(track.id),
                    onClick = { onPlayTrack(track, tracks) },
                    onLongPress = { onTrackLongPress(track) },
                    onToggleLike = { onToggleLike(track) },
                    onSwipeToQueue = { onSwipeToQueue(track) },
                    onArtistClick = { onOpenArtist(track.artistId, track.artist) },
                    onRemove = onRemoveTrack?.let { remove -> { remove(track) } }
                )
            }
        }
    }
}

@Composable
fun PlaylistDetailScreen(
    playlist: Playlist?,
    userState: UserDataState,
    playback: PlaybackUiState,
    downloadingIds: Set<String>,
    onBack: () -> Unit,
    onPlayTrack: (Track, List<Track>) -> Unit,
    onPlayAll: (List<Track>, Boolean) -> Unit,
    onRemoveTrack: (String, String) -> Unit,
    onDeletePlaylist: (String) -> Unit,
    onUpdateCustomization: (String, String?, String?, String?, String?) -> Unit,
    onPickCoverImage: (String) -> Unit,
    onPickBannerImage: (String) -> Unit,
    onTrackLongPress: (Track) -> Unit,
    onToggleLike: (Track) -> Unit,
    onSwipeToQueue: (Track) -> Unit,
    onOpenArtist: (String, String) -> Unit,
    bottomPadding: PaddingValues
) {
    val colors = LocalVamusColors.current
    if (playlist == null) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .statusBarsPadding()
                .padding(14.dp)
        ) {
            EmptyState(title = "Playlist not found")
        }
        return
    }

    var showCustomize by remember { mutableStateOf(false) }
    var showDeleteConfirm by remember { mutableStateOf(false) }
    var showColorWheel by remember { mutableStateOf(false) }

    val heroBackground = if (playlist.customColor.isNotBlank()) {
        Brush.linearGradient(listOf(parseHexColor(playlist.customColor, PlaylistGradientStart), Color.Black.copy(alpha = 0.8f)))
    } else {
        Brush.linearGradient(listOf(PlaylistGradientStart, PlaylistGradientEnd))
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(
            start = 14.dp,
            end = 14.dp,
            top = 16.dp,
            bottom = bottomPadding.calculateBottomPadding() + 16.dp
        )
    ) {
        item(key = "pl_hero") {
            CollectionHero(
                title = playlist.name,
                meta = pluralize(playlist.tracks.size, "song"),
                background = heroBackground,
                typeLabel = "Playlist",
                backgroundImage = playlist.customBanner,
                modifier = Modifier.statusBarsPadding()
            ) {
                if (playlist.customCover.isNotBlank()) {
                    PlaylistCover(playlist, modifier = Modifier.size(120.dp), corner = 12)
                } else {
                    HeroIconBox(
                        icon = Icons.Rounded.MusicNote,
                        background = Brush.linearGradient(listOf(PlaylistGradientStart, PlaylistGradientEnd))
                    )
                }
            }
        }

        // .playlist-actions-row
        item(key = "pl_actions") {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 20.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                if (playlist.tracks.isNotEmpty()) {
                    PillButton("Play All", icon = Icons.Rounded.PlayArrow, onClick = { onPlayAll(playlist.tracks, false) }, modifier = Modifier.weight(1f))
                    PillButton("Shuffle", icon = Icons.Rounded.Shuffle, style = PillStyle.Secondary, onClick = { onPlayAll(playlist.tracks, true) }, modifier = Modifier.weight(1f))
                } else {
                    PillButton("Customize", icon = Icons.Rounded.Palette, style = PillStyle.Secondary, onClick = { showCustomize = true }, modifier = Modifier.weight(1f))
                }
                if (playlist.tracks.isNotEmpty()) {
                    CircleIconButton(
                        icon = Icons.Rounded.Palette,
                        contentDescription = "Customize",
                        onClick = { showCustomize = true },
                        background = Color.White.copy(alpha = 0.07f),
                        iconSize = 18.dp
                    )
                }
                CircleIconButton(
                    icon = Icons.Rounded.DeleteOutline,
                    contentDescription = "Delete playlist",
                    onClick = { showDeleteConfirm = true },
                    tint = colors.danger,
                    background = colors.danger.copy(alpha = 0.1f),
                    bordered = false,
                    iconSize = 18.dp
                )
            }
        }

        if (playlist.tracks.isEmpty()) {
            item(key = "pl_empty") {
                EmptyState(title = "No songs yet", subtitle = "Search for songs and add them to this playlist")
            }
        } else {
            itemsIndexed(playlist.tracks, key = { idx, t -> "plt_${idx}_${t.id}" }) { _, track ->
                TrackRow(
                    track = track,
                    isCurrent = playback.currentTrack?.id == track.id,
                    isLiked = userState.likedIds.contains(track.id),
                    isDownloaded = userState.downloadedIds.contains(track.id),
                    isDownloading = downloadingIds.contains(track.id),
                    onClick = { onPlayTrack(track, playlist.tracks) },
                    onLongPress = { onTrackLongPress(track) },
                    onToggleLike = { onToggleLike(track) },
                    onSwipeToQueue = { onSwipeToQueue(track) },
                    onArtistClick = { onOpenArtist(track.artistId, track.artist) },
                    onRemove = { onRemoveTrack(playlist.id, track.id) }
                )
            }
        }
    }

    if (showCustomize) {
        var nameInput by remember(playlist.id) { mutableStateOf(playlist.name) }
        VamusDrawer(onDismiss = { showCustomize = false }, title = "Customize Playlist") {
            OutlinedTextField(
                value = nameInput,
                onValueChange = { nameInput = it },
                label = { Text("Playlist name") },
                singleLine = true,
                colors = vamusTextFieldColors(),
                modifier = Modifier.fillMaxWidth()
            )
            Spacer(Modifier.height(16.dp))
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                PillButton("Custom Cover Image", icon = Icons.Rounded.Image, style = PillStyle.Secondary, onClick = { onPickCoverImage(playlist.id) }, modifier = Modifier.fillMaxWidth())
                PillButton("Custom Banner Image", icon = Icons.Rounded.Panorama, style = PillStyle.Secondary, onClick = { onPickBannerImage(playlist.id) }, modifier = Modifier.fillMaxWidth())
                PillButton("Background Color", icon = Icons.Rounded.ColorLens, style = PillStyle.Secondary, onClick = { showColorWheel = true }, modifier = Modifier.fillMaxWidth())
            }
            Spacer(Modifier.height(8.dp))
            TextButton(
                onClick = {
                    onUpdateCustomization(playlist.id, nameInput, "", "", "")
                    showCustomize = false
                },
                modifier = Modifier.fillMaxWidth()
            ) {
                Text("Reset custom visuals", color = colors.textMuted)
            }
            Spacer(Modifier.height(8.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp, Alignment.End)
            ) {
                ModalButton("Close", primary = false) { showCustomize = false }
                ModalButton("Save", primary = true) {
                    onUpdateCustomization(playlist.id, nameInput, null, null, null)
                    showCustomize = false
                }
            }
        }
    }

    if (showColorWheel) {
        ColorWheelDialog(
            title = "Playlist Color",
            initialHex = playlist.customColor.ifBlank { "#4c1d95" },
            onDismiss = { showColorWheel = false },
            onColorSelected = { hex ->
                onUpdateCustomization(playlist.id, null, null, null, hex)
                showColorWheel = false
            }
        )
    }

    if (showDeleteConfirm) {
        AlertDialog(
            onDismissRequest = { showDeleteConfirm = false },
            containerColor = colors.surface,
            title = { Text("Delete this playlist?", color = colors.textPrimary, fontSize = 18.sp, fontWeight = FontWeight.SemiBold) },
            text = { Text("\"${playlist.name}\" will be removed from your library. Offline downloads are kept.", color = colors.textSecondary) },
            confirmButton = {
                PillButton(
                    "Delete",
                    style = PillStyle.Danger,
                    compact = true,
                    onClick = {
                        showDeleteConfirm = false
                        onDeletePlaylist(playlist.id)
                        onBack()
                    }
                )
            },
            dismissButton = {
                ModalButton("Cancel", primary = false) { showDeleteConfirm = false }
            }
        )
    }
}
