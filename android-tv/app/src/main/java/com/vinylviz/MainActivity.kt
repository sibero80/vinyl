package com.vinylviz

import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.opengl.GLSurfaceView
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.text.style.RelativeSizeSpan
import android.text.style.StyleSpan
import android.view.Gravity
import android.view.KeyEvent
import android.view.Surface
import android.view.SurfaceHolder
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.vinylviz.sendspin.PrefsIdentityStore
import com.vinylviz.sendspin.SendspinAdvertiser
import com.vinylviz.sendspin.SendspinMetadata
import com.vinylviz.sendspin.SendspinSatellite
import com.vinylviz.sendspin.SendspinStatus
import kotlin.math.roundToInt
import org.json.JSONObject
import java.io.FileDescriptor
import java.io.PrintWriter

class MainActivity : Activity() {
    enum class UpDownMode(val label: String) {
        GAIN("Gain"),
        SUB_PRESET("Sub-Preset"),
        PALETTE("Palette"),
        AUTO_CYCLE("Auto-Cycle"),
    }

    data class BtDeviceItem(val mac: String, val name: String, val paired: Boolean, val connected: Boolean)
    data class DspProfile(
        val name: String,
        val agc: Boolean,
        val gain: Float,
        val tilt: Float,
        val floorDb: Float,
        val gravity: Float,
        val smooth: Float,
        val onset: Float,
        val motion: Float,
    )

    companion object {
        private val DSP_PROFILES = listOf(
            DspProfile("Balanced Vinyl", true, 1.4f, 1.0f, -55f, 1.0f, 0.35f, 1.0f, 1.0f),
            DspProfile("Club Punchy", true, 1.6f, 0.8f, -48f, 1.5f, 0.20f, 1.45f, 1.5f),
            DspProfile("Smooth Ambient", true, 1.3f, 1.1f, -60f, 0.4f, 0.75f, 0.75f, 0.5f),
            DspProfile("Studio Accurate", false, 1.0f, 0.0f, -65f, 0.0f, 0.0f, 1.0f, 0.0f),
        )
    }

    private lateinit var glView: GLSurfaceView
    private lateinit var engine: AudioEngine
    private lateinit var ledMapper: LedColorMapper
    private lateinit var renderer: VisualizerRenderer
    private lateinit var projectM: ProjectMBridge
    private lateinit var avs: AvsBridge

    private lateinit var hudView: TextView
    private lateinit var bridgeHintBox: TextView

