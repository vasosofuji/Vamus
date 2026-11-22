package com.matej.vamus.ui.screens

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Album
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Shuffle
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.matej.vamus.AlbumUiState
import com.matej.vamus.data.*
import com.matej.vamus.ui.components.*
import com.matej.vamus.ui.theme.LocalVamusColors

@Composable
fun AlbumScreen(
    albumState: AlbumUiState,
    userState: UserDataState,
    playback: PlaybackUiState,
    downloadingIds: Set<String>,
    onBack: () -> Unit,
    onOpenArtist: (String, String) -> Unit,
    onPlayTrack: (Track, List<Track>) -> Unit,
    onPlayAll: (List<Track>, Boolean) -> Unit,
    onTrackLongPress: (Track) -> Unit,
    onToggleLike: (Track) -> Unit,
    onSwipeToQueue: (Track) -> Unit,
    bottomPadding: PaddingValues
) {
    val colors = LocalVamusColors.current
    val detail = albumState.detail

    if (albumState.isLoading && detail == null) {
        PageLoader("Loading album...", modifier = Modifier.statusBarsPadding().padding(top = 16.dp))
        return
    }

    if (detail == null) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .statusBarsPadding()
                .padding(14.dp)
        ) {
            EmptyState(
                title = "Couldn't load this album",
                subtitle = albumState.error ?: "It may no longer be available, or the connection dropped.",
                action = { PillButton("Go Back", onClick = onBack, style = PillStyle.Secondary) }
            )
        }
        return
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
        // .hero-section.album-hero
        item(key = "album_hero") {
            CollectionHero(
                title = detail.name,
                meta = "",
                typeLabel = detail.type.ifBlank { "Album" },
                background = Brush.linearGradient(listOf(Color(0xFF1A1A2E), Color(0xFF16213E))),
                modifier = Modifier.statusBarsPadding(),
                metaContent = {
                    Row {
                        if (detail.artistName.isNotBlank()) {
                            Text(
                                text = detail.artistName,
                                fontSize = 14.4.sp,
                                color = colors.textPrimary,
                                modifier = Modifier.clickable { onOpenArtist(detail.artistId, detail.artistName) }
                            )
                        }
                        Text(
                            text = listOfNotNull(
                                detail.year.takeIf { it.isNotBlank() },
                                pluralize(detail.songs.size, "song")
                            ).joinToString(prefix = if (detail.artistName.isNotBlank()) " • " else "", separator = " • "),
                            fontSize = 14.4.sp,
                            color = colors.textSecondary,
                            textAlign = TextAlign.Center
                        )
                    }
                }
            ) {
                ArtworkImage(
                    primaryUrl = detail.thumbnail,
                    contentDescription = detail.name,
                    shape = RoundedCornerShape(8.dp),
                    placeholderIcon = Icons.Rounded.Album,
                    modifier = Modifier.size(120.dp)
                )
            }
        }

        if (detail.songs.isNotEmpty()) {
            item(key = "album_actions") {
                Row(
                    modifier = Modifier.padding(vertical = 24.dp),
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    PillButton("Play All", icon = Icons.Rounded.PlayArrow, onClick = { onPlayAll(detail.songs, false) })
                    PillButton("Shuffle", icon = Icons.Rounded.Shuffle, style = PillStyle.Secondary, onClick = { onPlayAll(detail.songs, true) })
                }
            }
        }

        itemsIndexed(detail.songs, key = { idx, t -> "albt_${idx}_${t.id}" }) { _, track ->
            TrackRow(
                track = track,
                isCurrent = playback.currentTrack?.id == track.id,
                isLiked = userState.likedIds.contains(track.id),
                isDownloaded = userState.downloadedIds.contains(track.id),
                isDownloading = downloadingIds.contains(track.id),
                onClick = { onPlayTrack(track, detail.songs) },
                onLongPress = { onTrackLongPress(track) },
                onToggleLike = { onToggleLike(track) },
                onSwipeToQueue = { onSwipeToQueue(track) },
                onArtistClick = { onOpenArtist(track.artistId.ifBlank { detail.artistId }, track.artist) }
            )
        }
    }
}
