/*
 * SPDX-FileCopyrightText: 2024-2026 Anjishnu Nandi <https://github.com/cromaguy>
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package chromahub.rhythm.app.features.local.data.tags

import android.content.Context
import android.util.Log
import chromahub.rhythm.app.shared.data.model.AppSettings
import chromahub.rhythm.app.shared.data.model.Song
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Fills in missing genres automatically.
 *
 * Runs after a library scan, looks up each untagged track on MusicBrainz and writes the genre into
 * the file itself through the folder grant. A track that already has a genre is never touched, and
 * every write is recorded so it can be undone.
 */
class GenreAutoTagger(
    context: Context,
    private val appSettings: AppSettings
) {
    companion object {
        private const val TAG = "GenreAutoTagger"
        private const val MAX_PER_PASS = 300
    }

    private val lookupClient = GenreLookupClient(context)
    private val tagWriter = SafGenreTagWriter(context)

    data class PassResult(val written: Int, val skipped: Int, val failed: Int, val reason: String? = null)

    /**
     * One bounded pass over the library. Returns what it did so the UI can say so.
     * [onProgress] gets (processed, total) for the tracks this pass will attempt.
     */
    suspend fun runPass(
        songs: List<Song>,
        onProgress: (processed: Int, total: Int) -> Unit = { _, _ -> }
    ): PassResult = withContext(Dispatchers.IO) {
        if (!appSettings.genreAutoTagEnabled.value) {
            return@withContext PassResult(0, 0, 0, "disabled")
        }
        if (!appSettings.hasMusicTreeWriteGrant()) {
            return@withContext PassResult(0, 0, 0, "no folder write grant")
        }

        val alreadyWritten = appSettings.genreTagJournalUris()
        val candidates = songs.asSequence()
            .filter { it.genre.isNullOrBlank() }
            .filter { !alreadyWritten.contains(it.uri.toString()) }
            .filter { tagWriter.supports(it.uri) }
            .take(MAX_PER_PASS)
            .toList()

        if (candidates.isEmpty()) {
            return@withContext PassResult(0, 0, 0, "nothing to tag")
        }

        var written = 0
        var skipped = 0
        var failed = 0
        candidates.forEachIndexed { index, song ->
            try {
                val genre = lookupClient.lookup(song.artist, song.title)
                if (genre.isNullOrBlank()) {
                    skipped += 1
                } else {
                    when (val result = tagWriter.writeGenre(song.uri, genre)) {
                        is SafGenreTagWriter.Result.Written -> {
                            written += 1
                            appSettings.appendGenreTagJournal(
                                uri = song.uri.toString(),
                                displayPath = tagWriter.displayPath(song.uri),
                                title = song.title,
                                artist = song.artist,
                                genre = result.genre
                            )
                        }
                        is SafGenreTagWriter.Result.Skipped -> skipped += 1
                        is SafGenreTagWriter.Result.Failed -> {
                            failed += 1
                            Log.d(TAG, "Stopped genre pass after a write failure: ${result.reason}")
                            // A write failure usually means the grant or the file is gone; stop
                            // rather than churn through the rest of the library.
                            onProgress(index + 1, candidates.size)
                            return@withContext PassResult(written, skipped, failed, result.reason)
                        }
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                failed += 1
                Log.d(TAG, "Genre pass error on ${song.title}: ${error.message}")
            }
            onProgress(index + 1, candidates.size)
        }
        PassResult(written, skipped, failed)
    }

    /** Puts the files the app tagged back to having no genre, and clears those journal entries. */
    suspend fun undoAll(onProgress: (processed: Int, total: Int) -> Unit = { _, _ -> }): Int =
        withContext(Dispatchers.IO) {
            val entries = appSettings.genreTagJournal()
            var undone = 0
            entries.forEachIndexed { index, entry ->
                val uri = runCatching { android.net.Uri.parse(entry.uri) }.getOrNull()
                if (uri != null) {
                    when (tagWriter.clearGenre(uri, entry.genre)) {
                        is SafGenreTagWriter.Result.Written -> {
                            undone += 1
                            appSettings.removeGenreTagJournalEntry(entry.uri)
                        }
                        else -> Unit
                    }
                }
                onProgress(index + 1, entries.size)
            }
            undone
        }
}
