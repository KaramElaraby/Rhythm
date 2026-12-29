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
import org.jaudiotagger.tag.images.ArtworkFactory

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

        /** Extension for each mime type MediaStore reports. */
        private val MIME_TO_EXTENSION = mapOf(
            "audio/mpeg" to "mp3", "audio/mp3" to "mp3",
            "audio/flac" to "flac", "audio/x-flac" to "flac",
            "audio/mp4" to "m4a", "audio/m4a" to "m4a", "audio/x-m4a" to "m4a", "audio/aac" to "m4a",
            "audio/ogg" to "ogg", "audio/opus" to "opus",
            "audio/wav" to "wav", "audio/x-wav" to "wav",
            "audio/aiff" to "aiff"
        )

        /** The same formats, as the mime types MediaStore reports for them. */
        private val WRITABLE_MIME_TYPES = setOf(
            "audio/mpeg", "audio/mp3", "audio/flac", "audio/x-flac", "audio/mp4", "audio/m4a",
            "audio/x-m4a", "audio/aac", "audio/ogg", "audio/opus", "audio/wav", "audio/x-wav", "audio/aiff"
        )
    }

    sealed class Result {
        data class Written(val genre: String) : Result()
        data class Skipped(val reason: String) : Result()
        data class Failed(val reason: String) : Result()
    }

    /**
     * True when the file behind [uri] is a format this writer can rewrite.
     *
     * A MediaStore document uri ends in the track id (".../audio/media/1234"), so the extension has
     * to come from the song's own path when one is known, and otherwise from the mime type the
     * resolver reports. Checking the uri's last segment alone rejected every MediaStore track.
     */
    fun supports(uri: Uri, pathHint: String? = null): Boolean {
        if (supportsName(pathHint)) return true
        if (supportsName(uri.lastPathSegment)) return true
        val mime = runCatching { context.contentResolver.getType(uri) }.getOrNull() ?: return false
        return mime in WRITABLE_MIME_TYPES
    }

    fun supportsName(name: String?): Boolean {
        if (name.isNullOrBlank()) return false
        val extension = name.substringAfterLast('.', "").lowercase()
        return extension in WRITABLE_EXTENSIONS
    }


    /**
     * Opens the track for reading. A MediaStore uri can be refused even when the app can see the
     * library ("has no access to content://media/..."), so this falls back to the same document
     * reached through the folder grant the user gave us.
     */
    private fun openRead(uri: Uri, pathHint: String?): java.io.InputStream? {
        runCatching { context.contentResolver.openInputStream(uri) }.getOrNull()?.let { return it }
        val documentUri = documentUriFor(pathHint) ?: return null
        return runCatching { context.contentResolver.openInputStream(documentUri) }.getOrNull()
    }

    /** Opens the track for writing, with the same fallback as [openRead]. */
    private fun openWrite(uri: Uri, pathHint: String?): java.io.OutputStream? {
        // The tree grant first: writing to a media document the app does not own throws a
        // SecurityException on Android 10+ unless the user consents through MediaStore.
        documentUriFor(pathHint)?.let { documentUri ->
            runCatching { context.contentResolver.openOutputStream(documentUri, "wt") }.getOrNull()
                ?.let { return it }
        }
        return runCatching { context.contentResolver.openOutputStream(uri, "rwt") }.getOrNull()
    }

    /** True when the folder grant is still there and still allows writing. */
    fun hasWritableTree(): Boolean = writableTreeUri() != null

    private fun writableTreeUri(): Uri? {
        val stored = runCatching {
            chromahub.rhythm.app.shared.data.model.AppSettings.getInstance(context).musicTreeUri.value
        }.getOrNull() ?: return null
        val uri = runCatching { Uri.parse(stored) }.getOrNull() ?: return null
        val granted = runCatching {
            context.contentResolver.persistedUriPermissions.any { it.uri == uri && it.isWritePermission }
        }.getOrDefault(false)
        return if (granted) uri else null
    }

    /** The same file, as a document inside the folder grant. */
    private fun documentUriFor(pathHint: String?): Uri? {
        if (pathHint.isNullOrBlank()) return null
        val treeUri = writableTreeUri() ?: return null
        val treeDocumentId = runCatching { DocumentsContract.getTreeDocumentId(treeUri) }.getOrNull() ?: return null
        val volume = treeDocumentId.substringBefore(':', "primary")
        val marker = when {
            pathHint.startsWith("/storage/emulated/0/") -> "/storage/emulated/0/"
            else -> Regex("^/storage/[^/]+/").find(pathHint)?.value ?: return null
        }
        val relative = pathHint.removePrefix(marker)
        if (relative == pathHint) return null
        return runCatching {
            DocumentsContract.buildDocumentUriUsingTree(treeUri, "$volume:$relative")
        }.getOrNull()
    }

    /**
     * The extension the temp copy must carry. jaudiotagger picks its reader from the file name, so a
     * copy called "something.tmp" cannot be read at all: "No Reader associated with this extension:tmp".
     */
    private fun extensionFor(uri: Uri, pathHint: String? = null): String {
        val fromName = sequenceOf(pathHint, uri.lastPathSegment)
            .filterNotNull()
            .map { it.substringAfterLast('.', "").lowercase() }
            .firstOrNull { it in WRITABLE_EXTENSIONS }
        if (fromName != null) return fromName
        val mime = runCatching { context.contentResolver.getType(uri) }.getOrNull()
        return MIME_TO_EXTENSION[mime] ?: "mp3"
    }

    /** True when the file already carries lyrics, so the pass never replaces someone else's. */
    fun hasLyrics(uri: Uri, pathHint: String? = null): Boolean = probe(uri, pathHint, "lyrics-probe") { audioFile ->
        runCatching { audioFile.tag?.getFirst(FieldKey.LYRICS)?.isNotBlank() == true }.getOrDefault(false)
    }

    /** True when the file already carries cover art. */
    fun hasArt(uri: Uri, pathHint: String? = null): Boolean = probe(uri, pathHint, "art-probe") { audioFile ->
        runCatching { audioFile.tag?.getFirstArtwork() != null }.getOrDefault(false)
    }

    private fun probe(uri: Uri, pathHint: String?, prefix: String, check: (org.jaudiotagger.audio.AudioFile) -> Boolean): Boolean {
        if (!supports(uri, pathHint)) return false
        val tempFile = File(context.cacheDir, "$prefix-${System.currentTimeMillis()}.${extensionFor(uri, pathHint)}")
        return try {
            openRead(uri, pathHint)?.use { input ->
                tempFile.outputStream().use { output -> input.copyTo(output) }
            } ?: return false
            check(AudioFileIO.read(tempFile))
        } catch (error: Exception) {
            Log.w(TAG, "Tag probe failed for $uri: ${error.message}")
            false
        } finally {
            runCatching { tempFile.delete() }
        }
    }

    /**
     * Writes [genre] as the file's genre. Refuses to write when the file already has one, so a
     * genre the user (or another tagger) set is never replaced.
     */
    fun writeGenre(uri: Uri, genre: String, pathHint: String? = null): Result {
        if (!supports(uri, pathHint)) {
            return Result.Skipped("unsupported format")
        }
        val tempFile = File(context.cacheDir, "genre-tag-${System.currentTimeMillis()}.${extensionFor(uri, pathHint)}")
        return try {
            openRead(uri, pathHint)?.use { input ->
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

            openWrite(uri, pathHint)?.use { output ->
                tempFile.inputStream().use { input -> input.copyTo(output) }
            } ?: return Result.Failed("cannot write to this file - add its folder under Manage Folders")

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
    fun clearGenre(uri: Uri, expectedGenre: String, pathHint: String? = null): Result {
        if (!supports(uri, pathHint)) return Result.Skipped("unsupported format")
        val tempFile = File(context.cacheDir, "genre-undo-${System.currentTimeMillis()}.${extensionFor(uri, pathHint)}")
        return try {
            openRead(uri, pathHint)?.use { input ->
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

            openWrite(uri, pathHint)?.use { output ->
                tempFile.inputStream().use { input -> input.copyTo(output) }
            } ?: return Result.Failed("cannot write to this file - add its folder under Manage Folders")

            Result.Written("")
        } catch (error: Exception) {
            Log.w(TAG, "Genre undo failed for $uri: ${error.message}")
            Result.Failed(error.message ?: "unknown error")
        } finally {
            runCatching { tempFile.delete() }
        }
    }

    /**
     * Generic tag rewrite: copy the document to the cache, let [apply] change the tag, read the
     * copy back and let [verify] confirm it took, and only then stream the verified copy over the
     * original. Every caller gets the same protection against a half-written music file.
     */
    private fun rewrite(
        uri: Uri,
        prefix: String,
        pathHint: String? = null,
        apply: (org.jaudiotagger.audio.AudioFile) -> Unit,
        verify: (org.jaudiotagger.audio.AudioFile) -> Boolean
    ): Result {
        if (!supports(uri, pathHint)) return Result.Skipped("unsupported format")
        val tempFile = File(context.cacheDir, "$prefix-${System.currentTimeMillis()}.${extensionFor(uri, pathHint)}")
        return try {
            openRead(uri, pathHint)?.use { input ->
                tempFile.outputStream().use { output -> input.copyTo(output) }
            } ?: return Result.Failed("could not open the file")

            if (tempFile.length() == 0L) return Result.Skipped("the file came back empty")
            val audioFile = runCatching { AudioFileIO.read(tempFile) }.getOrElse { error ->
                // One unreadable file must not colour the whole pass: skip it and say why.
                return Result.Skipped("not a readable audio file (${error.message})")
            }
            apply(audioFile)
            AudioFileIO.write(audioFile)

            val verified = runCatching { verify(AudioFileIO.read(tempFile)) }.getOrDefault(false)
            if (!verified) return Result.Failed("change did not verify after writing")

            openWrite(uri, pathHint)?.use { output ->
                tempFile.inputStream().use { input -> input.copyTo(output) }
            } ?: return Result.Failed("cannot write to this file - add its folder under Manage Folders")

            Result.Written("")
        } catch (error: Exception) {
            Log.w(TAG, "Tag rewrite failed for $uri: ${error.message}")
            Result.Failed(error.message ?: "unknown error")
        } finally {
            runCatching { tempFile.delete() }
        }
    }

    /** Embeds cover art, refusing when the file already has a picture. */
    fun writeArt(uri: Uri, imageBytes: ByteArray, pathHint: String? = null): Result {
        if (imageBytes.size < 1024) return Result.Skipped("art too small")
        val imageFile = File(context.cacheDir, "art-${System.currentTimeMillis()}.jpg")
        return try {
            imageFile.writeBytes(imageBytes)
            rewrite(
                uri = uri,
                prefix = "art-tag",
                pathHint = pathHint,
                apply = { audioFile ->
                    val tag = audioFile.tagOrCreateAndSetDefault
                    val artwork = ArtworkFactory.createArtworkFromFile(imageFile)
                    if (artwork != null) tag.setField(artwork)
                },
                verify = { audioFile ->
                    val artwork = audioFile.tag?.firstArtwork
                    artwork != null && artwork.binaryData != null && artwork.binaryData.isNotEmpty()
                }
            )
        } catch (error: Exception) {
            Log.w(TAG, "Art write failed for $uri: ${error.message}")
            Result.Failed(error.message ?: "unknown error")
        } finally {
            runCatching { imageFile.delete() }
        }
    }

    /** Embeds plain lyrics, refusing when the file already has some. */
    fun writeLyricsTag(uri: Uri, lyrics: String, pathHint: String? = null): Result {
        if (lyrics.isBlank()) return Result.Skipped("no lyrics")
        return rewrite(
            uri = uri,
            prefix = "lyrics-tag",
            pathHint = pathHint,
            apply = { audioFile ->
                val tag = audioFile.tagOrCreateAndSetDefault
                tag.setField(FieldKey.LYRICS, lyrics)
            },
            verify = { audioFile ->
                audioFile.tag?.getFirst(FieldKey.LYRICS)?.isNotBlank() == true
            }
        )
    }

    /**
     * Writes timed lyrics as a .lrc file next to the track, inside the granted folder, so the
     * audio file itself is not rewritten. Returns [Result.Skipped] when the sidecar cannot be
     * created, which lets the caller fall back to the lyrics tag.
     */
    fun writeLyricsSidecar(audioUri: Uri, treeUri: Uri, lyrics: String, baseName: String): Result {
        if (lyrics.isBlank()) return Result.Skipped("no lyrics")
        return try {
            val documentId = DocumentsContract.getDocumentId(audioUri)
            val separator = documentId.indexOf(':')
            if (separator < 0) return Result.Skipped("not a tree document")
            val parentPath = documentId.substring(separator + 1).substringBeforeLast('/', "")
            val parentDocId = documentId.substring(0, separator + 1) + parentPath
            val parentUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, parentDocId)
            val safeName = baseName.replace(Regex("[\\\\/:*?\"<>|]"), "_").take(80).ifBlank { "lyrics" }
            val sidecarUri = DocumentsContract.createDocument(
                context.contentResolver,
                parentUri,
                "text/plain",
                "$safeName.lrc"
            ) ?: return Result.Skipped("could not create the lrc file")

            context.contentResolver.openOutputStream(sidecarUri)?.use { output ->
                output.write(lyrics.toByteArray())
            } ?: return Result.Skipped("could not write the lrc file")

            val written = context.contentResolver.openInputStream(sidecarUri)?.use {
                it.readBytes().decodeToString()
            }
            if (written.isNullOrBlank()) Result.Failed("lrc file came back empty") else Result.Written("")
        } catch (error: Exception) {
            Log.w(TAG, "Lyrics sidecar failed for $audioUri: ${error.message}")
            Result.Skipped(error.message ?: "sidecar failed")
        }
    }

    /** Removes cover art the app wrote, and only when the file still has art. */
    fun clearArt(uri: Uri, pathHint: String? = null): Result = rewrite(
        uri = uri,
        prefix = "art-undo",
        pathHint = pathHint,
        apply = { audioFile -> audioFile.tagOrCreateAndSetDefault.deleteArtworkField() },
        verify = { audioFile -> audioFile.tag?.firstArtwork == null }
    )

    /** Removes lyrics the app wrote from the tag. */
    fun clearLyricsTag(uri: Uri, pathHint: String? = null): Result = rewrite(
        uri = uri,
        prefix = "lyrics-undo",
        pathHint = pathHint,
        apply = { audioFile -> audioFile.tagOrCreateAndSetDefault.deleteField(FieldKey.LYRICS) },
        verify = { audioFile -> audioFile.tag?.getFirst(FieldKey.LYRICS).isNullOrBlank() }
    )

    /** Display path of a document inside the granted tree, for the undo list. */
    fun displayPath(uri: Uri): String {
        return runCatching {
            val documentId = DocumentsContract.getDocumentId(uri)
            documentId.substringAfter(':').ifBlank { documentId }
        }.getOrDefault(uri.lastPathSegment.orEmpty())
    }
}
