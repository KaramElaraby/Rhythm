/*
 * SPDX-FileCopyrightText: 2024-2026 Anishnu Nandi <https://github.com/cromaguy>
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package chromahub.rhythm.app.features.local.data.tags

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import android.util.Log
import java.io.File
import org.jaudiotagger.audio.AudioFileIO
import org.jaudiotagger.tag.FieldKey

/**
 * Writes a genre into an audio file's tag through the folder grant the user picked in onboarding.
 *
 * Android 11+ has no plain-file access, so the write goes: copy the document into the app cache,
 * edit the tag on that copy, read it back to prove the tag is really there, and only then stream
 * the verified copy over the original document. If anything fails before that last step the
 * original file is untouched, which is the only thing that matters here: a wrong genre is an
 * annoyance, a truncated music file is not.
 */
class SafGenreTagWriter(private val context: Context) {

    companion object {
        private const val TAG = "SafGenreTagWriter"

        /** Extensions jaudiotagger can rewrite safely. Anything else is left alone. */
        private val WRITABLE_EXTENSIONS = setOf("mp3", "flac", "m4a", "mp4", "ogg", "opus", "wav", "aiff")
    }

    sealed class Result {
        data class Written(val genre: String) : Result()
        data class Skipped(val reason: String) : Result()
        data class Failed(val reason: String) : Result()
    }

    fun supports(uri: Uri): Boolean {
        val name = uri.lastPathSegment ?: return false
        val extension = name.substringAfterLast('.', "").lowercase()
        return extension in WRITABLE_EXTENSIONS
    }

    /**
     * Writes [genre] as the file's genre. Refuses to write when the file already has one, so a
     * genre the user (or another tagger) set is never replaced.
     */
    fun writeGenre(uri: Uri, genre: String): Result {
        if (!supports(uri)) {
            return Result.Skipped("unsupported format")
        }
        val resolver = context.contentResolver
        val tempFile = File(context.cacheDir, "genre-tag-${System.currentTimeMillis()}.tmp")
        return try {
            resolver.openInputStream(uri)?.use { input ->
                tempFile.outputStream().use { output -> input.copyTo(output) }
            } ?: return Result.Failed("could not open the file")

            if (!tempFile.exists() || tempFile.length() == 0L) {
                return Result.Failed("empty copy")
            }

            val audioFile = AudioFileIO.read(tempFile)
            val tag = audioFile.tagOrCreateAndSetDefault
            val existing = runCatching { tag.getFirst(FieldKey.GENRE) }.getOrNull().orEmpty().trim()
            if (existing.isNotEmpty()) {
                return Result.Skipped("already tagged")
            }

            tag.setField(FieldKey.GENRE, genre)
            AudioFileIO.write(audioFile)

            // Prove the tag landed before the original is touched.
            val verify = runCatching { AudioFileIO.read(tempFile).tag.getFirst(FieldKey.GENRE) }
                .getOrNull().orEmpty().trim()
            if (!verify.equals(genre, ignoreCase = true)) {
                return Result.Failed("tag did not verify after writing")
            }

            resolver.openOutputStream(uri, "rwt")?.use { output ->
                tempFile.inputStream().use { input -> input.copyTo(output) }
            } ?: return Result.Failed("could not open the file for writing")

            Result.Written(genre)
        } catch (error: Exception) {
            Log.w(TAG, "Genre write failed for $uri: ${error.message}")
            Result.Failed(error.message ?: "unknown error")
        } finally {
            runCatching { tempFile.delete() }
        }
    }

    /**
     * Clears the genre the app wrote. Used by undo: only removes the tag when it still holds the
     * value the app wrote, so a genre the user set afterwards survives.
     */
    fun clearGenre(uri: Uri, expectedGenre: String): Result {
        if (!supports(uri)) return Result.Skipped("unsupported format")
        val resolver = context.contentResolver
        val tempFile = File(context.cacheDir, "genre-undo-${System.currentTimeMillis()}.tmp")
        return try {
            resolver.openInputStream(uri)?.use { input ->
                tempFile.outputStream().use { output -> input.copyTo(output) }
            } ?: return Result.Failed("could not open the file")

            val audioFile = AudioFileIO.read(tempFile)
            val tag = audioFile.tagOrCreateAndSetDefault
            val current = runCatching { tag.getFirst(FieldKey.GENRE) }.getOrNull().orEmpty().trim()
            if (!current.equals(expectedGenre, ignoreCase = true)) {
                return Result.Skipped("genre changed since the app wrote it")
            }

            tag.deleteField(FieldKey.GENRE)
            AudioFileIO.write(audioFile)

            val verify = runCatching { AudioFileIO.read(tempFile).tag.getFirst(FieldKey.GENRE) }
                .getOrNull().orEmpty().trim()
            if (verify.isNotEmpty()) return Result.Failed("genre did not clear")

            resolver.openOutputStream(uri, "rwt")?.use { output ->
                tempFile.inputStream().use { input -> input.copyTo(output) }
            } ?: return Result.Failed("could not open the file for writing")

            Result.Written("")
        } catch (error: Exception) {
            Log.w(TAG, "Genre undo failed for $uri: ${error.message}")
            Result.Failed(error.message ?: "unknown error")
        } finally {
            runCatching { tempFile.delete() }
        }
    }

    /** Display path of a document inside the granted tree, for the undo list. */
    fun displayPath(uri: Uri): String {
        return runCatching {
            val documentId = DocumentsContract.getDocumentId(uri)
            documentId.substringAfter(':').ifBlank { documentId }
        }.getOrDefault(uri.lastPathSegment.orEmpty())
    }
}
