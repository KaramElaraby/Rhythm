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
 * Looks up the genre of a track on MusicBrainz.
 *
 * Only used to fill in tracks whose file carries no genre at all; nothing here ever replaces a
 * genre that already exists. Requests are serialized to one per second, which is what the
 * MusicBrainz terms ask of anonymous clients, and results (including "nothing found") are cached
 * in shared preferences so a rescan never asks again for the same track.
 */
class GenreLookupClient(context: Context) {

    companion object {
        private const val TAG = "GenreLookup"
        private const val ENDPOINT = "https://musicbrainz.org/ws/2/recording"
        private const val USER_AGENT = "Rhythm/5.7.521 ( https://github.com/KaramElaraby/Rhythm )"
        private const val CACHE_PREFS = "genre_lookup_cache"
        private const val MIN_INTERVAL_MS = 1100L
        private const val TIMEOUT_MS = 8000
        private const val NOT_FOUND = "NONE"
    }

    private val appContext = context.applicationContext
    private val cache = appContext.getSharedPreferences(CACHE_PREFS, Context.MODE_PRIVATE)
    private val lastRequestAt = AtomicLong(0L)

    /** Returns a genre for the track, or null when MusicBrainz has nothing usable. */
    fun lookup(artist: String, title: String): String? {
        val cleanArtist = artist.trim()
        val cleanTitle = title.trim()
        if (cleanTitle.isEmpty()) return null

        val key = cacheKey(cleanArtist, cleanTitle)
        cache.getString(key, null)?.let { cached ->
            return if (cached == NOT_FOUND) null else cached
        }

        val genre = runCatching { query(cleanArtist, cleanTitle) }.getOrElse { error ->
            Log.d(TAG, "Lookup failed for '$cleanTitle': ${error.message}")
            null
        }

        // Only cache a definite answer; a network failure should be retried on a later pass.
        if (genre != null) {
            cache.edit().putString(key, genre).apply()
        } else if (isOffline()) {
            return null
        } else {
            cache.edit().putString(key, NOT_FOUND).apply()
        }
        return genre
    }

    private fun isOffline(): Boolean {
        val cm = appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? android.net.ConnectivityManager
            ?: return false
        val network = cm.activeNetwork ?: return true
        val caps = cm.getNetworkCapabilities(network) ?: return true
        return !caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }

    private fun cacheKey(artist: String, title: String): String =
        (normalize(artist) + "|" + normalize(title)).take(200)

    private fun normalize(value: String): String =
        value.lowercase().replace(Regex("[^a-z0-9 ]"), " ").replace(Regex("\\s+"), " ").trim()

    private fun throttle() {
        val now = System.currentTimeMillis()
        val previous = lastRequestAt.get()
        val wait = previous + MIN_INTERVAL_MS - now
        if (wait > 0) Thread.sleep(wait)
        lastRequestAt.set(System.currentTimeMillis())
    }

    private fun query(artist: String, title: String): String? {
        val query = buildString {
            append("recording:\"")
            append(escape(title))
            append("\"")
            if (artist.isNotBlank()) {
                append(" AND artist:\"")
                append(escape(artist))
                append("\"")
            }
        }
        val url = URL("$ENDPOINT?query=${URLEncoder.encode(query, "UTF-8")}&fmt=json&limit=5")

        throttle()
        val connection = (url.openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            setRequestProperty("User-Agent", USER_AGENT)
            setRequestProperty("Accept", "application/json")
            connectTimeout = TIMEOUT_MS
            readTimeout = TIMEOUT_MS
        }
        try {
            if (connection.responseCode !in 200..299) {
                Log.d(TAG, "MusicBrainz returned ${connection.responseCode}")
                return null
            }
            val body = connection.inputStream.bufferedReader().use { it.readText() }
            return parseGenre(body, artist, title)
        } finally {
            connection.disconnect()
        }
    }

    private fun escape(value: String): String = value.replace("\"", "")

    private fun parseGenre(body: String, artist: String, title: String): String? {
        val root = JSONObject(body)
        val recordings = root.optJSONArray("recordings") ?: return null
        if (recordings.length() == 0) return null

        val wantedTitle = normalize(title)
        val wantedArtist = normalize(artist)

        var best: JSONObject? = null
        var bestScore = -1
        for (i in 0 until recordings.length()) {
            val recording = recordings.optJSONObject(i) ?: continue
            var score = 0
            if (normalize(recording.optString("title")) == wantedTitle) score += 3
            val artistCredit = recording.optJSONArray("artist-credit")
            if (artistCredit != null && wantedArtist.isNotEmpty()) {
                for (a in 0 until artistCredit.length()) {
                    val credit = artistCredit.optJSONObject(a) ?: continue
                    val name = credit.optJSONObject("artist")?.optString("name").orEmpty()
                    if (normalize(name) == wantedArtist) { score += 3; break }
                }
            }
            if (score > bestScore) {
                bestScore = score
                best = recording
            }
        }
        if (best == null || bestScore < 3) return null

        // Prefer the release-group type, which is the closest thing MusicBrainz has to a genre.
        val releases = best.optJSONArray("releases") ?: return null
        for (i in 0 until releases.length()) {
            val releaseGroup = releases.optJSONObject(i)?.optJSONObject("release-group") ?: continue
            val primary = releaseGroup.optString("primary-type").orEmpty()
            val secondary = releaseGroup.optJSONArray("secondary-types")?.let { types ->
                (0 until types.length()).mapNotNull { types.optString(it).takeIf(String::isNotBlank) }
            }.orEmpty()
            mapReleaseGroupType(primary, secondary)?.let { return it }
        }

        // Fall back to the free-form tags other editors attached to the release group.
        for (i in 0 until releases.length()) {
            val tags = releases.optJSONObject(i)?.optJSONObject("release-group")?.optJSONArray("tags") ?: continue
            if (tags.length() > 0) {
                val name = tags.optJSONObject(0)?.optString("name").orEmpty().trim()
                if (name.isNotEmpty() && name.length <= 30) return name.replaceFirstChar { it.uppercase() }
            }
        }
        return null
    }

    private fun mapReleaseGroupType(primary: String, secondary: List<String>): String? {
        val secondaryLower = secondary.map { it.lowercase() }
        return when {
            primary.equals("Album", true) && secondaryLower.any { it == "soundtrack" } -> "Soundtrack"
            primary.equals("Album", true) && secondaryLower.any { it == "compilation" } -> "Compilation"
            primary.equals("Album", true) && secondaryLower.any { it == "live" } -> "Live"
            primary.equals("Single", true) || primary.equals("EP", true) -> null
            primary.equals("Broadcast", true) -> "Spoken Word"
            primary.equals("Other", true) -> null
            primary.isNotBlank() -> primary
            else -> null
        }
    }
}
