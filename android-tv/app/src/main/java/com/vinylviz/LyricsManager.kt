package com.vinylviz

import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.concurrent.Executors
import kotlin.math.abs

data class LyricLine(
    val timeMs: Long,
    val text: String,
)

data class LyricsResult(
    val trackKey: String,
    val synced: List<LyricLine> = emptyList(),
    val plain: List<String> = emptyList(),
) {
    val isEmpty: Boolean get() = synced.isEmpty() && plain.isEmpty()
}

/**
 * Fetches free, keyless timestamped LRC lyrics from LRCLIB (https://lrclib.net)
 * strictly for Music Assistant (Sendspin) playback where exact track title, artist,
 * and Kalman-synced millisecond track progress are already provided locally.
 */
class LyricsManager {
    companion object {
        private const val USER_AGENT = "VinylViz/4.3.0 (https://github.com/sibero80/vinyl)"
        private const val MAX_CACHE = 50
        private val TAG_REGEX = Regex("""\[(\d{1,3}):(\d{2})(?:\.(\d{1,3}))?]""")

        fun makeTrackKey(title: String, artist: String): String =
            "${artist.trim().lowercase()}|${title.trim().lowercase()}"

        fun parseLrc(raw: String): List<LyricLine> {
            if (raw.isBlank()) return emptyList()
            val out = ArrayList<LyricLine>()
            for (rawLine in raw.lineSequence()) {
                val matches = TAG_REGEX.findAll(rawLine).toList()
                if (matches.isEmpty()) continue
                val text = rawLine.replace(TAG_REGEX, "").trim()
                for (m in matches) {
                    val mins = m.groupValues[1].toLongOrNull() ?: continue
                    val secs = m.groupValues[2].toLongOrNull() ?: continue
                    val fracStr = m.groupValues[3]
                    val ms = when (fracStr.length) {
                        0 -> 0L
                        1 -> (fracStr.toLongOrNull() ?: 0L) * 100L
                        2 -> (fracStr.toLongOrNull() ?: 0L) * 10L
                        else -> fracStr.take(3).toLongOrNull() ?: 0L
                    }
                    val totalMs = mins * 60_000L + secs * 1000L + ms
                    out.add(LyricLine(totalMs, text))
                }
            }
            return out.sortedBy { it.timeMs }
        }

        fun findActiveIndex(lines: List<LyricLine>, posMs: Long): Int {
            if (lines.isEmpty()) return -1
            var lo = 0
            var hi = lines.lastIndex
            var ans = -1
            while (lo <= hi) {
                val mid = (lo + hi) ushr 1
                if (lines[mid].timeMs <= posMs + 120L) {
                    ans = mid
                    lo = mid + 1
                } else {
                    hi = mid - 1
                }
            }
            return ans
        }
    }

    private val executor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "VinylLyrics").apply { isDaemon = true }
    }
    private val cacheLock = Any()
    private val cache = LinkedHashMap<String, LyricsResult>(64, 0.75f, true)

    fun fetchAsync(
        title: String,
        artist: String,
        album: String,
        durationMs: Long,
        onResult: (LyricsResult) -> Unit,
    ) {
        val cleanTitle = title.trim()
        val cleanArtist = artist.trim()
        if (cleanTitle.isEmpty()) return
        val key = makeTrackKey(cleanTitle, cleanArtist)
        val cached = synchronized(cacheLock) { cache[key] }
        if (cached != null) {
            onResult(cached)
            return
        }

        executor.execute {
            val result = queryLrcLib(key, cleanTitle, cleanArtist, album.trim(), durationMs)
            synchronized(cacheLock) {
                cache[key] = result
                while (cache.size > MAX_CACHE) {
                    val oldest = cache.entries.iterator().next().key
                    cache.remove(oldest)
                }
            }
            onResult(result)
        }
    }

    fun shutdown() {
        executor.shutdownNow()
    }

    private fun queryLrcLib(
        key: String,
        title: String,
        artist: String,
        album: String,
        durationMs: Long,
    ): LyricsResult {
        try {
            val encTitle = URLEncoder.encode(title, "UTF-8")
            val encArtist = URLEncoder.encode(artist, "UTF-8")
            val encAlbum = URLEncoder.encode(album, "UTF-8")
            val durSec = (durationMs / 1000L).coerceAtLeast(0L)

            val getUrl = buildString {
                append("https://lrclib.net/api/get?track_name=").append(encTitle)
                if (artist.isNotEmpty()) append("&artist_name=").append(encArtist)
                if (album.isNotEmpty()) append("&album_name=").append(encAlbum)
                if (durSec > 0L) append("&duration=").append(durSec)
            }
            val directBody = httpGet(getUrl)
            if (directBody != null) {
                val obj = JSONObject(directBody)
                val parsed = extractFromJson(key, obj)
                if (!parsed.isEmpty) return parsed
            }

            val searchUrl = buildString {
                append("https://lrclib.net/api/search?track_name=").append(encTitle)
                if (artist.isNotEmpty()) append("&artist_name=").append(encArtist)
            }
            val searchBody = httpGet(searchUrl)
            if (searchBody != null) {
                val arr = JSONArray(searchBody)
                var bestObj: JSONObject? = null
                var bestScore = Long.MAX_VALUE
                for (i in 0 until arr.length()) {
                    val item = arr.optJSONObject(i) ?: continue
                    if (item.optBoolean("instrumental", false)) continue
                    val hasSynced = !item.optString("syncedLyrics", "").isNullOrBlank()
                    val hasPlain = !item.optString("plainLyrics", "").isNullOrBlank()
                    if (!hasSynced && !hasPlain) continue
                    val itemDur = item.optLong("duration", 0L)
                    val durPenalty = if (durSec > 0L && itemDur > 0L) abs(itemDur - durSec) else 0L
                    val score = (if (hasSynced) 0L else 100_000L) + durPenalty
                    if (score < bestScore) {
                        bestScore = score
                        bestObj = item
                    }
                }
                if (bestObj != null) return extractFromJson(key, bestObj)
            }
        } catch (_: Throwable) {
        }
        return LyricsResult(key)
    }

    private fun extractFromJson(key: String, obj: JSONObject): LyricsResult {
        val syncedRaw = obj.optString("syncedLyrics", "")
        val plainRaw = obj.optString("plainLyrics", "")
        val synced = if (syncedRaw.isNotBlank() && syncedRaw != "null") parseLrc(syncedRaw) else emptyList()
        val plain = if (plainRaw.isNotBlank() && plainRaw != "null") {
            plainRaw.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()
        } else {
            emptyList()
        }
        return LyricsResult(key, synced, plain)
    }

    private fun httpGet(urlStr: String): String? {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 5000
                readTimeout = 5000
                setRequestProperty("User-Agent", USER_AGENT)
                setRequestProperty("Accept", "application/json")
            }
            if (conn.responseCode != 200) return null
            BufferedReader(InputStreamReader(conn.inputStream, Charsets.UTF_8)).use { it.readText() }
        } catch (_: Throwable) {
            null
        } finally {
            conn?.disconnect()
        }
    }
}
