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

    /** Drops the app's cached lyrics for a track, so the player re-reads the tag it just got. */
    private fun dropCachedLyrics(artist: String, title: String) {
        runCatching {
            val fileName = "${artist}_${title}.json".replace(Regex("[^a-zA-Z0-9._-]"), "_")
            val file = java.io.File(java.io.File(appContext.filesDir, "lyrics"), fileName)
            if (file.exists()) file.delete()
        }
    }

    /** True when the folder grant is still valid, so a pass has somewhere to write. */
    fun hasWritableTree(): Boolean = tagWriter.hasWritableTree()

    /** Reading the library is not the same as being allowed to open each track. */
    private fun hasMusicReadAccess(): Boolean {
        val permission = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU) {
            android.Manifest.permission.READ_MEDIA_AUDIO
        } else {
            android.Manifest.permission.READ_EXTERNAL_STORAGE
        }
        return appContext.checkSelfPermission(permission) == android.content.pm.PackageManager.PERMISSION_GRANTED
    }

    /** One bounded pass over the library. [onProgress] gets (processed, total) for this pass. */
    suspend fun runPass(
        songs: List<Song>,
        onProgress: (processed: Int, total: Int) -> Unit = { _, _ -> }
    ): PassResult = withContext(Dispatchers.IO) {
        if (!appSettings.autoFillEnabled.value) {
            return@withContext PassResult(0, 0, 0, 0, 0, "disabled")
        }
        if (!tagWriter.hasWritableTree()) {
            return@withContext PassResult(
                0, 0, 0, 0, 0,
                "the folder permission is missing - pick your music folder again in Media Scan"
            )
        }
        if (!hasMusicReadAccess()) {
            return@withContext PassResult(0, 0, 0, 0, 0, "needs music access - allow it for MusiK in Android settings")
        }

        val journal = appSettings.genreTagJournal()
        val alreadyWritten = journal.map { it.uri + "|" + it.kind }.toSet()

        val candidates = songs.asSequence()
            .filter { tagWriter.supports(it.uri, it.path ?: it.title) }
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
        var lastReason: String? = null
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
                        when (val result = tagWriter.writeGenre(song.uri, genre, song.path)) {
                            is SafGenreTagWriter.Result.Written -> {
                                genres += 1
                                appSettings.appendGenreTagJournal(
                                    uri = song.uri.toString(),
                                    displayPath = song.path ?: tagWriter.displayPath(song.uri),
                                    title = song.title,
                                    artist = song.artist,
                                    genre = result.genre,
                                    kind = AutoFillKinds.GENRE
                                )
                            }
                            is SafGenreTagWriter.Result.Skipped -> skipped += 1
                            is SafGenreTagWriter.Result.Failed -> {
                                failed += 1
                                lastReason = result.reason
                            }
                        }
                    }
                }

                // Lyrics: timed ones go into a sidecar .lrc, plain ones into the tag.
                val lyricsPresent = if (alreadyWritten.contains(song.uri.toString() + "|" + AutoFillKinds.LYRICS)) {
                    true
                } else {
                    tagWriter.hasLyrics(song.uri, song.path ?: song.title)
                }
                if (!lyricsPresent) {
                    val found = enrichmentClient.lookupLyrics(
                        artist = song.artist,
                        title = song.title,
                        album = song.album,
                        durationSeconds = song.duration / 1000L
                    )
                    if (found == null) {
                        skipped += 1
                    } else {
                        // Embedded, always. The app reads embedded lyrics through its own tag
                        // readers, while a .lrc written through the folder grant cannot be read back
                        // by path on Android 11+, so the sidecar would be invisible in the player.
                        val result = tagWriter.writeLyricsTag(song.uri, found.text, song.path)
                        when (result) {
                            is SafGenreTagWriter.Result.Written -> {
                                lyrics += 1
                                dropCachedLyrics(song.artist, song.title)
                                appSettings.appendGenreTagJournal(
                                    uri = song.uri.toString(),
                                    displayPath = song.path ?: tagWriter.displayPath(song.uri),
                                    title = song.title,
                                    artist = song.artist,
                                    genre = "",
                                    kind = AutoFillKinds.LYRICS
                                )
                            }
                            is SafGenreTagWriter.Result.Skipped -> skipped += 1
                            is SafGenreTagWriter.Result.Failed -> {
                                failed += 1
                                lastReason = result.reason
                            }
                        }
                    }
                }

                // Art last: it is the write that rewrites the most of the file.
                val artPresent = if (alreadyWritten.contains(song.uri.toString() + "|" + AutoFillKinds.ART)) {
                    true
                } else {
                    tagWriter.hasArt(song.uri, song.path ?: song.title)
                }
                if (!artPresent) {
                    val bytes = enrichmentClient.lookupArt(
                        artist = song.artist,
                        title = song.title,
                        album = song.album,
                        releaseGroupId = null
                    )
                    if (bytes == null) {
                        skipped += 1
                    } else {
                        when (val result = tagWriter.writeArt(song.uri, bytes, song.path)) {
                            is SafGenreTagWriter.Result.Written -> {
                                art += 1
                                appSettings.appendGenreTagJournal(
                                    uri = song.uri.toString(),
                                    displayPath = song.path ?: tagWriter.displayPath(song.uri),
                                    title = song.title,
                                    artist = song.artist,
                                    genre = "",
                                    kind = AutoFillKinds.ART
                                )
                            }
                            is SafGenreTagWriter.Result.Skipped -> skipped += 1
                            is SafGenreTagWriter.Result.Failed -> {
                                failed += 1
                                lastReason = result.reason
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
        PassResult(genres, lyrics, art, skipped, failed, lastReason)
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
                        AutoFillKinds.ART -> tagWriter.clearArt(uri, entry.displayPath)
                        AutoFillKinds.LYRICS -> tagWriter.clearLyricsTag(uri, entry.displayPath)
                        else -> tagWriter.clearGenre(uri, entry.genre, entry.displayPath)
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
