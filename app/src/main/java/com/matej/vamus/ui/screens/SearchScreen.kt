package com.matej.vamus.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.History
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.matej.vamus.SearchTab
import com.matej.vamus.SearchUiState
import com.matej.vamus.data.*
import com.matej.vamus.ui.components.*
import com.matej.vamus.ui.theme.LocalVamusColors

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SearchScreen(
    searchState: SearchUiState,
    userState: UserDataState,
    playback: PlaybackUiState,
    downloadingIds: Set<String>,
    onQueryChange: (String) -> Unit,
    onSearchSubmit: (String) -> Unit,
    onTabChange: (SearchTab) -> Unit,
    onPlayTrack: (Track, List<Track>) -> Unit,
    onTrackLongPress: (Track) -> Unit,
    onToggleLike: (Track) -> Unit,
    onSwipeToQueue: (Track) -> Unit,
    onOpenArtist: (String, String) -> Unit,
    onRemoveRecentSearch: (String) -> Unit,
    onClearRecentSearches: () -> Unit,
    bottomPadding: PaddingValues
) {
    val colors = LocalVamusColors.current
    val keyboard = LocalSoftwareKeyboardController.current
    val listBottom = bottomPadding.calculateBottomPadding() + 16.dp

    Column(
        modifier = Modifier
            .fillMaxSize()
            .statusBarsPadding()
            .padding(start = 14.dp, end = 14.dp, top = 16.dp)
    ) {
        PillSearchField(
            value = searchState.query,
            onValueChange = onQueryChange,
            onSearch = {
                keyboard?.hide()
                onSearchSubmit(searchState.query)
            },
            modifier = Modifier.fillMaxWidth()
        )

        // .suggestions-dropdown
        if (searchState.showSuggestions && searchState.suggestions.isNotEmpty()) {
            Spacer(Modifier.height(4.dp))
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(8.dp))
                    .background(colors.surfaceElevated)
                    .border(1.dp, colors.glassBorder, RoundedCornerShape(8.dp))
            ) {
                searchState.suggestions.forEach { sug ->
                    Text(
                        text = sug,
                        fontSize = 14.4.sp,
                        color = colors.textSecondary,
                        maxLines = 1,
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable {
                                keyboard?.hide()
                                onSearchSubmit(sug)
                            }
                            .heightIn(min = 44.dp)
                            .wrapContentHeight(Alignment.CenterVertically)
                            .padding(horizontal = 12.dp)
                    )
                }
            }
        }

        Spacer(Modifier.height(20.dp))

        // .chip-tabs
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            VamusChip("Songs", selected = searchState.tab == SearchTab.SONGS, onClick = { onTabChange(SearchTab.SONGS) })
            VamusChip("Artists", selected = searchState.tab == SearchTab.ARTISTS, onClick = { onTabChange(SearchTab.ARTISTS) })
        }

        Spacer(Modifier.height(24.dp))

        when {
            searchState.isLoading -> PageLoader()
            !searchState.hasSearched -> {
                if (userState.recentSearches.isNotEmpty()) {
                    SectionTitle(
                        text = "Recent Searches",
                        modifier = Modifier.padding(bottom = 12.dp),
                        trailing = {
                            PillButton("Clear", onClick = onClearRecentSearches, style = PillStyle.Secondary, compact = true)
                        }
                    )
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        userState.recentSearches.forEach { recent ->
                            VamusChip(
                                text = recent,
                                selected = false,
                                leadingIcon = Icons.Rounded.History,
                                onClick = {
                                    keyboard?.hide()
                                    onSearchSubmit(recent)
                                },
                                onTrailingClick = { onRemoveRecentSearch(recent) }
                            )
                        }
                    }
                } else {
                    EmptyState(title = "Search for music", subtitle = "Find songs, artists, and more", minHeight = 300.dp)
                }
            }
            searchState.tab == SearchTab.SONGS -> {
                if (searchState.tracks.isEmpty()) {
                    EmptyState(title = "No tracks found", subtitle = "Try a different spelling or search for the artist", minHeight = 300.dp)
                } else {
                    LazyColumn(contentPadding = PaddingValues(bottom = listBottom)) {
                        items(searchState.tracks, key = { "st_${it.id}" }) { track ->
                            TrackRow(
                                track = track,
                                isCurrent = playback.currentTrack?.id == track.id,
                                isLiked = userState.likedIds.contains(track.id),
                                isDownloaded = userState.downloadedIds.contains(track.id),
                                isDownloading = downloadingIds.contains(track.id),
                                onClick = { onPlayTrack(track, searchState.tracks) },
                                onLongPress = { onTrackLongPress(track) },
                                onToggleLike = { onToggleLike(track) },
                                onSwipeToQueue = { onSwipeToQueue(track) },
                                onArtistClick = { onOpenArtist(track.artistId, track.artist) }
                            )
                        }
                    }
                }
            }
            else -> {
                if (searchState.artists.isEmpty()) {
                    EmptyState(title = "No artists found", subtitle = "Try a different spelling", minHeight = 300.dp)
                } else {
                    // .card-grid — minmax(130px, 1fr)
                    LazyVerticalGrid(
                        columns = GridCells.Adaptive(minSize = 130.dp),
                        contentPadding = PaddingValues(bottom = listBottom),
                        verticalArrangement = Arrangement.spacedBy(20.dp),
                        horizontalArrangement = Arrangement.spacedBy(16.dp)
                    ) {
                        items(searchState.artists, key = { "sa_${it.id}_${it.name}" }) { artist ->
                            ArtistCard(
                                artist = artist,
                                onClick = { onOpenArtist(artist.id, artist.name) }
                            )
                        }
                    }
                }
            }
        }
    }
}
