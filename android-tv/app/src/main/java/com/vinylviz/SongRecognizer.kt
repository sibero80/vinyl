package com.vinylviz

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Log
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Automatic & on-demand Audio ID via Shazam discovery v5 + LRCLIB synced lyrics
 * + album cover palette extraction + genre-based visualizer suggestions.
 */
class SongRecognizer(
    private val engine: AudioEngine,
    private val onRecognized: (RecognizedTrack) -> Unit,
    private val onStatus: (String) -> Unit,
) {
    data class RecognizedTrack(
        val title: String,
        val artist: String,
        val album: String?,
        val genre: String?,
        val coverUrl: String?,
        val coverBitmap: Bitmap?,
        val trackStartWallMs: Long,
        val lyrics: LyricsClient.LyricsData?,
        val suggestedPreset: Int,
        val suggestedPalette: Int,
    )

    @Volatile var autoIdEnabled = true
    @Volatile var lastStatus = "Listening..."
        private set

    private val executor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "VinylSongId").apply { isDaemon = true }
    }
    private val busy = AtomicBoolean(false)
    private val running = AtomicBoolean(false)
    private var monitorThread: Thread? = null

    @Volatile private var lastQueryMs = 0L
    @Volatile private var lastTrackKey = ""

    fun start() {
        if (!running.compareAndSet(false, true)) return
        monitorThread = Thread({ trackChangeMonitorLoop() }, "TrackChangeMon").apply {
            isDaemon = true
            start()
        }
    }

    fun stop() {
        running.set(false)
        monitorThread?.interrupt()
    }

    fun identifyNow() {
        if (busy.get()) return
        triggerRecognition(force = true)
    }

    /**
     * Watches RMS envelope for track transitions:
     * - first music start after >= 6s of continuous music
     * - OR gap of >= 1.8s silence (between LP tracks) followed by >= 6s of music
     */
    private fun trackChangeMonitorLoop() {
        var musicStartMs = 0L
        var silenceStartMs = 0L
        var sawBreak = true
        var identifiedThisSegment = false

        while (running.get()) {
            try {
                Thread.sleep(400)
            } catch (_: InterruptedException) {
                break
            }
            if (!autoIdEnabled || engine.mode == AudioEngine.InputMode.DEMO || !engine.isExternalPlaying) {
                musicStartMs = 0L
                silenceStartMs = 0L
                sawBreak = true
                identifiedThisSegment = false
                continue
            }

            val now = System.currentTimeMillis()
            val rms = engine.analyzer.rmsLevel
            if (rms < 0.008f) {
                if (silenceStartMs == 0L) silenceStartMs = now
                if (now - silenceStartMs >= 1800L) {
                    sawBreak = true
                    musicStartMs = 0L
                    identifiedThisSegment = false
                }
            } else {
                silenceStartMs = 0L
                if (musicStartMs == 0L) musicStartMs = now
                if (sawBreak && !identifiedThisSegment && (now - musicStartMs >= 6500L) && (now - lastQueryMs >= 25000L)) {
                    identifiedThisSegment = true
                    triggerRecognition(force = false)
                }
            }
        }
    }

    private fun triggerRecognition(force: Boolean) {
        if (!busy.compareAndSet(false, true)) return
        executor.execute {
            try {
                val clip = engine.capture16kClip(6)
                if (clip == null) {
                    updateStatus(if (force) "Play at least 6s of LP audio first" else "Waiting for LP audio")
                    return@execute
                }
                lastQueryMs = System.currentTimeMillis()
                updateStatus("Fingerprinting audio...")
                val sig = ShazamFingerprinter.generateSignature(clip.first)
                if (sig == null) {
                    updateStatus("Audio too quiet for ID")
                    return@execute
                }

                updateStatus("Querying Audio ID...")
                val result = queryShazam(sig.first, sig.second, clip.second)
                val track = result.first
                if (track == null) {
                    updateStatus(result.second)
                    return@execute
                }

                val key = "${track.artist}|${track.title}".lowercase()
                if (!force && key == lastTrackKey) {
                    updateStatus("${track.artist} - ${track.title}")
                    return@execute
                }
                lastTrackKey = key
                updateStatus("${track.artist} - ${track.title}")
                onRecognized(track)
            } catch (e: Exception) {
                Log.w("VinylViz", "Audio ID error: ${e.message}")
                updateStatus("Audio ID error")
            } finally {
                busy.set(false)
            }
        }
    }

    private fun updateStatus(s: String) {
        lastStatus = s
        onStatus(s)
    }

    private val dalvikAgents = listOf(
        "Dalvik/2.1.0 (Linux; U; Android 6.0.1; SM-G920F Build/MMB29K)",
        "Dalvik/2.1.0 (Linux; U; Android 5.0.2; VS980 4G Build/LRX22G)",
        "Dalvik/2.1.0 (Linux; U; Android 5.1.1; SM-J500FN Build/LMY48B)",
        "Dalvik/2.1.0 (Linux; U; Android 6.0.1; SM-G928F Build/MMB29K)",
    )

    private fun queryShazam(sigUri: String, sampleMs: Int, clipStartWallMs: Long): Pair<RecognizedTrack?, String> {
        val u1 = UUID.randomUUID().toString().uppercase()
        val u2 = UUID.randomUUID().toString().lowercase()
        val urlStr = "https://amp.shazam.com/discovery/v5/en/US/android/-/tag/$u1/$u2" +
            "?sync=true&webv3=true&sampling=true&connected=&shazamapiversion=v3" +
            "&sharehub=true&video=v3"

        val nowMs = System.currentTimeMillis()
        val body = JSONObject().apply {
            put("geolocation", JSONObject().apply {
                put("altitude", 300)
                put("latitude", 45)
                put("longitude", 2)
            })
            put("signature", JSONObject().apply {
                put("samplems", sampleMs)
                put("timestamp", nowMs)
                put("uri", sigUri)
            })
            put("timestamp", nowMs)
            put("timezone", "Europe/Paris")
        }

        val ua = dalvikAgents[(nowMs / 1000L).toInt().mod(dalvikAgents.size)]
        val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            doOutput = true
            connectTimeout = 7000
            readTimeout = 8000
            setRequestProperty("Content-Type", "application/json")
            setRequestProperty("Content-Language", "en_US")
            setRequestProperty("User-Agent", ua)
        }
        conn.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }

        val code = conn.responseCode
        if (code !in 200..299) {
            Log.w("VinylViz", "Shazam HTTP $code")
            conn.disconnect()
            return Pair(null, "Audio ID HTTP $code")
        }

        val respText = conn.inputStream.bufferedReader().use { it.readText() }
        conn.disconnect()
        val json = JSONObject(respText)
        val trackObj = json.optJSONObject("track") ?: return Pair(null, "No match (HTTP $code)")
        val title = trackObj.optString("title", "").ifBlank { return Pair(null, "No match (HTTP $code)") }
        val artist = trackObj.optString("subtitle", "Unknown Artist")

        val matches = json.optJSONArray("matches")
        val offsetSec = if (matches != null && matches.length() > 0) {
            matches.optJSONObject(0)?.optDouble("offset", 0.0) ?: 0.0
        } else 0.0
        val trackStartWallMs = clipStartWallMs - (offsetSec * 1000.0).toLong()

        val genre = trackObj.optJSONObject("genres")?.optString("primary", "")?.ifBlank { null }
        val images = trackObj.optJSONObject("images")
        val coverUrl = images?.optString("coverarthq", "")?.ifBlank { null }
            ?: images?.optString("coverart", "")?.ifBlank { null }

        var album: String? = null
        val sections = trackObj.optJSONArray("sections")
        if (sections != null) {
            for (i in 0 until sections.length()) {
                val sec = sections.optJSONObject(i) ?: continue
                if (sec.optString("type") == "SONG") {
                    val meta = sec.optJSONArray("metadata") ?: continue
                    for (m in 0 until meta.length()) {
                        val item = meta.optJSONObject(m) ?: continue
                        if (item.optString("title").equals("Album", ignoreCase = true)) {
                            album = item.optString("text", "").ifBlank { null }
                        }
                    }
                }
            }
        }

        val coverBmp = coverUrl?.let { fetchCoverBitmap(it) }
        if (coverBmp != null) {
            ColorPalette.extractPaletteFromBitmap(coverBmp)
        }
        val lyrics = LyricsClient.fetchLyrics(artist, title)

        val sugPreset = ColorPalette.suggestPresetForGenre(genre)
        val sugPalette = ColorPalette.suggestPaletteForGenre(genre, coverBmp != null)

        return Pair(
            RecognizedTrack(
                title = title,
                artist = artist,
                album = album,
                genre = genre,
                coverUrl = coverUrl,
                coverBitmap = coverBmp,
                trackStartWallMs = trackStartWallMs,
                lyrics = lyrics,
                suggestedPreset = sugPreset,
                suggestedPalette = sugPalette,
            ),
            "$artist - $title"
        )
    }

    private fun fetchCoverBitmap(urlStr: String): Bitmap? {
        return try {
            val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                connectTimeout = 5000
                readTimeout = 6000
            }
            if (conn.responseCode != 200) {
                conn.disconnect()
                return null
            }
            val bytes = conn.inputStream.use { it.readBytes() }
            conn.disconnect()
            val opts = BitmapFactory.Options().apply { inSampleSize = 2 }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
        } catch (_: Exception) {
            null
        }
    }
}
