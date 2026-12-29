/*
 * SPDX-FileCopyrightText: 2024-2026 Anjishnu Nandi <https://github.com/cromaguy>
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package chromahub.rhythm.app.features.local.data.tags

import android.content.Context
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.concurrent.atomic.AtomicLong

/**
 * Fetches the two things a track can be missing besides its genre: lyrics and cover art.
 *
 * Lyrics come from LRCLib, which needs no key and returns timed lyrics (LRC) when it has them.
 * Art comes from the Cover Art Archive, which pairs with the MusicBrainz lookup already in this
 * pass, with the iTunes search API as the fallback. Both are one-shot lookups per track, cached,
 * and never called for a track that already has the thing it would fetch.
 */
class MediaEnrichmentClient(context: Context) {

    companion object {
        private const val TAG = "MediaEnrichment"
        private const val USER_AGENT = "Rhythm/5.7.521 ( https://github.com/KaramElaraby/Rhythm )"
        private const val LRCLIB_ENDPOINT = "https://lrclib.net/api/get"
        private const val LRCLIB_SEARCH_ENDPOINT = "https://lrclib.net/api/search"
        private const val CAA_ENDPOINT = "https://coverartarchive.org"
        private const val ITUNES_ENDPOINT = "https://itunes.apple.com/search"
        private const val TIMEOUT_MS = 10000
        private const val MIN_INTERVAL_MS = 1100L
        private const val MAX_ART_BYTES = 8 * 1024 * 1024
        private const val DURATION_TOLERANCE_SECONDS = 10L
    }

    data class Lyrics(val text: String, val synced: Boolean)

    private val appContext = context.applicationContext
    private val lastRequestAt = AtomicLong(0L)

    /** Last HTTP status seen, so a caller can tell a rate limit from a genuine miss. */
    @Volatile
    var lastStatus: Int = 0
        private set

    private fun throttle() {
        val now = System.currentTimeMillis()
        val wait = lastRequestAt.get() + MIN_INTERVAL_MS - now
        if (wait > 0) Thread.sleep(wait)
        lastRequestAt.set(System.currentTimeMillis())
    }

