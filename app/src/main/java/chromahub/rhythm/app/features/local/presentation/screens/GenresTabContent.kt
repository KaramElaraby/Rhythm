/*
 * SPDX-FileCopyrightText: 2024-2026 Anjishnu Nandi <https://github.com/cromaguy>
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package chromahub.rhythm.app.features.local.presentation.screens

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items as gridItems
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import chromahub.rhythm.app.shared.data.model.Song
import chromahub.rhythm.app.shared.presentation.components.icons.Icon
import chromahub.rhythm.app.shared.presentation.components.icons.MaterialSymbolIcon
import chromahub.rhythm.app.shared.presentation.components.icons.RhythmIcons

/**
 * The Genres tab: every genre in the library as a card with its track count, and tapping one
 * opens that genre's tracks with Play all and Shuffle.
 *
 * Rhythm had no way to browse by genre before this, even though the tag was always read.
 */
private const val UNKNOWN_GENRE = "Unknown genre"

private fun genreLabelOf(song: Song): String {
    val raw = song.genre?.trim().orEmpty()
    if (raw.isEmpty()) return UNKNOWN_GENRE
    // A file can carry several genres separated by ; or / from older taggers.
    val first = raw.split(';', '/').firstOrNull()?.trim().orEmpty()
    return first.ifEmpty { UNKNOWN_GENRE }
}

@Composable
fun GenresTabContent(
    songs: List<Song>,
    onSongClick: (Song) -> Unit,
    onPlayQueue: (List<Song>) -> Unit,
    onShuffleQueue: (List<Song>) -> Unit,
    modifier: Modifier = Modifier,
    contentPadding: PaddingValues = PaddingValues(16.dp)
) {
    val byGenre = remember(songs) {
        songs.groupBy(::genreLabelOf)
            .toList()
            .sortedWith(
                compareBy(
                    { it.first == UNKNOWN_GENRE },
                    { it.first.lowercase() }
                )
            )
    }
    var selectedGenre by rememberSaveable { mutableStateOf<String?>(null) }

    val genre = selectedGenre
    if (genre == null) {
        if (byGenre.isEmpty()) {
            EmptyGenreState(modifier)
            return
        }
        LazyVerticalGrid(
            columns = GridCells.Adaptive(minSize = 150.dp),
            contentPadding = contentPadding,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
            modifier = modifier.fillMaxSize()
        ) {
            gridItems(byGenre, key = { it.first }) { entry ->
                GenreCard(
                    name = entry.first,
                    trackCount = entry.second.size,
                    onClick = { selectedGenre = entry.first }
                )
            }
        }
    } else {
        val tracks = byGenre.firstOrNull { it.first == genre }?.second.orEmpty()
        LazyColumn(
            contentPadding = contentPadding,
            modifier = modifier.fillMaxSize()
        ) {
            item(key = "header") {
                GenreHeader(
                    genre = genre,
                    tracks = tracks,
                    onBack = { selectedGenre = null },
                    onPlayAll = { onPlayQueue(tracks) },
                    onShuffle = { onShuffleQueue(tracks) }
                )
            }
            items(tracks, key = { it.id }) { song ->
                GenreSongRow(song = song, onClick = { onSongClick(song) })
            }
            item(key = "tail") { Spacer(Modifier.height(24.dp)) }
        }
    }
}

@Composable
private fun GenreCard(name: String, trackCount: Int, onClick: () -> Unit) {
    Card(
        shape = RoundedCornerShape(24.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh),
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            Icon(
                icon = RhythmIcons.Music.Album,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                size = 22.dp
            )
            Spacer(Modifier.height(12.dp))
            Text(
                text = name,
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )
            Text(
                text = if (trackCount == 1) "1 track" else "$trackCount tracks",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

@Composable
private fun GenreHeader(
    genre: String,
    tracks: List<Song>,
    onBack: () -> Unit,
    onPlayAll: () -> Unit,
    onShuffle: () -> Unit
) {
    Column(modifier = Modifier.fillMaxWidth()) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = onBack) {
                Icon(
                    icon = RhythmIcons.Back,
                    contentDescription = "Back to genres"
                )
            }
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = genre,
                    style = MaterialTheme.typography.headlineSmall,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = if (tracks.size == 1) "1 track" else "${tracks.size} tracks",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
        Spacer(Modifier.height(12.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FilledTonalButton(onClick = onPlayAll) {
                Icon(
                    icon = RhythmIcons.Play,
                    contentDescription = null,
                    size = 18.dp
                )
                Spacer(Modifier.width(6.dp))
                Text("Play all")
            }
            TextButton(onClick = onShuffle) {
                Icon(
                    icon = RhythmIcons.Shuffle,
                    contentDescription = null,
                    size = 18.dp
                )
                Spacer(Modifier.width(6.dp))
                Text("Shuffle")
            }
        }
        Spacer(Modifier.height(8.dp))
    }
}

@Composable
private fun GenreSongRow(song: Song, onClick: () -> Unit) {
    Surface(
        color = MaterialTheme.colorScheme.surface,
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 12.dp)
        ) {
            Icon(
                icon = MaterialSymbolIcon("music_note"),
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                size = 20.dp
            )
            Spacer(Modifier.width(14.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = song.title,
                    style = MaterialTheme.typography.bodyLarge,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = song.artist,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
    }
}

@Composable
private fun EmptyGenreState(modifier: Modifier = Modifier) {
    Box(modifier = modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text(
                text = "No genres yet",
                style = MaterialTheme.typography.titleMedium
            )
            Spacer(Modifier.height(6.dp))
            Text(
                text = "Turn on Fill in missing genres in Settings, Media Scan.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}
