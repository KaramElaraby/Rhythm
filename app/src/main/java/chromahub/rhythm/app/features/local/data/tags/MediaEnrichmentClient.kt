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
        private const val CAA_ENDPOINT = "https://coverartarchive.org"
        private const val ITUNES_ENDPOINT = "https://itunes.apple.com/search"
        private const val TIMEOUT_MS = 10000
        private const val MIN_INTERVAL_MS = 1100L
        private const val MAX_ART_BYTES = 8 * 1024 * 1024
    }

    data class Lyrics(val text: String, val synced: Boolean)

    private val appContext = context.applicationContext
    private val lastRequestAt = AtomicLong(0L)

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
            if (connection.responseCode !in 200..299) {
                Log.d(TAG, "GET $url -> ${connection.responseCode}")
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

    /** Timed lyrics when LRCLib has them, plain text otherwise, null when it has neither. */
    fun lookupLyrics(artist: String, title: String, album: String, durationSeconds: Long): Lyrics? {
        if (title.isBlank()) return null
        val url = buildString {
            append(LRCLIB_ENDPOINT)
            append("?artist_name=").append(URLEncoder.encode(artist, "UTF-8"))
            append("&track_name=").append(URLEncoder.encode(title, "UTF-8"))
            if (album.isNotBlank()) append("&album_name=").append(URLEncoder.encode(album, "UTF-8"))
            if (durationSeconds > 0) append("&duration=").append(durationSeconds)
        }
        val body = get(url) ?: return null
        return runCatching {
            val json = JSONObject(String(body))
            val synced = json.optString("syncedLyrics").trim()
            if (synced.isNotEmpty()) return Lyrics(synced, synced = true)
            val plain = json.optString("plainLyrics").trim()
            if (plain.isNotEmpty()) Lyrics(plain, synced = false) else null
        }.getOrNull()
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
