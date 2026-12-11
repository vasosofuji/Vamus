package com.matej.vamus.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Favorite
import androidx.compose.material.icons.rounded.MusicNote
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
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
import com.matej.vamus.HomeUiState
import com.matej.vamus.VamusRoute
import com.matej.vamus.data.*
import com.matej.vamus.ui.components.*
import com.matej.vamus.ui.theme.LocalVamusColors
import com.matej.vamus.ui.theme.parseHexColor
import java.util.Calendar

@Composable
fun HomeScreen(
    userState: UserDataState,
    playback: PlaybackUiState,
    homeState: HomeUiState,
    downloadingIds: Set<String>,
    onNavigate: (VamusRoute) -> Unit,
    onPlayTrack: (Track, List<Track>) -> Unit,
    onPlaySingle: (Track, List<Track>) -> Unit,
    onTrackLongPress: (Track) -> Unit,
    onToggleLike: (Track) -> Unit,
    onSwipeToQueue: (Track) -> Unit,
    onOpenArtist: (String, String) -> Unit,
    onRefreshRecs: () -> Unit,
    onGenreClick: (String) -> Unit,
    onOpenQuickSearch: () -> Unit,
    bottomPadding: PaddingValues
) {
    val colors = LocalVamusColors.current
    val greeting = remember {
        val h = Calendar.getInstance().get(Calendar.HOUR_OF_DAY)
        when {
            h < 12 -> "Good morning"
            h < 18 -> "Good afternoon"
            else -> "Good evening"
        }
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(
            top = 16.dp,
            bottom = bottomPadding.calculateBottomPadding() + 16.dp,
            start = 14.dp,
            end = 14.dp
        )
    ) {
        // .home-greeting, with the floating search bubble beside it
        item(key = "header") {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .statusBarsPadding()
                    .padding(top = 8.dp, bottom = 24.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = greeting,
                    style = MaterialTheme.typography.headlineLarge,
                    color = colors.textPrimary,
                    modifier = Modifier.weight(1f)
                )
                Box(
                    modifier = Modifier
                        .size(44.dp)
                        .clip(CircleShape)
                        .background(Color.White.copy(alpha = 0.08f))
                        .border(1.dp, Color.White.copy(alpha = 0.1f), CircleShape)
                        .clickable(onClick = onOpenQuickSearch),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(Icons.Rounded.Search, contentDescription = "Search", tint = colors.textPrimary, modifier = Modifier.size(20.dp))
                }
            }
        }

        // .quick-row — Liked Songs and every playlist
        if (userState.likedSongs.isNotEmpty() || userState.playlists.isNotEmpty()) {
            item(key = "quick_picks") {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    if (userState.likedSongs.isNotEmpty()) {
                        QuickCard(
                            title = "Liked Songs",
                            subtitle = pluralize(userState.likedSongs.size, "song"),
                            icon = Icons.Rounded.Favorite,
                            iconBackground = Brush.linearGradient(listOf(Color(0xFF1E3A8A), Color(0xFF3B82F6))),
                            onClick = { onNavigate(VamusRoute.Liked) }
                        )
                    }
                    userState.playlists.forEach { pl ->
                        QuickCard(
                            title = pl.name,
                            subtitle = pluralize(pl.tracks.size, "song"),
                            icon = Icons.Rounded.MusicNote,
                            iconBackground = Brush.linearGradient(
                                listOf(parseHexColor(pl.customColor, Color(0xFF4C1D95)), Color(0xFF7C3AED))
                            ),
                            coverUrl = pl.customCover,
                            onClick = { onNavigate(VamusRoute.PlaylistDetail(pl.id)) }
                        )
                    }
                }
            }
        }

        // Recently Played
        if (userState.recentlyPlayed.isNotEmpty()) {
            item(key = "recent_header") {
                SectionTitle("Recently Played", modifier = Modifier.padding(top = 32.dp, bottom = 16.dp))
            }
            item(key = "recent_row") {
                val recent = userState.recentlyPlayed.take(20)
                LazyRow(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                    items(recent, key = { "rec_${it.id}" }) { track ->
                        TrackSquareCard(
                            track = track,
                            onClick = { onPlaySingle(track, recent) },
                            onLongPress = { onTrackLongPress(track) }
                        )
                    }
                }
            }
        }

        // Recommended For You
        item(key = "recs_header") {
            SectionTitle(
                text = "Recommended For You",
                modifier = Modifier.padding(top = 32.dp, bottom = 12.dp),
                trailing = {
                    Box(
                        modifier = Modifier
                            .size(34.dp)
                            .clip(CircleShape)
                            .background(Color.White.copy(alpha = 0.06f))
                            .clickable(enabled = !homeState.isLoadingRecs, onClick = onRefreshRecs),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(Icons.Rounded.Refresh, contentDescription = "Refresh recommendations", tint = colors.textSecondary, modifier = Modifier.size(18.dp))
                    }
                }
            )
        }
        if (homeState.isLoadingRecs && homeState.recommended.isEmpty()) {
            item(key = "recs_loading") {
                PageLoader("Finding songs you'll love...")
            }
        } else {
            items(homeState.recommended.take(15), key = { "foru_${it.id}" }) { track ->
                TrackRow(
                    track = track,
                    isCurrent = playback.currentTrack?.id == track.id,
                    isLiked = userState.likedIds.contains(track.id),
                    isDownloaded = userState.downloadedIds.contains(track.id),
                    isDownloading = downloadingIds.contains(track.id),
                    onClick = { onPlayTrack(track, homeState.recommended) },
                    onLongPress = { onTrackLongPress(track) },
                    onToggleLike = { onToggleLike(track) },
                    onSwipeToQueue = { onSwipeToQueue(track) },
                    onArtistClick = { onOpenArtist(track.artistId, track.artist) }
                )
            }
        }

        // Explore Genres (.genre-grid, two columns on a phone)
        item(key = "genres_header") {
            SectionTitle("Explore Genres", modifier = Modifier.padding(top = 32.dp, bottom = 16.dp))
        }
        item(key = "genres_grid") {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                EXPLORE_GENRES.chunked(2).forEach { pair ->
                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        pair.forEach { genre ->
                            GenreTile(genre = genre, onClick = { onGenreClick(genre.query) }, modifier = Modifier.weight(1f))
                        }
                        if (pair.size == 1) Spacer(Modifier.weight(1f))
                    }
                }
            }
        }

        if (userState.recentlyPlayed.isEmpty()) {
            item(key = "welcome") {
                EmptyState(
                    title = "Welcome to Vamus",
                    subtitle = "Search for songs and artists to get started",
                    icon = Icons.Rounded.MusicNote,
                    modifier = Modifier.padding(top = 32.dp)
                )
            }
        }
    }
}