    private class MaxHeightScrollView(
        context: android.content.Context,
        private val maxH: Int,
    ) : ScrollView(context) {
        init {
            isVerticalScrollBarEnabled = true
            isScrollbarFadingEnabled = false
            isFocusable = false
            descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
        }

        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val capped = MeasureSpec.makeMeasureSpec(maxH, MeasureSpec.AT_MOST)
            super.onMeasure(widthMeasureSpec, capped)
        }
    }

    private lateinit var drawerBox: LinearLayout
    private lateinit var drawerTitleView: TextView
    private lateinit var drawerScroll: ScrollView
    private lateinit var drawerRows: ArrayList<TextView>
    private lateinit var dspBox: LinearLayout
    private lateinit var dspTitleView: TextView
    private lateinit var dspScroll: ScrollView
    private lateinit var dspRows: ArrayList<TextView>
    private lateinit var dspMeterView: TextView
    private lateinit var wizardBox: LinearLayout
    private lateinit var wizardTitle: TextView
    private lateinit var wizardStatus: TextView
    private lateinit var wizardScroll: ScrollView
    private lateinit var wizardListBox: LinearLayout
    private lateinit var benchResultBox: TextView
    private lateinit var sendspinInfoBox: TextView
    private lateinit var lyricsView: TextView
    private lateinit var playbackBarBox: LinearLayout
    private lateinit var playbackBarHeader: TextView
    private lateinit var playbackBarBtns: ArrayList<TextView>

    private lateinit var sendspinIdentity: PrefsIdentityStore
    private lateinit var sendspin: SendspinSatellite
    private lateinit var sendspinAdvertiser: SendspinAdvertiser
    private lateinit var lyricsManager: LyricsManager
    @Volatile private var sendspinEnabled = true
    @Volatile private var sendspinMeta = SendspinMetadata()
    @Volatile private var sendspinStatus = SendspinStatus()
    @Volatile private var sendspinMdnsOk = false
    private var sendspinOverlayVisible = false
    @Volatile private var lyricsEnabled = true
    @Volatile private var activeLyrics = LyricsResult("")
    private var requestedLyricsKey = ""
    private var lastRenderedLyricsState = ""

    private var upDownMode = UpDownMode.GAIN
    private var playbackBarVisible = false
    private var playbackBarSelected = 0
    private var trackedHoldKey = 0
    private var holdTriggered = false

    private val handler = Handler(Looper.getMainLooper())
    private val prefs by lazy { getSharedPreferences("vinylviz_prefs", MODE_PRIVATE) }

    // App settings & states
    private var drawerVisible = false
    private var drawerSelected = 0
    private var dspVisible = false
    private var dspSelected = 0
    private var dspProfileName = "Balanced Vinyl"
    private var wizardVisible = false
    private var wizardSelected = 0
    private var benchOverlayVisible = false
    private var bridgeHintDismissed = false
    private val btDevices = ArrayList<BtDeviceItem>()
    private val favoriteSet = LinkedHashSet<Int>()

    // Pi USB control telemetry & LED configuration
    @Volatile private var piWifiMode = "auto"
    @Volatile private var piWifiUp = false
    @Volatile private var piIp = ""
    @Volatile private var piBtName = ""
    @Volatile private var piBtConnected = false
    @Volatile private var piPairedCount = -1
    @Volatile private var piRssi = 0
    @Volatile private var piLq = 0
    @Volatile private var piLedCount = 60
    @Volatile private var piLedBrightness = 180
    @Volatile private var piLedMode = 0
    @Volatile private var piSummary = "waiting for USB status"

    private val hideHudRunnable = Runnable {
        hudView.visibility = View.GONE
    }
    private val holdRunnable = Runnable {
        val k = trackedHoldKey
        trackedHoldKey = 0
        holdTriggered = true
        when (k) {
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> {
                val vals = UpDownMode.entries
                upDownMode = vals[(upDownMode.ordinal + 1) % vals.size]
                prefs.edit().putString("up_down_mode", upDownMode.name).apply()
                showHud()
            }
            KeyEvent.KEYCODE_DPAD_DOWN -> {
                openPlaybackBar()
            }
        }
    }
    private val uiTickRunnable = object : Runnable {
        override fun run() {
            if (hudView.visibility == View.VISIBLE) updateHudText()
            if (drawerVisible) refreshDrawer()
            if (dspVisible) refreshDspMenu()
            if (playbackBarVisible) refreshPlaybackBar()
            updateLyricsOverlay()
            updateBridgeHintVisibility()
            handler.postDelayed(this, 120)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.setBackgroundDrawable(null)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        if (Build.VERSION.SDK_INT >= 24) {
            try { window.setSustainedPerformanceMode(true) } catch (_: Exception) {}
        }

        val analyzer = AudioAnalyzer()
        engine = AudioEngine(applicationContext, analyzer)
        engine.avSyncMs = prefs.getInt("av_sync_ms", 0).coerceIn(-200, 200)
        projectM = ProjectMBridge(applicationContext)
        avs = AvsBridge(applicationContext)
        ledMapper = LedColorMapper(60)
        renderer = VisualizerRenderer(engine, ledMapper, projectM, avs, applicationContext.cacheDir)
        engine.onPcmBlock = { pcm, frames, agcMult ->
            val cur = renderer.presetIndex.mod(VisualizerRenderer.PRESET_NAMES.size)
            if (cur == VisualizerRenderer.PROJECTM_PRESET_INDEX) {
                val a = engine.analyzer
                projectM.feedSculptedPcm(
                    pcm, frames, agcMult,
                    a.lastSubBass, a.lastKick, a.lastSnare, a.lastDownbeat,
                    a.lastSectionDrop, a.lastVocalLevel, a.lastVocalOnset, a.onsetSensitivity,
                )
            } else if (cur == VisualizerRenderer.AVS_PRESET_INDEX) {
                avs.feedPcm(pcm, frames, agcMult)
            }
        }
        renderer.presetIndex = prefs.getInt("preset_idx", 0)
        renderer.setWmpSubPreset(prefs.getInt("wmp_sub_preset", 0))
        avs.setPresetIndex(prefs.getInt("avs_sub_preset", 0))
        projectM.setPresetIndex(prefs.getInt("pm_sub_preset", 0))
        renderer.paletteIndex = prefs.getInt("palette_idx", 0)
        renderer.overlayMode = prefs.getInt("overlay_mode", 0).coerceIn(0, VisualizerRenderer.OVERLAY_NAMES.lastIndex)
        val legacyCycle = prefs.getBoolean("auto_cycle", false)
        renderer.autoCycleMode = prefs.getInt("auto_cycle_mode", if (legacyCycle) 2 else 0).coerceIn(0, 3)
        renderer.setRenderQuality(prefs.getInt("render_quality", 1))
        ledMapper.patternIndex = prefs.getInt("led_pattern", 0).coerceIn(0, LedColorMapper.PATTERN_NAMES.lastIndex)
        loadFavorites()
        loadDspPrefs()

        engine.onControlResponse = { json ->
            handler.post { handlePiJson(json) }
        }

        sendspinEnabled = prefs.getBoolean("sendspin_enabled", true)
        lyricsEnabled = prefs.getBoolean("ma_lyrics_enabled", true)
        upDownMode = UpDownMode.entries.firstOrNull {
            it.name == prefs.getString("up_down_mode", UpDownMode.GAIN.name)
        } ?: UpDownMode.GAIN
        lyricsManager = LyricsManager()
        sendspinIdentity = PrefsIdentityStore(prefs)
        sendspin = SendspinSatellite(
            identityStore = sendspinIdentity,
            clientName = "VinylViz TV",
            port = 8928,
            softwareVersion = "4.6.0",
            log = { msg -> android.util.Log.i("VinylViz", "[Sendspin] $msg") },
        )
        sendspinAdvertiser = SendspinAdvertiser(applicationContext) { ok, msg ->
            sendspinMdnsOk = ok
            if (!ok) android.util.Log.w("VinylViz", "Sendspin mDNS: $msg")
        }
        sendspin.listener = object : SendspinSatellite.Listener {
            override fun onPcmChunk(
                playAtLocalUs: Long,
                pcmBytes: ByteArray,
                offset: Int,
                length: Int,
                sampleRate: Int,
                channels: Int,
                bitDepth: Int,
            ) {
                engine.pushSendspinPcm(playAtLocalUs, pcmBytes, offset, length, sampleRate, channels, bitDepth)
            }

            override fun onStreamClear(fromLocalUs: Long?) {
                engine.clearSendspinStream(fromLocalUs)
            }

            override fun onStreamState(streaming: Boolean) {
                engine.setSendspinStreaming(streaming)
                if (!streaming) {
                    handler.post { updateLyricsOverlay() }
                }
            }

            override fun onVolumeChanged(volume: Int, muted: Boolean) {
                engine.setSendspinVolume(volume, muted)
            }

            override fun onMetadataChanged(meta: SendspinMetadata) {
                val prevTitle = sendspinMeta.title
                val prevKey = LyricsManager.makeTrackKey(sendspinMeta.title, sendspinMeta.artist)
                sendspinMeta = meta
                val nextKey = LyricsManager.makeTrackKey(meta.title, meta.artist)
                if (meta.title.isNotBlank() && nextKey != prevKey) {
                    activeLyrics = LyricsResult(nextKey)
                    requestedLyricsKey = ""
                    maybeFetchLyricsForCurrentTrack()
                } else if (meta.title.isBlank()) {
                    activeLyrics = LyricsResult("")
                    requestedLyricsKey = ""
                }
                if (meta.title.isNotBlank() && meta.title != prevTitle) {
                    handler.post { showHud() }
                }
            }

            override fun onStatusChanged(status: SendspinStatus) {
                sendspinStatus = status
                if (status.streaming) {
                    maybeFetchLyricsForCurrentTrack()
                }
                if (sendspinOverlayVisible) {
                    handler.post { updateSendspinInfoText() }
                }
            }
        }
        if (sendspinEnabled) {
            sendspin.start()
            sendspinAdvertiser.start("VinylViz TV", 8928, "/sendspin")
        }

        buildUi()
        applyRenderQuality(renderer.renderQuality)
        engine.start()
        showHud()
        handler.post(uiTickRunnable)
        handleLaunchIntent(intent)
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        if (intent != null) handleLaunchIntent(intent)
    }

    private fun handleLaunchIntent(intent: Intent) {
        if (!engine.isUsbConnected) {
            engine.rescanUsb()
        }
        val res = intent.getStringExtra("res")
        if (!res.isNullOrBlank()) {
            val q = when (res.lowercase()) {
                "540p" -> 0
                "900p" -> 2
                "1080p" -> 3
                else -> 1
            }
            applyRenderQuality(q)
            prefs.edit().putInt("render_quality", q).apply()
        }
        val presetExtra = intent.getIntExtra("preset", -1)
        if (presetExtra in VisualizerRenderer.PRESET_NAMES.indices) {
            renderer.presetIndex = presetExtra
            prefs.edit().putInt("preset_idx", presetExtra).apply()
        }
        val subExtra = intent.getIntExtra("sub_preset", -1)
        if (subExtra >= 0) {
            when (renderer.presetIndex.mod(VisualizerRenderer.PRESET_NAMES.size)) {
                VisualizerRenderer.WMP_SUITE_PRESET_INDEX -> {
                    renderer.setWmpSubPreset(subExtra)
                    prefs.edit().putInt("wmp_sub_preset", renderer.wmpSubPreset).apply()
                }
                VisualizerRenderer.AVS_PRESET_INDEX -> {
                    avs.setPresetIndex(subExtra)
                    prefs.edit().putInt("avs_sub_preset", avs.presetIndex).apply()
                }
                VisualizerRenderer.PROJECTM_PRESET_INDEX -> {
                    projectM.setPresetIndex(subExtra)
                    prefs.edit().putInt("pm_sub_preset", projectM.presetIndex).apply()
                }
            }
        }
        val overlayExtra = intent.getIntExtra("overlay", -1)
        if (overlayExtra in VisualizerRenderer.OVERLAY_NAMES.indices) {
            renderer.overlayMode = overlayExtra
            prefs.edit().putInt("overlay_mode", overlayExtra).apply()
        }
        val modeExtra = intent.getStringExtra("input_mode")
        if (!modeExtra.isNullOrBlank()) {
            when (modeExtra.lowercase()) {
                "auto" -> engine.setInputMode(AudioEngine.InputMode.AUTO)
                "usb" -> engine.setInputMode(AudioEngine.InputMode.USB)
                "udp" -> engine.setInputMode(AudioEngine.InputMode.UDP)
                "sendspin" -> engine.setInputMode(AudioEngine.InputMode.SENDSPIN)
                "demo" -> engine.setInputMode(AudioEngine.InputMode.DEMO)
            }
        }
        val dspProfExtra = intent.getStringExtra("dsp_profile")
        if (!dspProfExtra.isNullOrBlank()) {
            val match = DSP_PROFILES.firstOrNull { it.name.equals(dspProfExtra.trim(), ignoreCase = true) }
            if (match != null) {
                applyDspProfile(match)
            }
        }
        val traceSec = intent.getIntExtra("trace_sec", 0)
        if (traceSec in 2..30) {
            renderer.startReactivityTrace(java.io.File(filesDir, "reactivity_trace.csv"), traceSec, dspProfileName)
        }
        val piCmd = intent.getStringExtra("pi_cmd")
        if (!piCmd.isNullOrBlank()) {
            handler.postDelayed({ engine.sendControlCommand(piCmd) }, 400)
        }
        if (intent.getBooleanExtra("benchmark", false)) {
            handler.postDelayed({ triggerBenchmark() }, 1200)
        }
    }

    private fun applyRenderQuality(q: Int) {
        val clamped = q.coerceIn(0, 3)
        renderer.setRenderQuality(clamped)
        val (w, h) = when (clamped) {
            0 -> Pair(960, 540)
            2 -> Pair(1600, 900)
            3 -> Pair(1920, 1080)
            else -> Pair(1280, 720)
        }
        runOnUiThread {
            if (::glView.isInitialized) {
                glView.holder.setFixedSize(w, h)
            }
        }
    }

    private fun cardBg(alphaHex: Int = 0xCC): GradientDrawable {
        return GradientDrawable().apply {
            setColor((alphaHex shl 24) or 0x0D111C)
            cornerRadius = 18f
            setStroke(2, 0x44FFFFFF)
        }
    }

    private fun buildUi() {
        glView = GLSurfaceView(this).apply {
            setEGLConfigChooser(8, 8, 8, 0, 0, 0)
            setEGLContextClientVersion(3)
            preserveEGLContextOnPause = true
            setRenderer(renderer)
            renderMode = GLSurfaceView.RENDERMODE_CONTINUOUSLY
            holder.addCallback(object : SurfaceHolder.Callback {
                override fun surfaceCreated(h: SurfaceHolder) {
                    if (Build.VERSION.SDK_INT >= 30) {
                        try {
                            h.surface.setFrameRate(60f, Surface.FRAME_RATE_COMPATIBILITY_FIXED_SOURCE)
                        } catch (_: Exception) {}
                    }
                }
                override fun surfaceChanged(h: SurfaceHolder, format: Int, width: Int, height: Int) {}
                override fun surfaceDestroyed(h: SurfaceHolder) {}
            })
        }

        val root = FrameLayout(this)
        root.addView(glView)

        // Top-left transient HUD
        hudView = TextView(this).apply {
            setTextColor(Color.WHITE)
            textSize = 15f
            setPadding(24, 16, 24, 16)
            background = cardBg(0xD0)
        }
        root.addView(
            hudView,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.START
            ).apply { setMargins(28, 24, 28, 24) }
        )

        // First-run / no-bridge dismissible hint (auto-hides on USB/UDP audio or benchmark)
        bridgeHintBox = TextView(this).apply {
            setTextColor(0xFFE6EEFF.toInt())
            textSize = 13.5f
            setPadding(24, 12, 24, 14)
            background = cardBg(0xB8)
            gravity = Gravity.CENTER
            text = "VinylViz Idle (Silent)  •  Stream via Music Assistant (Sendspin) or Pi USB Bridge  •  OK: Menu  •  BACK: Hide"
            visibility = View.GONE
        }
        root.addView(
            bridgeHintBox,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            ).apply { setMargins(36, 16, 36, 26) }
        )

        val screenH = resources.displayMetrics.heightPixels.coerceAtLeast(540)

        // Left-side D-Pad Settings Drawer (18 scrollable rows)
        drawerBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(22, 16, 22, 16)
            background = cardBg(0xE8)
            visibility = View.GONE
        }
        drawerTitleView = TextView(this).apply {
            setTextColor(0xFF7BE0FF.toInt())
            textSize = 16.5f
            typeface = Typeface.DEFAULT_BOLD
            text = "VinylViz Settings  (▲/▼ Scroll  •  ◀/▶ Change  •  OK Select)"
            setPadding(8, 0, 8, 8)
        }
        drawerBox.addView(drawerTitleView)
        val drawerList = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        drawerRows = ArrayList()
        for (i in 0 until 18) {
            val row = TextView(this).apply {
                textSize = 13.5f
                setPadding(16, 6, 16, 6)
            }
            drawerRows.add(row)
            drawerList.addView(row)
        }
        drawerScroll = MaxHeightScrollView(this, (screenH * 0.72f).toInt()).apply {
            addView(
                drawerList,
                FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT)
            )
        }
        drawerBox.addView(
            drawerScroll,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
        )
        root.addView(
            drawerBox,
            FrameLayout.LayoutParams(700, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.CENTER_VERTICAL or Gravity.START)
                .apply { setMargins(36, 16, 20, 16) }
        )

        // Left-side Live Audio Reactivity & DSP Tuning Sub-Menu (15 scrollable rows + pinned live telemetry)
        dspBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(22, 16, 22, 16)
            background = cardBg(0xD8)
            visibility = View.GONE
        }
        dspTitleView = TextView(this).apply {
            setTextColor(0xFF7BE0FF.toInt())
            textSize = 16f
            typeface = Typeface.DEFAULT_BOLD
            text = "Audio Reactivity & DSP  (◀/▶ Tune  •  OK Toggle  •  BACK Return)"
            setPadding(8, 0, 8, 8)
        }
        dspBox.addView(dspTitleView)
        val dspList = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        dspRows = ArrayList()
        for (i in 0 until 15) {
            val row = TextView(this).apply {
                textSize = 13.5f
                setPadding(16, 6, 16, 6)
            }
            dspRows.add(row)
            dspList.addView(row)
        }
        dspScroll = MaxHeightScrollView(this, (screenH * 0.66f).toInt()).apply {
            addView(
                dspList,
                FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT)
            )
        }
        dspBox.addView(
            dspScroll,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
        )
        dspMeterView = TextView(this).apply {
            setTextColor(0xFFB8D4FF.toInt())
            textSize = 12.5f
            typeface = Typeface.MONOSPACE
            setPadding(12, 10, 12, 0)
        }
        dspBox.addView(dspMeterView)
        root.addView(
            dspBox,
            FrameLayout.LayoutParams(640, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.CENTER_VERTICAL or Gravity.START)
                .apply { setMargins(36, 16, 20, 16) }
        )

        // Centered First-Time / Bluetooth Emitter Setup Wizard (scrollable emitter list)
        wizardBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(30, 24, 30, 24)
            background = cardBg(0xF0)
            visibility = View.GONE
        }
        wizardTitle = TextView(this).apply {
            setTextColor(0xFF7BE0FF.toInt())
            textSize = 20f
            typeface = Typeface.DEFAULT_BOLD
            text = "Turntable Bluetooth Setup Wizard"
        }
        wizardStatus = TextView(this).apply {
            setTextColor(0xFFD0D8E8.toInt())
            textSize = 14f
            setPadding(0, 6, 0, 14)
        }
        wizardListBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        wizardScroll = MaxHeightScrollView(this, (screenH * 0.56f).toInt()).apply {
            addView(
                wizardListBox,
                FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT)
            )
        }
        wizardBox.addView(wizardTitle)
        wizardBox.addView(wizardStatus)
        wizardBox.addView(
            wizardScroll,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
        )
        root.addView(
            wizardBox,
            FrameLayout.LayoutParams(740, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.CENTER)
        )

        // Benchmark results popup
        benchResultBox = TextView(this).apply {
            setTextColor(Color.WHITE)
            textSize = 14f
            typeface = Typeface.MONOSPACE
            setPadding(28, 22, 28, 22)
            background = cardBg(0xEC)
            visibility = View.GONE
        }
        root.addView(
            benchResultBox,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER
            )
        )

        // Sendspin / Music Assistant satellite status & Pairing Token popup
        sendspinInfoBox = TextView(this).apply {
            setTextColor(Color.WHITE)
            textSize = 14f
            typeface = Typeface.MONOSPACE
            setPadding(28, 22, 28, 22)
            background = cardBg(0xEC)
            visibility = View.GONE
        }
        root.addView(
            sendspinInfoBox,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER
            )
        )

        // Synced Karaoke Lyrics Overlay (Music Assistant Sendspin only)
        lyricsView = TextView(this).apply {
            setTextColor(Color.WHITE)
            textSize = 15f
            gravity = Gravity.CENTER
            setPadding(30, 14, 30, 14)
            background = cardBg(0xB4)
            visibility = View.GONE
        }
        root.addView(
            lyricsView,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            ).apply { setMargins(48, 16, 48, 36) }
        )

        // Quick Playback Options Bar (opened by holding DOWN)
        playbackBarBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(24, 14, 24, 16)
            background = cardBg(0xEC)
            visibility = View.GONE
        }
        playbackBarHeader = TextView(this).apply {
            setTextColor(0xFF7BE0FF.toInt())
            textSize = 14f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setPadding(8, 0, 8, 10)
        }
        playbackBarBox.addView(playbackBarHeader)
        val btnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        playbackBarBtns = ArrayList()
        for (i in 0 until 5) {
            val b = TextView(this).apply {
                textSize = 14f
                setPadding(18, 8, 18, 8)
            }
            val lp = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(6, 0, 6, 0) }
            playbackBarBtns.add(b)
            btnRow.addView(b, lp)
        }
        playbackBarBox.addView(btnRow)
        root.addView(
            playbackBarBox,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            ).apply { setMargins(28, 16, 28, 32) }
        )

        setContentView(root)
    }

    private fun updateBridgeHintVisibility() {
        val show = !bridgeHintDismissed &&
            !engine.isUsbConnected &&
            !engine.isExternalPlaying &&
            !drawerVisible &&
            !dspVisible &&
            !wizardVisible &&
            !benchOverlayVisible &&
            !sendspinOverlayVisible &&
            !playbackBarVisible
        val target = if (show) View.VISIBLE else View.GONE
        if (bridgeHintBox.visibility != target) {
            bridgeHintBox.visibility = target
        }
    }

    private fun handlePiJson(raw: String) {
        try {
            val obj = JSONObject(raw)
            when (obj.optString("type")) {
                "status" -> {
                    piWifiMode = obj.optString("wifi_mode", piWifiMode)
                    piWifiUp = obj.optBoolean("wifi_up", false)
                    piIp = obj.optString("ip", "")
                    piPairedCount = obj.optInt("paired_count", -1)
                    piBtConnected = obj.optBoolean("bt_connected", false)
                    piBtName = obj.optString("bt_name", "")
                    piRssi = obj.optInt("bt_rssi", 0)
                    piLq = obj.optInt("bt_lq", 0)
                    val piLeds = obj.optInt("led_count", 0)
                    if (piLeds in 1..300) {
                        piLedCount = piLeds
                        ledMapper.setLedCount(piLeds)
                    }
                    val piBright = obj.optInt("led_brightness", -1)
                    if (piBright in 0..255) {
                        piLedBrightness = piBright
                    }
                    val piMode = obj.optInt("led_mode", -1)
                    if (piMode in 0..2) {
                        piLedMode = piMode
                    }
                    piSummary = "wifi=$piWifiMode up=$piWifiUp ip=$piIp paired=$piPairedCount btConn=$piBtConnected($piBtName) rssi=$piRssi lq=$piLq leds=$piLedCount"
                    if (piPairedCount == 0 && !prefs.getBoolean("setup_skipped", false) && !wizardVisible) {
                        openWizard()
                    }
                    if (drawerVisible) refreshDrawer()
                }
                "scan" -> {
                    val scanning = obj.optBoolean("scanning", false)
                    val arr = obj.optJSONArray("devices")
                    if (arr != null) {
                        btDevices.clear()
                        for (i in 0 until arr.length()) {
                            val d = arr.optJSONObject(i) ?: continue
                            btDevices.add(
                                BtDeviceItem(
                                    mac = d.optString("mac"),
                                    name = d.optString("name"),
                                    paired = d.optBoolean("paired", false),
                                    connected = d.optBoolean("connected", false),
                                )
                            )
                        }
                        if (wizardSelected >= btDevices.size + 2) wizardSelected = 0
                    }
                    wizardStatus.text = if (scanning) {
                        "Scanning Bluetooth emitters via Pi Zero W (6s)... Put your LP player in pairing mode."
                    } else if (btDevices.isEmpty()) {
                        "No Bluetooth emitters found yet. Select 'Rescan' below."
                    } else {
                        "▲/▼ Select  •  OK: Pair/Connect  •  ◀: Forget Paired"
                    }
                    refreshWizardList()
                }
                "pair" -> {
                    val state = obj.optString("state")
                    if (state == "pairing") {
                        wizardStatus.text = "Pairing & trusting emitter..."
                    } else {
                        val ok = obj.optBoolean("ok", false)
                        val mac = obj.optString("mac")
                        if (ok) {
                            prefs.edit().putBoolean("setup_skipped", true).apply()
                            wizardStatus.text = "Connected to $mac! Starting audio stream..."
                            handler.postDelayed({ closeWizard() }, 1400)
                        } else {
                            wizardStatus.text = "Pairing $mac did not connect. Put LP in pairing mode and retry."
                        }
                    }
                }
            }
        } catch (_: Exception) {
        }
    }

    private fun loadFavorites() {
        favoriteSet.clear()
        val raw = prefs.getString("favorite_presets", "") ?: ""
        for (tok in raw.split(",")) {
            val idx = tok.trim().toIntOrNull()
            if (idx != null && idx in VisualizerRenderer.PRESET_NAMES.indices) {
                favoriteSet.add(idx)
            }
        }
        renderer.favoritePresets = favoriteSet.toSet()
    }

    private fun toggleFavorite(idx: Int) {
        val norm = idx.mod(VisualizerRenderer.PRESET_NAMES.size)
        if (!favoriteSet.add(norm)) {
            favoriteSet.remove(norm)
        }
        prefs.edit().putString("favorite_presets", favoriteSet.sorted().joinToString(",")).apply()
        renderer.favoritePresets = favoriteSet.toSet()
    }

    private fun loadDspPrefs() {
        val a = engine.analyzer
        dspProfileName = prefs.getString("dsp_profile", "Balanced Vinyl") ?: "Balanced Vinyl"
        a.autoGainEnabled = prefs.getBoolean("dsp_agc", true)
        a.gain = prefs.getFloat("dsp_gain", 1.4f).coerceIn(0.4f, 4.0f)
        a.trebleTilt = prefs.getFloat("dsp_tilt", 1.0f).coerceIn(0.0f, 2.0f)
        a.noiseFloorDb = prefs.getFloat("dsp_floor", -55f).coerceIn(-70f, -35f)
        a.gravityStrength = prefs.getFloat("dsp_gravity", 1.0f).coerceIn(0.0f, 2.0f)
        a.spatialSmooth = prefs.getFloat("dsp_smooth", 0.35f).coerceIn(0.0f, 1.0f)
        a.onsetSensitivity = prefs.getFloat("dsp_onset", 1.0f).coerceIn(0.4f, 2.0f)
        a.audioTimeScale = prefs.getFloat("dsp_motion", 1.0f).coerceIn(0.0f, 2.0f)
        a.scopeTriggerEnabled = prefs.getBoolean("dsp_trigger", true)
        a.ambientIdleEnabled = prefs.getBoolean("dsp_idle", true)
        a.rumbleFilterEnabled = prefs.getBoolean("dsp_rumble", true)
        a.softKneeEnabled = prefs.getBoolean("dsp_soft_knee", dspProfileName != "Studio Accurate")
        val timbre = prefs.getBoolean("dsp_timbre", true)
        renderer.timbreColorEnabled = timbre
        ledMapper.timbreColorEnabled = timbre
        renderer.melodyOrbEnabled = prefs.getBoolean("dsp_melody_orb", false)
    }

    private fun saveDspPrefs() {
        val a = engine.analyzer
        prefs.edit()
            .putString("dsp_profile", dspProfileName)
            .putBoolean("dsp_agc", a.autoGainEnabled)
            .putFloat("dsp_gain", a.gain)
            .putFloat("dsp_tilt", a.trebleTilt)
            .putFloat("dsp_floor", a.noiseFloorDb)
            .putFloat("dsp_gravity", a.gravityStrength)
            .putFloat("dsp_smooth", a.spatialSmooth)
            .putFloat("dsp_onset", a.onsetSensitivity)
            .putFloat("dsp_motion", a.audioTimeScale)
            .putBoolean("dsp_trigger", a.scopeTriggerEnabled)
            .putBoolean("dsp_timbre", renderer.timbreColorEnabled)
            .putBoolean("dsp_melody_orb", renderer.melodyOrbEnabled)
            .putBoolean("dsp_idle", a.ambientIdleEnabled)
            .putBoolean("dsp_rumble", a.rumbleFilterEnabled)
            .putBoolean("dsp_soft_knee", a.softKneeEnabled)
            .apply()
    }

    private fun applyDspProfile(prof: DspProfile) {
        val a = engine.analyzer
        dspProfileName = prof.name
        a.autoGainEnabled = prof.agc
        a.gain = prof.gain
        a.trebleTilt = prof.tilt
        a.noiseFloorDb = prof.floorDb
        a.gravityStrength = prof.gravity
        a.spatialSmooth = prof.smooth
        a.onsetSensitivity = prof.onset
        a.audioTimeScale = prof.motion
        a.softKneeEnabled = (prof.name != "Studio Accurate")
        saveDspPrefs()
    }

    private fun openDspMenu() {
        dspVisible = true
        dspSelected = 0
        dspBox.visibility = View.VISIBLE
        updateBridgeHintVisibility()
        refreshDspMenu()
    }

    private fun closeDspMenu(returnToDrawer: Boolean) {
        dspVisible = false
        dspBox.visibility = View.GONE
        if (returnToDrawer) {
            openDrawer()
        } else {
            updateBridgeHintVisibility()
        }
    }

    private fun refreshDspMenu() {
        val a = engine.analyzer
        val tiltStr = if (a.trebleTilt <= 0.01f) {
            "Flat (0.0 dB/oct)"
        } else {
            String.format("+%.1f dB/oct", a.trebleTilt * 3.0f)
        }
        val gravStr = if (a.gravityStrength <= 0.01f) {
            "OFF (Exp)"
        } else {
            String.format("%.1fx", a.gravityStrength)
        }
        val motionStr = if (a.audioTimeScale <= 0.01f) {
            "OFF (Constant)"
        } else {
            String.format("%.1fx", a.audioTimeScale)
        }
        val agcStr = if (a.autoGainEnabled) {
            "ON (${String.format("%.2fx", a.agcMultiplier)})"
        } else {
            "OFF"
        }
        val labels = listOf(
            "DSP Profile:  $dspProfileName",
            "Auto Gain (AGC):  $agcStr",
            "Input Gain Trim:  ${String.format("%.1fx", a.gain)}",
            "Treble Tilt:  $tiltStr",
            "Dynamic Range Floor:  ${a.noiseFloorDb.roundToInt()} dB",
            "Bar Gravity Falloff:  $gravStr",
            "Spectrum Smoothing:  ${(a.spatialSmooth * 100f).roundToInt()}%",
            "Beat/Onset Sensitivity:  ${String.format("%.1fx", a.onsetSensitivity)}",
            "Audio-Driven Motion:  $motionStr",
            "Scope Zero-Cross Lock:  ${if (a.scopeTriggerEnabled) "ON" else "OFF"}",
            "Timbre Color Shift:  ${if (renderer.timbreColorEnabled) "ON" else "OFF"}",
            "Vinyl Side-End Idle:  ${if (a.ambientIdleEnabled) "ON" else "OFF"}",
            "Turntable 28Hz Rumble HPF:  ${if (a.rumbleFilterEnabled) "ON" else "OFF"}",
            "Melody Orb Sphere:  ${if (renderer.melodyOrbEnabled) "ON" else "OFF"}",
            "Reset to Balanced Vinyl  [OK]",
        )
        dspTitleView.text = "Audio Reactivity & DSP [${dspSelected + 1}/${dspRows.size}]  (◀/▶ Tune • OK Toggle • BACK)"
        for (i in dspRows.indices) {
            val tv = dspRows[i]
            val sel = (i == dspSelected)
            tv.text = (if (sel) "▶  " else "    ") + labels[i]
            tv.setTextColor(if (sel) 0xFF0A101D.toInt() else Color.WHITE)
            tv.setBackgroundColor(if (sel) 0xFF7BE0FF.toInt() else Color.TRANSPARENT)
            tv.typeface = if (sel) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
        }
        if (dspSelected in dspRows.indices) {
            scrollRowIntoView(dspScroll, dspRows[dspSelected])
        }
        val m = a.latestSnapshot().metrics
        val kDot = if (m.kick > 0.25f) "●" else "○"
        val sDot = if (m.snare > 0.25f) "●" else "○"
        val hDot = if (m.hihat > 0.25f) "●" else "○"
        val mDot = if (m.melodyOnset > 0.25f || m.melodyStrength > 0.45f) "●" else "○"
        val vDot = if (m.vocalOnset > 0.25f || m.vocalLevel > 0.40f) "●" else "○"
        val dDot = if (m.sectionDrop > 0.25f || m.downbeat > 0.45f) "●" else "○"
        val bpmStr = if (m.bpm > 1f) "${m.bpm.roundToInt()} BPM" else "--- BPM"
        val noteStr = AudioAnalyzer.NOTE_NAMES[m.dominantPitch.coerceIn(0, 11)]
        val hypePct = (m.hype * 100f).roundToInt()
        val idleTag = if (m.idleLevel > 0.25f) " | IDLE" else ""
        dspMeterView.text = String.format(
            "AGC %.2fx | %s | Key %s | Hype %d%% | K%s S%s H%s M%s V%s D%s%s",
            a.agcMultiplier, bpmStr, noteStr, hypePct, kDot, sDot, hDot, mDot, vDot, dDot, idleTag
        )
    }

    private fun adjustDspItem(dir: Int) {
        val a = engine.analyzer
        val defProf = DSP_PROFILES[0]
        when (dspSelected) {
            0 -> {
                val step = if (dir == 0) 1 else dir
                val cur = DSP_PROFILES.indexOfFirst { it.name == dspProfileName }
                val nextIdx = if (cur < 0) 0 else (cur + step + DSP_PROFILES.size) % DSP_PROFILES.size
                applyDspProfile(DSP_PROFILES[nextIdx])
            }
            1 -> {
                a.autoGainEnabled = !a.autoGainEnabled
                dspProfileName = "Custom"
                saveDspPrefs()
            }
            2 -> {
                a.gain = if (dir == 0) defProf.gain else ((a.gain + dir * 0.2f) * 10f).roundToInt().div(10f).coerceIn(0.4f, 4.0f)
                dspProfileName = "Custom"
                saveDspPrefs()
            }
            3 -> {
                a.trebleTilt = if (dir == 0) defProf.tilt else ((a.trebleTilt + dir * 0.1f) * 10f).roundToInt().div(10f).coerceIn(0.0f, 2.0f)
                dspProfileName = "Custom"
                saveDspPrefs()
            }
            4 -> {
                a.noiseFloorDb = if (dir == 0) defProf.floorDb else ((a.noiseFloorDb + dir * 5f).roundToInt()).toFloat().coerceIn(-70f, -35f)
                dspProfileName = "Custom"
                saveDspPrefs()
            }
            5 -> {
                a.gravityStrength = if (dir == 0) defProf.gravity else ((a.gravityStrength + dir * 0.2f) * 10f).roundToInt().div(10f).coerceIn(0.0f, 2.0f)
                dspProfileName = "Custom"
                saveDspPrefs()
            }
            6 -> {
                a.spatialSmooth = if (dir == 0) defProf.smooth else ((a.spatialSmooth + dir * 0.05f) * 20f).roundToInt().div(20f).coerceIn(0.0f, 1.0f)
                dspProfileName = "Custom"
                saveDspPrefs()
            }
            7 -> {
                a.onsetSensitivity = if (dir == 0) defProf.onset else ((a.onsetSensitivity + dir * 0.1f) * 10f).roundToInt().div(10f).coerceIn(0.4f, 2.0f)
                dspProfileName = "Custom"
                saveDspPrefs()
            }
            8 -> {
                a.audioTimeScale = if (dir == 0) defProf.motion else ((a.audioTimeScale + dir * 0.1f) * 10f).roundToInt().div(10f).coerceIn(0.0f, 2.0f)
                dspProfileName = "Custom"
                saveDspPrefs()
            }
            9 -> {
                a.scopeTriggerEnabled = !a.scopeTriggerEnabled
                saveDspPrefs()
            }
            10 -> {
                val next = !renderer.timbreColorEnabled
                renderer.timbreColorEnabled = next
                ledMapper.timbreColorEnabled = next
                saveDspPrefs()
            }
            11 -> {
                a.ambientIdleEnabled = !a.ambientIdleEnabled
                saveDspPrefs()
            }
            12 -> {
                a.rumbleFilterEnabled = !a.rumbleFilterEnabled
                saveDspPrefs()
            }
            13 -> {
                renderer.melodyOrbEnabled = !renderer.melodyOrbEnabled
                saveDspPrefs()
            }
            14 -> if (dir == 0) {
                a.scopeTriggerEnabled = true
                renderer.timbreColorEnabled = true
                ledMapper.timbreColorEnabled = true
                renderer.melodyOrbEnabled = false
                a.ambientIdleEnabled = true
                a.rumbleFilterEnabled = true
                applyDspProfile(defProf)
            }
        }
        refreshDspMenu()
    }

    private fun openDrawer() {
        drawerVisible = true
        drawerBox.visibility = View.VISIBLE
        updateBridgeHintVisibility()
        engine.sendControlCommand("STATUS")
        refreshDrawer()
    }

    private fun closeDrawer() {
        drawerVisible = false
        drawerBox.visibility = View.GONE
        updateBridgeHintVisibility()
    }

    private fun sendLedConfigToPi() {
        engine.sendControlCommand("LED_CFG:$piLedCount:$piLedBrightness:$piLedMode")
    }

    private fun refreshDrawer() {
        val pName = VisualizerRenderer.PRESET_NAMES[renderer.presetIndex.mod(VisualizerRenderer.PRESET_NAMES.size)]
        val palName = ColorPalette.PALETTES[renderer.paletteIndex.mod(ColorPalette.PALETTES.size)].name
        val wifiDetail = when {
            !engine.isUsbConnected -> "${piWifiMode.uppercase()} (USB needed)"
            piWifiUp && piIp.isNotBlank() -> "${piWifiMode.uppercase()} (ON • $piIp)"
            piWifiUp -> "${piWifiMode.uppercase()} (ON)"
            else -> "${piWifiMode.uppercase()} (PAUSED)"
        }
        val btInfo = if (piBtConnected) "Connected: $piBtName (LQ $piLq)" else "Open Scan & Pair"
        val fpsStr = String.format("%.1f", renderer.currentFps)

        val qLabels = listOf(
            "540p Fast (960x540 HWC)",
            "720p HWC (1280x720 HWC)",
            "900p Crisp (1600x900 HWC)",
            "1080p Native (1920x1080)",
        )
        val qStr = qLabels[renderer.renderQuality.coerceIn(0, 3)]
        val pmLabel = if (ProjectMBridge.nativeLoaded && projectM.presetCount > 0) {
            "[${projectM.presetIndex + 1}/${projectM.presetCount}] ${projectM.currentPresetDisplayName()}"
        } else {
            "Unavailable"
        }
        val syncMs = engine.avSyncMs
        val syncStr = when {
            syncMs > 0 -> "+${syncMs}ms (Delay Visuals)"
            syncMs < 0 -> "${syncMs}ms (Delay Audio)"
            else -> "0ms (Locked)"
        }
        val ledModeName = when (piLedMode) {
            1 -> "Warm Ambient"
            2 -> "Off"
            else -> "Reactive"
        }
        val ledSuffix = if (engine.isUsbConnected) "" else " (USB needed)"
        val ovName = VisualizerRenderer.OVERLAY_NAMES[renderer.overlayMode.coerceIn(0, VisualizerRenderer.OVERLAY_NAMES.lastIndex)]
        val ledPatName = LedColorMapper.PATTERN_NAMES[ledMapper.patternIndex.coerceIn(0, LedColorMapper.PATTERN_NAMES.lastIndex)]
        val curPresetNorm = renderer.presetIndex.mod(VisualizerRenderer.PRESET_NAMES.size)
        val favStar = if (curPresetNorm in favoriteSet) " ★" else ""
        val subRowLabel = when (curPresetNorm) {
            VisualizerRenderer.WMP_SUITE_PRESET_INDEX -> {
                "WMP Suite Sub-Preset:  [${renderer.wmpSubPreset + 1}/${VisualizerRenderer.WMP_SUITE_PRESETS.size}] ${renderer.currentWmpSubPresetName()}"
            }
            VisualizerRenderer.AVS_PRESET_INDEX -> {
                val avsLabel = if (AvsBridge.nativeLoaded && avs.presetCount > 0) {
                    "[${avs.presetIndex + 1}/${avs.presetCount}] ${avs.currentPresetDisplayName()}"
                } else {
                    "Unavailable (run scripts/build-libavs-android.sh)"
                }
                "Winamp AVS .avs Preset:  $avsLabel"
            }
            else -> "MilkDrop .milk Sub-Preset:  $pmLabel"
        }
        val cycleName = when (renderer.autoCycleMode) {
            1 -> "Beat-Synced (All)"
            2 -> "Fixed 20s (All)"
            3 -> "Beat-Synced (${favoriteSet.size} ★ Favs)"
            else -> "OFF"
        }
        val sendspinSummary = when {
            !sendspinEnabled -> "OFF"
            sendspinStatus.streaming && sendspinMeta.title.isNotBlank() ->
                "Streaming: ${sendspinMeta.title}"
            sendspinStatus.streaming ->
                "Streaming (${sendspinStatus.serverName.ifBlank { "Music Assistant" }})"
            sendspinStatus.connected ->
                "Connected: ${sendspinStatus.serverName.ifBlank { "Server" }} (${if (sendspinStatus.paired) "Paired" else "Unpaired"})"
            sendspinStatus.listening && sendspinMdnsOk ->
                "Listening :8928 (mDNS OK)"
            sendspinStatus.listening ->
                "Listening :8928 (mDNS Pending)"
            sendspinStatus.lastError.isNotBlank() ->
                "Error: ${sendspinStatus.lastError}"
            else -> "Starting..."
        }
        val labels = listOf(
            "Visualizer [${curPresetNorm + 1}/${VisualizerRenderer.PRESET_NAMES.size}]$favStar:  $pName  [OK ★]",
            subRowLabel,
            "Color Palette [${renderer.paletteIndex + 1}/${ColorPalette.PALETTES.size}]:  $palName",
            "Foreground Overlay:  $ovName",
            "Render Quality:  $qStr",
            "A/V Sync Offset:  $syncStr",
            "Audio Reactivity & DSP:  $dspProfileName  [OK]",
            "LED Strip Mode:  $ledModeName$ledSuffix",
            "LED Strip Pattern:  $ledPatName",
            "LED Brightness:  $piLedBrightness / 255$ledSuffix",
            "LED Count:  $piLedCount LEDs$ledSuffix",
            "Raspberry Pi Wi-Fi:  $wifiDetail",
            "Bluetooth Emitter Wizard:  $btInfo",
            "Music Assistant (Sendspin):  $sendspinSummary  [◀/▶ Toggle • OK Token]",
            "Music Assistant Lyrics:  ${if (lyricsEnabled) "ON (LRCLIB Synced)" else "OFF"}",
            "Audio Input Mode:  ${engine.mode}  (${engine.activeSourceLabel})",
            "Auto-Cycle Presets:  $cycleName",
            "GPU FPS Benchmark (${VisualizerRenderer.PRESET_NAMES.size} Presets):  Live $fpsStr fps  •  [OK to Run]",
        )
        drawerTitleView.text = "VinylViz Settings [${drawerSelected + 1}/${drawerRows.size}]  (▲/▼ Scroll • ◀/▶ Change • OK)"
        for (i in drawerRows.indices) {
            val tv = drawerRows[i]
            val sel = (i == drawerSelected)
            tv.text = (if (sel) "▶  " else "    ") + labels[i]
            tv.setTextColor(if (sel) 0xFF0A101D.toInt() else Color.WHITE)
            tv.setBackgroundColor(if (sel) 0xFF7BE0FF.toInt() else Color.TRANSPARENT)
            tv.typeface = if (sel) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
        }
        if (drawerSelected in drawerRows.indices) {
            scrollRowIntoView(drawerScroll, drawerRows[drawerSelected])
        }
    }

    private fun scrollRowIntoView(scroll: ScrollView, row: View) {
        scroll.post {
            val viewH = scroll.height
            if (viewH <= 0) return@post
            val pad = 16
            val top = row.top
            val bot = row.bottom
            val curY = scroll.scrollY
            val targetY = when {
                top - pad < curY -> (top - pad).coerceAtLeast(0)
                bot + pad > curY + viewH -> (bot + pad - viewH).coerceAtLeast(0)
                else -> curY
            }
            if (targetY != curY) scroll.smoothScrollTo(0, targetY)
        }
    }

    private fun adjustDrawerItem(dir: Int) {
        val step = if (dir == 0) 1 else dir
        when (drawerSelected) {
            0 -> {
                if (dir == 0) {
                    toggleFavorite(renderer.presetIndex)
                } else {
                    val n = VisualizerRenderer.PRESET_NAMES.size
                    renderer.presetIndex = (renderer.presetIndex + step + n) % n
                    prefs.edit().putInt("preset_idx", renderer.presetIndex).apply()
                }
            }
            1 -> {
                when (renderer.presetIndex.mod(VisualizerRenderer.PRESET_NAMES.size)) {
                    VisualizerRenderer.WMP_SUITE_PRESET_INDEX -> {
                        val nextWmp = renderer.stepWmpSubPreset(step)
                        prefs.edit().putInt("wmp_sub_preset", nextWmp).apply()
                    }
                    VisualizerRenderer.AVS_PRESET_INDEX -> {
                        avs.stepPreset(step)
                        prefs.edit().putInt("avs_sub_preset", avs.presetIndex).apply()
                    }
                    else -> {
                        projectM.stepPreset(step)
                        renderer.presetIndex = VisualizerRenderer.PROJECTM_PRESET_INDEX
                        prefs.edit()
                            .putInt("preset_idx", renderer.presetIndex)
                            .putInt("pm_sub_preset", projectM.presetIndex)
                            .apply()
                    }
                }
            }
            2 -> {
                val n = ColorPalette.PALETTES.size
                renderer.paletteIndex = (renderer.paletteIndex + step + n) % n
                prefs.edit().putInt("palette_idx", renderer.paletteIndex).apply()
            }
            3 -> {
                val n = VisualizerRenderer.OVERLAY_NAMES.size
                renderer.overlayMode = (renderer.overlayMode + step + n) % n
                prefs.edit().putInt("overlay_mode", renderer.overlayMode).apply()
            }
            4 -> {
                val nextQ = (renderer.renderQuality + step + 4) % 4
                applyRenderQuality(nextQ)
                prefs.edit().putInt("render_quality", nextQ).apply()
            }
            5 -> {
                val nextSync = if (dir == 0) 0 else (engine.avSyncMs + dir * 10).coerceIn(-200, 200)
                engine.avSyncMs = nextSync
                prefs.edit().putInt("av_sync_ms", nextSync).apply()
            }
            6 -> if (dir == 0 || dir == 1) {
                closeDrawer()
                openDspMenu()
                return
            }
            7 -> {
                piLedMode = (piLedMode + step + 3) % 3
                sendLedConfigToPi()
            }
            8 -> {
                val n = LedColorMapper.PATTERN_NAMES.size
                ledMapper.patternIndex = (ledMapper.patternIndex + step + n) % n
                prefs.edit().putInt("led_pattern", ledMapper.patternIndex).apply()
            }
            9 -> {
                val delta = if (dir == 0) 15 else dir * 15
                piLedBrightness = (piLedBrightness + delta).coerceIn(0, 255)
                sendLedConfigToPi()
            }
            10 -> {
                val delta = if (dir == 0) 10 else dir * 10
                val nextCount = (piLedCount + delta).coerceIn(10, 300)
                piLedCount = nextCount
                ledMapper.setLedCount(nextCount)
                sendLedConfigToPi()
            }
            11 -> {
                val order = listOf("auto", "on", "off")
                val cur = order.indexOf(piWifiMode).coerceAtLeast(0)
                val next = order[(cur + step + order.size) % order.size]
                piWifiMode = next
                engine.sendControlCommand("WIFI:${next.uppercase()}")
            }
            12 -> if (dir == 0) {
                closeDrawer()
                openWizard()
                return
            }
            13 -> {
                if (dir == 0) {
                    closeDrawer()
                    openSendspinInfo()
                    return
                }
                sendspinEnabled = !sendspinEnabled
                prefs.edit().putBoolean("sendspin_enabled", sendspinEnabled).apply()
                if (sendspinEnabled) {
                    sendspin.start()
                    sendspinAdvertiser.start("VinylViz TV", 8928, "/sendspin")
                } else {
                    sendspinAdvertiser.stop()
                    sendspin.stop()
                    engine.setSendspinStreaming(false)
                    engine.clearSendspinStream(null)
                    sendspinMeta = SendspinMetadata()
                }
            }
            14 -> {
                toggleLyricsEnabled()
            }
            15 -> {
                engine.cycleMode()
            }
            16 -> {
                renderer.autoCycleMode = (renderer.autoCycleMode + step + 4) % 4
                prefs.edit().putInt("auto_cycle_mode", renderer.autoCycleMode).apply()
            }
            17 -> if (dir == 0) {
                closeDrawer()
                triggerBenchmark()
                return
            }
        }
        refreshDrawer()
        showHud()
    }

    private fun openSendspinInfo() {
        sendspinOverlayVisible = true
        updateSendspinInfoText()
        sendspinInfoBox.visibility = View.VISIBLE
        updateBridgeHintVisibility()
    }

    private fun updateSendspinInfoText() {
        val tok = sendspinIdentity.pairingToken
        val wrappedTok = tok.chunked(26).joinToString("\n")
        val st = sendspinStatus
        val pairedCount = sendspinIdentity.pairedServerCount()
        val connLine = when {
            !sendspinEnabled -> "Status: Disabled (enable in Settings Drawer)"
            st.connected -> "Connected: ${st.serverName} (${if (st.paired) "Paired" else "Sentinel/Unpaired"}, sync ${String.format("%.1f", st.clockOffsetMs)} ms)"
            st.listening -> "Listening on port ${st.port} (/sendspin)  |  mDNS: ${if (sendspinMdnsOk) "Advertising _sendspin._tcp" else "Pending"}"
            else -> "Status: Stopped ${if (st.lastError.isNotBlank()) "(${st.lastError})" else ""}"
        }
        sendspinInfoBox.text =
            "Music Assistant Sendspin v1 Satellite\n" +
            "───────────────────────────────────────────\n" +
            "$connLine\n" +
            "Paired Servers Stored: $pairedCount\n" +
            "Client ID: ${sendspinIdentity.clientId}\n\n" +
            "Pairing Token (optional — Music Assistant -> Players -> Pair):\n" +
            "$wrappedTok\n\n" +
            "Auto-discovery works out-of-the-box via mDNS (_sendspin._tcp).\n" +
            "[Press OK or BACK to close]"
    }

    private fun openWizard() {
        wizardVisible = true
        wizardSelected = 0
        wizardBox.visibility = View.VISIBLE
        updateBridgeHintVisibility()
        wizardStatus.text = "Starting Bluetooth scan on Pi Zero W..."
        engine.sendControlCommand("BT_SCAN")
        refreshWizardList()
    }

    private fun closeWizard() {
        wizardVisible = false
        wizardBox.visibility = View.GONE
        updateBridgeHintVisibility()
    }

    private fun refreshWizardList() {
        wizardListBox.removeAllViews()
        val totalRows = btDevices.size + 2
        if (wizardSelected >= totalRows) wizardSelected = 0

        for (i in 0 until totalRows) {
            val tv = TextView(this).apply {
                textSize = 15f
                setPadding(16, 10, 16, 10)
            }
            val label = when {
                i < btDevices.size -> {
                    val d = btDevices[i]
                    val tag = when {
                        d.connected -> " [CONNECTED • ◀ Forget]"
                        d.paired -> " [PAIRED • ◀ Forget]"
                        else -> ""
                    }
                    "${d.name}  (${d.mac})$tag"
                }
                i == btDevices.size -> "↻ Rescan Bluetooth Emitters"
                else -> "Skip / Close Setup Wizard"
            }
            val sel = (i == wizardSelected)
            tv.text = (if (sel) "▶  " else "    ") + label
            tv.setTextColor(if (sel) 0xFF0A101D.toInt() else Color.WHITE)
            tv.setBackgroundColor(if (sel) 0xFF7BE0FF.toInt() else Color.TRANSPARENT)
            tv.typeface = if (sel) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
            wizardListBox.addView(tv)
        }
        wizardListBox.getChildAt(wizardSelected)?.let { scrollRowIntoView(wizardScroll, it) }
    }

    private fun activateWizardSelection() {
        when {
            wizardSelected < btDevices.size -> {
                val dev = btDevices[wizardSelected]
                wizardStatus.text = "Pairing & connecting to ${dev.name} (${dev.mac})..."
                engine.sendControlCommand("BT_PAIR:${dev.mac}")
            }
            wizardSelected == btDevices.size -> {
                wizardStatus.text = "Rescanning Bluetooth emitters..."
                engine.sendControlCommand("BT_SCAN")
            }
            else -> {
                prefs.edit().putBoolean("setup_skipped", true).apply()
                closeWizard()
            }
        }
    }

    private fun triggerBenchmark() {
        benchOverlayVisible = true
        dspVisible = false
        dspBox.visibility = View.GONE
        // Hide all Android View overlays during measurement so MesonHwc2 uses pure DEVICE composition
        hudView.visibility = View.GONE
        bridgeHintBox.visibility = View.GONE
        benchResultBox.visibility = View.GONE
        handler.removeCallbacks(hideHudRunnable)
        renderer.startBenchmark(
            onProgress = { msg ->
                android.util.Log.i("VinylVizBench", msg)
            },
            onDone = { report ->
                handler.post {
                    benchResultBox.text = "GPU FPS Benchmark Complete (${renderer.activeFboWidth}x${renderer.activeFboHeight} FBO -> ${renderer.screenWidth}x${renderer.screenHeight} blit=${renderer.blitMode})\n\n$report\n\nPress OK or BACK to close"
                    benchResultBox.visibility = View.VISIBLE
                }
            }
        )
    }

    override fun onResume() {
        super.onResume()
        glView.onResume()
        if (!engine.isUsbConnected) {
            engine.rescanUsb()
        }
    }

    override fun onPause() {
        glView.onPause()
        super.onPause()
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        lyricsManager.shutdown()
        sendspinAdvertiser.stop()
        sendspin.stop()
        engine.stop()
        projectM.destroy()
        avs.destroy()
        super.onDestroy()
    }

    override fun dump(prefix: String, fd: FileDescriptor?, writer: PrintWriter, args: Array<out String>?) {
        super.dump(prefix, fd, writer, args)
        val a = engine.analyzer
        val m = a.latestSnapshot().metrics
        writer.println("${prefix}VinylVizStats: ${engine.debugSummary} fps=${String.format("%.1f", renderer.currentFps)} cpuMs=${String.format("%.2f", renderer.avgCpuMs)} [${renderer.avgBreakStr}] p=${renderer.presetIndex} wmpSub=${renderer.wmpSubPreset} avsSub=${avs.presetIndex} pmSub=${projectM.presetIndex} pmSkipped=${projectM.skippedFailedCount} avsLoaded=${AvsBridge.nativeLoaded} pmLoaded=${ProjectMBridge.nativeLoaded} ov=${renderer.overlayMode} cycle=${renderer.autoCycleMode} ledPat=${ledMapper.patternIndex} favs=${favoriteSet.size} fbo=${renderer.activeFboWidth}x${renderer.activeFboHeight} scr=${renderer.screenWidth}x${renderer.screenHeight} blit=${renderer.blitMode} shInit=${renderer.shaderInitMs}ms cache=${renderer.shaderCacheHits}/${renderer.shaderCacheTotal} fbFetch=${renderer.fbFetchActive} bufMs=${String.format("%.0f", engine.audioBufferLatencyMs)} tracing=${renderer.isTracing}")
        writer.println("${prefix}VinylVizDsp: dspNative=${AudioAnalyzer.nativeLoaded} profile=$dspProfileName agc=${a.autoGainEnabled}(${String.format("%.2f", a.agcMultiplier)}) gain=${String.format("%.2f", a.gain)} tilt=${String.format("%.2f", a.trebleTilt)} floor=${a.noiseFloorDb.roundToInt()}dB grav=${String.format("%.2f", a.gravityStrength)} smooth=${String.format("%.2f", a.spatialSmooth)} onset=${String.format("%.2f", a.onsetSensitivity)} motion=${String.format("%.2f", a.audioTimeScale)} trig=${a.scopeTriggerEnabled} knee=${a.softKneeEnabled} timbre=${renderer.timbreColorEnabled} melOrb=${renderer.melodyOrbEnabled} idle=${a.ambientIdleEnabled}(${String.format("%.2f", m.idleLevel)}) rumble=${a.rumbleFilterEnabled} bpm=${String.format("%.1f", m.bpm)} key=${AudioAnalyzer.NOTE_NAMES[m.dominantPitch.coerceIn(0, 11)]} hype=${String.format("%.2f", m.hype)} sub=${String.format("%.2f", m.subBass)} kick=${String.format("%.2f", m.kick)} snare=${String.format("%.2f", m.snare)} hat=${String.format("%.2f", m.hihat)} melP=${String.format("%.2f", m.melodyPitch)} melS=${String.format("%.2f", m.melodyStrength)} melO=${String.format("%.2f", m.melodyOnset)} melPan=${String.format("%.2f", m.melodyPan)} vox=${String.format("%.2f", m.vocalLevel)}/${String.format("%.2f", m.vocalOnset)} db=${String.format("%.2f", m.downbeat)} chd=${String.format("%.2f", m.chordChange)} drp=${String.format("%.2f", m.sectionDrop)} elec=${String.format("%.2f", m.electronicScore)}")
        writer.println("${prefix}VinylVizSendspin: enabled=$sendspinEnabled listening=${sendspinStatus.listening} mdns=$sendspinMdnsOk connected=${sendspinStatus.connected} server=${sendspinStatus.serverName} paired=${sendspinStatus.paired} streaming=${sendspinStatus.streaming} offsetMs=${String.format("%.2f", sendspinStatus.clockOffsetMs)} lyrics=$lyricsEnabled udMode=${upDownMode.name} meta=${sendspinMeta.title}|${sendspinMeta.artist}")
        writer.println("${prefix}VinylVizPi: $piSummary")
        if (renderer.isBenchmarking) {
            writer.println("${prefix}VinylVizBench: RUNNING")
        } else {
            writer.println("${prefix}VinylVizBench: ${renderer.lastBenchmarkReport.replace("\n", " | ")}")
        }
    }

    private fun showHud() {
        updateHudText()
        hudView.visibility = View.VISIBLE
        handler.removeCallbacks(hideHudRunnable)
        handler.postDelayed(hideHudRunnable, 4500)
    }

    private fun updateHudText() {
        val normIdx = renderer.presetIndex.mod(VisualizerRenderer.PRESET_NAMES.size)
        val subTag = when (normIdx) {
            VisualizerRenderer.WMP_SUITE_PRESET_INDEX ->
                " [${renderer.wmpSubPreset + 1}/${VisualizerRenderer.WMP_SUITE_PRESETS.size}: ${renderer.currentWmpSubPresetName()}]"
            VisualizerRenderer.AVS_PRESET_INDEX ->
                if (AvsBridge.nativeLoaded && avs.presetCount > 0) " [${avs.presetIndex + 1}/${avs.presetCount}: ${avs.currentPresetDisplayName()}]" else ""
            VisualizerRenderer.PROJECTM_PRESET_INDEX ->
                if (ProjectMBridge.nativeLoaded && projectM.presetCount > 0) " [${projectM.presetIndex + 1}/${projectM.presetCount}: ${projectM.currentPresetDisplayName()}]" else ""
            else -> ""
        }
        val pName = VisualizerRenderer.PRESET_NAMES[normIdx] + subTag + if (normIdx in favoriteSet) " ★" else ""
        val palName = ColorPalette.PALETTES[renderer.paletteIndex.mod(ColorPalette.PALETTES.size)].name
        val gainStr = String.format("%.1fx", engine.analyzer.gain) + if (engine.analyzer.autoGainEnabled) " (AGC)" else ""
        val m = engine.analyzer.latestSnapshot().metrics
        val bpmStr = if (m.bpm > 1f) "  •  ${m.bpm.roundToInt()} BPM" else ""
        val fpsStr = String.format("%.0f", renderer.currentFps)
        val trackLine = if (sendspinStatus.streaming && sendspinMeta.title.isNotBlank()) {
            val artistPart = if (sendspinMeta.artist.isNotBlank()) " — ${sendspinMeta.artist}" else ""
            "\n♪ ${sendspinMeta.title}$artistPart"
        } else {
            ""
        }
        val cycleShort = when (renderer.autoCycleMode) {
            1 -> "Beat"
            2 -> "20s"
            3 -> "Favs"
            else -> "OFF"
        }
        val udHint = when (upDownMode) {
            UpDownMode.GAIN -> "▲/▼ Gain ($gainStr)"
            UpDownMode.SUB_PRESET -> "▲/▼ Sub-Preset"
            UpDownMode.PALETTE -> "▲/▼ Palette ($palName)"
            UpDownMode.AUTO_CYCLE -> "▲/▼ Auto-Cycle ($cycleShort)"
        }
        hudView.text =
            "VinylViz  •  $pName  ($fpsStr fps$bpmStr)\n" +
            "${engine.activeSourceLabel}  |  Palette: $palName  |  ${engine.ledSyncLabel}  |  Gain: $gainStr$trackLine\n" +
            "◀/▶ Preset   $udHint   OK Menu (Hold: Switch)   Hold ▼ Playback"
    }

    private fun toggleLyricsEnabled() {
        lyricsEnabled = !lyricsEnabled
        prefs.edit().putBoolean("ma_lyrics_enabled", lyricsEnabled).apply()
        if (lyricsEnabled) {
            maybeFetchLyricsForCurrentTrack()
        } else {
            updateLyricsOverlay()
        }
    }

    private fun maybeFetchLyricsForCurrentTrack() {
        if (!lyricsEnabled || !sendspinStatus.streaming) return
        val meta = sendspinMeta
        if (meta.title.isBlank()) return
        val key = LyricsManager.makeTrackKey(meta.title, meta.artist)
        if (key == requestedLyricsKey) return
        requestedLyricsKey = key
        lyricsManager.fetchAsync(meta.title, meta.artist, meta.album, meta.durationMs) { res ->
            if (LyricsManager.makeTrackKey(sendspinMeta.title, sendspinMeta.artist) == res.trackKey) {
                activeLyrics = res
                handler.post { updateLyricsOverlay() }
            }
        }
    }

    private fun updateLyricsOverlay() {
        val shouldShow = lyricsEnabled &&
            sendspinStatus.streaming &&
            sendspinMeta.title.isNotBlank() &&
            !activeLyrics.isEmpty &&
            !drawerVisible &&
            !dspVisible &&
            !wizardVisible &&
            !benchOverlayVisible &&
            !sendspinOverlayVisible &&
            !playbackBarVisible
        if (!shouldShow) {
            if (lyricsView.visibility != View.GONE) {
                lyricsView.visibility = View.GONE
                lastRenderedLyricsState = ""
            }
            return
        }
        val res = activeLyrics
        val posMs = sendspinMeta.currentProgressMs(System.nanoTime() / 1000L)
        if (res.synced.isNotEmpty()) {
            val idx = LyricsManager.findActiveIndex(res.synced, posMs)
            val stateKey = "S:$idx:${res.trackKey}"
            if (stateKey != lastRenderedLyricsState) {
                lastRenderedLyricsState = stateKey
                val prevTxt = if (idx > 0) res.synced[idx - 1].text else ""
                val curTxt = if (idx >= 0) res.synced[idx].text else "♪ ..."
                val nextTxt = if (idx + 1 < res.synced.size) res.synced[idx + 1].text else ""
                renderThreeLineLyrics(prevTxt, curTxt, nextTxt)
            }
        } else if (res.plain.isNotEmpty()) {
            val dur = sendspinMeta.durationMs.coerceAtLeast(30_000L)
            val idx = ((posMs.toDouble() / dur.toDouble()) * res.plain.size).toInt().coerceIn(0, res.plain.lastIndex)
            val stateKey = "P:$idx:${res.trackKey}"
            if (stateKey != lastRenderedLyricsState) {
                lastRenderedLyricsState = stateKey
                val prevTxt = if (idx > 0) res.plain[idx - 1] else ""
                val curTxt = res.plain[idx]
                val nextTxt = if (idx + 1 < res.plain.size) res.plain[idx + 1] else ""
                renderThreeLineLyrics(prevTxt, curTxt, nextTxt)
            }
        }
        if (lyricsView.visibility != View.VISIBLE) {
            lyricsView.visibility = View.VISIBLE
        }
    }

    private fun renderThreeLineLyrics(prev: String, cur: String, next: String) {
        val sb = SpannableStringBuilder()
        if (prev.isNotBlank()) {
            val start = sb.length
            sb.append(prev).append("\n")
            sb.setSpan(ForegroundColorSpan(0x99CBD5E1.toInt()), start, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            sb.setSpan(RelativeSizeSpan(0.85f), start, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        val curDisplay = if (cur.isNotBlank()) cur else "♪"
        val curStart = sb.length
        sb.append(curDisplay)
        val curEnd = sb.length
        sb.setSpan(ForegroundColorSpan(Color.WHITE), curStart, curEnd, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        sb.setSpan(StyleSpan(Typeface.BOLD), curStart, curEnd, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        sb.setSpan(RelativeSizeSpan(1.18f), curStart, curEnd, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        if (next.isNotBlank()) {
            val start = sb.length
            sb.append("\n").append(next)
            sb.setSpan(ForegroundColorSpan(0x99CBD5E1.toInt()), start, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            sb.setSpan(RelativeSizeSpan(0.85f), start, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        lyricsView.text = sb
    }

    private fun openPlaybackBar() {
        playbackBarVisible = true
        playbackBarSelected = 0
        refreshPlaybackBar()
        playbackBarBox.visibility = View.VISIBLE
        updateLyricsOverlay()
        updateBridgeHintVisibility()
    }

    private fun closePlaybackBar() {
        playbackBarVisible = false
        playbackBarBox.visibility = View.GONE
        updateLyricsOverlay()
        updateBridgeHintVisibility()
    }

    private fun refreshPlaybackBar() {
        val titleStr = if (sendspinStatus.streaming && sendspinMeta.title.isNotBlank()) {
            "♪ ${sendspinMeta.title}" + if (sendspinMeta.artist.isNotBlank()) " — ${sendspinMeta.artist}" else ""
        } else {
            "Playback Options  •  ${engine.activeSourceLabel}"
        }
        playbackBarHeader.text = "$titleStr   [◀/▶ Select • OK Activate • BACK/▲ Close]"
        val playLabel = if (sendspinStatus.connected && sendspinStatus.streaming && sendspinStatus.playbackState == "playing") {
            "❚❚ Pause"
        } else {
            "▶ Play"
        }
        val items = listOf(
            playLabel,
            "⏮ Prev",
            "⏭ Next",
            "Lyrics: ${if (lyricsEnabled) "ON" else "OFF"}",
            "Input: ${engine.mode}",
        )
        for (i in playbackBarBtns.indices) {
            val b = playbackBarBtns[i]
            val sel = (i == playbackBarSelected)
            b.text = items[i]
            b.setTextColor(if (sel) 0xFF0A101D.toInt() else Color.WHITE)
            b.setBackgroundColor(if (sel) 0xFF7BE0FF.toInt() else 0x33FFFFFF)
            b.typeface = if (sel) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
        }
    }

    private fun activatePlaybackBarSelection() {
        when (playbackBarSelected) {
            0 -> {
                if (sendspinStatus.connected && sendspinStatus.streaming) {
                    val cmd = if (sendspinStatus.playbackState == "playing") "pause" else "play"
                    sendspin.sendControllerCommand(cmd)
                } else {
                    renderer.autoCycleMode = if (renderer.autoCycleMode == 0) 1 else 0
                    prefs.edit().putInt("auto_cycle_mode", renderer.autoCycleMode).apply()
                }
            }
            1 -> if (sendspinStatus.connected) sendspin.sendControllerCommand("previous")
            2 -> if (sendspinStatus.connected) sendspin.sendControllerCommand("next")
            3 -> toggleLyricsEnabled()
            4 -> engine.cycleMode()
        }
        refreshPlaybackBar()
        showHud()
    }

    private fun adjustQuickControl(step: Int) {
        when (upDownMode) {
            UpDownMode.GAIN -> {
                engine.analyzer.gain = ((engine.analyzer.gain + step * 0.2f) * 10f).roundToInt().div(10f).coerceIn(0.4f, 4.0f)
                dspProfileName = "Custom"
                saveDspPrefs()
            }
            UpDownMode.SUB_PRESET -> {
                when (renderer.presetIndex.mod(VisualizerRenderer.PRESET_NAMES.size)) {
                    VisualizerRenderer.WMP_SUITE_PRESET_INDEX -> {
                        val nextWmp = renderer.stepWmpSubPreset(step)
                        prefs.edit().putInt("wmp_sub_preset", nextWmp).apply()
                    }
                    VisualizerRenderer.AVS_PRESET_INDEX -> {
                        avs.stepPreset(step)
                        prefs.edit().putInt("avs_sub_preset", avs.presetIndex).apply()
                    }
                    else -> {
                        projectM.stepPreset(step)
                        renderer.presetIndex = VisualizerRenderer.PROJECTM_PRESET_INDEX
                        prefs.edit()
                            .putInt("preset_idx", renderer.presetIndex)
                            .putInt("pm_sub_preset", projectM.presetIndex)
                            .apply()
                    }
                }
            }
            UpDownMode.PALETTE -> {
                val n = ColorPalette.PALETTES.size
                renderer.paletteIndex = (renderer.paletteIndex + step + n) % n
                prefs.edit().putInt("palette_idx", renderer.paletteIndex).apply()
            }
            UpDownMode.AUTO_CYCLE -> {
                renderer.autoCycleMode = (renderer.autoCycleMode + step + 4) % 4
                prefs.edit().putInt("auto_cycle_mode", renderer.autoCycleMode).apply()
            }
        }
        showHud()
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (playbackBarVisible) {
            when (keyCode) {
                KeyEvent.KEYCODE_DPAD_LEFT -> {
                    playbackBarSelected = (playbackBarSelected - 1 + playbackBarBtns.size) % playbackBarBtns.size
                    refreshPlaybackBar()
                    return true
                }
                KeyEvent.KEYCODE_DPAD_RIGHT -> {
                    playbackBarSelected = (playbackBarSelected + 1) % playbackBarBtns.size
                    refreshPlaybackBar()
                    return true
                }
                KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> {
                    activatePlaybackBarSelection()
                    return true
                }
                KeyEvent.KEYCODE_BACK, KeyEvent.KEYCODE_DPAD_UP -> {
                    closePlaybackBar()
                    return true
                }
            }
            return true
        }
        if (sendspinOverlayVisible) {
            if (keyCode == KeyEvent.KEYCODE_BACK || keyCode == KeyEvent.KEYCODE_DPAD_CENTER || keyCode == KeyEvent.KEYCODE_ENTER) {
                sendspinOverlayVisible = false
                sendspinInfoBox.visibility = View.GONE
                updateBridgeHintVisibility()
                return true
            }
            return true
        }
        if (benchOverlayVisible) {
            if (keyCode == KeyEvent.KEYCODE_BACK || keyCode == KeyEvent.KEYCODE_DPAD_CENTER || keyCode == KeyEvent.KEYCODE_ENTER) {
                benchOverlayVisible = false
                benchResultBox.visibility = View.GONE
                updateBridgeHintVisibility()
                return true
            }
            return true
        }
        if (wizardVisible) {
            val totalRows = btDevices.size + 2
            when (keyCode) {
                KeyEvent.KEYCODE_DPAD_UP -> {
                    wizardSelected = (wizardSelected - 1 + totalRows) % totalRows
                    refreshWizardList()
                    return true
                }
                KeyEvent.KEYCODE_DPAD_DOWN -> {
                    wizardSelected = (wizardSelected + 1) % totalRows
                    refreshWizardList()
                    return true
                }
                KeyEvent.KEYCODE_DPAD_LEFT -> {
                    if (wizardSelected < btDevices.size && btDevices[wizardSelected].paired) {
                        val dev = btDevices[wizardSelected]
                        wizardStatus.text = "Forgetting ${dev.name} (${dev.mac})..."
                        engine.sendControlCommand("BT_FORGET:${dev.mac}")
                        handler.postDelayed({
                            if (wizardVisible) engine.sendControlCommand("BT_SCAN")
                        }, 600)
                    }
                    return true
                }
                KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> {
                    activateWizardSelection()
                    return true
                }
                KeyEvent.KEYCODE_BACK -> {
                    prefs.edit().putBoolean("setup_skipped", true).apply()
                    closeWizard()
                    return true
                }
            }
            return true
        }
        if (dspVisible) {
            when (keyCode) {
                KeyEvent.KEYCODE_DPAD_UP -> {
                    dspSelected = (dspSelected - 1 + dspRows.size) % dspRows.size
                    refreshDspMenu()
                    return true
                }
                KeyEvent.KEYCODE_DPAD_DOWN -> {
                    dspSelected = (dspSelected + 1) % dspRows.size
                    refreshDspMenu()
                    return true
                }
                KeyEvent.KEYCODE_DPAD_LEFT -> {
                    adjustDspItem(-1)
                    return true
                }
                KeyEvent.KEYCODE_DPAD_RIGHT -> {
                    adjustDspItem(1)
                    return true
                }
                KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> {
                    adjustDspItem(0)
                    return true
                }
                KeyEvent.KEYCODE_BACK, KeyEvent.KEYCODE_MENU -> {
                    closeDspMenu(returnToDrawer = true)
                    return true
                }
            }
            return true
        }
        if (drawerVisible) {
            when (keyCode) {
                KeyEvent.KEYCODE_DPAD_UP -> {
                    drawerSelected = (drawerSelected - 1 + drawerRows.size) % drawerRows.size
                    refreshDrawer()
                    return true
                }
                KeyEvent.KEYCODE_DPAD_DOWN -> {
                    drawerSelected = (drawerSelected + 1) % drawerRows.size
                    refreshDrawer()
                    return true
                }
                KeyEvent.KEYCODE_DPAD_LEFT -> {
                    adjustDrawerItem(-1)
                    return true
                }
                KeyEvent.KEYCODE_DPAD_RIGHT -> {
                    adjustDrawerItem(1)
                    return true
                }
                KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> {
                    adjustDrawerItem(0)
                    return true
                }
                KeyEvent.KEYCODE_BACK, KeyEvent.KEYCODE_MENU -> {
                    closeDrawer()
                    return true
                }
            }
            return true
        }

        when (keyCode) {
            KeyEvent.KEYCODE_DPAD_RIGHT -> {
                val n = VisualizerRenderer.PRESET_NAMES.size
                renderer.presetIndex = (renderer.presetIndex + 1) % n
                prefs.edit().putInt("preset_idx", renderer.presetIndex).apply()
                showHud()
                return true
            }
            KeyEvent.KEYCODE_DPAD_LEFT -> {
                val n = VisualizerRenderer.PRESET_NAMES.size
                renderer.presetIndex = (renderer.presetIndex - 1 + n) % n
                prefs.edit().putInt("preset_idx", renderer.presetIndex).apply()
                showHud()
                return true
            }
            KeyEvent.KEYCODE_DPAD_UP -> {
                adjustQuickControl(1)
                return true
            }
            KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> {
                if ((event?.repeatCount ?: 0) == 0) {
                    trackedHoldKey = keyCode
                    holdTriggered = false
                    handler.removeCallbacks(holdRunnable)
                    handler.postDelayed(holdRunnable, 520L)
                }
                return true
            }
            KeyEvent.KEYCODE_MENU -> {
                openDrawer()
                return true
            }
            KeyEvent.KEYCODE_MEDIA_NEXT -> {
                if (sendspinStatus.connected && sendspinStatus.streaming) {
                    sendspin.sendControllerCommand("next")
                    showHud()
                    return true
                }
            }
            KeyEvent.KEYCODE_MEDIA_PREVIOUS -> {
                if (sendspinStatus.connected && sendspinStatus.streaming) {
                    sendspin.sendControllerCommand("previous")
                    showHud()
                    return true
                }
            }
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> {
                if (sendspinStatus.connected && sendspinStatus.streaming) {
                    val cmd = if (sendspinStatus.playbackState == "playing") "pause" else "play"
                    sendspin.sendControllerCommand(cmd)
                    showHud()
                    return true
                }
                renderer.autoCycleMode = if (renderer.autoCycleMode == 0) 1 else 0
                prefs.edit().putInt("auto_cycle_mode", renderer.autoCycleMode).apply()
                showHud()
                return true
            }
            KeyEvent.KEYCODE_BACK -> {
                if (bridgeHintBox.visibility == View.VISIBLE) {
                    bridgeHintDismissed = true
                    bridgeHintBox.visibility = View.GONE
                    return true
                }
                if (hudView.visibility != View.VISIBLE) {
                    showHud()
                    return true
                }
            }
        }
        return super.onKeyDown(keyCode, event)
    }

    override fun onKeyUp(keyCode: Int, event: KeyEvent?): Boolean {
        if (keyCode == KeyEvent.KEYCODE_DPAD_CENTER || keyCode == KeyEvent.KEYCODE_ENTER || keyCode == KeyEvent.KEYCODE_DPAD_DOWN) {
            handler.removeCallbacks(holdRunnable)
            val wasTracked = (trackedHoldKey == keyCode)
            trackedHoldKey = 0
            val alreadyHandled = holdTriggered
            holdTriggered = false
            if (wasTracked && !alreadyHandled && !drawerVisible && !dspVisible && !wizardVisible && !benchOverlayVisible && !sendspinOverlayVisible && !playbackBarVisible) {
                if (keyCode == KeyEvent.KEYCODE_DPAD_DOWN) {
                    adjustQuickControl(-1)
                } else {
                    openDrawer()
                }
                return true
            }
            if (alreadyHandled) return true
        }
        return super.onKeyUp(keyCode, event)
    }
}
