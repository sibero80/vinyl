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
import android.view.Gravity
import android.view.KeyEvent
import android.view.Surface
import android.view.SurfaceHolder
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import org.json.JSONObject
import java.io.FileDescriptor
import java.io.PrintWriter

class MainActivity : Activity() {
    data class BtDeviceItem(val mac: String, val name: String, val paired: Boolean, val connected: Boolean)

    private lateinit var glView: GLSurfaceView
    private lateinit var engine: AudioEngine
    private lateinit var ledMapper: LedColorMapper
    private lateinit var renderer: VisualizerRenderer
    private lateinit var projectM: ProjectMBridge

    private lateinit var hudView: TextView
    private lateinit var bridgeHintBox: TextView

    private lateinit var drawerBox: LinearLayout
    private lateinit var drawerRows: ArrayList<TextView>
    private lateinit var wizardBox: LinearLayout
    private lateinit var wizardTitle: TextView
    private lateinit var wizardStatus: TextView
    private lateinit var wizardListBox: LinearLayout
    private lateinit var benchResultBox: TextView

    private val handler = Handler(Looper.getMainLooper())
    private val prefs by lazy { getSharedPreferences("vinylviz_prefs", MODE_PRIVATE) }

    // App settings & states
    private var drawerVisible = false
    private var drawerSelected = 0
    private var wizardVisible = false
    private var wizardSelected = 0
    private var benchOverlayVisible = false
    private var bridgeHintDismissed = false
    private val btDevices = ArrayList<BtDeviceItem>()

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
    private val uiTickRunnable = object : Runnable {
        override fun run() {
            if (hudView.visibility == View.VISIBLE) updateHudText()
            if (drawerVisible) refreshDrawer()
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
        ledMapper = LedColorMapper(60)
        renderer = VisualizerRenderer(engine, ledMapper, projectM, applicationContext.cacheDir)
        engine.onPcmBlock = { pcm, frames ->
            if (renderer.presetIndex.mod(VisualizerRenderer.PRESET_NAMES.size) == VisualizerRenderer.PRESET_NAMES.size - 1) {
                projectM.feedPcm(pcm, frames)
            }
        }
        renderer.presetIndex = prefs.getInt("preset_idx", 0)
        renderer.paletteIndex = prefs.getInt("palette_idx", 0)
        renderer.autoCycle = prefs.getBoolean("auto_cycle", false)
        renderer.setRenderQuality(prefs.getInt("render_quality", 1))

        engine.onControlResponse = { json ->
            handler.post { handlePiJson(json) }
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
            text = "Demo Synth Active  •  Connect Pi Zero W (inner USB port) or stream via LAN UDP  •  OK: Menu  •  BACK: Hide"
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

        // Left-side D-Pad Settings Drawer (13 rows)
        drawerBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(24, 20, 24, 20)
            background = cardBg(0xE8)
            visibility = View.GONE
        }
        val dTitle = TextView(this).apply {
            setTextColor(0xFF7BE0FF.toInt())
            textSize = 17f
            typeface = Typeface.DEFAULT_BOLD
            text = "VinylViz Settings  (◀/▶ Change  •  OK Select  •  BACK Close)"
            setPadding(8, 0, 8, 10)
        }
        drawerBox.addView(dTitle)
        drawerRows = ArrayList()
        for (i in 0 until 13) {
            val row = TextView(this).apply {
                textSize = 14f
                setPadding(16, 6, 16, 6)
            }
            drawerRows.add(row)
            drawerBox.addView(row)
        }
        root.addView(
            drawerBox,
            FrameLayout.LayoutParams(680, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.CENTER_VERTICAL or Gravity.START)
                .apply { setMargins(36, 16, 20, 16) }
        )

        // Centered First-Time / Bluetooth Emitter Setup Wizard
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
        wizardBox.addView(wizardTitle)
        wizardBox.addView(wizardStatus)
        wizardBox.addView(wizardListBox)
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

        setContentView(root)
    }

    private fun updateBridgeHintVisibility() {
        val show = !bridgeHintDismissed &&
            !engine.isUsbConnected &&
            !engine.isExternalPlaying &&
            !drawerVisible &&
            !wizardVisible &&
            !benchOverlayVisible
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
        val labels = listOf(
            "Visualizer [${renderer.presetIndex + 1}/${VisualizerRenderer.PRESET_NAMES.size}]:  $pName",
            "MilkDrop .milk Sub-Preset:  $pmLabel",
            "Color Palette [${renderer.paletteIndex + 1}/${ColorPalette.PALETTES.size}]:  $palName",
            "Render Quality:  $qStr",
            "A/V Sync Offset:  $syncStr",
            "LED Strip Mode:  $ledModeName$ledSuffix",
            "LED Brightness:  $piLedBrightness / 255$ledSuffix",
            "LED Count:  $piLedCount LEDs$ledSuffix",
            "Raspberry Pi Wi-Fi:  $wifiDetail",
            "Bluetooth Emitter Wizard:  $btInfo",
            "Audio Input Mode:  ${engine.mode}  (${engine.activeSourceLabel})",
            "Auto-Cycle Presets (20s):  ${if (renderer.autoCycle) "ON" else "OFF"}",
            "GPU FPS Benchmark (${VisualizerRenderer.PRESET_NAMES.size} Presets):  Live $fpsStr fps  •  [OK to Run]",
        )
        for (i in drawerRows.indices) {
            val tv = drawerRows[i]
            val sel = (i == drawerSelected)
            tv.text = (if (sel) "▶  " else "    ") + labels[i]
            tv.setTextColor(if (sel) 0xFF0A101D.toInt() else Color.WHITE)
            tv.setBackgroundColor(if (sel) 0xFF7BE0FF.toInt() else Color.TRANSPARENT)
            tv.typeface = if (sel) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
        }
    }

    private fun adjustDrawerItem(dir: Int) {
        val step = if (dir == 0) 1 else dir
        when (drawerSelected) {
            0 -> {
                val n = VisualizerRenderer.PRESET_NAMES.size
                renderer.presetIndex = (renderer.presetIndex + step + n) % n
                prefs.edit().putInt("preset_idx", renderer.presetIndex).apply()
            }
            1 -> {
                projectM.stepPreset(step)
                renderer.presetIndex = VisualizerRenderer.PRESET_NAMES.size - 1
                prefs.edit().putInt("preset_idx", renderer.presetIndex).apply()
            }
            2 -> {
                val n = ColorPalette.PALETTES.size
                renderer.paletteIndex = (renderer.paletteIndex + step + n) % n
                prefs.edit().putInt("palette_idx", renderer.paletteIndex).apply()
            }
            3 -> {
                val nextQ = (renderer.renderQuality + step + 4) % 4
                applyRenderQuality(nextQ)
                prefs.edit().putInt("render_quality", nextQ).apply()
            }
            4 -> {
                val nextSync = if (dir == 0) 0 else (engine.avSyncMs + dir * 10).coerceIn(-200, 200)
                engine.avSyncMs = nextSync
                prefs.edit().putInt("av_sync_ms", nextSync).apply()
            }
            5 -> {
                piLedMode = (piLedMode + step + 3) % 3
                sendLedConfigToPi()
            }
            6 -> {
                val delta = if (dir == 0) 15 else dir * 15
                piLedBrightness = (piLedBrightness + delta).coerceIn(0, 255)
                sendLedConfigToPi()
            }
            7 -> {
                val delta = if (dir == 0) 10 else dir * 10
                val nextCount = (piLedCount + delta).coerceIn(10, 300)
                piLedCount = nextCount
                ledMapper.setLedCount(nextCount)
                sendLedConfigToPi()
            }
            8 -> {
                val order = listOf("auto", "on", "off")
                val cur = order.indexOf(piWifiMode).coerceAtLeast(0)
                val next = order[(cur + step + order.size) % order.size]
                piWifiMode = next
                engine.sendControlCommand("WIFI:${next.uppercase()}")
            }
            9 -> if (dir == 0) {
                closeDrawer()
                openWizard()
            }
            10 -> {
                engine.cycleMode()
            }
            11 -> {
                renderer.autoCycle = !renderer.autoCycle
                prefs.edit().putBoolean("auto_cycle", renderer.autoCycle).apply()
            }
            12 -> if (dir == 0) {
                closeDrawer()
                triggerBenchmark()
            }
        }
        refreshDrawer()
        showHud()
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
        engine.stop()
        projectM.destroy()
        super.onDestroy()
    }

    override fun dump(prefix: String, fd: FileDescriptor?, writer: PrintWriter, args: Array<out String>?) {
        super.dump(prefix, fd, writer, args)
        writer.println("${prefix}VinylVizStats: ${engine.debugSummary} fps=${String.format("%.1f", renderer.currentFps)} cpuMs=${String.format("%.2f", renderer.avgCpuMs)} [${renderer.avgBreakStr}] p=${renderer.presetIndex} fbo=${renderer.activeFboWidth}x${renderer.activeFboHeight} scr=${renderer.screenWidth}x${renderer.screenHeight} blit=${renderer.blitMode} shInit=${renderer.shaderInitMs}ms cache=${renderer.shaderCacheHits}/${renderer.shaderCacheTotal} fbFetch=${renderer.fbFetchActive}")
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
        val pName = VisualizerRenderer.PRESET_NAMES[renderer.presetIndex.mod(VisualizerRenderer.PRESET_NAMES.size)]
        val palName = ColorPalette.PALETTES[renderer.paletteIndex.mod(ColorPalette.PALETTES.size)].name
        val gainStr = String.format("%.1fx", engine.analyzer.gain)
        val fpsStr = String.format("%.0f", renderer.currentFps)
        hudView.text =
            "VinylViz  •  $pName  ($fpsStr fps)\n" +
            "${engine.activeSourceLabel}  |  Palette: $palName  |  ${engine.ledSyncLabel}  |  Gain: $gainStr\n" +
            "◀/▶ Preset   ▲/▼ Gain   OK Settings Menu   ▶❚❚ Auto-Cycle"
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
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
                engine.analyzer.gain = (engine.analyzer.gain + 0.2f).coerceAtMost(4.0f)
                showHud()
                return true
            }
            KeyEvent.KEYCODE_DPAD_DOWN -> {
                engine.analyzer.gain = (engine.analyzer.gain - 0.2f).coerceAtLeast(0.4f)
                showHud()
                return true
            }
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_MENU -> {
                openDrawer()
                return true
            }
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> {
                renderer.autoCycle = !renderer.autoCycle
                prefs.edit().putBoolean("auto_cycle", renderer.autoCycle).apply()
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
}
