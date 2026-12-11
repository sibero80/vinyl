package com.vinylviz

import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/**
 * Free zero-key synced LRC & plain lyrics fetcher via LRCLIB (https://lrclib.net).
 */
object LyricsClient {
    data class LyricLine(val timeSec: Double, val text: String)

    data class LyricsData(
        val synced: List<LyricLine>,
        val plain: String?,
        val instrumental: Boolean,
    )

    private const val UA = "VinylViz/3.0 (Android TV Vinyl Visualizer)"
    private val LRC_REGEX = Regex("""\[(\d{1,3}):(\d{2})(?:[.:](\d{1,3}))?\]""")

    fun fetchLyrics(artist: String, title: String): LyricsData? {
        if (artist.isBlank() || title.isBlank()) return null
        val encArtist = URLEncoder.encode(artist.trim(), "UTF-8")
        val encTitle = URLEncoder.encode(title.trim(), "UTF-8")

        val exact = httpGetJson("https://lrclib.net/api/get?artist_name=$encArtist&track_name=$encTitle")
        if (exact != null) {
            return parseObject(exact)
        }

        val encQ = URLEncoder.encode("${artist.trim()} ${title.trim()}", "UTF-8")
        val arr = httpGetArray("https://lrclib.net/api/search?q=$encQ") ?: return null
        var best: LyricsData? = null
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            val parsed = parseObject(obj)
            if (parsed.synced.isNotEmpty()) return parsed
            if (best == null && !parsed.plain.isNullOrBlank()) best = parsed
        }
        return best
    }

    private fun parseObject(obj: JSONObject): LyricsData {
        val instrumental = obj.optBoolean("instrumental", false)
        val syncedStr = obj.optString("syncedLyrics", "")
        val plainStr = obj.optString("plainLyrics", "").ifBlank { null }
        val lines = if (syncedStr.isNotBlank() && syncedStr != "null") parseLrc(syncedStr) else emptyList()
        return LyricsData(lines, plainStr, instrumental)
    }

    private fun parseLrc(lrc: String): List<LyricLine> {
        val out = ArrayList<LyricLine>()
        for (rawLine in lrc.lineSequence()) {
            val matches = LRC_REGEX.findAll(rawLine).toList()
            if (matches.isEmpty()) continue
            val text = rawLine.replace(LRC_REGEX, "").trim()
            if (text.isEmpty()) continue
            for (m in matches) {
                val min = m.groupValues[1].toIntOrNull() ?: continue
                val sec = m.groupValues[2].toIntOrNull() ?: continue
                val fracStr = m.groupValues[3]
                val frac = when (fracStr.length) {
                    0 -> 0.0
                    1 -> (fracStr.toIntOrNull() ?: 0) / 10.0
                    2 -> (fracStr.toIntOrNull() ?: 0) / 100.0
                    else -> (fracStr.take(3).toIntOrNull() ?: 0) / 1000.0
                }
                out.add(LyricLine(min * 60.0 + sec + frac, text))
            }
        }
        return out.sortedBy { it.timeSec }
    }

    private fun httpGetJson(urlStr: String): JSONObject? {
        return try {
            val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 5000
                readTimeout = 6000
                setRequestProperty("User-Agent", UA)
            }
            if (conn.responseCode != 200) {
                conn.disconnect()
                return null
            }
            val body = conn.inputStream.bufferedReader().use { it.readText() }
            conn.disconnect()
            JSONObject(body)
        } catch (_: Exception) {
            null
        }
    }

    private fun httpGetArray(urlStr: String): JSONArray? {
        return try {
            val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 5000
                readTimeout = 6000
                setRequestProperty("User-Agent", UA)
            }
            if (conn.responseCode != 200) {
                conn.disconnect()
                return null
            }
            val body = conn.inputStream.bufferedReader().use { it.readText() }
            conn.disconnect()
            JSONArray(body)
        } catch (_: Exception) {
            null
        }
    }
}