/** .quick-card */
@Composable
private fun QuickCard(
    title: String,
    subtitle: String,
    icon: ImageVector,
    iconBackground: Brush,
    onClick: () -> Unit,
    coverUrl: String = ""
) {
    val colors = LocalVamusColors.current
    val shape = RoundedCornerShape(8.dp)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(Color.White.copy(alpha = 0.06f))
            .border(1.dp, Color.White.copy(alpha = 0.06f), shape)
            .clickable(onClick = onClick),
        verticalAlignment = Alignment.CenterVertically
    ) {
        if (coverUrl.isNotBlank()) {
            ArtworkImage(
                primaryUrl = coverUrl,
                contentDescription = title,
                shape = RoundedCornerShape(0.dp),
                modifier = Modifier.size(52.dp)
            )
        } else {
            Box(
                modifier = Modifier
                    .size(52.dp)
                    .background(iconBackground),
                contentAlignment = Alignment.Center
            ) {
                Icon(icon, contentDescription = null, tint = Color.White, modifier = Modifier.size(20.dp))
            }
        }
        Column(modifier = Modifier.padding(horizontal = 12.dp)) {
            Text(
                text = title,
                fontSize = 14.4.sp,
                fontWeight = FontWeight.SemiBold,
                color = colors.textPrimary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Text(text = subtitle, fontSize = 12.sp, color = colors.textSecondary)
        }
    }
}

/** .genre-card */
@Composable
private fun GenreTile(
    genre: GenreCard,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val c1 = parseHexColor(genre.colorStartHex, Color(0xFF4A00E0))
    val c2 = parseHexColor(genre.colorEndHex, Color(0xFF8E2DE2))
    Box(
        modifier = modifier
            .clip(RoundedCornerShape(8.dp))
            .background(Brush.linearGradient(listOf(c1, c2)))
            .clickable(onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 20.dp)
    ) {
        Text(
            text = genre.title,
            fontSize = 16.sp,
            fontWeight = FontWeight.Bold,
            color = Color.White,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}
