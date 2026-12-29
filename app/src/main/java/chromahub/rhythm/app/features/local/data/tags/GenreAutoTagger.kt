/*
 * SPDX-FileCopyrightText: 2024-2026 Anjishnu Nandi <https://github.com/cromaguy>
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package chromahub.rhythm.app.features.local.data.tags

import android.content.Context
import android.util.Log
import chromahub.rhythm.app.shared.data.model.AppSettings
import chromahub.rhythm.app.shared.data.model.AutoFillKinds
import chromahub.rhythm.app.shared.data.model.Song
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Fills in what a track is missing: its genre, its lyrics and its cover art.
 *
 * Runs after a library scan, or when the switch is turned on. Nothing that already exists is ever
 * replaced, every write is recorded with its kind so it can be undone, and the pass stops at the
 * first write failure rather than churning through the rest of the library.
 */
class GenreAutoTagger(
    context: Context,
    private val appSettings: AppSettings
) {
    companion object {
        private const val TAG = "AutoFill"
        private const val MAX_PER_PASS = 300
    }

    private val appContext = context.applicationContext
    private val lookupClient = GenreLookupClient(appContext)
    private val enrichmentClient = MediaEnrichmentClient(appContext)
    private val tagWriter = SafGenreTagWriter(appContext)

    data class PassResult(
        val genres: Int,
        val lyrics: Int,
        val art: Int,
        val skipped: Int,
        val failed: Int,
        val reason: String? = null
    ) {
        val written: Int get() = genres + lyrics + art
    }

    /** One bounded pass over the library. [onProgress] gets (processed, total) for this pass. */
    suspend fun runPass(
        songs: List<Song>,
        onProgress: (processed: Int, total: Int) -> Unit = { _, _ -> }
    ): PassResult = withContext(Dispatchers.IO) {
        if (!appSettings.autoFillEnabled.value) {
            return@withContext PassResult(0, 0, 0, 0, 0, "disabled")
        }
        if (!appSettings.hasMusicTreeWriteGrant()) {
            return@withContext PassResult(0, 0, 0, 0, 0, "no folder write grant")
        }

        val journal = appSettings.genreTagJournal()
        val alreadyWritten = journal.map { it.uri + "|" + it.kind }.toSet()

        val candidates = songs.asSequence()
            .filter { tagWriter.supports(it.uri) }
            .filter { song ->
                song.genre.isNullOrBlank() ||
                    !alreadyWritten.contains(song.uri.toString() + "|" + AutoFillKinds.LYRICS) ||
                    !alreadyWritten.contains(song.uri.toString() + "|" + AutoFillKinds.ART)
            }
            .take(MAX_PER_PASS)
            .toList()

        if (candidates.isEmpty()) {
            return@withContext PassResult(0, 0, 0, 0, 0, "nothing to fill")
        }

        var genres = 0
        var lyrics = 0
        var art = 0
        var skipped = 0
        var failed = 0
        val treeUri = appSettings.musicTreeUri.value?.let { android.net.Uri.parse(it) }

        candidates.forEachIndexed { index, song ->
            try {
                // Genre first: it is the cheapest lookup and the one the library browses by.
                if (song.genre.isNullOrBlank() &&
                    !alreadyWritten.contains(song.uri.toString() + "|" + AutoFillKinds.GENRE)
                ) {
                    val genre = lookupClient.lookup(song.artist, song.title)
                    if (genre.isNullOrBlank()) {
                        skipped += 1
                    } else {
                        when (val result = tagWriter.writeGenre(song.uri, genre)) {
                            is SafGenreTagWriter.Result.Written -> {
                                genres += 1
                                appSettings.appendGenreTagJournal(
                                    uri = song.uri.toString(),
                                    displayPath = tagWriter.displayPath(song.uri),
                                    title = song.title,
                                    artist = song.artist,
                                    genre = result.genre,
                                    kind = AutoFillKinds.GENRE
                                )
                            }
                            is SafGenreTagWriter.Result.Skipped -> skipped += 1
                            is SafGenreTagWriter.Result.Failed -> {
                                onProgress(index + 1, candidates.size)
                                return@withContext PassResult(
                                    genres, lyrics, art, skipped, failed + 1, result.reason
                                )
                            }
                        }
                    }
                }

                // Lyrics: timed ones go into a sidecar .lrc, plain ones into the tag.
                if (!alreadyWritten.contains(song.uri.toString() + "|" + AutoFillKinds.LYRICS)) {
                    val found = enrichmentClient.lookupLyrics(
                        artist = song.artist,
                        title = song.title,
                        album = song.album,
                        durationSeconds = song.duration / 1000L
                    )
                    if (found == null) {
                        skipped += 1
                    } else {
                        val sidecar = if (found.synced && treeUri != null) {
                            tagWriter.writeLyricsSidecar(
                                audioUri = song.uri,
                                treeUri = treeUri,
                                lyrics = found.text,
                                baseName = "${song.artist} - ${song.title}"
                            )
                        } else {
                            SafGenreTagWriter.Result.Skipped("plain lyrics")
                        }
                        val result = when (sidecar) {
                            is SafGenreTagWriter.Result.Written -> sidecar
                            else -> tagWriter.writeLyricsTag(song.uri, found.text)
                        }
                        when (result) {
                            is SafGenreTagWriter.Result.Written -> {
                                lyrics += 1
                                appSettings.appendGenreTagJournal(
                                    uri = song.uri.toString(),
                                    displayPath = tagWriter.displayPath(song.uri),
                                    title = song.title,
                                    artist = song.artist,
                                    genre = "",
                                    kind = AutoFillKinds.LYRICS
                                )
                            }
                            is SafGenreTagWriter.Result.Skipped -> skipped += 1
                            is SafGenreTagWriter.Result.Failed -> {
                                onProgress(index + 1, candidates.size)
                                return@withContext PassResult(
                                    genres, lyrics, art, skipped, failed + 1, result.reason
                                )
                            }
                        }
                    }
                }

                // Art last: it is the write that rewrites the most of the file.
                if (!alreadyWritten.contains(song.uri.toString() + "|" + AutoFillKinds.ART)) {
                    val bytes = enrichmentClient.lookupArt(
                        artist = song.artist,
                        title = song.title,
                        album = song.album,
                        releaseGroupId = null
                    )
                    if (bytes == null) {
                        skipped += 1
                    } else {
                        when (val result = tagWriter.writeArt(song.uri, bytes)) {
                            is SafGenreTagWriter.Result.Written -> {
                                art += 1
                                appSettings.appendGenreTagJournal(
                                    uri = song.uri.toString(),
                                    displayPath = tagWriter.displayPath(song.uri),
                                    title = song.title,
                                    artist = song.artist,
                                    genre = "",
                                    kind = AutoFillKinds.ART
                                )
                            }
                            is SafGenreTagWriter.Result.Skipped -> skipped += 1
                            is SafGenreTagWriter.Result.Failed -> {
                                onProgress(index + 1, candidates.size)
                                return@withContext PassResult(
                                    genres, lyrics, art, skipped, failed + 1, result.reason
                                )
                            }
                        }
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                failed += 1
                Log.d(TAG, "Auto-fill error on ${song.title}: ${error.message}")
            }
            onProgress(index + 1, candidates.size)
        }
        PassResult(genres, lyrics, art, skipped, failed)
    }

    /** Undoes the writes the app made, per kind, and clears those journal entries. */
    suspend fun undoAll(onProgress: (processed: Int, total: Int) -> Unit = { _, _ -> }): Int =
        withContext(Dispatchers.IO) {
            val entries = appSettings.genreTagJournal()
            var undone = 0
            entries.forEachIndexed { index, entry ->
                val uri = runCatching { android.net.Uri.parse(entry.uri) }.getOrNull()
                if (uri != null) {
                    val result = when (entry.kind) {
                        AutoFillKinds.ART -> tagWriter.clearArt(uri)
                        AutoFillKinds.LYRICS -> tagWriter.clearLyricsTag(uri)
                        else -> tagWriter.clearGenre(uri, entry.genre)
                    }
                    if (result is SafGenreTagWriter.Result.Written) {
                        undone += 1
                        appSettings.removeGenreTagJournalEntry(entry.uri, entry.kind)
                    }
                }
                onProgress(index + 1, entries.size)
            }
            undone
        }
}