    private fun get(url: String, accept: String = "application/json"): ByteArray? {
        throttle()
        val connection = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            setRequestProperty("User-Agent", USER_AGENT)
            setRequestProperty("Accept", accept)
            connectTimeout = TIMEOUT_MS
            readTimeout = TIMEOUT_MS
            instanceFollowRedirects = true
        }
        return try {
            var code = connection.responseCode
            if (code == 429 || code in 500..599) {
                // Rate limited or a hiccup on their side is not the same as "no lyrics". Back off
                // once and try again before calling it a miss.
                Log.d(TAG, "GET $url -> $code, backing off")
                Thread.sleep(3000)
                lastStatus = code
                return get(url, accept)
            }
            if (code !in 200..299) {
                Log.d(TAG, "GET $url -> $code")
                lastStatus = code
                return null
            }
            connection.inputStream.use { it.readBytes() }
        } catch (error: Exception) {
            Log.d(TAG, "GET $url failed: ${error.message}")
            null
        } finally {
            connection.disconnect()
        }
    }

    /**
     * Timed lyrics when LRCLib has them, plain text otherwise, null when it has neither.
     *
     * This searches rather than fetching by exact identity. LRCLib's /api/get only answers when
     * track, artist, album and duration all match the database exactly, so a file whose tags carry
     * a featuring credit, a remaster note, or a duration a second off gets nothing at all. Search
     * returns candidates; the best one is picked here and its duration is checked against ours.
     */
    fun lookupLyrics(artist: String, title: String, album: String, durationSeconds: Long): Lyrics? {
        if (title.isBlank()) return null
        val cleanTitle = cleanForLookup(title)
        val cleanArtist = cleanForLookup(artist)
        if (cleanTitle.isBlank()) return null

        val attempts = listOf(
            buildString {
                append(LRCLIB_SEARCH_ENDPOINT)
                append("?track_name=").append(URLEncoder.encode(cleanTitle, "UTF-8"))
                if (cleanArtist.isNotBlank()) append("&artist_name=").append(URLEncoder.encode(cleanArtist, "UTF-8"))
            },
            "$LRCLIB_SEARCH_ENDPOINT?q=" + URLEncoder.encode("$cleanArtist $cleanTitle".trim(), "UTF-8"),
            // Last resort: the tag exactly as the file carries it, in case cleaning removed the
            // word the database keys on.
            "$LRCLIB_SEARCH_ENDPOINT?q=" + URLEncoder.encode("$artist $title".trim(), "UTF-8")
        )

        for (url in attempts) {
            val body = get(url) ?: continue
            val best = runCatching { pickBestLyrics(String(body), cleanTitle, cleanArtist, durationSeconds) }.getOrNull()
            if (best != null) return best
        }
        return null
    }

    private fun pickBestLyrics(
        body: String,
        cleanTitle: String,
        cleanArtist: String,
        durationSeconds: Long
    ): Lyrics? {
        val array = JSONArray(body)
        var bestSynced: String? = null
        var bestPlain: String? = null
        var bestScore = -1
        var bestSyncedScore = -1
        var bestPlainScore = -1

        for (index in 0 until array.length()) {
            val item = array.optJSONObject(index) ?: continue
            val candidateTitle = cleanForLookup(item.optString("trackName"))
            val candidateArtist = cleanForLookup(item.optString("artistName"))
            val candidateDuration = item.optLong("duration", 0L)

            // A different song with the same name is worse than no lyrics at all.
            if (candidateTitle != cleanTitle) continue
            if (durationSeconds > 0 && candidateDuration > 0 &&
                kotlin.math.abs(candidateDuration - durationSeconds) > DURATION_TOLERANCE_SECONDS
            ) continue

            var score = 10
            if (cleanArtist.isNotBlank() && candidateArtist.contains(cleanArtist)) score += 5
            if (durationSeconds > 0 && candidateDuration > 0) {
                score += (DURATION_TOLERANCE_SECONDS - kotlin.math.abs(candidateDuration - durationSeconds)).toInt()
            }

            val synced = item.optString("syncedLyrics").trim()
            if (synced.isNotEmpty() && score > bestSyncedScore) {
                bestSyncedScore = score
                bestSynced = synced
            }
            val plain = item.optString("plainLyrics").trim()
            if (plain.isNotEmpty() && score > bestPlainScore) {
                bestPlainScore = score
                bestPlain = plain
            }
            if (score > bestScore) bestScore = score
        }

        if (bestScore < 0) return null
        bestSynced?.let { return Lyrics(it, synced = true) }
        bestPlain?.let { return Lyrics(it, synced = false) }
        return null
    }

    /** Strips the noise that keeps a tag from matching a database: credits, remaster notes, punctuation. */
    private fun cleanForLookup(value: String): String {
        if (value.isBlank()) return ""
        return value
            .replace(Regex("\\([^)]*\\)"), " ")
            .replace(Regex("\\[[^]]*]"), " ")
            .replace(Regex("(?i)\\s[-\u2013]\\s.*$"), " ")
            .replace(Regex("(?i)\\b(feat|ft|featuring|with)\\.?\\s+.*$"), " ")
            .replace(Regex("[^\\p{L}\\p{N} ]"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
            .lowercase()
    }

    /**
     * Cover art bytes for the track, Cover Art Archive first, iTunes second.
     * [releaseGroupId] comes from the MusicBrainz lookup when the caller has one.
     */
    fun lookupArt(artist: String, title: String, album: String, releaseGroupId: String?): ByteArray? {
        if (!releaseGroupId.isNullOrBlank()) {
            val url = "$CAA_ENDPOINT/release-group/$releaseGroupId/front-500"
            val bytes = get(url, accept = "image/*")
            if (bytes != null && bytes.size in 1024..MAX_ART_BYTES) return bytes
        }
        if (album.isBlank()) return null
        val term = URLEncoder.encode("$artist $album", "UTF-8")
        val url = "$ITUNES_ENDPOINT?term=$term&entity=album&limit=1"
        val body = get(url) ?: return null
        val artworkUrl = runCatching {
            val results = JSONObject(String(body)).optJSONArray("results") ?: JSONArray()
            if (results.length() == 0) null
            else results.optJSONObject(0)?.optString("artworkUrl100")
                ?.replace("100x100bb", "600x600bb")
        }.getOrNull() ?: return null
        val bytes = get(artworkUrl, accept = "image/*")
        return if (bytes != null && bytes.size in 1024..MAX_ART_BYTES) bytes else null
    }
}
