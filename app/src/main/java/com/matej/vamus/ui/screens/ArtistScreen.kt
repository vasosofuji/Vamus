package com.matej.vamus.ui.screens

import android.os.Build
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.blur
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.matej.vamus.ArtistUiState
import com.matej.vamus.data.*
import com.matej.vamus.ui.components.*
import com.matej.vamus.ui.theme.LocalVamusColors

@Composable
fun ArtistScreen(
    artistState: ArtistUiState,
    userState: UserDataState,
    playback: PlaybackUiState,
    downloadingIds: Set<String>,
    onBack: () -> Unit,
    onPlayTrack: (Track, List<Track>) -> Unit,
    onPlayAll: (List<Track>, Boolean) -> Unit,
    onToggleAllSongs: () -> Unit,
    onOpenAlbum: (String) -> Unit,
    onTrackLongPress: (Track) -> Unit,
    onToggleLike: (Track) -> Unit,
    onSwipeToQueue: (Track) -> Unit,
    bottomPadding: PaddingValues
) {
    val colors = LocalVamusColors.current
    val detail = artistState.detail

    if (artistState.isLoading && detail == null) {
        PageLoader("Loading artist...", modifier = Modifier.statusBarsPadding().padding(top = 16.dp))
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
                title = "Couldn't load this artist",
                subtitle = artistState.error ?: "They may not have a YouTube Music page, or the connection dropped.",
                action = { PillButton("Go Back", onClick = onBack, style = PillStyle.Secondary) }
            )
        }
        return
    }

    val showingAll = detail.showingAll
    val visibleSongs = if (showingAll) detail.songs else detail.songs.take(15)
    val canExpand = detail.songs.size > 15 || detail.hasMoreSongs

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(
            start = 14.dp,
            end = 14.dp,
            top = 16.dp,
            bottom = bottomPadding.calculateBottomPadding() + 16.dp
        )
    ) {
        // .hero-section.artist-hero — banner, avatar beside the name
        item(key = "artist_hero") {
            Box(
                modifier = Modifier
                    .statusBarsPadding()
                    .fillMaxWidth()
                    .heightIn(min = 168.dp)
                    .clip(RoundedCornerShape(16.dp)),
                contentAlignment = Alignment.BottomStart
            ) {
                ArtworkImage(
                    primaryUrl = detail.banner.ifBlank { detail.avatar },
                    fallbackUrl = detail.avatar.ifBlank { detail.avatarFallback },
                    contentDescription = null,
                    shape = RectangleShape,
                    placeholderIcon = Icons.Rounded.Person,
                    modifier = Modifier
                        .matchParentSize()
                        .then(if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) Modifier.blur(8.dp) else Modifier)
                )
                Box(
                    modifier = Modifier
                        .matchParentSize()
                        .background(Brush.verticalGradient(listOf(Color.Black.copy(alpha = 0.3f), Color(0xD909090B))))
                )
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 20.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    ArtworkImage(
                        primaryUrl = detail.avatar,
                        fallbackUrl = detail.avatarFallback,
                        contentDescription = detail.name,
                        shape = CircleShape,
                        placeholderIcon = Icons.Rounded.Person,
                        modifier = Modifier
                            .size(84.dp)
                            .border(2.5.dp, Color.White.copy(alpha = 0.3f), CircleShape)
                    )
                    Spacer(Modifier.width(14.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            "ARTIST",
                            fontSize = 11.2.sp,
                            fontWeight = FontWeight.ExtraBold,
                            letterSpacing = 1.2.sp,
                            color = colors.primary
                        )
                        Spacer(Modifier.height(4.dp))
                        Text(
                            text = detail.name,
                            fontSize = 23.sp,
                            lineHeight = 28.sp,
                            fontWeight = FontWeight.Black,
                            letterSpacing = (-0.5).sp,
                            color = Color.White,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis
                        )
                        if (detail.songs.isNotEmpty()) {
                            Spacer(Modifier.height(6.dp))
                            Text(
                                text = pluralize(detail.songs.size, "song"),
                                fontSize = 12.5.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = Color.White.copy(alpha = 0.75f)
                            )
                        }
                    }
                }
            }
        }

        if (detail.songs.isNotEmpty()) {
            item(key = "artist_actions") {
                Row(
                    modifier = Modifier.padding(vertical = 24.dp),
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    PillButton("Play", icon = Icons.Rounded.PlayArrow, onClick = { onPlayAll(detail.songs, false) })
                    PillButton("Shuffle", icon = Icons.Rounded.Shuffle, style = PillStyle.Secondary, onClick = { onPlayAll(detail.songs, true) })
                }
            }

            item(key = "songs_header") {
                SectionTitle(
                    text = if (showingAll) "All Songs" else "Popular Songs",
                    modifier = Modifier.padding(bottom = 12.dp),
                    trailing = if (canExpand || showingAll) {
                        {
                            if (artistState.isLoadingAllSongs) {
                                VamusSpinner(size = 20.dp, strokeWidth = 2.dp)
                            } else {
                                PillButton(
                                    text = if (showingAll) "Show Top Songs"
                                    else "View All Music (${detail.songs.size}${if (detail.hasMoreSongs) "+" else ""})",
                                    onClick = onToggleAllSongs,
                                    style = PillStyle.Secondary,
                                    compact = true
                                )
                            }
                        }
                    } else null
                )
            }

            itemsIndexed(visibleSongs, key = { idx, t -> "as_${idx}_${t.id}" }) { _, track ->
                TrackRow(
                    track = track,
                    isCurrent = playback.currentTrack?.id == track.id,
                    isLiked = userState.likedIds.contains(track.id),
                    isDownloaded = userState.downloadedIds.contains(track.id),
                    isDownloading = downloadingIds.contains(track.id),
                    onClick = { onPlayTrack(track, detail.songs) },
                    onLongPress = { onTrackLongPress(track) },
                    onToggleLike = { onToggleLike(track) },
                    onSwipeToQueue = { onSwipeToQueue(track) }
                )
            }
        } else if (!artistState.isLoading) {
            item(key = "songs_empty") {
                EmptyState(
                    title = "No songs listed",
                    subtitle = "Explore this artist's releases below",
                    modifier = Modifier.padding(top = 24.dp),
                    minHeight = 140.dp
                )
            }
        }

        albumGrid("Albums", "alb", detail.topAlbums, "Album", onOpenAlbum)
        albumGrid("Singles & EPs", "sng", detail.singles, "Single", onOpenAlbum)
    }
}

/** A titled .card-grid of album cards, two per row on a phone. */
private fun androidx.compose.foundation.lazy.LazyListScope.albumGrid(
    title: String,
    keyPrefix: String,
    albums: List<AlbumSummary>,
    fallbackType: String,
    onOpenAlbum: (String) -> Unit
) {
    if (albums.isEmpty()) return
    item(key = "${keyPrefix}_header") {
        SectionTitle(title, modifier = Modifier.padding(top = 32.dp, bottom = 16.dp))
    }
    items(albums.chunked(2), key = { row -> "${keyPrefix}_${row.first().id}" }) { row ->
        Row(
            modifier = Modifier.padding(bottom = 16.dp),
            horizontalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            row.forEach { album ->
                AlbumCard(
                    album = album,
                    onClick = { onOpenAlbum(album.id) },
                    fallbackType = fallbackType,
                    modifier = Modifier.weight(1f)
                )
            }
            if (row.size == 1) Spacer(Modifier.weight(1f))
        }
    }
}
