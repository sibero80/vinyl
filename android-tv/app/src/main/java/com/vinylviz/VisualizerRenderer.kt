package com.vinylviz

import android.graphics.Color
import android.opengl.GLES30
import android.opengl.GLES31
import android.opengl.GLSurfaceView
import android.util.Log
import java.io.BufferedWriter
import java.io.File
import java.io.FileWriter
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.security.MessageDigest
import java.util.Locale
import java.util.Random
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.sin

/**
 * High-performance OpenGL ES 3.2 Renderer for Chromecast Mali-G31:
 *  - FP16 (mediump) shader ALU + pre-cached uniform locations
 *  - GL_RGB565 (with GL_RGBA8 fallback) + glInvalidateFramebuffer tile bandwidth savings
 *  - Selectable feedback FBO resolution (540p / 720p / 1080p) + crisp native 1080p geometry overlays
 *  - GLES 3.2 Compute Shader 4,096-particle galaxy (Preset #15)
 */
class VisualizerRenderer(
    private val engine: AudioEngine,
    private val ledMapper: LedColorMapper,
    private val projectM: ProjectMBridge? = null,
    private val avs: AvsBridge? = null,
    private val cacheDir: File? = null,
) : GLSurfaceView.Renderer {

    companion object {
        const val NUM_PARTICLES = 4096
        private const val LINE_VERTS = 128
        private const val CRT_VERTS = 256
        private const val OVERLAY_VBO_BYTES = 16384
        private const val HIST_ROWS = 128
        private const val MESH_COLS = 32
        private const val MESH_ROWS = 18
        private const val MESH_INDEX_COUNT = MESH_COLS * MESH_ROWS * 6
        private const val PM_FBO_W = 1024
        private const val PM_FBO_H = 576
        private const val AVS_W = 640
        private const val AVS_H = 360
        private const val PROBE_W = 16
        private const val PROBE_H = 9
        private const val TL_LEN = 180
        const val WMP_SUITE_PRESET_INDEX = 34
        const val AVS_PRESET_INDEX = 35
        const val PROJECTM_PRESET_INDEX = 36
        val OVERLAY_NAMES = listOf(
            "Off", "Triggered Scope", "Bottom Spectrum", "Corner VU+Scope", "Melody + Stem HUD", "Sync Timeline Debug"
        )
        data class WmpSuitePreset(
            val name: String,
            val shift: Int,
            val draw: Int,
            val decay: Float,
            val shiftStrength: Float,
            val kaleidoSlices: Float,
            val ink: Float,
            val seed: Float,
            val paletteHex: IntArray,
        )
        val WMP_SUITE_PRESETS = listOf(
            WmpSuitePreset("Plenoptic: Smokey Circles", 5, 1, 0.978f, 0.70f, 6f, 0.95f, 0.22f, intArrayOf(0x061018, 0x0d4a3a, 0x2f8f4a, 0xd4c44a, 0xe07a28)),
            WmpSuitePreset("Plenoptic: Fountain", 15, 8, 0.952f, 1.00f, 6f, 1.20f, 0.40f, intArrayOf(0x12080a, 0x7a2018, 0xe07030, 0xffd080, 0xfff4dc)),
            WmpSuitePreset("Plenoptic: Vox", 14, 10, 0.966f, 0.85f, 6f, 1.05f, 0.61f, intArrayOf(0x0a0614, 0x3a1860, 0x8a40c8, 0xe0a0ff, 0xf8e8ff)),
            WmpSuitePreset("Plenoptic: Spyro", 0, 2, 0.970f, 1.10f, 6f, 1.00f, 0.17f, intArrayOf(0x08140c, 0x1a6030, 0x7ad040, 0xe8ff8a)),
            WmpSuitePreset("Musical Colors: Motion", 0, 19, 0.955f, 0.90f, 6f, 1.20f, 0.05f, intArrayOf(0xc02818, 0xe8c018, 0x38b838, 0x3858e0, 0xe04030)),
            WmpSuitePreset("Musical Colors: Aurora", 15, 20, 0.975f, 0.60f, 6f, 1.05f, 0.29f, intArrayOf(0x1c0402, 0xa03018, 0xf0a088, 0xe8e8e4)),
            WmpSuitePreset("Musical Colors: Night Lights", 12, 7, 0.982f, 0.55f, 6f, 1.15f, 0.73f, intArrayOf(0x02040c, 0x0a1838, 0xf0c060, 0xff7040, 0xffffff)),
            WmpSuitePreset("Musical Colors: Ice Crystals", 1, 14, 0.970f, 0.85f, 5f, 1.00f, 0.11f, intArrayOf(0x071018, 0x1a4a68, 0x7ec8e8, 0xe4f6ff)),
            WmpSuitePreset("Musical Colors: Soft Fire", 7, 4, 0.958f, 0.95f, 6f, 1.10f, 0.36f, intArrayOf(0x100404, 0x6a1408, 0xe05018, 0xffb040, 0xfff0c8)),
            WmpSuitePreset("Musical Colors: Neon Highway", 9, 15, 0.950f, 1.05f, 6f, 1.15f, 0.58f, intArrayOf(0x05010c, 0x2a0860, 0xff2ea6, 0x2ef0ff, 0xf5e9ff)),
            WmpSuitePreset("Battery: Brightsphere", 0, 17, 0.965f, 1.10f, 6f, 1.20f, 0.12f, intArrayOf(0x101c2a, 0x88b0d8, 0xc8e0f0, 0xffffff, 0xa8c8e8)),
            WmpSuitePreset("Battery: Freaky Circles", 6, 1, 0.962f, 1.15f, 5f, 1.10f, 0.66f, intArrayOf(0x04060c, 0x1a1040, 0x7b2dff, 0xc8ff4a, 0xf0f6ff)),
            WmpSuitePreset("Battery: Kaleidovision", 1, 4, 0.970f, 1.20f, 8f, 1.05f, 0.33f, intArrayOf(0x08010a, 0x6b1578, 0xff3366, 0xffcc33, 0x33e0ff, 0xffffff)),
            WmpSuitePreset("Battery: Event Horizon", 3, 2, 0.978f, 1.25f, 6f, 0.95f, 0.91f, intArrayOf(0x000000, 0x1a0505, 0x7a1408, 0xff4d1a, 0xffd7a0)),
            WmpSuitePreset("Alchemy: Squiggle Rings", 0, 16, 0.930f, 0.60f, 6f, 1.35f, 0.21f, intArrayOf(0x30101c, 0x40c0d8, 0x50c878, 0x9868d8, 0xe880c0, 0xe8f4ec)),
            WmpSuitePreset("Ambience: Swirl", 3, 18, 0.880f, 1.20f, 6f, 1.20f, 0.20f, intArrayOf(0x2a0806, 0xa02414, 0xe05030, 0xff9868)),
            WmpSuitePreset("Ambience: Water", 13, 9, 0.976f, 0.75f, 6f, 1.00f, 0.14f, intArrayOf(0x021018, 0x0a3a58, 0x2f8fbf, 0xb8ecff, 0xffffff)),
            WmpSuitePreset("Ambience: Warp", 3, 10, 0.960f, 1.30f, 6f, 1.10f, 0.77f, intArrayOf(0x12081a, 0x6a2d8a, 0xff6b4a, 0xffd36a)),
        )
        val PRESET_NAMES = listOf(
            "MilkDrop: Plasma Warp",
            "WMP: Alchemy Nebula",
            "WMP: Bars & Waves",
            "WMP: Fire Storm",
            "WMP: Ocean Mist",
            "WMP: Phosphor Scope",
            "WMP: Battery Kaleidoscope",
            "WMP: Ambience Liquid",
            "Winamp: Geiss Classic",
            "Winamp: AVS 3D Knot",
            "Winamp: MilkDrop Mandala",
            "Winamp: AVS Matrix Spectrum",
            "MilkDrop: Hyperspace Tunnel",
            "Vinyl Groove Radial",
            "GLES 3.2: Compute Galaxy",
            "Locomotion: White Dot Tunnel",
            "Locomotion: Amber Radial Blocks",
            "Pulse: Studio Analyzer",
            "GLava: Radial Spectrum",
            "GLMViz: Waterfall Spectrogram",
            "CRT: Vector Oscilloscope",
            "Onset: Rhythm World",
            "WhiteCap: 3D Ridge Terrain",
            "G-Force: FlowField Ribbon",
            "Cymatics: Chladni Plate",
            "Vinyl: 33⅓ RPM Platter",
            "Stem: Melody Constellation",
            "Stem: 4-Instrument Stage",
            "WMP: Spikes & Amoeba",
            "WMP: Particle Sheet",
            "WMP: Energy Bliss",
            "Winamp: Geiss Vector Plasma",
            "Classic: GOOM Flow",
            "Winamp 2.x: Classic Analyzer",
            "WMP: Classic Suite",
            "Winamp Native (AVS)",
            "MilkDrop Native (projectM)",
        )
    }

    private data class PresetLocs(
        val prog: Int,
        val aPos: Int,
        val uAudio: Int,
        val uPrev: Int,
        val uPalTex: Int,
        val uSpecHist: Int,
        val uRes: Int,
        val uTime: Int,
        val uBass: Int,
        val uMid: Int,
        val uHigh: Int,
        val uBeat: Int,
        val uPalMix: Int,
        val uHistRow: Int,
        val uVuData: Int,
        val uOnsets: Int,
        val uMood: Int,
        val uMelody: Int,
        val uMelodyOrb: Int,
        val uRhythm: Int,
        val uStruct: Int,
        val uWarpMode: Int,
        val uWarpZoom: Int,
        val uWarpParam: Int,
        val uWmpCfg: Int,
        val uWmpCfg2: Int,
    )

    @Volatile var presetIndex = 0
    @Volatile var wmpSubPreset = 0
        private set

    fun setWmpSubPreset(idx: Int) {
        wmpSubPreset = idx.mod(WMP_SUITE_PRESETS.size)
    }

    fun stepWmpSubPreset(dir: Int): Int {
        wmpSubPreset = (wmpSubPreset + dir + WMP_SUITE_PRESETS.size) % WMP_SUITE_PRESETS.size
        return wmpSubPreset
    }

    fun currentWmpSubPresetName(): String =
        WMP_SUITE_PRESETS[wmpSubPreset.mod(WMP_SUITE_PRESETS.size)].name
    @Volatile var paletteIndex = 0
    @Volatile var autoCycleMode = 0 // 0=OFF, 1=Beat-Synced (All), 2=Fixed 20s (All), 3=Beat-Synced (Favorites)
    @Volatile var favoritePresets: Set<Int> = emptySet()
    var autoCycle: Boolean
        get() = autoCycleMode != 0
        set(value) {
            autoCycleMode = if (value) 1 else 0
        }
    @Volatile var overlayMode = 0 // 0=Off, 1=Triggered Scope, 2=Bottom Spectrum, 3=Corner VU+Scope
    @Volatile var timbreColorEnabled = true
    @Volatile var melodyOrbEnabled = false
    private var subCycleCount = 0
    @Volatile private var lastCyclePreset = -1
    @Volatile var renderQuality = 1 // 0=540p, 1=720p HWC, 2=900p Crisp, 3=1080p Native
        private set
    @Volatile var activeFboWidth = 1280
        private set
    @Volatile var activeFboHeight = 720
        private set
    @Volatile var screenWidth = 1920
        private set
    @Volatile var screenHeight = 1080
        private set
    @Volatile var blitMode = "glBlit"
        private set
    @Volatile var shaderInitMs = 0
        private set
    @Volatile var shaderCacheHits = 0
        private set
    @Volatile var shaderCacheTotal = 0
        private set
    @Volatile var fbFetchActive = false
        private set

    @Volatile var currentFps = 0f
        private set
    @Volatile var avgCpuMs = 0f
        private set
    @Volatile var avgBreakStr = ""
        private set
    @Volatile var isBenchmarking = false
        private set
    @Volatile var isTracing = false
        private set
    @Volatile var lastBenchmarkReport = "Not run yet"
        private set
    @Volatile var supportsCompute = false
        private set

    private var desiredQuality = 1
    private var appliedQuality = -1
    private var screenW = 1920
    private var screenH = 1080
    private var useGlBlit = true
    private var blitChecked = false
    private var shaderCacheDir: File? = null
    private var glRendererStr = ""
    private var glVersionStr = ""
    private var canCacheProgramBinary = false
    private var startNs = System.nanoTime()
    private var prevFrameNs = System.nanoTime()
    private var audioTimeSec = 0.0
    private var pmTimeSec = 0.0
    private var lastLedSendMs = 0L
    private var lastCycleMs = System.currentTimeMillis()

    // Rolling FPS & CPU frame time counter
    private var fpsLastMarkNs = System.nanoTime()
    private var fpsFrames = 0
    private var cpuSumNs = 0L
    private var tTexSumNs = 0L
    private var tPass1SumNs = 0L
    private var tPass2SumNs = 0L
    private var tOvSumNs = 0L

    // Benchmark state
    private var benchIdx = 0
    private var benchPhaseStartNs = 0L
    private var benchMeasureFrames = 0
    private var benchMeasureSumNs = 0L
    private var benchMinFrameNs = Long.MAX_VALUE
    private var benchMaxFrameNs = 0L
    private var benchPrevFrameNs = 0L
    private var benchLines = ArrayList<String>()
    private var benchSavedPreset = 0
    private var benchSavedAutoCycle = false
    private var benchSavedMode = AudioEngine.InputMode.AUTO
    private var benchOnProgress: ((String) -> Unit)? = null
    private var benchOnDone: ((String) -> Unit)? = null

    private var lastDrawnPreset = -1
    private var transAlpha = 0f

    private var quadVbo = 0
    private var meshVbo = 0
    private var meshIbo = 0
    private var overlayVbo = 0
    private var overlayVboOffset = 0
    private lateinit var lineBuf: FloatBuffer
    private val lineArr = FloatArray(LINE_VERTS * 2)
    private lateinit var overlayBuf: FloatBuffer
    private val overlayArr = FloatArray(256 * 2)
    private lateinit var crtLineBuf: FloatBuffer
    private val crtLineArr = FloatArray(CRT_VERTS * 3)
    private val gGuidesScratch = FloatArray(16)
    private val vuLinesScratch = FloatArray(16)
    private val baseLinesScratch = FloatArray(20)
    private val stemLinesScratch = FloatArray(16)
    private val bgLinesScratch = FloatArray(8)
    private var audioTex = 0
    private val audioByteBuf = ByteBuffer.allocateDirect(AudioAnalyzer.TEX_WIDTH * AudioAnalyzer.TEX_HEIGHT)
    private var palTex = 0
    private val palByteBuf = ByteBuffer.allocateDirect(256 * 3)
    private var specHistTex = 0
    private val specRowBuf = ByteBuffer.allocateDirect(64)
    private var histRow = 0
    private var lastLutPreset = -1
    private var lastLutPalIdx = -1
    private var lastLutWmpSub = -1
    private val melHistPitch = FloatArray(64) { 0.5f }
    private val melHistStr = FloatArray(64)
    private var melHistIdx = 0

    private val fboIds = IntArray(3)
    private val fboTex = IntArray(3)
    private var fboAllocated = false
    private var pmFbo = 0
    private var pmTex = 0
    private var avsFbo = 0
    private var avsTex = 0
    private var probeFbo = 0
    private var probeTex = 0
    private val probePbo = IntArray(2)
    private var probePboIdx = 0
    private var probePboPrimed = false
    private val prevProbeRgb = FloatArray(PROBE_W * PROBE_H * 3)
    private var probeInitialized = false
    private var visLumaMean = 0f
    private var visLumaPeak = 0f
    private var visMotion = 0f
    private var visFlash = 0f
    private var visCentroidX = 0f
    private var visCentroidY = 0.5f
    private var prevVisLumaMean = 0f

    @Volatile private var tracePendingFile: File? = null
    @Volatile private var tracePendingSec = 0
    @Volatile private var traceProfileName = ""
    private var traceWriter: BufferedWriter? = null
    private var traceStartNs = 0L
    private var traceEndNs = 0L
    private var traceFrames = 0
    private var traceFilePath = ""
    private var hasPendingTraceRow = false
    private var pendWallMs = 0.0
    private var pendDtMs = 0f
    private var pendPreset = 0
    private var pendSrc = ""
    private var pendDemoSec = -1f
    private var pendExtSec = -1f
    private var pendBufMs = 0f
    private var pendRawRms = 0f
    private val pendMetrics = AudioAnalyzer.FrameMetrics()

    private val tlKick = FloatArray(TL_LEN)
    private val tlSnare = FloatArray(TL_LEN)
    private val tlMelP = FloatArray(TL_LEN)
    private val tlVisMot = FloatArray(TL_LEN)
    private var tlIdx = 0

    private var ping = 0
    private val invalidateAttachment = intArrayOf(GLES30.GL_COLOR_ATTACHMENT0)
    private val invalidateDefaultColor = intArrayOf(GLES30.GL_COLOR)

    private val presetLocs = arrayOfNulls<PresetLocs>(PRESET_SHADERS.size)
    private val presetUsesFbFetch = BooleanArray(PRESET_SHADERS.size)
    private var blitProg = 0
    private var blitAPos = 0
    private var blitUTex = 0

    private var composeProg = 0
    private var compBlitAPos = 0
    private var compBlitUTex = 0
    private var compBlitUOldTex = 0
    private var compBlitUMix = 0
    private var compBlitUDim = 0
    private var compBlitUTint = 0
    private var compBlitUZoom = -1
    private var compBlitULift = -1

    private var lineProg = 0
    private var lineAPos = 0
    private var lineUCol = 0

    private var crtLineProg = 0
    private var crtLineAPos = 0
    private var crtLineABright = 0
    private var crtLineUCol = 0

    // Compute particle system (GLES 3.1/3.2)
    private var computeProg = 0
    private var compUAudio = 0
    private var compUTime = 0
    private var compUDt = 0
    private var compUBass = 0
    private var compUHigh = 0
    private var compUBeat = 0
    private var compUOnsets = 0
    private var compUMelody = 0
    private var compUStruct = -1

    private var particleDrawProg = 0
    private var partAPosVel = 0
    private var partAMeta = 0
    private var partUResY = 0
    private var partUAspect = 0
    private var partUBeat = 0
    private var partUOnsets = 0
    private var partUMelody = 0
    private var partUStruct = -1
    private var partUPalA = 0
    private var partUPalB = 0
    private var partUPalC = 0
    private var partUPalMix = 0
    private var particleSsbo = 0

    fun setRenderQuality(q: Int) {
        val clamped = q.coerceIn(0, 3)
        renderQuality = clamped
        desiredQuality = clamped
    }

    fun startReactivityTrace(outFile: File, durationSec: Int, profileName: String) {
        traceProfileName = profileName.ifBlank { "Custom" }
        tracePendingSec = durationSec.coerceIn(2, 30)
        tracePendingFile = outFile
    }

    fun startBenchmark(onProgress: (String) -> Unit, onDone: (String) -> Unit) {
        if (isBenchmarking) return
        benchOnProgress = onProgress
        benchOnDone = onDone
        benchSavedPreset = presetIndex
        benchSavedAutoCycle = autoCycle
        benchSavedMode = engine.mode
        autoCycle = false
        if (engine.mode != AudioEngine.InputMode.DEMO && !engine.isExternalPlaying) {
            engine.mode = AudioEngine.InputMode.DEMO
        }
        benchLines = ArrayList(PRESET_NAMES.size)
        benchIdx = 0
        benchMeasureFrames = 0
        benchMeasureSumNs = 0L
        benchMinFrameNs = Long.MAX_VALUE
        benchMaxFrameNs = 0L
        benchPhaseStartNs = System.nanoTime()
        benchPrevFrameNs = benchPhaseStartNs
        presetIndex = 0
        isBenchmarking = true
        onProgress("Benchmarking [1/${PRESET_NAMES.size}] ${PRESET_NAMES[0]}...")
    }

    override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
        val initStartNs = System.nanoTime()
        // Destroy any stale projectM handle BEFORE allocating fresh GL IDs in the new EGL context
        // so projectm_destroy() never deletes newly created VBOs/textures/FBOs/shaders.
        projectM?.onGlContextCreated(PM_FBO_W, PM_FBO_H)
        GLES30.glBindVertexArray(0)
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, 0)
        GLES30.glPixelStorei(GLES30.GL_UNPACK_ALIGNMENT, 1)

        // Reset stale GL object flags so EGL context recreation never calls glDelete* on dead IDs
        fboAllocated = false
        appliedQuality = -1
        pmFbo = 0; pmTex = 0
        avsFbo = 0; avsTex = 0
        probeFbo = 0; probeTex = 0
        probePboPrimed = false
        probeInitialized = false
        blitChecked = false
        lastDrawnPreset = -1
        lastLutPreset = -1
        overlayVboOffset = 0
        for (i in presetLocs.indices) presetLocs[i] = null

        val verts = floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f)
        val quadBuf = ByteBuffer.allocateDirect(verts.size * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
        quadBuf.put(verts).position(0)
        val vboArr = IntArray(4)
        GLES30.glGenBuffers(4, vboArr, 0)
        quadVbo = vboArr[0]
        meshVbo = vboArr[1]
        meshIbo = vboArr[2]
        overlayVbo = vboArr[3]
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, overlayVbo)
        GLES30.glBufferData(GLES30.GL_ARRAY_BUFFER, OVERLAY_VBO_BYTES, null, GLES30.GL_STREAM_DRAW)
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, quadVbo)
        GLES30.glBufferData(GLES30.GL_ARRAY_BUFFER, verts.size * 4, quadBuf, GLES30.GL_STATIC_DRAW)

        // Upload static 32x18 vertex warp mesh (33x19 verts, 3456 triangle indices)
        val vxCount = MESH_COLS + 1
        val vyCount = MESH_ROWS + 1
        val meshVerts = FloatArray(vxCount * vyCount * 2)
        var mv = 0
        for (y in 0 until vyCount) {
            val ny = -1f + 2f * y / MESH_ROWS
            for (x in 0 until vxCount) {
                val nx = -1f + 2f * x / MESH_COLS
                meshVerts[mv++] = nx
                meshVerts[mv++] = ny
            }
        }
        val meshBuf = ByteBuffer.allocateDirect(meshVerts.size * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
        meshBuf.put(meshVerts).position(0)
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, meshVbo)
        GLES30.glBufferData(GLES30.GL_ARRAY_BUFFER, meshVerts.size * 4, meshBuf, GLES30.GL_STATIC_DRAW)
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, 0)

        val meshIdx = ShortArray(MESH_INDEX_COUNT)
        var mi = 0
        for (y in 0 until MESH_ROWS) {
            val row0 = y * vxCount
            val row1 = (y + 1) * vxCount
            for (x in 0 until MESH_COLS) {
                val i00 = (row0 + x).toShort()
                val i10 = (row0 + x + 1).toShort()
                val i01 = (row1 + x).toShort()
                val i11 = (row1 + x + 1).toShort()
                meshIdx[mi++] = i00
                meshIdx[mi++] = i10
                meshIdx[mi++] = i01
                meshIdx[mi++] = i10
                meshIdx[mi++] = i11
                meshIdx[mi++] = i01
            }
        }
        val idxBuf = ByteBuffer.allocateDirect(meshIdx.size * 2).order(ByteOrder.nativeOrder()).asShortBuffer()
        idxBuf.put(meshIdx).position(0)
        GLES30.glBindBuffer(GLES30.GL_ELEMENT_ARRAY_BUFFER, meshIbo)
        GLES30.glBufferData(GLES30.GL_ELEMENT_ARRAY_BUFFER, meshIdx.size * 2, idxBuf, GLES30.GL_STATIC_DRAW)
        GLES30.glBindBuffer(GLES30.GL_ELEMENT_ARRAY_BUFFER, 0)

        lineBuf = ByteBuffer.allocateDirect(LINE_VERTS * 2 * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
        overlayBuf = ByteBuffer.allocateDirect(256 * 2 * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
        crtLineBuf = ByteBuffer.allocateDirect(CRT_VERTS * 3 * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()

        val glVer = GLES30.glGetString(GLES30.GL_VERSION) ?: ""
        val glRend = GLES30.glGetString(GLES30.GL_RENDERER) ?: ""
        glVersionStr = glVer
        glRendererStr = glRend
        supportsCompute = glVer.contains("3.1") || glVer.contains("3.2")

        val fmts = IntArray(1)
        GLES30.glGetIntegerv(GLES30.GL_NUM_PROGRAM_BINARY_FORMATS, fmts, 0)
        canCacheProgramBinary = (cacheDir != null && fmts[0] > 0)
        shaderCacheDir = if (canCacheProgramBinary) File(cacheDir, "mali_shader_cache_v4").apply { mkdirs() } else null
        shaderCacheHits = 0
        shaderCacheTotal = 0

        val texArr = IntArray(3)
        GLES30.glGenTextures(3, texArr, 0)
        audioTex = texArr[0]
        palTex = texArr[1]
        specHistTex = texArr[2]
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, audioTex)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glPixelStorei(GLES30.GL_UNPACK_ALIGNMENT, 1)
        GLES30.glTexImage2D(
            GLES30.GL_TEXTURE_2D, 0, GLES30.GL_R8,
            AudioAnalyzer.TEX_WIDTH, AudioAnalyzer.TEX_HEIGHT, 0,
            GLES30.GL_RED, GLES30.GL_UNSIGNED_BYTE, null
        )

        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, palTex)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexImage2D(
            GLES30.GL_TEXTURE_2D, 0, GLES30.GL_RGB8,
            256, 1, 0, GLES30.GL_RGB, GLES30.GL_UNSIGNED_BYTE, null
        )
        lastLutPreset = -1

        val zeroHist = ByteBuffer.allocateDirect(64 * HIST_ROWS)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, specHistTex)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_REPEAT)
        GLES30.glTexImage2D(
            GLES30.GL_TEXTURE_2D, 0, GLES30.GL_R8,
            64, HIST_ROWS, 0, GLES30.GL_RED, GLES30.GL_UNSIGNED_BYTE, zeroHist
        )
        histRow = 0

        setupFbosForQuality(desiredQuality)
        setupPmFbo()
        setupAvsFbo()
        setupProbeFbo()

        blitProg = linkProgram(VS_QUAD, FS_BLIT)
        blitAPos = GLES30.glGetAttribLocation(blitProg, "aPos")
        blitUTex = GLES30.glGetUniformLocation(blitProg, "uTex")

        composeProg = linkProgram(VS_QUAD, FS_COMPOSE)
        compBlitAPos = GLES30.glGetAttribLocation(composeProg, "aPos")
        compBlitUTex = GLES30.glGetUniformLocation(composeProg, "uTex")
        compBlitUOldTex = GLES30.glGetUniformLocation(composeProg, "uOldTex")
        compBlitUMix = GLES30.glGetUniformLocation(composeProg, "uMix")
        compBlitUDim = GLES30.glGetUniformLocation(composeProg, "uDim")
        compBlitUTint = GLES30.glGetUniformLocation(composeProg, "uTint")
        compBlitUZoom = GLES30.glGetUniformLocation(composeProg, "uZoom")
        compBlitULift = GLES30.glGetUniformLocation(composeProg, "uLift")

        lineProg = linkProgram(VS_LINE, FS_LINE)
        lineAPos = GLES30.glGetAttribLocation(lineProg, "aPos")
        lineUCol = GLES30.glGetUniformLocation(lineProg, "uColor")

        crtLineProg = linkProgram(VS_CRT_LINE, FS_CRT_LINE)
        crtLineAPos = GLES30.glGetAttribLocation(crtLineProg, "aPos")
        crtLineABright = GLES30.glGetAttribLocation(crtLineProg, "aBright")
        crtLineUCol = GLES30.glGetUniformLocation(crtLineProg, "uColor")

        // Lazy GLSL compilation: compile only the active preset on startup for fast cold boot
        fbFetchActive = false
        for (i in presetUsesFbFetch.indices) presetUsesFbFetch[i] = false
        val initIdx = presetIndex.mod(PRESET_NAMES.size).coerceIn(0, PRESET_SHADERS.lastIndex)
        ensurePresetCompiled(initIdx)

        if (supportsCompute) {
            initComputeParticles()
        }
        shaderInitMs = ((System.nanoTime() - initStartNs) / 1_000_000L).toInt()
    }

    private fun ensurePresetCompiled(shaderIdx: Int): PresetLocs {
        val existing = presetLocs[shaderIdx]
        if (existing != null) return existing
        val p = linkProgram(VS_WARP, PRESET_SHADERS[shaderIdx])
        val locs = PresetLocs(
            prog = p,
            aPos = GLES30.glGetAttribLocation(p, "aPos"),
            uAudio = GLES30.glGetUniformLocation(p, "uAudio"),
            uPrev = GLES30.glGetUniformLocation(p, "uPrev"),
            uPalTex = GLES30.glGetUniformLocation(p, "uPalTex"),
            uSpecHist = GLES30.glGetUniformLocation(p, "uSpecHist"),
            uRes = GLES30.glGetUniformLocation(p, "uRes"),
            uTime = GLES30.glGetUniformLocation(p, "uTime"),
            uBass = GLES30.glGetUniformLocation(p, "uBass"),
            uMid = GLES30.glGetUniformLocation(p, "uMid"),
            uHigh = GLES30.glGetUniformLocation(p, "uHigh"),
            uBeat = GLES30.glGetUniformLocation(p, "uBeat"),
            uPalMix = GLES30.glGetUniformLocation(p, "uPalMix"),
            uHistRow = GLES30.glGetUniformLocation(p, "uHistRow"),
            uVuData = GLES30.glGetUniformLocation(p, "uVuData"),
            uOnsets = GLES30.glGetUniformLocation(p, "uOnsets"),
            uMood = GLES30.glGetUniformLocation(p, "uMood"),
            uMelody = GLES30.glGetUniformLocation(p, "uMelody"),
            uMelodyOrb = GLES30.glGetUniformLocation(p, "uMelodyOrb"),
            uRhythm = GLES30.glGetUniformLocation(p, "uRhythm"),
            uStruct = GLES30.glGetUniformLocation(p, "uStruct"),
            uWarpMode = GLES30.glGetUniformLocation(p, "uWarpMode"),
            uWarpZoom = GLES30.glGetUniformLocation(p, "uWarpZoom"),
            uWarpParam = GLES30.glGetUniformLocation(p, "uWarpParam"),
            uWmpCfg = GLES30.glGetUniformLocation(p, "uWmpCfg"),
            uWmpCfg2 = GLES30.glGetUniformLocation(p, "uWmpCfg2"),
        )
        presetLocs[shaderIdx] = locs
        return locs
    }

    private fun setupAvsFbo() {
        val ids = IntArray(1)
        val texs = IntArray(1)
        GLES30.glGenFramebuffers(1, ids, 0)
        GLES30.glGenTextures(1, texs, 0)
        avsFbo = ids[0]
        avsTex = texs[0]
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, avsTex)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexImage2D(
            GLES30.GL_TEXTURE_2D, 0, GLES30.GL_RGBA8,
            AVS_W, AVS_H, 0, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, null
        )
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, avsFbo)
        GLES30.glFramebufferTexture2D(
            GLES30.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT0,
            GLES30.GL_TEXTURE_2D, avsTex, 0
        )
        GLES30.glClearColor(0f, 0f, 0f, 1f)
        GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT)
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
    }

    private fun setupPmFbo() {
        val ids = IntArray(1)
        val texs = IntArray(1)
        GLES30.glGenFramebuffers(1, ids, 0)
        GLES30.glGenTextures(1, texs, 0)
        pmFbo = ids[0]
        pmTex = texs[0]
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, pmTex)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexImage2D(
            GLES30.GL_TEXTURE_2D, 0, GLES30.GL_RGBA8,
            PM_FBO_W, PM_FBO_H, 0, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, null
        )
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, pmFbo)
        GLES30.glFramebufferTexture2D(
            GLES30.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT0,
            GLES30.GL_TEXTURE_2D, pmTex, 0
        )
        GLES30.glClearColor(0f, 0f, 0f, 1f)
        GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT)
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
    }

    private fun setupProbeFbo() {
        val ids = IntArray(1)
        val texs = IntArray(1)
        GLES30.glGenFramebuffers(1, ids, 0)
        GLES30.glGenTextures(1, texs, 0)
        probeFbo = ids[0]
        probeTex = texs[0]
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, probeTex)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexImage2D(
            GLES30.GL_TEXTURE_2D, 0, GLES30.GL_RGBA8,
            PROBE_W, PROBE_H, 0, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, null
        )
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, probeFbo)
        GLES30.glFramebufferTexture2D(
            GLES30.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT0,
            GLES30.GL_TEXTURE_2D, probeTex, 0
        )
        GLES30.glClearColor(0f, 0f, 0f, 1f)
        GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT)
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)

        GLES30.glGenBuffers(2, probePbo, 0)
        val byteCount = PROBE_W * PROBE_H * 4
        for (i in 0..1) {
            GLES30.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, probePbo[i])
            GLES30.glBufferData(GLES30.GL_PIXEL_PACK_BUFFER, byteCount, null, GLES30.GL_STREAM_READ)
        }
        GLES30.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, 0)
        probePboIdx = 0
        probePboPrimed = false
    }

    private fun setupFbosForQuality(quality: Int) {
        val (w, h) = when (quality) {
            0 -> Pair(960, 540)
            2 -> Pair(1600, 900)
            3 -> Pair(1920, 1080)
            else -> Pair(1280, 720)
        }
        if (fboAllocated) {
            GLES30.glDeleteFramebuffers(3, fboIds, 0)
            GLES30.glDeleteTextures(3, fboTex, 0)
        }
        GLES30.glGenFramebuffers(3, fboIds, 0)
        GLES30.glGenTextures(3, fboTex, 0)

        var useRgb565 = true
        for (attempt in 0..1) {
            var ok = true
            for (i in 0..2) {
                GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, fboTex[i])
                GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
                GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
                GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
                GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
                if (useRgb565) {
                    GLES30.glTexImage2D(
                        GLES30.GL_TEXTURE_2D, 0, GLES30.GL_RGB565,
                        w, h, 0, GLES30.GL_RGB, GLES30.GL_UNSIGNED_SHORT_5_6_5, null
                    )
                } else {
                    GLES30.glTexImage2D(
                        GLES30.GL_TEXTURE_2D, 0, GLES30.GL_RGBA8,
                        w, h, 0, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, null
                    )
                }
                GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fboIds[i])
                GLES30.glFramebufferTexture2D(
                    GLES30.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT0,
                    GLES30.GL_TEXTURE_2D, fboTex[i], 0
                )
                if (GLES30.glCheckFramebufferStatus(GLES30.GL_FRAMEBUFFER) != GLES30.GL_FRAMEBUFFER_COMPLETE) {
                    ok = false
                    break
                }
                GLES30.glClearColor(0f, 0f, 0f, 1f)
                GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT)
            }
            if (ok) break
            useRgb565 = false
        }
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
        fboAllocated = true
        appliedQuality = quality
        activeFboWidth = w
        activeFboHeight = h
    }

    private fun initComputeParticles() {
        try {
            shaderCacheTotal++
            val compKey = "CS|$CS_PARTICLES"
            var p = loadCachedProgram(compKey)
            if (p == 0) {
                val cs = compileShader(GLES31.GL_COMPUTE_SHADER, CS_PARTICLES)
                p = GLES30.glCreateProgram()
                GLES30.glAttachShader(p, cs)
                if (canCacheProgramBinary) {
                    GLES30.glProgramParameteri(p, GLES30.GL_PROGRAM_BINARY_RETRIEVABLE_HINT, GLES30.GL_TRUE)
                }
                GLES30.glLinkProgram(p)
                GLES30.glDeleteShader(cs)
                val status = IntArray(1)
                GLES30.glGetProgramiv(p, GLES30.GL_LINK_STATUS, status, 0)
                if (status[0] == 0) {
                    val err = GLES30.glGetProgramInfoLog(p)
                    GLES30.glDeleteProgram(p)
                    throw RuntimeException("Compute link error: $err")
                }
                if (canCacheProgramBinary) saveCachedProgram(p, compKey)
            }
            computeProg = p
            compUAudio = GLES30.glGetUniformLocation(p, "uAudio")
            compUTime = GLES30.glGetUniformLocation(p, "uTime")
            compUDt = GLES30.glGetUniformLocation(p, "uDt")
            compUBass = GLES30.glGetUniformLocation(p, "uBass")
            compUHigh = GLES30.glGetUniformLocation(p, "uHigh")
            compUBeat = GLES30.glGetUniformLocation(p, "uBeat")
            compUOnsets = GLES30.glGetUniformLocation(p, "uOnsets")
            compUMelody = GLES30.glGetUniformLocation(p, "uMelody")
            compUStruct = GLES30.glGetUniformLocation(p, "uStruct")

            particleDrawProg = linkProgram(VS_PARTICLE, FS_PARTICLE)
            partAPosVel = GLES30.glGetAttribLocation(particleDrawProg, "aPosVel")
            partAMeta = GLES30.glGetAttribLocation(particleDrawProg, "aMeta")
            partUResY = GLES30.glGetUniformLocation(particleDrawProg, "uResY")
            partUAspect = GLES30.glGetUniformLocation(particleDrawProg, "uAspect")
            partUBeat = GLES30.glGetUniformLocation(particleDrawProg, "uBeat")
            partUOnsets = GLES30.glGetUniformLocation(particleDrawProg, "uOnsets")
            partUMelody = GLES30.glGetUniformLocation(particleDrawProg, "uMelody")
            partUStruct = GLES30.glGetUniformLocation(particleDrawProg, "uStruct")
            partUPalA = GLES30.glGetUniformLocation(particleDrawProg, "uPalA")
            partUPalB = GLES30.glGetUniformLocation(particleDrawProg, "uPalB")
            partUPalC = GLES30.glGetUniformLocation(particleDrawProg, "uPalC")
            partUPalMix = GLES30.glGetUniformLocation(particleDrawProg, "uPalMix")

            val rng = Random(1337L)
            val initData = ByteBuffer.allocateDirect(NUM_PARTICLES * 8 * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
            for (i in 0 until NUM_PARTICLES) {
                val r = 0.05f + rng.nextFloat() * 0.9f
                val ang = rng.nextFloat() * (2f * Math.PI.toFloat())
                val x = cos(ang) * r
                val y = sin(ang) * r
                val vx = -sin(ang) * 0.12f
                val vy = cos(ang) * 0.12f
                initData.put(x)
                initData.put(y)
                initData.put(vx)
                initData.put(vy)
                initData.put(rng.nextFloat())                 // hue
                initData.put(2.2f + rng.nextFloat() * 4.2f)   // size
                initData.put(rng.nextFloat())                 // life
                initData.put(rng.nextFloat())                 // freq band
            }
            initData.position(0)

            val bufs = IntArray(1)
            GLES30.glGenBuffers(1, bufs, 0)
            particleSsbo = bufs[0]
            GLES30.glBindBuffer(GLES31.GL_SHADER_STORAGE_BUFFER, particleSsbo)
            GLES30.glBufferData(GLES31.GL_SHADER_STORAGE_BUFFER, NUM_PARTICLES * 8 * 4, initData, GLES30.GL_DYNAMIC_DRAW)
            GLES30.glBindBuffer(GLES31.GL_SHADER_STORAGE_BUFFER, 0)
        } catch (e: Exception) {
            Log.w("VinylViz", "Compute init fallback: ${e.message}")
            supportsCompute = false
        }
    }

    override fun onSurfaceChanged(gl: GL10?, width: Int, height: Int) {
        screenW = width.coerceAtLeast(1)
        screenH = height.coerceAtLeast(1)
        screenWidth = screenW
        screenHeight = screenH
    }

    override fun onDrawFrame(gl: GL10?) {
        val frameNs = System.nanoTime()
        val dtSec = ((frameNs - prevFrameNs) / 1e9f).coerceIn(0.001f, 0.05f)
        prevFrameNs = frameNs
        overlayVboOffset = 0
        if (overlayVbo != 0) {
            GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, overlayVbo)
            GLES30.glBufferData(GLES30.GL_ARRAY_BUFFER, OVERLAY_VBO_BYTES, null, GLES30.GL_STREAM_DRAW)
            GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, 0)
        }

        if (desiredQuality != appliedQuality) {
            setupFbosForQuality(desiredQuality)
        }

        fpsFrames++
        val fpsDt = frameNs - fpsLastMarkNs
        if (fpsDt >= 500_000_000L) {
            currentFps = fpsFrames * 1e9f / fpsDt
            avgCpuMs = if (fpsFrames > 0) (cpuSumNs / fpsFrames) / 1e6f else 0f
            if (fpsFrames > 0) {
                avgBreakStr = String.format(
                    "tex=%.2f p1=%.2f p2=%.2f ov=%.2f",
                    (tTexSumNs / fpsFrames) / 1e6f,
                    (tPass1SumNs / fpsFrames) / 1e6f,
                    (tPass2SumNs / fpsFrames) / 1e6f,
                    (tOvSumNs / fpsFrames) / 1e6f,
                )
            }
            fpsFrames = 0
            cpuSumNs = 0L
            tTexSumNs = 0L
            tPass1SumNs = 0L
            tPass2SumNs = 0L
            tOvSumNs = 0L
            fpsLastMarkNs = frameNs
        }

        if (isBenchmarking) {
            tickBenchmark(frameNs)
        }

        val t0Ns = System.nanoTime()
        val snap = engine.analyzer.acquireSnapshot()
        try {
        val metrics = snap.metrics
        val texBytes = snap.textureBytes

        melHistPitch[melHistIdx] = metrics.melodyPitch
        melHistStr[melHistIdx] = metrics.melodyStrength
        melHistIdx = (melHistIdx + 1) and 63

        val nowMs = System.currentTimeMillis()
        if (!isBenchmarking && autoCycleMode != 0) {
            if (presetIndex != lastCyclePreset) {
                subCycleCount = 0
                lastCyclePreset = presetIndex
            }
            val elapsedMs = nowMs - lastCycleMs
            val beatReady = (elapsedMs >= 16_000L && metrics.sectionDrop > 0.45f) ||
                (elapsedMs >= 16_000L && metrics.downbeat > 0.50f && metrics.chordChange > 0.30f) ||
                (elapsedMs >= 18_000L && (metrics.kick > 0.55f || metrics.beat > 0.68f)) ||
                (elapsedMs >= 20_000L && metrics.rms < 0.05f) ||
                elapsedMs >= 26_000L
            val shouldAdvance = when (autoCycleMode) {
                1, 3 -> beatReady
                else -> elapsedMs > 20_000L
            }
            if (shouldAdvance) {
                val hardDrop = (autoCycleMode == 1 || autoCycleMode == 3) &&
                    (metrics.sectionDrop > 0.45f ||
                        (metrics.downbeat > 0.45f && metrics.kick > 0.45f) ||
                        (metrics.kick > 0.72f && metrics.hype > 0.55f))
                if (autoCycleMode == 3 && favoritePresets.isNotEmpty()) {
                    val sorted = favoritePresets.filter { it in PRESET_NAMES.indices }.sorted()
                    if (sorted.isNotEmpty()) {
                        val nextFav = sorted.firstOrNull { it > presetIndex } ?: sorted.first()
                        when (nextFav) {
                            WMP_SUITE_PRESET_INDEX -> stepWmpSubPreset(1)
                            AVS_PRESET_INDEX -> if (avs != null && avs.presetCount > 1) avs.stepPreset(1)
                            PROJECTM_PRESET_INDEX -> if (projectM != null && projectM.presetCount > 1) projectM.stepPreset(1, smooth = !hardDrop)
                        }
                        presetIndex = nextFav
                        lastCyclePreset = nextFav
                    }
                } else {
                    val curNorm = presetIndex.mod(PRESET_NAMES.size)
                    val isMultiSub = (curNorm == WMP_SUITE_PRESET_INDEX) ||
                        (curNorm == AVS_PRESET_INDEX && avs != null && avs.presetCount > 1) ||
                        (curNorm == PROJECTM_PRESET_INDEX && projectM != null && projectM.presetCount > 1)
                    if (isMultiSub && subCycleCount < 1) {
                        when (curNorm) {
                            WMP_SUITE_PRESET_INDEX -> stepWmpSubPreset(1)
                            AVS_PRESET_INDEX -> avs?.stepPreset(1)
                            PROJECTM_PRESET_INDEX -> projectM?.stepPreset(1, smooth = !hardDrop)
                        }
                        subCycleCount++
                    } else {
                        subCycleCount = 0
                        val nextIdx = (curNorm + 1) % PRESET_NAMES.size
                        when (nextIdx) {
                            WMP_SUITE_PRESET_INDEX -> stepWmpSubPreset(1)
                            AVS_PRESET_INDEX -> if (avs != null && avs.presetCount > 1) avs.stepPreset(1)
                            PROJECTM_PRESET_INDEX -> if (projectM != null && projectM.presetCount > 1) projectM.stepPreset(1, smooth = !hardDrop)
                        }
                        presetIndex = nextIdx
                        lastCyclePreset = nextIdx
                    }
                }
                lastCycleMs = nowMs
            }
        }

        val timeScale = engine.analyzer.audioTimeScale.coerceIn(0f, 2f)
        var speedMult = if (timeScale <= 0.001f) {
            1.0
        } else {
            val energy = metrics.bass * 0.42 + metrics.mid * 0.25 + metrics.high * 0.12
            val surge = metrics.kick * 1.40 + metrics.snare * 0.85 + metrics.downbeat * 0.45 + metrics.vocalLevel * 0.25
            (0.58 + timeScale * ((energy - 0.28) * 0.55 + surge * 1.05)).coerceIn(0.32, 2.9)
        }
        speedMult *= (1.0 - 0.65 * metrics.idleLevel)
        audioTimeSec += dtSec.toDouble() * speedMult
        val tSec = audioTimeSec.toFloat()
        val simDtSec = (dtSec * speedMult.toFloat().coerceIn(0.5f, 2.0f)).coerceIn(0.001f, 0.05f)

        if (nowMs - lastLedSendMs >= 33L) {
            lastLedSendMs = nowMs
            val pkt = ledMapper.buildPacket(presetIndex, paletteIndex, tSec, snap.bands64, metrics)
            engine.sendLedFrame(pkt)
        }

        audioByteBuf.clear()
        audioByteBuf.put(texBytes)
        audioByteBuf.flip()

        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, audioTex)
        GLES30.glTexSubImage2D(
            GLES30.GL_TEXTURE_2D, 0, 0, 0,
            AudioAnalyzer.TEX_WIDTH, AudioAnalyzer.TEX_HEIGHT,
            GLES30.GL_RED, GLES30.GL_UNSIGNED_BYTE, audioByteBuf
        )

        // Append 1 row (64 bands) to scrolling spectrogram history ring texture
        specRowBuf.clear()
        for (i in 0 until 64) {
            specRowBuf.put((snap.bands64[i] * 255f).toInt().coerceIn(0, 255).toByte())
        }
        specRowBuf.flip()
        GLES30.glActiveTexture(GLES30.GL_TEXTURE3)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, specHistTex)
        GLES30.glTexSubImage2D(
            GLES30.GL_TEXTURE_2D, 0, 0, histRow, 64, 1,
            GLES30.GL_RED, GLES30.GL_UNSIGNED_BYTE, specRowBuf
        )
        histRow = (histRow + 1) and (HIST_ROWS - 1)

        val t1Ns = System.nanoTime()

        val activePreset = presetIndex.mod(PRESET_NAMES.size)
        val pal = ColorPalette.PALETTES[paletteIndex.mod(ColorPalette.PALETTES.size)]

        val dst = ping
        val src = 1 - ping

        if (activePreset != lastDrawnPreset) {
            if (lastDrawnPreset >= 0 && !isBenchmarking && fboAllocated) {
                val fromPm = (lastDrawnPreset == PROJECTM_PRESET_INDEX && ProjectMBridge.nativeLoaded && pmFbo != 0)
                val fromAvs = (lastDrawnPreset == AVS_PRESET_INDEX && AvsBridge.nativeLoaded && avsFbo != 0)
                if (!fromPm || screenW > PM_FBO_W) {
                    val outFbo = when {
                        fromPm -> pmFbo
                        fromAvs -> avsFbo
                        else -> fboIds[src]
                    }
                    val outW = when {
                        fromPm -> PM_FBO_W
                        fromAvs -> AVS_W
                        else -> activeFboWidth
                    }
                    val outH = when {
                        fromPm -> PM_FBO_H
                        fromAvs -> AVS_H
                        else -> activeFboHeight
                    }
                    GLES30.glBindFramebuffer(GLES30.GL_READ_FRAMEBUFFER, outFbo)
                    GLES30.glBindFramebuffer(GLES30.GL_DRAW_FRAMEBUFFER, fboIds[2])
                    GLES30.glBlitFramebuffer(
                        0, 0, outW, outH,
                        0, 0, activeFboWidth, activeFboHeight,
                        GLES30.GL_COLOR_BUFFER_BIT, GLES30.GL_LINEAR
                    )
                    GLES30.glBindFramebuffer(GLES30.GL_READ_FRAMEBUFFER, 0)
                    GLES30.glBindFramebuffer(GLES30.GL_DRAW_FRAMEBUFFER, 0)
                    transAlpha = 1.0f
                }
            }
            lastDrawnPreset = activePreset
        } else if (transAlpha > 0f) {
            transAlpha = (transAlpha - dtSec / 1.4f).coerceAtLeast(0f)
        }
        val smoothMix = transAlpha * transAlpha * (3f - 2f * transAlpha)
        val ambientDim = if (isBenchmarking) 1f else (1f - 0.78f * metrics.idleLevel).coerceIn(0.20f, 1f)
        val tintWarm = if (timbreColorEnabled && !isBenchmarking) (0.5f - metrics.centroid) * 0.16f else 0f
        val tintR = (1f + tintWarm).coerceIn(0.90f, 1.12f)
        val tintG = 1f
        val tintB = (1f - tintWarm).coerceIn(0.90f, 1.12f)

        val needAmbilight = (ledMapper.patternIndex == 6 && !isBenchmarking)
        if (activePreset == AVS_PRESET_INDEX && avs != null && AvsBridge.nativeLoaded && avsFbo != 0) {
            val needProbe = tracePendingFile != null || isTracing || overlayMode == 5
            val isBeat = metrics.kick > 0.45f || metrics.beat > 0.65f
            val mouseX = (metrics.melodyPan * 0.45f + 0.5f).coerceIn(0.05f, 0.95f)
            val mouseY = (1f - metrics.melodyPitch).coerceIn(0.05f, 0.95f)
            val mouseDown = metrics.melodyOnset > 0.50f
            val freshBuf = avs.requestFrameAndGetFront(AVS_W, AVS_H, isBeat, mouseX, mouseY, mouseDown)
            if (freshBuf != null) {
                GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
                GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, avsTex)
                GLES30.glPixelStorei(GLES30.GL_UNPACK_ALIGNMENT, 4)
                GLES30.glTexSubImage2D(
                    GLES30.GL_TEXTURE_2D, 0, 0, 0, AVS_W, AVS_H,
                    GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, freshBuf
                )
                GLES30.glPixelStorei(GLES30.GL_UNPACK_ALIGNMENT, 1)
            }
            val t2Ns = System.nanoTime()
            if (needProbe || needAmbilight) {
                sampleVisualProbe(avsFbo, AVS_W, AVS_H)
                if (needProbe) {
                    recordTimelineSample(metrics)
                    tickReactivityTrace(frameNs, dtSec, activePreset, metrics)
                }
            }
            blitFboToScreen(avsFbo, avsTex, AVS_W, AVS_H, smoothMix, ambientDim, tintR, tintG, tintB)
            val t3Ns = System.nanoTime()
            if (overlayMode in 1..5 && !isBenchmarking) {
                drawForegroundOverlay(overlayMode, pal, metrics, snap.bands64, texBytes, ambientDim)
            }
            val t4Ns = System.nanoTime()
            tTexSumNs += (t1Ns - t0Ns)
            tPass1SumNs += (t2Ns - t1Ns)
            tPass2SumNs += (t3Ns - t2Ns)
            tOvSumNs += (t4Ns - t3Ns)
            cpuSumNs += (t4Ns - frameNs)
            return
        }

        if (activePreset == PROJECTM_PRESET_INDEX && projectM != null && ProjectMBridge.nativeLoaded) {
            // Keep pmSpeed in [0.78, 1.45] so libprojectM's internal Loudness average stays crisp on kicks
            val pmSpeed = if (timeScale <= 0.001f) 1.0 else (
                0.86 + timeScale * (
                    metrics.kick * 0.24 + metrics.downbeat * 0.14 +
                        metrics.sectionDrop * 0.26 + metrics.vocalLevel * 0.10
                    )
                ).coerceIn(0.78, 1.45) * (1.0 - 0.18 * metrics.idleLevel)
            pmTimeSec += dtSec.toDouble() * pmSpeed

            projectM.syncParams(
                currentFps.toInt().coerceAtLeast(30),
                engine.analyzer.onsetSensitivity,
                autoCycleMode == 1 || autoCycleMode == 3
            )
            projectM.updateMelodyTouch(
                melodyOrbEnabled,
                metrics.melodyPan,
                metrics.melodyPitch,
                maxOf(metrics.melodyOnset, metrics.vocalOnset),
                maxOf(metrics.melodyStrength, metrics.vocalLevel),
            )
            val pmZoom = if (isBenchmarking) 1f else (1f + metrics.kick * 0.016f + metrics.downbeat * 0.008f + metrics.sectionDrop * 0.014f).coerceIn(1f, 1.036f)
            val pmLift = if (isBenchmarking) 0f else (metrics.vocalLevel * 0.07f + metrics.kick * 0.04f + metrics.sectionDrop * 0.06f).coerceIn(0f, 0.16f)
            val needProbe = tracePendingFile != null || isTracing || overlayMode == 5
            val needCompose = smoothMix > 0.001f || ambientDim < 0.998f || (timbreColorEnabled && !isBenchmarking) || pmZoom > 1.0005f || pmLift > 0.001f
            if (screenW <= PM_FBO_W && !needCompose && overlayMode == 0 && !needProbe && !needAmbilight) {
                // Direct-to-FBO-0 at 540p
                GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
                GLES30.glInvalidateFramebuffer(GLES30.GL_FRAMEBUFFER, 1, invalidateDefaultColor, 0)
                GLES30.glViewport(0, 0, screenW, screenH)
                projectM.renderFrame(0, screenW, screenH, pmTimeSec)
                GLES30.glBindVertexArray(0)
                GLES30.glDisable(GLES30.GL_BLEND)
                GLES30.glDisable(GLES30.GL_DEPTH_TEST)
                GLES30.glPixelStorei(GLES30.GL_UNPACK_ALIGNMENT, 1)
            } else {
                // Render into adaptive 1024x576 FBO and hardware-upscale to screen
                projectM.renderFrame(pmFbo, PM_FBO_W, PM_FBO_H, pmTimeSec)
                GLES30.glBindVertexArray(0)
                GLES30.glDisable(GLES30.GL_BLEND)
                GLES30.glDisable(GLES30.GL_DEPTH_TEST)
                GLES30.glPixelStorei(GLES30.GL_UNPACK_ALIGNMENT, 1)
                if (needProbe || needAmbilight) {
                    sampleVisualProbe(pmFbo, PM_FBO_W, PM_FBO_H)
                    if (needProbe) {
                        recordTimelineSample(metrics)
                        tickReactivityTrace(frameNs, dtSec, activePreset, metrics)
                    }
                }
                blitFboToScreen(pmFbo, pmTex, PM_FBO_W, PM_FBO_H, smoothMix, ambientDim, tintR, tintG, tintB, pmZoom, pmLift)
                if (overlayMode in 1..5 && !isBenchmarking) {
                    drawForegroundOverlay(overlayMode, pal, metrics, snap.bands64, texBytes, ambientDim)
                }
            }
            val tEndNs = System.nanoTime()
            tTexSumNs += (t1Ns - t0Ns)
            tPass1SumNs += (tEndNs - t1Ns)
            cpuSumNs += (tEndNs - frameNs)
            return
        }

        val shaderIdx = if (activePreset >= PRESET_SHADERS.size) 9 else activePreset
        val locs = ensurePresetCompiled(shaderIdx)
        val inPlace = presetUsesFbFetch[shaderIdx]
        val targetFbo = if (inPlace) fboIds[src] else fboIds[dst]
        val targetTex = if (inPlace) fboTex[src] else fboTex[dst]
        val wmpIdx = wmpSubPreset.mod(WMP_SUITE_PRESETS.size)
        updatePaletteLutIfNeeded(shaderIdx, paletteIndex.mod(ColorPalette.PALETTES.size), wmpIdx, pal)

        // Pass 1: Feedback shader at selected FBO resolution via 32x18 vertex warp mesh
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, targetFbo)
        if (!inPlace) {
            GLES30.glInvalidateFramebuffer(GLES30.GL_FRAMEBUFFER, 1, invalidateAttachment, 0)
        }
        GLES30.glViewport(0, 0, activeFboWidth, activeFboHeight)
        GLES30.glUseProgram(locs.prog)

        if (!inPlace && locs.uPrev >= 0) {
            GLES30.glActiveTexture(GLES30.GL_TEXTURE1)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, fboTex[src])
            GLES30.glUniform1i(locs.uPrev, 1)
        }
        GLES30.glActiveTexture(GLES30.GL_TEXTURE2)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, palTex)

        GLES30.glUniform1i(locs.uAudio, 0)
        GLES30.glUniform1i(locs.uPalTex, 2)
        if (locs.uSpecHist >= 0) GLES30.glUniform1i(locs.uSpecHist, 3)
        GLES30.glUniform2f(locs.uRes, activeFboWidth.toFloat(), activeFboHeight.toFloat())
        GLES30.glUniform1f(locs.uTime, tSec)
        GLES30.glUniform1f(locs.uBass, metrics.bass)
        GLES30.glUniform1f(locs.uMid, metrics.mid)
        GLES30.glUniform1f(locs.uHigh, metrics.high)
        GLES30.glUniform1f(locs.uBeat, metrics.beat)
        GLES30.glUniform1f(locs.uPalMix, if (pal.useOverride) 1f else 0f)
        if (locs.uHistRow >= 0) GLES30.glUniform1f(locs.uHistRow, histRow.toFloat() / HIST_ROWS.toFloat())
        if (locs.uVuData >= 0) GLES30.glUniform4f(locs.uVuData, metrics.rmsL, metrics.rmsR, metrics.peakL, metrics.peakR)
        if (locs.uOnsets >= 0) GLES30.glUniform4f(locs.uOnsets, metrics.kick, metrics.snare, metrics.hihat, metrics.corr)
        if (locs.uMood >= 0) GLES30.glUniform4f(locs.uMood, metrics.centroid, metrics.flatness, metrics.hype, metrics.chromaHue)
        if (locs.uMelody >= 0) GLES30.glUniform4f(locs.uMelody, metrics.melodyPitch, metrics.melodyStrength, metrics.melodyOnset, metrics.melodyPan)
        if (locs.uMelodyOrb >= 0) GLES30.glUniform1f(locs.uMelodyOrb, if (melodyOrbEnabled) 1f else 0f)
        if (locs.uRhythm >= 0) GLES30.glUniform4f(locs.uRhythm, metrics.beatPhase, metrics.downbeat, metrics.vocalLevel, metrics.vocalOnset)
        if (locs.uStruct >= 0) GLES30.glUniform4f(locs.uStruct, metrics.subBass, metrics.chordChange, metrics.sectionDrop, metrics.melodyVelocity)
        if (locs.uWmpCfg >= 0) {
            val wp = WMP_SUITE_PRESETS[wmpIdx]
            GLES30.glUniform4f(locs.uWmpCfg, wp.shift.toFloat(), wp.draw.toFloat(), wp.decay, wp.seed)
            if (locs.uWmpCfg2 >= 0) {
                GLES30.glUniform4f(locs.uWmpCfg2, wp.shiftStrength, wp.kaleidoSlices, wp.ink, metrics.hype)
            }
        }

        val warpMode = when (shaderIdx) {
            0 -> 0
            1, 6, 10, 12, 18, 21, 24, 26, 27, 28 -> 1
            2, 11 -> 2
            3 -> 3
            4 -> 4
            5, 13, 20, 22, 25, 29, 33, 34 -> 5
            7, 23, 30 -> 7
            8, 31 -> 8
            15, 16 -> 15
            else -> 9
        }
        val warpZoom = when (shaderIdx) {
            1 -> 0.996f - 0.048f * metrics.kick
            6 -> 0.995f - 0.048f * metrics.kick
            10 -> 0.995f - 0.050f * metrics.kick
            12 -> 0.991f - 0.052f * metrics.kick
            18 -> 0.996f - 0.042f * metrics.kick
            21 -> 0.996f - 0.046f * metrics.kick
            24 -> 0.996f - 0.038f * metrics.kick
            26 -> 0.997f - 0.046f * metrics.kick
            27 -> 0.997f - 0.044f * metrics.kick
            28 -> 0.995f - 0.046f * metrics.kick
            2 -> -0.0015f - 0.010f * metrics.kick
            11 -> 0.004f + 0.011f * metrics.kick
            9 -> 0.995f - 0.044f * metrics.kick
            14 -> 0.996f - 0.040f * metrics.kick
            32 -> 0.993f - 0.048f * metrics.kick
            16 -> 1.25f + 0.45f * sin(tSec * 0.45f) - 0.55f * metrics.kick
            else -> 1f
        }
        val warpParam = when (shaderIdx) {
            9 -> 0.005f * sin(tSec * 0.5f) + 0.034f * metrics.snare + 0.020f * metrics.downbeat
            14 -> 0.007f * (0.3f + metrics.bass) + 0.034f * metrics.snare
            32 -> 0.008f * sin(tSec * 0.55f) + 0.038f * metrics.snare + 0.022f * metrics.downbeat
            15 -> 0.22f * sin(tSec * 0.42f) + 0.12f * (metrics.mid - metrics.bass) + 0.09f * metrics.snare
            16 -> 0.30f * sin(tSec * 0.35f) + 0.16f * (metrics.high - metrics.bass) + 0.08f * metrics.snare
            else -> 0f
        }
        GLES30.glUniform1i(locs.uWarpMode, warpMode)
        GLES30.glUniform1f(locs.uWarpZoom, warpZoom)
        GLES30.glUniform1f(locs.uWarpParam, warpParam)

        if (warpMode == 5) {
            drawQuad(locs.aPos)
        } else {
            drawWarpMesh(locs.aPos)
        }

        if (activePreset == 14 && supportsCompute && particleSsbo != 0) {
            dispatchComputeGalaxy(tSec, simDtSec, metrics)
        } else if (activePreset == 20) {
            drawCrtVectorBeam(pal, metrics, texBytes)
        }

        // Pass 2: Probe (when tracing, Timeline overlay, or Screen Ambilight LEDs active) + Blit FBO
        val t2Ns = System.nanoTime()
        val needTraceProbe = tracePendingFile != null || isTracing || overlayMode == 5
        if (needTraceProbe || needAmbilight) {
            sampleVisualProbe(targetFbo, activeFboWidth, activeFboHeight)
            if (needTraceProbe) {
                recordTimelineSample(metrics)
                tickReactivityTrace(frameNs, dtSec, activePreset, metrics)
            }
        }
        blitFboToScreen(targetFbo, targetTex, activeFboWidth, activeFboHeight, smoothMix, ambientDim, tintR, tintG, tintB)
        val t3Ns = System.nanoTime()

        if (activePreset == 5 || activePreset == 9 || activePreset == 17 || activePreset == 23 || activePreset == 27) {
            drawLineOverlay(activePreset, pal, tSec, metrics, texBytes)
        } else if (activePreset == 14 && supportsCompute && particleSsbo != 0) {
            drawComputeParticles(pal, metrics)
        }
        if (overlayMode in 1..5 && !isBenchmarking) {
            drawForegroundOverlay(overlayMode, pal, metrics, snap.bands64, texBytes, ambientDim)
        }
        val t4Ns = System.nanoTime()

        if (!inPlace) {
            ping = src
        }
        tTexSumNs += (t1Ns - t0Ns)
        tPass1SumNs += (t2Ns - t1Ns)
        tPass2SumNs += (t3Ns - t2Ns)
        tOvSumNs += (t4Ns - t3Ns)
        cpuSumNs += (t4Ns - frameNs)
        } finally {
            engine.analyzer.releaseSnapshot(snap)
        }
    }

    private fun dispatchComputeGalaxy(tSec: Float, dtSec: Float, metrics: AudioAnalyzer.FrameMetrics) {
        GLES30.glUseProgram(computeProg)
        GLES31.glBindBufferBase(GLES31.GL_SHADER_STORAGE_BUFFER, 0, particleSsbo)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, audioTex)
        GLES30.glUniform1i(compUAudio, 0)
        GLES30.glUniform1f(compUTime, tSec)
        GLES30.glUniform1f(compUDt, dtSec)
        GLES30.glUniform1f(compUBass, metrics.bass)
        GLES30.glUniform1f(compUHigh, metrics.high)
        GLES30.glUniform1f(compUBeat, metrics.beat)
        if (compUOnsets >= 0) GLES30.glUniform4f(compUOnsets, metrics.kick, metrics.snare, metrics.hihat, metrics.corr)
        if (compUMelody >= 0) GLES30.glUniform4f(compUMelody, metrics.melodyPitch, metrics.melodyStrength, metrics.melodyOnset, metrics.melodyPan)
        if (compUStruct >= 0) GLES30.glUniform4f(compUStruct, metrics.subBass, metrics.chordChange, metrics.sectionDrop, metrics.melodyVelocity)
        GLES31.glDispatchCompute(NUM_PARTICLES / 64, 1, 1)
        GLES31.glMemoryBarrier(GLES31.GL_VERTEX_ATTRIB_ARRAY_BARRIER_BIT or GLES31.GL_SHADER_STORAGE_BARRIER_BIT)
        GLES31.glBindBufferBase(GLES31.GL_SHADER_STORAGE_BUFFER, 0, 0)
    }

    private fun drawComputeParticles(pal: ColorPalette.PaletteDef, metrics: AudioAnalyzer.FrameMetrics) {
        GLES30.glEnable(GLES30.GL_BLEND)
        GLES30.glBlendFunc(GLES30.GL_SRC_ALPHA, GLES30.GL_ONE)
        GLES30.glUseProgram(particleDrawProg)

        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, particleSsbo)
        GLES30.glEnableVertexAttribArray(partAPosVel)
        GLES30.glVertexAttribPointer(partAPosVel, 4, GLES30.GL_FLOAT, false, 32, 0)
        GLES30.glEnableVertexAttribArray(partAMeta)
        GLES30.glVertexAttribPointer(partAMeta, 4, GLES30.GL_FLOAT, false, 32, 16)

        GLES30.glUniform1f(partUResY, screenH.toFloat())
        GLES30.glUniform1f(partUAspect, screenH.toFloat() / screenW.toFloat())
        GLES30.glUniform1f(partUBeat, metrics.beat)
        if (partUOnsets >= 0) GLES30.glUniform4f(partUOnsets, metrics.kick, metrics.snare, metrics.hihat, metrics.corr)
        if (partUMelody >= 0) GLES30.glUniform4f(partUMelody, metrics.melodyPitch, metrics.melodyStrength, metrics.melodyOnset, metrics.melodyPan)
        if (partUStruct >= 0) GLES30.glUniform4f(partUStruct, metrics.subBass, metrics.chordChange, metrics.sectionDrop, metrics.melodyVelocity)
        GLES30.glUniform3f(partUPalA, pal.a[0], pal.a[1], pal.a[2])
        GLES30.glUniform3f(partUPalB, pal.b[0], pal.b[1], pal.b[2])
        GLES30.glUniform3f(partUPalC, pal.c[0], pal.c[1], pal.c[2])
        GLES30.glUniform1f(partUPalMix, if (pal.useOverride) 1f else 0f)

        GLES30.glDrawArrays(GLES30.GL_POINTS, 0, NUM_PARTICLES)

        GLES30.glDisableVertexAttribArray(partAPosVel)
        GLES30.glDisableVertexAttribArray(partAMeta)
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, 0)
        GLES30.glDisable(GLES30.GL_BLEND)
    }

    private fun drawLineOverlay(
        preset: Int,
        pal: ColorPalette.PaletteDef,
        tSec: Float,
        metrics: AudioAnalyzer.FrameMetrics,
        tex: ByteArray,
    ) {
        val aspect = screenH.toFloat() / screenW.toFloat()
        val count: Int
        if (preset == 5) {
            count = 128
            for (i in 0 until count) {
                val xIdx = (i * (AudioAnalyzer.TEX_WIDTH - 1)) / (count - 1)
                val wl = ((tex[AudioAnalyzer.TEX_WIDTH + xIdx].toInt() and 0xFF) / 127.5f) - 1f
                val wr = ((tex[AudioAnalyzer.TEX_WIDTH * 2 + xIdx].toInt() and 0xFF) / 127.5f) - 1f
                lineArr[i * 2] = (wl * 1.15f * aspect).coerceIn(-0.95f, 0.95f)
                lineArr[i * 2 + 1] = (wr * 1.15f).coerceIn(-0.95f, 0.95f)
            }
        } else if (preset == 17) {
            // Top-left CRT stereo goniometer (Mid-Side rotated 45 deg inside reticle at UV 0.255, 0.69)
            count = 128
            for (i in 0 until count) {
                val xIdx = (i * (AudioAnalyzer.TEX_WIDTH - 1)) / (count - 1)
                val wl = ((tex[AudioAnalyzer.TEX_WIDTH + xIdx].toInt() and 0xFF) / 127.5f) - 1f
                val wr = ((tex[AudioAnalyzer.TEX_WIDTH * 2 + xIdx].toInt() and 0xFF) / 127.5f) - 1f
                val side = (wl - wr) * 0.707f
                val mid = (wl + wr) * 0.707f
                lineArr[i * 2] = (-0.49f + side * 0.34f * aspect).coerceIn(-0.91f, -0.07f)
                lineArr[i * 2 + 1] = (0.38f + mid * 0.34f).coerceIn(-0.08f, 0.84f)
            }
        } else if (preset == 23) {
            // G-Force harmonic waveform ribbon across vertical center
            count = 128
            for (i in 0 until count) {
                val frac = i.toFloat() / (count - 1)
                val xIdx = (i * (AudioAnalyzer.TEX_WIDTH - 1)) / (count - 1)
                val xIdxR = ((i * 3 / 2) % count) * (AudioAnalyzer.TEX_WIDTH - 1) / (count - 1)
                val wl = ((tex[AudioAnalyzer.TEX_WIDTH + xIdx].toInt() and 0xFF) / 127.5f) - 1f
                val wr = ((tex[AudioAnalyzer.TEX_WIDTH * 2 + xIdxR].toInt() and 0xFF) / 127.5f) - 1f
                lineArr[i * 2] = -0.94f + frac * 1.88f
                lineArr[i * 2 + 1] = (0.34f * wl + 0.14f * wr * sin(frac * 6.28318f + tSec)).coerceIn(-0.85f, 0.85f)
            }
        } else if (preset == 27) {
            // Live 64-frame scrolling Melody Pitch Contour Ribbon along lower stage
            count = 64
            for (i in 0 until count) {
                val idx = (melHistIdx + i) and 63
                val frac = i.toFloat() / (count - 1)
                val p = melHistPitch[idx]
                val s = melHistStr[idx]
                lineArr[i * 2] = -0.82f + frac * 1.64f
                lineArr[i * 2 + 1] = (-0.78f + p * (0.14f + 0.18f * s)).coerceIn(-0.90f, -0.42f)
            }
        } else {
            count = 96
            val t0 = tSec * 0.7f
            for (i in 0 until count) {
                val frac = i.toFloat() / (count - 1)
                val s = frac * (2f * Math.PI.toFloat())
                val xIdx = (frac * (AudioAnalyzer.TEX_WIDTH - 1)).toInt().coerceIn(0, AudioAnalyzer.TEX_WIDTH - 1)
                val wl = ((tex[AudioAnalyzer.TEX_WIDTH + xIdx].toInt() and 0xFF) / 127.5f) - 1f
                val w = 1f + 0.35f * wl + 0.25f * metrics.bass
                val x3 = sin(s * 2f + t0) * 0.62f * w
                val y3 = cos(s * 3f - t0 * 0.8f) * 0.56f * w
                val z3 = 1.55f + 0.48f * sin(s * 5f + t0 * 1.2f)
                lineArr[i * 2] = (x3 / z3) * 1.45f * aspect
                lineArr[i * 2 + 1] = (y3 / z3) * 1.45f
            }
        }

        lineBuf.clear()
        lineBuf.put(lineArr, 0, count * 2)
        lineBuf.position(0)

        GLES30.glEnable(GLES30.GL_BLEND)
        GLES30.glBlendFunc(GLES30.GL_SRC_ALPHA, GLES30.GL_ONE)
        GLES30.glUseProgram(lineProg)

        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, overlayVbo)
        val off = uploadToOverlayVbo(lineBuf, count * 2 * 4)
        GLES30.glEnableVertexAttribArray(lineAPos)
        GLES30.glVertexAttribPointer(lineAPos, 2, GLES30.GL_FLOAT, false, 0, off)

        val glowRgb = if (pal.useOverride) pal.b else if (preset == 5 || preset == 17) floatArrayOf(0.06f, 0.92f, 0.45f) else floatArrayOf(0.35f, 0.72f, 1.0f)
        val coreRgb = if (pal.useOverride) pal.c else if (preset == 5 || preset == 17) floatArrayOf(0.65f, 1.0f, 0.85f) else floatArrayOf(1.0f, 0.85f, 0.98f)
        val pulse = if (preset == 9) (0.55f + 0.95f * metrics.kick + 0.65f * metrics.snare) else (0.75f + 0.5f * metrics.beat)
        val lineGain = when (preset) {
            27 -> 0.15f + 0.85f * metrics.melodyStrength
            9 -> 0.42f + 0.58f * max(metrics.kick, metrics.snare)
            else -> 1f
        }

        GLES30.glLineWidth(if (preset == 17) 4.0f else 6.0f)
        GLES30.glUniform4f(lineUCol, glowRgb[0] * pulse, glowRgb[1] * pulse, glowRgb[2] * pulse, 0.50f * lineGain)
        GLES30.glDrawArrays(GLES30.GL_LINE_STRIP, 0, count)

        GLES30.glLineWidth(if (preset == 17) 1.8f else 2.2f)
        GLES30.glUniform4f(lineUCol, coreRgb[0], coreRgb[1], coreRgb[2], 0.96f * lineGain)
        GLES30.glDrawArrays(GLES30.GL_LINE_STRIP, 0, count)

        GLES30.glDisableVertexAttribArray(lineAPos)
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, 0)
        GLES30.glDisable(GLES30.GL_BLEND)
    }

    private fun uploadToOverlayVbo(buf: FloatBuffer, byteCount: Int): Int {
        if (overlayVboOffset + byteCount > OVERLAY_VBO_BYTES) {
            GLES30.glBufferData(GLES30.GL_ARRAY_BUFFER, OVERLAY_VBO_BYTES, null, GLES30.GL_STREAM_DRAW)
            overlayVboOffset = 0
        }
        val off = overlayVboOffset
        GLES30.glBufferSubData(GLES30.GL_ARRAY_BUFFER, off, byteCount, buf)
        overlayVboOffset += (byteCount + 15) and 15.inv()
        return off
    }

    private fun drawCrtVectorBeam(
        pal: ColorPalette.PaletteDef,
        metrics: AudioAnalyzer.FrameMetrics,
        tex: ByteArray,
    ) {
        val aspect = activeFboHeight.toFloat() / activeFboWidth.toFloat()
        var prevX = 0f
        var prevY = 0f
        for (i in 0 until CRT_VERTS) {
            val xIdx = (i * (AudioAnalyzer.TEX_WIDTH - 1)) / (CRT_VERTS - 1)
            val wl = ((tex[AudioAnalyzer.TEX_WIDTH + xIdx].toInt() and 0xFF) / 127.5f) - 1f
            val wr = ((tex[AudioAnalyzer.TEX_WIDTH * 2 + xIdx].toInt() and 0xFF) / 127.5f) - 1f
            val px = (wl * 1.25f * aspect).coerceIn(-0.96f, 0.96f)
            val py = (wr * 1.25f).coerceIn(-0.96f, 0.96f)
            val dx = px - prevX
            val dy = py - prevY
            val dist = kotlin.math.sqrt(dx * dx + dy * dy)
            // Inverse beam velocity dwell brightness (slow beam burns hotter like real CRT phosphor)
            val bright = if (i == 0) 0.5f else (0.045f / (0.022f + dist)).coerceIn(0.18f, 1.0f)
            crtLineArr[i * 3 + 0] = px
            crtLineArr[i * 3 + 1] = py
            crtLineArr[i * 3 + 2] = bright
            prevX = px
            prevY = py
        }
        crtLineBuf.clear()
        crtLineBuf.put(crtLineArr, 0, CRT_VERTS * 3)
        crtLineBuf.position(0)

        GLES30.glEnable(GLES30.GL_BLEND)
        GLES30.glBlendFunc(GLES30.GL_SRC_ALPHA, GLES30.GL_ONE)
        GLES30.glUseProgram(crtLineProg)

        val stride = 3 * 4
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, overlayVbo)
        val off = uploadToOverlayVbo(crtLineBuf, CRT_VERTS * stride)
        GLES30.glEnableVertexAttribArray(crtLineAPos)
        GLES30.glVertexAttribPointer(crtLineAPos, 2, GLES30.GL_FLOAT, false, stride, off)
        GLES30.glEnableVertexAttribArray(crtLineABright)
        GLES30.glVertexAttribPointer(crtLineABright, 1, GLES30.GL_FLOAT, false, stride, off + 8)

        val glowRgb = if (pal.useOverride) pal.b else floatArrayOf(0.12f, 0.98f, 0.44f)
        val coreRgb = if (pal.useOverride) pal.c else floatArrayOf(0.84f, 1.0f, 0.90f)
        val pulse = 0.80f + 0.45f * metrics.beat

        GLES30.glLineWidth(4.2f)
        GLES30.glUniform4f(crtLineUCol, glowRgb[0] * pulse, glowRgb[1] * pulse, glowRgb[2] * pulse, 0.65f)
        GLES30.glDrawArrays(GLES30.GL_LINE_STRIP, 0, CRT_VERTS)

        GLES30.glLineWidth(1.6f)
        GLES30.glUniform4f(crtLineUCol, coreRgb[0], coreRgb[1], coreRgb[2], 0.98f)
        GLES30.glDrawArrays(GLES30.GL_LINE_STRIP, 0, CRT_VERTS)

        GLES30.glDisableVertexAttribArray(crtLineAPos)
        GLES30.glDisableVertexAttribArray(crtLineABright)
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, 0)
        GLES30.glDisable(GLES30.GL_BLEND)
    }

    private fun drawForegroundOverlay(
        mode: Int,
        pal: ColorPalette.PaletteDef,
        metrics: AudioAnalyzer.FrameMetrics,
        bands64: FloatArray,
        tex: ByteArray,
        ambientDim: Float,
    ) {
        val aspect = screenH.toFloat() / screenW.toFloat()
        val glowRgb = if (pal.useOverride) pal.b else floatArrayOf(0.18f, 0.85f, 1.0f)
        val coreRgb = if (pal.useOverride) pal.c else floatArrayOf(0.90f, 0.97f, 1.0f)
        val pulse = (0.78f + 0.40f * metrics.beat) * ambientDim

        GLES30.glEnable(GLES30.GL_BLEND)
        GLES30.glBlendFunc(GLES30.GL_SRC_ALPHA, GLES30.GL_ONE)
        GLES30.glUseProgram(lineProg)
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, overlayVbo)
        GLES30.glEnableVertexAttribArray(lineAPos)

        fun uploadOverlay(floats: Int) {
            overlayBuf.position(0)
            val off = uploadToOverlayVbo(overlayBuf, floats * 4)
            GLES30.glVertexAttribPointer(lineAPos, 2, GLES30.GL_FLOAT, false, 0, off)
        }

        when (mode) {
            1 -> { // Triggered Scope across lower third
                val count = 128
                for (i in 0 until count) {
                    val frac = i.toFloat() / (count - 1)
                    val xIdx = (i * (AudioAnalyzer.TEX_WIDTH - 1)) / (count - 1)
                    val wl = ((tex[AudioAnalyzer.TEX_WIDTH + xIdx].toInt() and 0xFF) / 127.5f) - 1f
                    val wr = ((tex[AudioAnalyzer.TEX_WIDTH * 2 + xIdx].toInt() and 0xFF) / 127.5f) - 1f
                    overlayArr[i * 2] = -0.88f + frac * 1.76f
                    overlayArr[i * 2 + 1] = (-0.70f + 0.5f * (wl + wr) * 0.18f).coerceIn(-0.96f, -0.35f)
                }
                overlayBuf.clear()
                overlayBuf.put(overlayArr, 0, count * 2)
                uploadOverlay(count * 2)

                GLES30.glLineWidth(5.5f)
                GLES30.glUniform4f(lineUCol, glowRgb[0] * pulse, glowRgb[1] * pulse, glowRgb[2] * pulse, 0.45f * ambientDim)
                GLES30.glDrawArrays(GLES30.GL_LINE_STRIP, 0, count)

                GLES30.glLineWidth(2.0f)
                GLES30.glUniform4f(lineUCol, coreRgb[0], coreRgb[1], coreRgb[2], 0.92f * ambientDim)
                GLES30.glDrawArrays(GLES30.GL_LINE_STRIP, 0, count)
            }
            2 -> { // Minimal 64-bar bottom spectrum
                val bars = 64
                for (i in 0 until bars) {
                    val x = -0.90f + (i.toFloat() / (bars - 1)) * 1.80f
                    val h = (bands64[i] * 0.36f).coerceIn(0.01f, 0.42f)
                    overlayArr[i * 4 + 0] = x
                    overlayArr[i * 4 + 1] = -0.94f
                    overlayArr[i * 4 + 2] = x
                    overlayArr[i * 4 + 3] = -0.94f + h
                }
                overlayBuf.clear()
                overlayBuf.put(overlayArr, 0, bars * 4)
                uploadOverlay(bars * 4)

                GLES30.glLineWidth(6.0f)
                GLES30.glUniform4f(lineUCol, glowRgb[0] * pulse, glowRgb[1] * pulse, glowRgb[2] * pulse, 0.48f * ambientDim)
                GLES30.glDrawArrays(GLES30.GL_LINES, 0, bars * 2)

                GLES30.glLineWidth(2.4f)
                GLES30.glUniform4f(lineUCol, coreRgb[0], coreRgb[1], coreRgb[2], 0.92f * ambientDim)
                GLES30.glDrawArrays(GLES30.GL_LINES, 0, bars * 2)
            }
            3 -> { // Corner Mid-Side Goniometer + Stereo VU bars (bottom-right)
                val cx = 0.66f
                val cy = -0.68f
                val rad = 0.19f
                val gGuides = gGuidesScratch
                gGuides[0] = cx - rad * aspect; gGuides[1] = cy - rad; gGuides[2] = cx + rad * aspect; gGuides[3] = cy + rad
                gGuides[4] = cx - rad * aspect; gGuides[5] = cy + rad; gGuides[6] = cx + rad * aspect; gGuides[7] = cy - rad
                gGuides[8] = 0.87f; gGuides[9] = -0.88f; gGuides[10] = 0.87f; gGuides[11] = -0.48f
                gGuides[12] = 0.91f; gGuides[13] = -0.88f; gGuides[14] = 0.91f; gGuides[15] = -0.48f
                overlayBuf.clear()
                overlayBuf.put(gGuides, 0, gGuides.size)
                uploadOverlay(gGuides.size)
                GLES30.glLineWidth(1.2f)
                GLES30.glUniform4f(lineUCol, 0.35f, 0.55f, 0.72f, 0.35f * ambientDim)
                GLES30.glDrawArrays(GLES30.GL_LINES, 0, 8)

                // 64-pt goniometer trace
                val gCount = 64
                for (i in 0 until gCount) {
                    val xIdx = (i * (AudioAnalyzer.TEX_WIDTH - 1)) / (gCount - 1)
                    val wl = ((tex[AudioAnalyzer.TEX_WIDTH + xIdx].toInt() and 0xFF) / 127.5f) - 1f
                    val wr = ((tex[AudioAnalyzer.TEX_WIDTH * 2 + xIdx].toInt() and 0xFF) / 127.5f) - 1f
                    val side = (wl - wr) * 0.707f
                    val mid = (wl + wr) * 0.707f
                    overlayArr[i * 2] = (cx + side * rad * aspect).coerceIn(0.48f, 0.84f)
                    overlayArr[i * 2 + 1] = (cy + mid * rad).coerceIn(-0.90f, -0.46f)
                }
                overlayBuf.clear()
                overlayBuf.put(overlayArr, 0, gCount * 2)
                uploadOverlay(gCount * 2)

                GLES30.glLineWidth(3.8f)
                GLES30.glUniform4f(lineUCol, glowRgb[0] * pulse, glowRgb[1] * pulse, glowRgb[2] * pulse, 0.50f * ambientDim)
                GLES30.glDrawArrays(GLES30.GL_LINE_STRIP, 0, gCount)

                GLES30.glLineWidth(1.6f)
                GLES30.glUniform4f(lineUCol, coreRgb[0], coreRgb[1], coreRgb[2], 0.94f * ambientDim)
                GLES30.glDrawArrays(GLES30.GL_LINE_STRIP, 0, gCount)

                // Stereo VU bars + Peak ticks
                val hL = (metrics.rmsL * 1.35f).coerceIn(0.02f, 1f) * 0.40f
                val hR = (metrics.rmsR * 1.35f).coerceIn(0.02f, 1f) * 0.40f
                val pL = metrics.peakL.coerceIn(0f, 1f) * 0.40f
                val pR = metrics.peakR.coerceIn(0f, 1f) * 0.40f
                val vuLines = vuLinesScratch
                vuLines[0] = 0.87f; vuLines[1] = -0.88f; vuLines[2] = 0.87f; vuLines[3] = -0.88f + hL
                vuLines[4] = 0.91f; vuLines[5] = -0.88f; vuLines[6] = 0.91f; vuLines[7] = -0.88f + hR
                vuLines[8] = 0.858f; vuLines[9] = -0.88f + pL; vuLines[10] = 0.882f; vuLines[11] = -0.88f + pL
                vuLines[12] = 0.898f; vuLines[13] = -0.88f + pR; vuLines[14] = 0.922f; vuLines[15] = -0.88f + pR
                overlayBuf.clear()
                overlayBuf.put(vuLines, 0, vuLines.size)
                uploadOverlay(vuLines.size)
                GLES30.glLineWidth(5.0f)
                GLES30.glUniform4f(lineUCol, glowRgb[0], glowRgb[1], glowRgb[2], 0.92f * ambientDim)
                GLES30.glDrawArrays(GLES30.GL_LINES, 0, 8)
            }
            4 -> { // Melody Pitch Contour Ribbon + 4 crisp Stem Pulse Bars (Kick / Snare / Hat / Melody)
                val baseLines = baseLinesScratch
                baseLines[0] = -0.88f; baseLines[1] = -0.90f; baseLines[2] = 0.52f; baseLines[3] = -0.90f
                baseLines[4] = 0.62f; baseLines[5] = -0.90f; baseLines[6] = 0.62f; baseLines[7] = -0.54f
                baseLines[8] = 0.70f; baseLines[9] = -0.90f; baseLines[10] = 0.70f; baseLines[11] = -0.54f
                baseLines[12] = 0.78f; baseLines[13] = -0.90f; baseLines[14] = 0.78f; baseLines[15] = -0.54f
                baseLines[16] = 0.86f; baseLines[17] = -0.90f; baseLines[18] = 0.86f; baseLines[19] = -0.54f
                overlayBuf.clear()
                overlayBuf.put(baseLines, 0, baseLines.size)
                uploadOverlay(baseLines.size)
                GLES30.glLineWidth(1.4f)
                GLES30.glUniform4f(lineUCol, 0.35f, 0.55f, 0.72f, 0.32f * ambientDim)
                GLES30.glDrawArrays(GLES30.GL_LINES, 0, 10)

                // 64-frame pitch-tracking melody ribbon on bottom-left/center
                val mCount = 64
                for (i in 0 until mCount) {
                    val idx = (melHistIdx + i) and 63
                    val frac = i.toFloat() / (mCount - 1)
                    val p = melHistPitch[idx]
                    val s = melHistStr[idx]
                    overlayArr[i * 2] = -0.88f + frac * 1.40f
                    overlayArr[i * 2 + 1] = (-0.88f + (0.08f + p * 0.24f) * (0.25f + 0.75f * s)).coerceIn(-0.90f, -0.54f)
                }
                overlayBuf.clear()
                overlayBuf.put(overlayArr, 0, mCount * 2)
                uploadOverlay(mCount * 2)

                val melBoost = (0.65f + 0.65f * metrics.melodyOnset) * ambientDim
                GLES30.glLineWidth(5.5f)
                GLES30.glUniform4f(lineUCol, glowRgb[0] * melBoost, glowRgb[1] * melBoost, glowRgb[2] * melBoost, 0.52f * ambientDim)
                GLES30.glDrawArrays(GLES30.GL_LINE_STRIP, 0, mCount)

                GLES30.glLineWidth(2.2f)
                GLES30.glUniform4f(lineUCol, coreRgb[0], coreRgb[1], coreRgb[2], (0.50f + 0.50f * metrics.melodyStrength) * ambientDim)
                GLES30.glDrawArrays(GLES30.GL_LINE_STRIP, 0, mCount)

                // 4 vertical stem bars (Kick, Snare, Hi-Hat, Melody)
                val hKick = (metrics.kick * 0.36f).coerceIn(0.015f, 0.36f)
                val hSnare = (metrics.snare * 0.36f).coerceIn(0.015f, 0.36f)
                val hHat = (metrics.hihat * 0.36f).coerceIn(0.015f, 0.36f)
                val hMel = (metrics.melodyStrength * 0.36f).coerceIn(0.015f, 0.36f)
                val stemLines = stemLinesScratch
                stemLines[0] = 0.62f; stemLines[1] = -0.90f; stemLines[2] = 0.62f; stemLines[3] = -0.90f + hKick
                stemLines[4] = 0.70f; stemLines[5] = -0.90f; stemLines[6] = 0.70f; stemLines[7] = -0.90f + hSnare
                stemLines[8] = 0.78f; stemLines[9] = -0.90f; stemLines[10] = 0.78f; stemLines[11] = -0.90f + hHat
                stemLines[12] = 0.86f; stemLines[13] = -0.90f; stemLines[14] = 0.86f; stemLines[15] = -0.90f + hMel
                overlayBuf.clear()
                overlayBuf.put(stemLines, 0, stemLines.size)
                uploadOverlay(stemLines.size)
                GLES30.glLineWidth(7.5f)
                GLES30.glUniform4f(lineUCol, coreRgb[0], coreRgb[1], coreRgb[2], 0.92f * ambientDim)
                GLES30.glDrawArrays(GLES30.GL_LINES, 0, 8)
            }
            5 -> { // Live Sync Timeline Debug: 3s scrolling Kick (Red), Snare (Cyan), Melody Pitch (Gold), Rendered Motion (White)
                val bgLines = bgLinesScratch
                bgLines[0] = -0.90f; bgLines[1] = -0.92f; bgLines[2] = 0.90f; bgLines[3] = -0.92f
                bgLines[4] = -0.90f; bgLines[5] = -0.66f; bgLines[6] = 0.90f; bgLines[7] = -0.66f
                overlayBuf.clear()
                overlayBuf.put(bgLines, 0, 8)
                uploadOverlay(8)
                GLES30.glLineWidth(1.2f)
                GLES30.glUniform4f(lineUCol, 0.40f, 0.50f, 0.65f, 0.45f * ambientDim)
                GLES30.glDrawArrays(GLES30.GL_LINES, 0, 4)

                fun drawTl(arr: FloatArray, scale: Float, r: Float, g: Float, b: Float) {
                    for (i in 0 until TL_LEN) {
                        val idx = (tlIdx + i) % TL_LEN
                        overlayArr[i * 2] = -0.90f + (i.toFloat() / (TL_LEN - 1)) * 1.80f
                        overlayArr[i * 2 + 1] = (-0.92f + (arr[idx] * scale).coerceIn(0f, 1f) * 0.25f)
                    }
                    overlayBuf.clear()
                    overlayBuf.put(overlayArr, 0, TL_LEN * 2)
                    uploadOverlay(TL_LEN * 2)
                    GLES30.glLineWidth(2.4f)
                    GLES30.glUniform4f(lineUCol, r, g, b, 0.92f * ambientDim)
                    GLES30.glDrawArrays(GLES30.GL_LINE_STRIP, 0, TL_LEN)
                }

                drawTl(tlKick, 1.0f, 1.0f, 0.25f, 0.25f)
                drawTl(tlSnare, 1.0f, 0.20f, 0.90f, 1.0f)
                drawTl(tlMelP, 1.0f, 1.0f, 0.85f, 0.20f)
                drawTl(tlVisMot, 4.0f, 0.96f, 0.96f, 0.96f)
            }
        }

        GLES30.glDisableVertexAttribArray(lineAPos)
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, 0)
        GLES30.glDisable(GLES30.GL_BLEND)
    }

    private fun sampleVisualProbe(srcFbo: Int, srcW: Int, srcH: Int) {
        if (probeFbo == 0) return
        GLES30.glBindFramebuffer(GLES30.GL_READ_FRAMEBUFFER, srcFbo)
        GLES30.glBindFramebuffer(GLES30.GL_DRAW_FRAMEBUFFER, probeFbo)
        GLES30.glBlitFramebuffer(
            0, 0, srcW, srcH,
            0, 0, PROBE_W, PROBE_H,
            GLES30.GL_COLOR_BUFFER_BIT, GLES30.GL_LINEAR
        )

        // Enqueue asynchronous GPU read into current PBO (zero pipeline stall)
        val curIdx = probePboIdx
        val prevIdx = 1 - curIdx
        val byteCount = PROBE_W * PROBE_H * 4
        GLES30.glBindFramebuffer(GLES30.GL_READ_FRAMEBUFFER, probeFbo)
        GLES30.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, probePbo[curIdx])
        GLES30.glReadPixels(0, 0, PROBE_W, PROBE_H, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, 0)

        if (probePboPrimed) {
            GLES30.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, probePbo[prevIdx])
            val mapped = GLES30.glMapBufferRange(
                GLES30.GL_PIXEL_PACK_BUFFER, 0, byteCount, GLES30.GL_MAP_READ_BIT
            ) as? ByteBuffer
            if (mapped != null) {
                var lumaSum = 0f
                var lumaMax = 0f
                var motSum = 0f
                var wSum = 0f
                var wxSum = 0f
                var wySum = 0f
                val nPix = PROBE_W * PROBE_H
                for (y in 0 until PROBE_H) {
                    val ny = y.toFloat() / (PROBE_H - 1)
                    for (x in 0 until PROBE_W) {
                        val nx = (x.toFloat() / (PROBE_W - 1)) * 2f - 1f
                        val pIdx = y * PROBE_W + x
                        val bOff = pIdx * 4
                        val r = (mapped.get(bOff).toInt() and 0xFF) / 255f
                        val g = (mapped.get(bOff + 1).toInt() and 0xFF) / 255f
                        val b = (mapped.get(bOff + 2).toInt() and 0xFF) / 255f
                        val luma = 0.299f * r + 0.587f * g + 0.114f * b
                        lumaSum += luma
                        if (luma > lumaMax) lumaMax = luma

                        val prevOff = pIdx * 3
                        if (probeInitialized) {
                            motSum += (abs(r - prevProbeRgb[prevOff]) + abs(g - prevProbeRgb[prevOff + 1]) + abs(b - prevProbeRgb[prevOff + 2])) / 3f
                        }
                        prevProbeRgb[prevOff] = r
                        prevProbeRgb[prevOff + 1] = g
                        prevProbeRgb[prevOff + 2] = b

                        val w = luma * luma
                        wSum += w
                        wxSum += w * nx
                        wySum += w * ny
                    }
                }
                GLES30.glUnmapBuffer(GLES30.GL_PIXEL_PACK_BUFFER)

                val meanL = lumaSum / nPix
                visLumaMean = meanL
                visLumaPeak = lumaMax
                visMotion = if (probeInitialized) motSum / nPix else 0f
                visFlash = if (probeInitialized) max(0f, meanL - prevVisLumaMean) else 0f
                prevVisLumaMean = meanL
                if (wSum > 1e-4f) {
                    visCentroidX = (wxSum / wSum).coerceIn(-1f, 1f)
                    visCentroidY = (wySum / wSum).coerceIn(0f, 1f)
                } else {
                    visCentroidX = 0f
                    visCentroidY = 0.5f
                }
                probeInitialized = true
                ledMapper.updateScreenRgb16x9(prevProbeRgb)
            }
        }

        GLES30.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, 0)
        GLES30.glBindFramebuffer(GLES30.GL_READ_FRAMEBUFFER, 0)
        GLES30.glBindFramebuffer(GLES30.GL_DRAW_FRAMEBUFFER, 0)
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
        probePboIdx = prevIdx
        probePboPrimed = true
    }

    private fun recordTimelineSample(metrics: AudioAnalyzer.FrameMetrics) {
        if (overlayMode != 5) return
        tlKick[tlIdx] = metrics.kick
        tlSnare[tlIdx] = metrics.snare
        tlMelP[tlIdx] = metrics.melodyPitch * (0.15f + 0.85f * metrics.melodyStrength)
        tlVisMot[tlIdx] = visMotion
        tlIdx = (tlIdx + 1) % TL_LEN
    }

    private fun tickReactivityTrace(
        frameNs: Long,
        dtSec: Float,
        activePreset: Int,
        metrics: AudioAnalyzer.FrameMetrics,
    ) {
        val pend = tracePendingFile
        if (pend != null) {
            tracePendingFile = null
            try {
                traceWriter?.close()
            } catch (_: Exception) {}
            try {
                pend.parentFile?.mkdirs()
                val w = BufferedWriter(FileWriter(pend, false))
                w.write("wallMs,dtMs,preset,profile,src,demoPosSec,extPosSec,audioBufMs,rawRms,bass,mid,high,kick,snare,hat,beat,melPitch,melStr,melOnset,melPan,bpm,hype,visLuma,visPeak,visMotion,visFlash,visCx,visCy,subBass,chordChange,sectionDrop,downbeat,electronicScore\n")
                traceWriter = w
                traceStartNs = frameNs
                traceEndNs = frameNs + tracePendingSec * 1_000_000_000L
                traceFrames = 0
                traceFilePath = pend.absolutePath
                hasPendingTraceRow = false
                probePboPrimed = false
                probeInitialized = false
                isTracing = true
                Log.i("VinylVizTrace", "START sec=$tracePendingSec preset=$activePreset profile=$traceProfileName path=$traceFilePath")
            } catch (e: Exception) {
                Log.e("VinylVizTrace", "Failed to start trace: ${e.message}")
                isTracing = false
                traceWriter = null
            }
        }
        val w = traceWriter ?: return
        if (!isTracing) return

        val wallMs = (frameNs - traceStartNs) / 1e6
        val dtMs = dtSec * 1000f
        val srcClean = engine.activeSourceLabel.replace(',', ';')
        val profClean = traceProfileName.replace(',', ';')
        try {
            // sampleVisualProbe() maps PBO from frame N-1 on frame N, so pair frame N-1's metadata with it
            if (hasPendingTraceRow && probeInitialized) {
                w.write(
                    String.format(
                        Locale.US,
                        "%.2f,%.2f,%d,%s,%s,%.4f,%.4f,%.2f,%.4f,%.4f,%.4f,%.4f,%.4f,%.4f,%.4f,%.4f,%.4f,%.4f,%.4f,%.4f,%.2f,%.4f,%.4f,%.4f,%.4f,%.4f,%.4f,%.4f,%.4f,%.4f,%.4f,%.4f,%.4f\n",
                        pendWallMs, pendDtMs, pendPreset, profClean, pendSrc,
                        pendDemoSec, pendExtSec, pendBufMs, pendRawRms,
                        pendMetrics.bass, pendMetrics.mid, pendMetrics.high,
                        pendMetrics.kick, pendMetrics.snare, pendMetrics.hihat, pendMetrics.beat,
                        pendMetrics.melodyPitch, pendMetrics.melodyStrength, pendMetrics.melodyOnset, pendMetrics.melodyPan,
                        pendMetrics.bpm, pendMetrics.hype,
                        visLumaMean, visLumaPeak, visMotion, visFlash, visCentroidX, visCentroidY,
                        pendMetrics.subBass, pendMetrics.chordChange, pendMetrics.sectionDrop,
                        pendMetrics.downbeat, pendMetrics.electronicScore
                    )
                )
                traceFrames++
            }
            pendWallMs = wallMs
            pendDtMs = dtMs
            pendPreset = activePreset
            pendSrc = srcClean
            pendDemoSec = engine.demoTrackPosSec
            pendExtSec = engine.externalPlayedSec
            pendBufMs = engine.audioBufferLatencyMs
            pendRawRms = engine.analyzer.rawRmsLevel
            pendMetrics.copyFrom(metrics)
            hasPendingTraceRow = true
        } catch (e: Exception) {
            Log.e("VinylVizTrace", "Write error: ${e.message}")
        }

        if (frameNs >= traceEndNs) {
            isTracing = false
            hasPendingTraceRow = false
            try {
                w.flush()
                w.close()
            } catch (_: Exception) {}
            traceWriter = null
            Log.i("VinylVizTrace", "DONE frames=$traceFrames path=$traceFilePath")
        }
    }

    private fun tickBenchmark(nowNs: Long) {
        val elapsedNs = nowNs - benchPhaseStartNs
        val dtNs = nowNs - benchPrevFrameNs
        benchPrevFrameNs = nowNs

        val warmupNs = if (benchIdx == 0) 1_200_000_000L else 500_000_000L
        if (elapsedNs >= warmupNs && dtNs > 100_000L) {
            benchMeasureFrames++
            benchMeasureSumNs += dtNs
            if (dtNs < benchMinFrameNs) benchMinFrameNs = dtNs
            if (dtNs > benchMaxFrameNs) benchMaxFrameNs = dtNs
        }
        if (elapsedNs >= warmupNs + 3_000_000_000L) {
            val avgFps = if (benchMeasureSumNs > 0L) benchMeasureFrames * 1e9 / benchMeasureSumNs else 0.0
            val minFps = if (benchMaxFrameNs > 0L && benchMaxFrameNs < Long.MAX_VALUE) 1e9 / benchMaxFrameNs else 0.0
            val avgMs = if (benchMeasureFrames > 0) (benchMeasureSumNs / benchMeasureFrames) / 1e6 else 0.0
            val row = String.format(
                "%2d. %-28s avg=%.1f fps  min=%.1f fps  (%.2f ms)",
                benchIdx + 1, PRESET_NAMES[benchIdx], avgFps, minFps, avgMs
            )
            benchLines.add(row)
            Log.i("VinylVizBench", row)

            benchIdx++
            if (benchIdx >= PRESET_NAMES.size) {
                val report = benchLines.joinToString("\n")
                lastBenchmarkReport = report
                isBenchmarking = false
                presetIndex = benchSavedPreset
                autoCycle = benchSavedAutoCycle
                engine.mode = benchSavedMode
                benchOnDone?.invoke(report)
            } else {
                presetIndex = benchIdx
                benchPhaseStartNs = nowNs
                benchMeasureFrames = 0
                benchMeasureSumNs = 0L
                benchMinFrameNs = Long.MAX_VALUE
                benchMaxFrameNs = 0L
                benchOnProgress?.invoke("Benchmarking [${benchIdx + 1}/${PRESET_NAMES.size}] ${PRESET_NAMES[benchIdx]}...")
            }
        }
    }

    private fun updatePaletteLutIfNeeded(preset: Int, palIdx: Int, wmpSub: Int, pal: ColorPalette.PaletteDef) {
        if (preset == lastLutPreset && palIdx == lastLutPalIdx && wmpSub == lastLutWmpSub) return
        lastLutPreset = preset
        lastLutPalIdx = palIdx
        lastLutWmpSub = wmpSub

        val wrapRepeat = !pal.useOverride && when (preset) {
            2, 3, 4, 5, 11, 15, 16, 17, 18, 19, 20, 21, 22, 23, 24, 25, 26, 27, 28, 29, 30, 32, 33, 34 -> false
            else -> true
        }

        palByteBuf.clear()
        val hsvArr = FloatArray(3)
        fun smoothstep(e0: Float, e1: Float, x: Float): Float {
            val t = ((x - e0) / (e1 - e0)).coerceIn(0f, 1f)
            return t * t * (3f - 2f * t)
        }
        for (i in 0..255) {
            val t = i / 255f
            val r: Float
            val g: Float
            val b: Float
            if (pal.useOverride) {
                val c = ColorPalette.sampleRgb(pal, t)
                r = c[0]; g = c[1]; b = c[2]
            } else {
                when (preset) {
                    2 -> { // Bars & Waves: cyan -> magenta
                        r = 0.0f + (1.0f - 0.0f) * t
                        g = 0.85f + (0.25f - 0.85f) * t
                        b = 1.0f + (0.65f - 1.0f) * t
                    }
                    3 -> { // Fire Storm: dark red -> orange -> yellow
                        val m1 = smoothstep(0.15f, 0.65f, t)
                        val m2 = smoothstep(0.65f, 1.0f, t)
                        val r1 = 0.55f + (1.0f - 0.55f) * m1
                        val g1 = 0.04f + (0.45f - 0.04f) * m1
                        val b1 = 0.01f + (0.02f - 0.01f) * m1
                        r = r1 + (1.0f - r1) * m2
                        g = g1 + (0.95f - g1) * m2
                        b = b1 + (0.55f - b1) * m2
                    }
                    4 -> { // Ocean Mist: deep blue -> teal -> ice cyan
                        if (t < 0.5f) {
                            val u = t * 2f
                            r = 0.05f + (0.08f - 0.05f) * u
                            g = 0.45f + (0.85f - 0.45f) * u
                            b = 0.95f + (0.90f - 0.95f) * u
                        } else {
                            val u = (t - 0.5f) * 2f
                            r = 0.08f + (0.55f - 0.08f) * u
                            g = 0.85f + (0.95f - 0.85f) * u
                            b = 0.90f + (1.00f - 0.90f) * u
                        }
                    }
                    5 -> { // Phosphor CRT green
                        r = 0.05f + (0.65f - 0.05f) * t
                        g = 0.45f + (1.00f - 0.45f) * t
                        b = 0.25f + (0.85f - 0.25f) * t
                    }
                    11 -> { // Matrix emerald -> lime
                        r = 0.05f + (0.75f - 0.05f) * t
                        g = 0.95f + (1.00f - 0.95f) * t
                        b = 0.35f + (0.45f - 0.35f) * t
                    }
                    15 -> { // Locomotion White Dot Tunnel: crimson -> vermilion -> coral
                        if (t < 0.5f) {
                            val u = t * 2f
                            r = 0.76f + (0.90f - 0.76f) * u
                            g = 0.08f + (0.14f - 0.08f) * u
                            b = 0.07f + (0.11f - 0.07f) * u
                        } else {
                            val u = (t - 0.5f) * 2f
                            r = 0.90f + (1.00f - 0.90f) * u
                            g = 0.14f + (0.30f - 0.14f) * u
                            b = 0.11f + (0.20f - 0.11f) * u
                        }
                    }
                    16 -> { // Locomotion Amber Radial Blocks: deep ochre -> Y2K amber -> warm gold
                        if (t < 0.5f) {
                            val u = t * 2f
                            r = 0.36f + (0.95f - 0.36f) * u
                            g = 0.19f + (0.56f - 0.19f) * u
                            b = 0.05f + (0.20f - 0.05f) * u
                        } else {
                            val u = (t - 0.5f) * 2f
                            r = 0.95f + (1.00f - 0.95f) * u
                            g = 0.56f + (0.80f - 0.56f) * u
                            b = 0.20f + (0.44f - 0.20f) * u
                        }
                    }
                    17 -> { // Pulse Studio Analyzer: emerald -> amber -> crimson
                        if (t < 0.6f) {
                            val u = t / 0.6f
                            r = 0.08f + (0.98f - 0.08f) * u
                            g = 0.92f + (0.74f - 0.92f) * u
                            b = 0.48f + (0.14f - 0.48f) * u
                        } else {
                            val u = (t - 0.6f) / 0.4f
                            r = 0.98f + (1.00f - 0.98f) * u
                            g = 0.74f + (0.20f - 0.74f) * u
                            b = 0.14f + (0.26f - 0.14f) * u
                        }
                    }
                    18 -> { // GLava Radial Spectrum: deep cobalt -> electric cyan -> violet
                        if (t < 0.5f) {
                            val u = t * 2f
                            r = 0.08f + (0.06f - 0.08f) * u
                            g = 0.32f + (0.90f - 0.32f) * u
                            b = 0.94f + (1.00f - 0.94f) * u
                        } else {
                            val u = (t - 0.5f) * 2f
                            r = 0.06f + (0.86f - 0.06f) * u
                            g = 0.90f + (0.48f - 0.90f) * u
                            b = 1.00f
                        }
                    }
                    19 -> { // GLMViz Waterfall Magma: obsidian indigo -> crimson -> amber -> white
                        when {
                            t < 0.35f -> {
                                val u = t / 0.35f
                                r = 0.03f + (0.75f - 0.03f) * u
                                g = 0.02f + (0.10f - 0.02f) * u
                                b = 0.12f + (0.38f - 0.12f) * u
                            }
                            t < 0.72f -> {
                                val u = (t - 0.35f) / 0.37f
                                r = 0.75f + (1.00f - 0.75f) * u
                                g = 0.10f + (0.62f - 0.10f) * u
                                b = 0.38f + (0.08f - 0.38f) * u
                            }
                            else -> {
                                val u = (t - 0.72f) / 0.28f
                                r = 1.00f
                                g = 0.62f + (0.98f - 0.62f) * u
                                b = 0.08f + (0.88f - 0.08f) * u
                            }
                        }
                    }
                    20 -> { // CRT Vector Phosphor green
                        r = 0.04f + (0.75f - 0.04f) * t
                        g = 0.36f + (1.00f - 0.36f) * t
                        b = 0.14f + (0.88f - 0.14f) * t
                    }
                    21 -> { // Onset Rhythm World: synth magenta -> cyan -> gold
                        if (t < 0.5f) {
                            val u = t * 2f
                            r = 0.62f + (0.06f - 0.62f) * u
                            g = 0.08f + (0.90f - 0.08f) * u
                            b = 0.78f + (1.00f - 0.78f) * u
                        } else {
                            val u = (t - 0.5f) * 2f
                            r = 0.06f + (1.00f - 0.06f) * u
                            g = 0.90f + (0.92f - 0.90f) * u
                            b = 1.00f + (0.48f - 1.00f) * u
                        }
                    }
                    22 -> { // WhiteCap 3D Ridge: deep indigo -> electric cyan -> ice white
                        if (t < 0.5f) {
                            val u = t * 2f
                            r = 0.14f + (0.16f - 0.14f) * u
                            g = 0.12f + (0.82f - 0.12f) * u
                            b = 0.45f + (1.00f - 0.45f) * u
                        } else {
                            val u = (t - 0.5f) * 2f
                            r = 0.16f + (0.96f - 0.16f) * u
                            g = 0.82f + (0.98f - 0.82f) * u
                            b = 1.00f
                        }
                    }
                    23 -> { // G-Force FlowField: sapphire -> coral magenta -> bright gold
                        if (t < 0.5f) {
                            val u = t * 2f
                            r = 0.08f + (0.95f - 0.08f) * u
                            g = 0.36f + (0.28f - 0.36f) * u
                            b = 0.98f + (0.68f - 0.98f) * u
                        } else {
                            val u = (t - 0.5f) * 2f
                            r = 0.95f + (1.00f - 0.95f) * u
                            g = 0.28f + (0.90f - 0.28f) * u
                            b = 0.68f + (0.42f - 0.68f) * u
                        }
                    }
                    24 -> { // Cymatics Chladni: bronze -> warm gold -> ivory
                        if (t < 0.5f) {
                            val u = t * 2f
                            r = 0.42f + (0.92f - 0.42f) * u
                            g = 0.22f + (0.68f - 0.22f) * u
                            b = 0.08f + (0.24f - 0.08f) * u
                        } else {
                            val u = (t - 0.5f) * 2f
                            r = 0.92f + (1.00f - 0.92f) * u
                            g = 0.68f + (0.96f - 0.68f) * u
                            b = 0.24f + (0.82f - 0.24f) * u
                        }
                    }
                    25 -> { // Vinyl 33 1/3 RPM Platter: warm amber -> crimson -> cream
                        if (t < 0.5f) {
                            val u = t * 2f
                            r = 0.72f + (0.96f - 0.72f) * u
                            g = 0.16f + (0.58f - 0.16f) * u
                            b = 0.12f + (0.18f - 0.12f) * u
                        } else {
                            val u = (t - 0.5f) * 2f
                            r = 0.96f + (1.00f - 0.96f) * u
                            g = 0.58f + (0.92f - 0.58f) * u
                            b = 0.18f + (0.74f - 0.18f) * u
                        }
                    }
                    26 -> { // Stem Melody Constellation: midnight violet -> electric cyan -> solar gold
                        if (t < 0.5f) {
                            val u = t * 2f
                            r = 0.24f + (0.08f - 0.24f) * u
                            g = 0.10f + (0.86f - 0.10f) * u
                            b = 0.82f + (1.00f - 0.82f) * u
                        } else {
                            val u = (t - 0.5f) * 2f
                            r = 0.08f + (1.00f - 0.08f) * u
                            g = 0.86f + (0.92f - 0.86f) * u
                            b = 1.00f + (0.42f - 1.00f) * u
                        }
                    }
                    27 -> { // Stem 4-Instrument Stage: crimson kick -> cyan snare -> warm white melody
                        if (t < 0.5f) {
                            val u = t * 2f
                            r = 0.92f + (0.14f - 0.92f) * u
                            g = 0.16f + (0.88f - 0.16f) * u
                            b = 0.28f + (1.00f - 0.28f) * u
                        } else {
                            val u = (t - 0.5f) * 2f
                            r = 0.14f + (1.00f - 0.14f) * u
                            g = 0.88f + (0.96f - 0.88f) * u
                            b = 1.00f + (0.78f - 1.00f) * u
                        }
                    }
                    28 -> { // WMP Spikes & Amoeba: charcoal -> amber gold -> electric white
                        if (t < 0.55f) {
                            val u = t / 0.55f
                            r = 0.08f + (0.96f - 0.08f) * u
                            g = 0.10f + (0.68f - 0.10f) * u
                            b = 0.18f + (0.12f - 0.18f) * u
                        } else {
                            val u = (t - 0.55f) / 0.45f
                            r = 0.96f + (1.00f - 0.96f) * u
                            g = 0.68f + (0.96f - 0.68f) * u
                            b = 0.12f + (0.72f - 0.12f) * u
                        }
                    }
                    29 -> { // WMP Particle Sheet: XP magenta -> violet -> blue -> cyan
                        when {
                            t < 0.34f -> {
                                val u = t / 0.34f
                                r = 0.85f + (0.53f - 0.85f) * u
                                g = 0.25f + (0.28f - 0.25f) * u
                                b = 0.85f + (0.88f - 0.85f) * u
                            }
                            t < 0.68f -> {
                                val u = (t - 0.34f) / 0.34f
                                r = 0.53f + (0.23f - 0.53f) * u
                                g = 0.28f + (0.47f - 0.28f) * u
                                b = 0.88f + (0.90f - 0.88f) * u
                            }
                            else -> {
                                val u = (t - 0.68f) / 0.32f
                                r = 0.23f + (0.19f - 0.23f) * u
                                g = 0.47f + (0.82f - 0.47f) * u
                                b = 0.90f + (0.86f - 0.90f) * u
                            }
                        }
                    }
                    30 -> { // WMP Energy Bliss: abyss navy -> MCE cyan -> aurora gold
                        if (t < 0.65f) {
                            val u = t / 0.65f
                            r = 0.04f + (0.14f - 0.04f) * u
                            g = 0.18f + (0.84f - 0.18f) * u
                            b = 0.62f + (1.00f - 0.62f) * u
                        } else {
                            val u = (t - 0.65f) / 0.35f
                            r = 0.14f + (1.00f - 0.14f) * u
                            g = 0.84f + (0.96f - 0.84f) * u
                            b = 1.00f + (0.82f - 1.00f) * u
                        }
                    }
                    32 -> { // Classic GOOM Flow: deep crimson -> amber -> ice cyan
                        if (t < 0.55f) {
                            val u = t / 0.55f
                            r = 0.68f + (1.00f - 0.68f) * u
                            g = 0.06f + (0.58f - 0.06f) * u
                            b = 0.16f + (0.14f - 0.16f) * u
                        } else {
                            val u = (t - 0.55f) / 0.45f
                            r = 1.00f + (0.40f - 1.00f) * u
                            g = 0.58f + (0.94f - 0.58f) * u
                            b = 0.14f + (1.00f - 0.14f) * u
                        }
                    }
                    33 -> { // Winamp 2.x Analyzer: classic phosphor green -> yellow -> red
                        if (t < 0.58f) {
                            val u = t / 0.58f
                            r = 0.06f + (0.98f - 0.06f) * u
                            g = 0.86f + (0.94f - 0.86f) * u
                            b = 0.16f + (0.12f - 0.16f) * u
                        } else {
                            val u = (t - 0.58f) / 0.42f
                            r = 0.98f + (1.00f - 0.98f) * u
                            g = 0.94f + (0.16f - 0.94f) * u
                            b = 0.12f + (0.12f - 0.12f) * u
                        }
                    }
                    34 -> { // WMP Classic Suite: sample sub-preset's authentic hex palette
                        val stops = WMP_SUITE_PRESETS[wmpSub.mod(WMP_SUITE_PRESETS.size)].paletteHex
                        val scaled = t * (stops.size - 1)
                        val idx0 = scaled.toInt().coerceIn(0, stops.size - 2)
                        val frac = scaled - idx0
                        val c0 = stops[idx0]
                        val c1 = stops[idx0 + 1]
                        val r0 = ((c0 shr 16) and 0xFF) / 255f
                        val g0 = ((c0 shr 8) and 0xFF) / 255f
                        val b0 = (c0 and 0xFF) / 255f
                        val r1 = ((c1 shr 16) and 0xFF) / 255f
                        val g1 = ((c1 shr 8) and 0xFF) / 255f
                        val b1 = (c1 and 0xFF) / 255f
                        r = r0 + (r1 - r0) * frac
                        g = g0 + (g1 - g0) * frac
                        b = b0 + (b1 - b0) * frac
                    }
                    else -> { // HSV rainbow for GL_REPEAT LUT lookups
                        hsvArr[0] = t * 360f
                        hsvArr[1] = 0.90f
                        hsvArr[2] = 1.0f
                        val c = Color.HSVToColor(hsvArr)
                        r = Color.red(c) / 255f
                        g = Color.green(c) / 255f
                        b = Color.blue(c) / 255f
                    }
                }
            }
            palByteBuf.put((r * 255f).toInt().coerceIn(0, 255).toByte())
            palByteBuf.put((g * 255f).toInt().coerceIn(0, 255).toByte())
            palByteBuf.put((b * 255f).toInt().coerceIn(0, 255).toByte())
        }
        palByteBuf.flip()
        GLES30.glActiveTexture(GLES30.GL_TEXTURE2)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, palTex)
        GLES30.glTexParameteri(
            GLES30.GL_TEXTURE_2D,
            GLES30.GL_TEXTURE_WRAP_S,
            if (wrapRepeat) GLES30.GL_REPEAT else GLES30.GL_CLAMP_TO_EDGE
        )
        GLES30.glTexSubImage2D(GLES30.GL_TEXTURE_2D, 0, 0, 0, 256, 1, GLES30.GL_RGB, GLES30.GL_UNSIGNED_BYTE, palByteBuf)
    }

    private fun drawWarpMesh(posLoc: Int) {
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, meshVbo)
        GLES30.glBindBuffer(GLES30.GL_ELEMENT_ARRAY_BUFFER, meshIbo)
        GLES30.glEnableVertexAttribArray(posLoc)
        GLES30.glVertexAttribPointer(posLoc, 2, GLES30.GL_FLOAT, false, 0, 0)
        GLES30.glDrawElements(GLES30.GL_TRIANGLES, MESH_INDEX_COUNT, GLES30.GL_UNSIGNED_SHORT, 0)
        GLES30.glDisableVertexAttribArray(posLoc)
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, 0)
        GLES30.glBindBuffer(GLES30.GL_ELEMENT_ARRAY_BUFFER, 0)
    }

    private fun blitFboToScreen(
        srcFbo: Int,
        srcTex: Int,
        srcW: Int,
        srcH: Int,
        smoothMix: Float = 0f,
        ambientDim: Float = 1f,
        tintR: Float = 1f,
        tintG: Float = 1f,
        tintB: Float = 1f,
        zoom: Float = 1f,
        lift: Float = 0f,
    ) {
        val needCompose = smoothMix > 0.001f || ambientDim < 0.998f ||
            abs(tintR - 1f) > 0.008f || abs(tintB - 1f) > 0.008f ||
            zoom > 1.0005f || lift > 0.001f
        if (needCompose) {
            drawComposeBlitTex(srcTex, smoothMix, ambientDim, tintR, tintG, tintB, zoom, lift)
            return
        }
        if (useGlBlit) {
            if (!blitChecked) {
                while (GLES30.glGetError() != GLES30.GL_NO_ERROR) {}
            }
            GLES30.glBindFramebuffer(GLES30.GL_READ_FRAMEBUFFER, srcFbo)
            GLES30.glBindFramebuffer(GLES30.GL_DRAW_FRAMEBUFFER, 0)
            GLES30.glInvalidateFramebuffer(GLES30.GL_DRAW_FRAMEBUFFER, 1, invalidateDefaultColor, 0)
            val filter = if (srcW == screenW && srcH == screenH) GLES30.GL_NEAREST else GLES30.GL_LINEAR
            GLES30.glBlitFramebuffer(
                0, 0, srcW, srcH,
                0, 0, screenW, screenH,
                GLES30.GL_COLOR_BUFFER_BIT, filter
            )
            GLES30.glBindFramebuffer(GLES30.GL_READ_FRAMEBUFFER, 0)
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
            if (!blitChecked) {
                blitChecked = true
                if (GLES30.glGetError() != GLES30.GL_NO_ERROR) {
                    useGlBlit = false
                    blitMode = "quadBlit"
                    drawQuadBlitTex(srcTex)
                } else {
                    blitMode = "glBlit"
                }
            }
        } else {
            drawQuadBlitTex(srcTex)
        }
    }

    private fun drawComposeBlitTex(
        srcTex: Int,
        mixOld: Float,
        ambientDim: Float,
        tintR: Float,
        tintG: Float,
        tintB: Float,
        zoom: Float = 1f,
        lift: Float = 0f,
    ) {
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
        GLES30.glInvalidateFramebuffer(GLES30.GL_FRAMEBUFFER, 1, invalidateDefaultColor, 0)
        GLES30.glViewport(0, 0, screenW, screenH)
        GLES30.glUseProgram(composeProg)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, srcTex)
        GLES30.glUniform1i(compBlitUTex, 0)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE1)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, fboTex[2])
        GLES30.glUniform1i(compBlitUOldTex, 1)
        GLES30.glUniform1f(compBlitUMix, mixOld)
        GLES30.glUniform1f(compBlitUDim, ambientDim)
        GLES30.glUniform3f(compBlitUTint, tintR, tintG, tintB)
        if (compBlitUZoom >= 0) GLES30.glUniform1f(compBlitUZoom, zoom)
        if (compBlitULift >= 0) GLES30.glUniform1f(compBlitULift, lift)
        drawQuad(compBlitAPos)
    }

    private fun drawQuadBlitTex(srcTex: Int) {
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
        GLES30.glInvalidateFramebuffer(GLES30.GL_FRAMEBUFFER, 1, invalidateDefaultColor, 0)
        GLES30.glViewport(0, 0, screenW, screenH)
        GLES30.glUseProgram(blitProg)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, srcTex)
        GLES30.glUniform1i(blitUTex, 0)
        drawQuad(blitAPos)
    }

    private fun drawQuad(posLoc: Int) {
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, quadVbo)
        GLES30.glEnableVertexAttribArray(posLoc)
        GLES30.glVertexAttribPointer(posLoc, 2, GLES30.GL_FLOAT, false, 0, 0)
        GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)
        GLES30.glDisableVertexAttribArray(posLoc)
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, 0)
    }

    private fun buildFbFetchShader(src: String): String? {
        if (!src.contains("out vec4 fragColor;") || !src.contains("texture(uPrev, vPrevUv).rgb")) return null
        return src
            .replaceFirst("#version 300 es", "#version 300 es\n#extension GL_EXT_shader_framebuffer_fetch : require")
            .replaceFirst("out vec4 fragColor;", "inout vec4 fragColor;")
            .replace("texture(uPrev, vPrevUv).rgb", "fragColor.rgb")
    }

    private fun cacheFileFor(keySrc: String): File? {
        val dir = shaderCacheDir ?: return null
        val md = MessageDigest.getInstance("SHA-256")
        val bytes = md.digest("$glRendererStr|$glVersionStr|$keySrc".toByteArray(Charsets.UTF_8))
        val hex = StringBuilder(bytes.size * 2)
        for (b in bytes) {
            val v = b.toInt() and 0xFF
            hex.append(Character.forDigit(v ushr 4, 16))
            hex.append(Character.forDigit(v and 0x0F, 16))
        }
        return File(dir, "$hex.bin")
    }

    private fun loadCachedProgram(keySrc: String): Int {
        if (!canCacheProgramBinary) return 0
        val file = cacheFileFor(keySrc) ?: return 0
        if (!file.exists() || file.length() <= 4L) return 0
        return try {
            val raw = file.readBytes()
            val fmt = ((raw[0].toInt() and 0xFF) shl 24) or
                ((raw[1].toInt() and 0xFF) shl 16) or
                ((raw[2].toInt() and 0xFF) shl 8) or
                (raw[3].toInt() and 0xFF)
            val len = raw.size - 4
            val buf = ByteBuffer.allocateDirect(len).order(ByteOrder.nativeOrder())
            buf.put(raw, 4, len).position(0)
            val p = GLES30.glCreateProgram()
            GLES30.glProgramBinary(p, fmt, buf, len)
            val status = IntArray(1)
            GLES30.glGetProgramiv(p, GLES30.GL_LINK_STATUS, status, 0)
            if (status[0] == GLES30.GL_TRUE) {
                shaderCacheHits++
                p
            } else {
                GLES30.glDeleteProgram(p)
                file.delete()
                0
            }
        } catch (_: Exception) {
            file.delete()
            0
        }
    }

    private fun saveCachedProgram(prog: Int, keySrc: String) {
        if (!canCacheProgramBinary) return
        val file = cacheFileFor(keySrc) ?: return
        try {
            val lenArr = IntArray(1)
            GLES30.glGetProgramiv(prog, GLES30.GL_PROGRAM_BINARY_LENGTH, lenArr, 0)
            val len = lenArr[0]
            if (len <= 0) return
            val buf = ByteBuffer.allocateDirect(len).order(ByteOrder.nativeOrder())
            val outLen = IntArray(1)
            val fmtArr = IntArray(1)
            GLES30.glGetProgramBinary(prog, len, outLen, 0, fmtArr, 0, buf)
            val actualLen = outLen[0]
            if (actualLen <= 0 || actualLen > len) return
            val out = ByteArray(4 + actualLen)
            val fmt = fmtArr[0]
            out[0] = (fmt ushr 24).toByte()
            out[1] = (fmt ushr 16).toByte()
            out[2] = (fmt ushr 8).toByte()
            out[3] = fmt.toByte()
            buf.position(0)
            buf.get(out, 4, actualLen)
            file.writeBytes(out)
        } catch (_: Exception) {
        }
    }

    private fun compileShader(type: Int, src: String): Int {
        val id = GLES30.glCreateShader(type)
        GLES30.glShaderSource(id, src)
        GLES30.glCompileShader(id)
        val status = IntArray(1)
        GLES30.glGetShaderiv(id, GLES30.GL_COMPILE_STATUS, status, 0)
        if (status[0] == 0) {
            throw RuntimeException("Shader compile error: ${GLES30.glGetShaderInfoLog(id)}")
        }
        return id
    }

    private fun linkProgram(vs: String, fs: String): Int {
        shaderCacheTotal++
        val keySrc = "$vs\n$fs"
        val cached = loadCachedProgram(keySrc)
        if (cached != 0) return cached

        val v = compileShader(GLES30.GL_VERTEX_SHADER, vs)
        val f = compileShader(GLES30.GL_FRAGMENT_SHADER, fs)
        val p = GLES30.glCreateProgram()
        GLES30.glAttachShader(p, v)
        GLES30.glAttachShader(p, f)
        if (canCacheProgramBinary) {
            GLES30.glProgramParameteri(p, GLES30.GL_PROGRAM_BINARY_RETRIEVABLE_HINT, GLES30.GL_TRUE)
        }
        GLES30.glLinkProgram(p)
        GLES30.glDeleteShader(v)
        GLES30.glDeleteShader(f)
        val status = IntArray(1)
        GLES30.glGetProgramiv(p, GLES30.GL_LINK_STATUS, status, 0)
        if (status[0] == 0) {
            val err = GLES30.glGetProgramInfoLog(p)
            GLES30.glDeleteProgram(p)
            throw RuntimeException("Program link error: $err")
        }
        if (canCacheProgramBinary) saveCachedProgram(p, keySrc)
        return p
    }
}

private const val VS_QUAD = """#version 300 es
in vec2 aPos;
out highp vec2 vUv;
void main() {
    vUv = aPos * 0.5 + 0.5;
    gl_Position = vec4(aPos, 0.0, 1.0);
}
"""

private const val FS_BLIT = """#version 300 es
precision mediump float;
in highp vec2 vUv;
uniform sampler2D uTex;
out vec4 fragColor;
void main() {
    fragColor = texture(uTex, vUv);
}
"""

private const val FS_COMPOSE = """#version 300 es
precision mediump float;
in highp vec2 vUv;
uniform sampler2D uTex;
uniform sampler2D uOldTex;
uniform float uMix;
uniform float uDim;
uniform vec3 uTint;
uniform float uZoom;
uniform float uLift;
out vec4 fragColor;
void main() {
    vec2 uv = (vUv - 0.5) / max(uZoom, 1.0) + 0.5;
    vec3 col = texture(uTex, uv).rgb;
    if (uMix > 0.001) {
        vec3 oldCol = texture(uOldTex, vUv).rgb;
        col = mix(col, oldCol, uMix);
    }
    fragColor = vec4(col * (uTint * (1.0 + uLift)) * uDim, 1.0);
}
"""

private const val VS_LINE = """#version 300 es
in vec2 aPos;
void main() {
    gl_Position = vec4(aPos, 0.0, 1.0);
}
"""

private const val FS_LINE = """#version 300 es
precision mediump float;
uniform vec4 uColor;
out vec4 fragColor;
void main() {
    fragColor = uColor;
}
"""

private const val VS_CRT_LINE = """#version 300 es
in vec2 aPos;
in float aBright;
out float vBright;
void main() {
    vBright = aBright;
    gl_Position = vec4(aPos, 0.0, 1.0);
}
"""

private const val FS_CRT_LINE = """#version 300 es
precision mediump float;
in float vBright;
uniform vec4 uColor;
out vec4 fragColor;
void main() {
    fragColor = vec4(uColor.rgb, uColor.a * vBright);
}
"""

private const val CS_PARTICLES = """#version 310 es
layout(local_size_x = 64) in;
struct Particle {
    vec4 posVel; // xy = norm pos (-1..1), zw = vel
    vec4 meta;   // x = hue, y = size, z = life, w = band
};
layout(std430, binding = 0) buffer Particles {
    Particle p[];
};
uniform sampler2D uAudio;
uniform float uTime;
uniform float uDt;
uniform float uBass;
uniform float uHigh;
uniform float uBeat;
uniform vec4 uOnsets;
uniform vec4 uMelody;
uniform vec4 uStruct;

void main() {
    uint idx = gl_GlobalInvocationID.x;
    Particle pt = p[idx];
    vec2 pos = pt.posVel.xy;
    vec2 vel = pt.posVel.zw;

    float r = max(length(pos), 0.02);
    vec2 dir = pos / r;
    vec2 tang = vec2(-dir.y, dir.x);

    float spec = textureLod(uAudio, vec2(pt.meta.w, 0.16), 0.0).r;
    float swirl = (0.35 + uBass * 0.85 + uStruct.x * 0.45 + spec * 0.9 + uOnsets.y * 2.2 + uStruct.z * 1.8) / (0.35 + r);
    vec2 mTarget = vec2(uMelody.w * 0.72, mix(-0.62, 0.65, uMelody.x));
    vec2 toMel = mTarget - pos;
    float dMel = max(length(toMel), 0.04);
    vec2 melPull = (toMel / dMel) * exp(-dMel * 2.5) * uMelody.y * (1.6 + 0.8 * uStruct.w);
    vec2 acc = tang * swirl - pos * (0.32 - 0.65 * uOnsets.x - 0.45 * uStruct.z) + dir * (spec * 0.35 + uOnsets.x * 1.45 + uStruct.z * 1.65) + melPull;

    vel = vel * 0.92 + acc * uDt;
    pos += vel * uDt;

    if (length(pos) > 1.35 || pt.meta.z > 1.0) {
        float a = float(idx) * 2.3999632 + uTime * 0.9;
        float rad = 0.03 + 0.18 * fract(float(idx) * 0.6180339);
        pos = vec2(cos(a), sin(a)) * rad;
        vel = vec2(-sin(a), cos(a)) * (0.15 + 0.35 * spec);
        pt.meta.z = 0.0;
    } else {
        pt.meta.z += uDt * (0.09 + 0.12 * uHigh + 0.08 * uOnsets.z);
    }

    pt.posVel = vec4(pos, vel);
    p[idx] = pt;
}
"""

private const val VS_PARTICLE = """#version 300 es
precision mediump float;
in vec4 aPosVel;
in vec4 aMeta;
uniform float uResY;
uniform float uAspect;
uniform float uBeat;
uniform vec4 uOnsets;
uniform vec4 uMelody;
uniform vec4 uStruct;
uniform vec3 uPalA;
uniform vec3 uPalB;
uniform vec3 uPalC;
uniform float uPalMix;
out vec4 vColor;

vec3 hsv(float h, float s, float v) {
    vec3 p = abs(fract(vec3(h) + vec3(1.0, 2.0/3.0, 1.0/3.0)) * 6.0 - 3.0);
    return v * mix(vec3(1.0), clamp(p - 1.0, 0.0, 1.0), s);
}
vec3 pal(float t) {
    float x = clamp(t, 0.0, 1.0);
    return x < 0.5 ? mix(uPalA, uPalB, x * 2.0) : mix(uPalB, uPalC, (x - 0.5) * 2.0);
}

void main() {
    vec2 screenPos = vec2(aPosVel.x * uAspect, aPosVel.y);
    gl_Position = vec4(screenPos, 0.0, 1.0);
    float speed = length(aPosVel.zw);
    vec2 mTarget = vec2(uMelody.w * 0.72, mix(-0.62, 0.65, uMelody.x));
    float melNear = exp(-length(aPosVel.xy - mTarget) * 4.5) * (0.4 + 0.8 * uMelody.y + 0.6 * uMelody.z + 0.4 * uStruct.w);
    gl_PointSize = clamp(aMeta.y * (0.65 + speed * 0.6 + uOnsets.x * 0.95 + uStruct.z * 0.85 + melNear * 0.75), 2.0, 14.0) * (uResY / 720.0);
    vec3 nativeCol = hsv(fract(aMeta.x + length(aPosVel.xy) * 0.25 + uOnsets.y * 0.15 + uStruct.y * 0.22), 0.88, 1.0);
    vec3 finalCol = mix(nativeCol, pal(aMeta.w) * 1.15, uPalMix);
    finalCol = mix(finalCol, vec3(0.85, 0.98, 1.0), clamp(uOnsets.y * 0.55 + uStruct.z * 0.50 + melNear * 0.35, 0.0, 0.85));
    float alpha = (0.22 + 0.38 * sin(aMeta.z * 3.14159)) * (0.45 + 0.95 * uOnsets.x + 0.55 * uOnsets.y + uStruct.z * 0.70 + melNear * 0.65);
    vColor = vec4(finalCol, clamp(alpha, 0.08, 1.0));
}
"""

private const val FS_PARTICLE = """#version 300 es
precision mediump float;
in vec4 vColor;
out vec4 fragColor;
void main() {
    vec2 d = gl_PointCoord - 0.5;
    float r2 = dot(d, d);
    if (r2 > 0.25) discard;
    float glow = exp(-r2 * 14.0);
    fragColor = vec4(vColor.rgb * glow, vColor.a * glow);
}
"""

private const val VS_WARP = """#version 300 es
precision mediump float;
in vec2 aPos;
uniform vec2 uRes;
uniform highp float uTime;
uniform float uBass;
uniform float uMid;
uniform float uHigh;
uniform float uBeat;
uniform vec4 uStruct;
uniform int uWarpMode;
uniform float uWarpZoom;
uniform float uWarpParam;
out highp vec2 vUv;
out highp vec2 vPrevUv;
out mediump vec2 vFlow;

void main() {
    highp vec2 uv = aPos * 0.5 + 0.5;
    vUv = uv;
    vFlow = vec2(0.0);
    highp vec2 p = uv - 0.5;
    if (uWarpMode == 0) {
        float zoom = 0.994 - 0.014 * uStruct.x - 0.044 * uBeat - 0.022 * uStruct.z;
        float rot = 0.008 * sin(uTime * 0.6) + 0.014 * (uHigh - uBass) + 0.016 * uStruct.y;
        float c = cos(rot), s = sin(rot);
        vPrevUv = vec2(c * p.x - s * p.y, s * p.x + c * p.y) * zoom + 0.5
                + vec2(sin(p.y * 8.0 + uTime) * 0.0012, cos(p.x * 8.0 - uTime) * 0.0012);
    } else if (uWarpMode == 1) {
        vPrevUv = p * (uWarpZoom - 0.012 * uStruct.z) + 0.5;
    } else if (uWarpMode == 2) {
        vPrevUv = vec2(uv.x, uv.y + uWarpZoom);
    } else if (uWarpMode == 3) {
        float n = sin(uv.x * 24.0 + uTime * 3.0) * cos(uv.y * 14.0 - uTime * 4.5);
        vPrevUv = vec2(uv.x + n * 0.004 * (0.5 + uBass), uv.y - 0.008 - 0.006 * uBass);
    } else if (uWarpMode == 4) {
        vPrevUv = vec2(uv.x - p.y * 0.003, uv.y + p.x * 0.002) * 0.992 + 0.004;
    } else if (uWarpMode == 7) {
        vec2 pa = p * vec2(uRes.x / uRes.y, 1.0);
        float t = uTime * 0.55;
        vec2 q = vec2(
            sin(pa.y * 4.2 + t + uBass * 1.6) + cos(pa.x * 3.4 - t),
            cos(pa.x * 4.0 - t + uMid * 1.6) - sin(pa.y * 3.1 + t)
        ) * 0.55;
        vFlow = q;
        vPrevUv = uv + (q - pa) * 0.005;
    } else if (uWarpMode == 8) {
        float r = length(p);
        float swirl = 0.015 * sin(r * 10.0 - uTime * 1.4);
        float zoom = 0.992 - 0.012 * uBass - 0.040 * uBeat;
        float c = cos(swirl), s = sin(swirl);
        vPrevUv = vec2(p.x * c - p.y * s, p.x * s + p.y * c) * zoom + 0.5;
    } else if (uWarpMode == 9) {
        float c = cos(uWarpParam), s = sin(uWarpParam);
        vPrevUv = vec2(c * p.x - s * p.y, s * p.x + c * p.y) * uWarpZoom + 0.5;
    } else if (uWarpMode == 15) {
        highp vec2 suv = p * vec2(uRes.x / uRes.y, 1.0);
        float cr = cos(uWarpParam), sr = sin(uWarpParam);
        suv = vec2(cr * suv.x - sr * suv.y, sr * suv.x + cr * suv.y);
        highp vec2 vanish = vec2(sin(uTime * 0.62) * 0.24, cos(uTime * 0.49) * 0.17);
        highp vec2 midSway = vec2(cos(uTime * 0.38) * 0.09, sin(uTime * 0.31) * 0.07);
        highp vec2 delta = suv - vanish;
        highp float w = 2.4 * dot(delta, delta);
        highp float edgeBlend = w / (1.0 + w);
        highp float bell = edgeBlend * (1.0 - edgeBlend) * 4.0;
        vPrevUv = delta + vanish * edgeBlend + midSway * bell;
    } else {
        vPrevUv = uv;
    }
    gl_Position = vec4(aPos, 0.0, 1.0);
}
"""

private const val COMMON_HEADER = """#version 300 es
precision mediump float;
in highp vec2 vUv;
in highp vec2 vPrevUv;
in mediump vec2 vFlow;
uniform sampler2D uAudio;
uniform sampler2D uPrev;
uniform sampler2D uPalTex;
uniform sampler2D uSpecHist;
uniform vec2 uRes;
uniform highp float uTime;
uniform float uBass;
uniform float uMid;
uniform float uHigh;
uniform float uBeat;
uniform float uPalMix;
uniform float uHistRow;
uniform vec4 uVuData;
uniform vec4 uOnsets;
uniform vec4 uMood;
uniform vec4 uMelody;
uniform float uMelodyOrb;
uniform vec4 uRhythm;
uniform vec4 uStruct;
out vec4 fragColor;

float fft(float x) { return texture(uAudio, vec2(clamp(x, 0.0, 1.0), 0.16)).r; }
float waveL(float x) { return texture(uAudio, vec2(clamp(x, 0.0, 1.0), 0.50)).r - 0.5; }
float waveR(float x) { return texture(uAudio, vec2(clamp(x, 0.0, 1.0), 0.83)).r - 0.5; }
float vocalGlow() { return clamp(uRhythm.z * 0.95 + uRhythm.w * 0.65, 0.0, 1.5); }
float downbeatFlash() { return clamp(uRhythm.y + uStruct.z * 0.85, 0.0, 1.5); }
float subBass() { return uStruct.x; }
float chordShift() { return uStruct.y; }
float dropPulse() { return uStruct.z; }
float melodyVel() { return uStruct.w; }
vec3 palCol(float hNative, float tPal, float lum) {
    float shift = uStruct.y * 0.14;
    float x = uPalMix > 0.5 ? clamp(tPal + shift * 0.5, 0.0, 1.0) : (hNative + shift);
    return texture(uPalTex, vec2(x, 0.5)).rgb * (lum * (1.0 + 0.28 * uStruct.z));
}
vec3 melodyOrb(vec2 p, vec3 tint) {
    if (uMelodyOrb < 0.5) return vec3(0.0);
    vec2 mPos = vec2(uMelody.w * 0.56, mix(-0.32, 0.34, uMelody.x));
    float md = length(p - mPos);
    float core = exp(-md * 11.0) * (0.04 + 0.95 * uMelody.y + 0.70 * uMelody.z + 0.35 * uStruct.w);
    float hot = exp(-md * 28.0) * (0.08 + 1.25 * uMelody.y + 0.70 * uMelody.z);
    float ringR = 0.040 + 0.15 * (1.0 - uMelody.z);
    float ring = smoothstep(0.015, 0.0, abs(md - ringR)) * (uMelody.z + 0.45 * uStruct.w) * 1.35;
    return tint * (core + hot + ring);
}
"""

private val PRESET_SHADERS = arrayOf(
    // 0: MilkDrop Plasma Warp (Kick ring + Snare flash + Hero Melody star)
    COMMON_HEADER + """
void main() {
    vec2 p = (vUv - 0.5) * vec2(uRes.x / uRes.y, 1.0);
    float r = length(vUv - 0.5);
    vec3 prevCol = texture(uPrev, vPrevUv).rgb * 0.72;

    float kick = uOnsets.x;
    float snare = uOnsets.y;
    float voc = vocalGlow();
    float w = waveL(vUv.x) * (0.34 + kick * 0.56);
    float w2 = waveR(vUv.x) * (0.32 + uMid * 0.35 + snare * 0.25 + voc * 0.22);
    float glow1 = (0.0034 / (abs(vUv.y - 0.5 - w) + 0.0020)) * (0.38 + 1.25 * kick + 0.45 * downbeatFlash());
    float glow2 = (0.0036 / (abs(vUv.y - 0.5 - w2) + 0.0020)) * (0.35 + 0.95 * snare + 0.95 * voc);
    float ring = smoothstep(0.022 + 0.016 * kick, 0.0, abs(r - (0.14 + 0.22 * (1.0 - kick)))) * (kick + 0.55 * downbeatFlash()) * 1.55;
    float snareFlash = smoothstep(0.016, 0.0, abs(p.y)) * snare * exp(-abs(p.x) * 1.6) * 1.35;

    float palScale = mix(1.0, 1.15, uPalMix);
    vec3 c1 = palCol(0.82 + 0.15 * sin(uTime * 0.4 + vUv.x * 2.0), vUv.x, palScale);
    vec3 c2 = palCol(0.48 + 0.15 * cos(uTime * 0.3 - vUv.x * 2.0), 1.0 - vUv.x, palScale);
    vec3 rc = palCol(fract(uMood.w + 0.1), 0.5 + 0.5 * uMelody.x, 1.25);
    vec3 mel = melodyOrb(p, palCol(fract(0.84 + uMelody.x * 0.2), clamp(0.6 + 0.4 * uMelody.x, 0.0, 1.0), 1.25));
    vec3 ink = c1 * glow1 * 0.70 + c2 * (glow2 * 0.65 + snareFlash) + rc * ring + mel;
    fragColor = vec4(clamp(prevCol + ink * 0.78, 0.0, 1.0), 1.0);
}
""",
    // 1: WMP Alchemy Nebula (branchless D6 dihedral fold + Kick bloom + Snare diamond + Melody core)
    COMMON_HEADER + """
void main() {
    vec2 p = (vUv - 0.5) * vec2(uRes.x / uRes.y, 1.0);
    float r = length(p);
    float ca = cos(uTime * 0.16), sa = sin(uTime * 0.16);
    vec2 k = abs(vec2(ca * p.x - sa * p.y, sa * p.x + ca * p.y));
    const vec2 n30 = vec2(0.5, -0.8660254);
    k -= 2.0 * min(0.0, dot(k, n30)) * n30;
    k.y = abs(k.y);

    float kick = uOnsets.x;
    float snare = uOnsets.y;
    float voc = vocalGlow();
    float f1 = fft(clamp(r * 0.8, 0.0, 1.0));
    float v1 = sin(k.x * 7.0 + uTime * 1.1 + kick * 2.8) + cos(k.y * 8.0 - uTime * 0.8 + uMid * 2.2 + voc * 1.4);
    float v2 = sin((k.x + k.y) * 5.5 - uTime * 1.2 + f1 * 5.5);
    float val = 0.5 + 0.5 * sin(v1 + v2);

    float lum = 0.08 + 0.42 * f1 + 1.15 * kick * kick + exp(-r * 6.5) * voc * 0.65;
    float diamond = smoothstep(0.016, 0.0, abs(k.x + k.y * 0.6 - (0.30 + 0.12 * snare))) * (snare + 0.45 * downbeatFlash()) * 1.45;
    vec3 col = palCol(0.68 + val * 0.35 + uMood.w * 0.25 + uHigh * 0.15, val, lum * mix(1.0, 1.2, uPalMix))
             + palCol(0.45, 0.75, 1.2) * diamond
             + melodyOrb(p, palCol(fract(0.85 + uMelody.x * 0.2), clamp(0.65 + 0.35 * uMelody.x, 0.0, 1.0), 1.3));
    vec3 prevCol = texture(uPrev, vPrevUv).rgb * 0.68;
    fragColor = vec4(clamp(max(prevCol, col * 0.75) + col * 0.35, 0.0, 1.0), 1.0);
}
""",
    // 2: WMP Bars & Waves (Kick bar slam + Snare wave flash + floating Melody cursor)
    COMMON_HEADER + """
void main() {
    vec2 p = (vUv - 0.5) * vec2(uRes.x / uRes.y, 1.0);
    vec3 prevCol = texture(uPrev, vPrevUv).rgb * 0.68;
    float kick = uOnsets.x;
    float snare = uOnsets.y;
    float bands = 32.0;
    float bx = floor(vUv.x * bands) / bands;
    float inBar = fract(vUv.x * bands);
    float maskX = step(0.14, inBar) * step(inBar, 0.86);
    float amp = fft(bx + 0.015) * (0.64 + 0.16 * kick) + 0.015;

    float yBase = 0.12;
    float barMask = step(yBase, vUv.y) * step(vUv.y, yBase + amp) * maskX;
    float seg = step(0.18, fract((vUv.y - yBase) * 48.0));
    float grad = clamp((vUv.y - yBase) / 0.68, 0.0, 1.0);
    vec3 barCol = palCol(grad, grad, 0.65 + 0.65 * kick);

    float floorPulse = smoothstep(0.016, 0.0, abs(vUv.y - yBase)) * (0.08 + 1.45 * kick + 0.50 * downbeatFlash());
    float voc = vocalGlow();
    float wY = 0.78 + waveL(vUv.x) * (0.18 + 0.14 * snare + 0.12 * voc);
    float waveGlow = (0.0032 / (abs(vUv.y - wY) + 0.0018)) * (0.35 + 1.15 * snare + 0.90 * voc);
    vec3 wCol = mix(vec3(0.25, 0.95, 1.0), palCol(vUv.x, vUv.x, 1.2), uPalMix);
    vec3 mel = melodyOrb(p, palCol(0.88, clamp(0.65 + 0.35 * uMelody.x, 0.0, 1.0), 1.3));
    vec3 col = prevCol * 0.52 + barCol * barMask * seg + barCol * floorPulse + wCol * waveGlow + mel;
    fragColor = vec4(clamp(col, 0.0, 1.0), 1.0);
}
""",
    // 3: WMP Fire Storm (MIT now-playing XP feathered striations + Kick roar + Snare ember + Melody fireball)
    COMMON_HEADER + """
void main() {
    vec2 p = (vUv - 0.5) * vec2(uRes.x / uRes.y, 1.0);
    vec3 prevCol = texture(uPrev, vPrevUv).rgb * 0.70;
    float kick = uOnsets.x;
    float snare = uOnsets.y;
    float voc = vocalGlow();

    float spec = fft(abs(vUv.x - 0.5) * 2.0);
    float colPx = floor(vUv.x * 240.0);
    float colHash = fract(sin(colPx * 0.713 + floor(uTime * 18.0) * 0.19) * 257.3);
    float w = abs(waveL(vUv.x)) * (0.18 + 0.36 * kick);
    float h = clamp(0.06 + spec * 0.46 + w + kick * 0.28 + voc * 0.12, 0.03, 0.92);
    float fill = smoothstep(h + 0.02, h - 0.06, vUv.y);
    float reach = h + colHash * (0.06 + 0.30 * spec + 0.16 * snare + 0.12 * voc);
    float feather = smoothstep(reach + 0.02, h, vUv.y) * (1.0 - fill) * (0.45 + 0.55 * colHash);
    float tongue = 0.5 + 0.5 * sin(vUv.x * 34.0 + uTime * 5.0 + sin(vUv.y * 12.0 - uTime * 7.0));
    float heat = clamp(fill * (0.28 + 0.72 * tongue) + feather * 0.85 + kick * 0.75 * (1.0 - vUv.y) + voc * 0.45 * fill, 0.0, 1.0);

    vec3 fireCol = palCol(heat, heat, mix(0.95, heat * 1.45, uPalMix));
    vec3 ember = palCol(0.95, 0.95, 1.35) * snare * exp(-abs(vUv.y - 0.45) * 6.0) * (0.4 + 0.6 * tongue);
    vec3 mel = melodyOrb(p, vec3(1.0, 0.94, 0.72));
    fragColor = vec4(clamp(max(prevCol * 0.84, fireCol * 0.90) + ember + mel, 0.0, 1.0), 1.0);
}
""",
    // 4: WMP Ocean Mist (XP per-column feathered silhouette + Kick swell + Snare horizon lightning + Melody orb)
    COMMON_HEADER + """
void main() {
    highp vec2 uv = vUv;
    vec2 p = (uv - 0.5) * vec2(uRes.x / uRes.y, 1.0);
    vec3 prevCol = texture(uPrev, vPrevUv).rgb * 0.68;
    float kick = uOnsets.x;
    float snare = uOnsets.y;
    float voc = vocalGlow();

    float spec = fft(clamp(pow(max(uv.x, 0.001), 1.15), 0.0, 1.0));
    float colPx = floor(uv.x * 260.0);
    float colHash = fract(sin(colPx * 0.831 + uTime * 0.15) * 257.3);
    float silH = clamp(0.08 + spec * 0.46 + 0.22 * kick, 0.04, 0.88);
    float silFill = smoothstep(silH + 0.02, silH - 0.05, uv.y) * (0.14 + 0.62 * kick);
    float silFeather = smoothstep(silH + colHash * (0.08 + 0.28 * spec), silH, uv.y) * (0.35 + 0.65 * colHash) * (0.22 + 0.80 * snare);

    float y0 = 0.24 + 0.10 * sin(uv.x * 5.0 + uTime * 0.9) + waveL(uv.x) * (0.14 + kick * 0.30);
    float y1 = 0.50 + 0.12 * cos(uv.x * 7.0 - uTime * 1.1) + waveR(uv.x) * (0.14 + snare * 0.24 + voc * 0.18);
    float y2 = 0.74 + 0.08 * sin(uv.x * 9.0 + uTime * 1.4) + (fft(uv.x) - 0.3) * 0.16;

    float g0 = (0.0038 / (abs(uv.y - y0) + 0.0026)) * (0.30 + 1.25 * kick + 0.45 * downbeatFlash());
    float g1 = (0.0040 / (abs(uv.y - y1) + 0.0026)) * (0.30 + 1.05 * snare + 0.95 * voc);
    float g2 = (0.0030 / (abs(uv.y - y2) + 0.0026)) * (0.25 + 1.05 * uOnsets.z);

    vec3 mist = palCol(0.05, 0.15, 1.05) * (g0 * 0.60 + silFill)
              + palCol(0.50, 0.55, 1.15) * (g1 * 0.60 + silFeather * 0.65)
              + palCol(0.95, 0.90, 1.25) * (g2 * 0.50 + silFeather * 0.35);
    vec3 mel = melodyOrb(p, palCol(0.75, clamp(0.6 + 0.4 * uMelody.x, 0.0, 1.0), 1.3));
    fragColor = vec4(clamp(prevCol + mist + mel, 0.0, 1.0), 1.0);
}
""",
    // 5: WMP Phosphor Scope (background feedback + graticule + Kick/Snare bloom + Melody pitch pip)
    COMMON_HEADER + """
void main() {
    vec2 aspect = vec2(uRes.x / uRes.y, 1.0);
    vec2 uv = (vUv - 0.5) * aspect;
    vec3 prevCol = texture(uPrev, vPrevUv).rgb * 0.78;
    float kick = uOnsets.x;
    float snare = uOnsets.y;

    vec2 grid = abs(fract(uv * 5.0 + 0.5) - 0.5);
    float gLine = smoothstep(0.025, 0.0, min(grid.x, grid.y)) * (0.05 + 0.08 * snare);
    vec3 bg = mix(vec3(0.0, gLine * 0.7, gLine * 0.35), palCol(0.2, 0.2, gLine * 2.0), uPalMix);
    bg += palCol(0.15, 0.25, 0.35) * exp(-length(uv) * 7.0) * kick * kick;

    float barDist = abs(vUv.y - 0.1 - waveL(vUv.x) * 0.14);
    vec3 waveBar = mix(vec3(0.1, 0.95, 0.55), palCol(vUv.x, vUv.x, 1.1), uPalMix) * (0.0020 / (barDist + 0.0016)) * 0.42;
    vec3 mel = melodyOrb(uv, mix(vec3(0.5, 1.0, 0.78), palCol(0.8, 0.85, 1.1), uPalMix)) * 0.55;
    fragColor = vec4(clamp(max(prevCol, bg) + waveBar + mel, 0.0, 1.0), 1.0);
}
""",
    // 6: WMP Battery Kaleidoscope (branchless D10 fold + Kick pulse + Snare facets + Melody prism star)
    COMMON_HEADER + """
void main() {
    vec2 p = (vUv - 0.5) * vec2(uRes.x / uRes.y, 1.0);
    float r = length(p);
    float ca = cos(uTime * 0.22), sa = sin(uTime * 0.22);
    vec2 q = abs(vec2(ca * p.x - sa * p.y, sa * p.x + ca * p.y));
    const vec2 n54 = vec2(0.8090170, -0.5877853);
    const vec2 n18 = vec2(0.3090170, -0.9510565);
    q -= 2.0 * min(0.0, dot(q, n54)) * n54;
    q -= 2.0 * min(0.0, dot(q, n18)) * n18;
    q.y = abs(q.y);

    float kick = uOnsets.x;
    float snare = uOnsets.y;
    float voc = vocalGlow();
    float cell = sin(q.x * 18.0 - uTime * 2.0) * cos(q.y * 18.0 + uTime * 1.5);
    float ring = smoothstep(0.036, 0.0, abs(fract(r * 4.2 - uTime * 0.45 - kick * 0.45) - 0.5) - 0.08);
    float spec = fft(clamp(r * 1.1, 0.0, 1.0));
    float energy = clamp((0.5 + 0.5 * cell) * (0.12 + spec * 0.85) + ring * (0.10 + 1.25 * kick) + exp(-r * 6.0) * voc * 0.65, 0.0, 1.25);
    float facet = smoothstep(0.015, 0.0, abs(q.y - (0.12 + 0.14 * snare))) * (snare + 0.45 * downbeatFlash()) * 1.35;

    vec3 col = palCol(r * 0.7 + (q.y / max(r, 0.01)) * 1.5 - uTime * 0.08, fract(r * 1.3 + cell * 0.3), energy * mix(1.0, 1.25, uPalMix))
             + palCol(0.55, 0.80, 1.25) * facet
             + melodyOrb(p, palCol(fract(0.85 + uMelody.x * 0.2), clamp(0.65 + 0.35 * uMelody.x, 0.0, 1.0), 1.3));
    vec3 prevCol = texture(uPrev, vPrevUv).rgb * 0.68;
    fragColor = vec4(clamp(max(prevCol * 0.88, col * 0.75) + col * 0.35, 0.0, 1.0), 1.0);
}
""",
    // 7: WMP Ambience Liquid (step-1 flow offloaded to VS_WARP + Kick/Snare caustic + Melody droplet)
    COMMON_HEADER + """
void main() {
    vec2 p = (vUv - 0.5) * vec2(uRes.x / uRes.y, 1.0);
    float kick = uOnsets.x;
    float snare = uOnsets.y;
    float t = uTime * 0.50;
    vec2 q = vec2(
        sin(vFlow.y * 3.0 + t) + cos(vFlow.x * 2.6 - t),
        cos(vFlow.x * 3.2 - t) - sin(vFlow.y * 2.5 + t)
    ) * 0.55;
    float d = length(q);
    float f = fft(clamp(d * 0.7, 0.0, 1.0));
    float voc = vocalGlow();
    float lum = clamp(0.08 + 0.36 * (1.0 - smoothstep(0.1, 1.2, d)) + f * 0.48 + kick * 1.05 + voc * 0.55, 0.0, 1.25);
    float caustic = smoothstep(0.06, 0.0, abs(d - (0.35 + 0.25 * snare))) * (snare + 0.50 * downbeatFlash()) * 1.30;
    vec3 col = palCol(0.55 + q.x * 0.35 + uMood.w * 0.25, clamp(d * 0.8, 0.0, 1.0), lum * mix(1.0, 1.2, uPalMix))
             + palCol(0.85, 0.85, 1.2) * caustic
             + melodyOrb(p, palCol(0.92, clamp(0.6 + 0.4 * uMelody.x, 0.0, 1.0), 1.3));
    vec3 prevCol = texture(uPrev, vPrevUv).rgb * 0.70;
    fragColor = vec4(clamp(max(prevCol * 0.86, col * 0.65) + col * 0.35, 0.0, 1.0), 1.0);
}
""",
    // 8: Winamp Geiss Classic (swirl warp + Kick outer shock ring + Snare stereo flash + Melody comet)
    COMMON_HEADER + """
void main() {
    vec2 p = (vUv - 0.5) * vec2(uRes.x / uRes.y, 1.0);
    vec2 pd = vUv - 0.5;
    float r = length(pd);
    float a = atan(pd.y, pd.x);
    vec3 prevCol = texture(uPrev, vPrevUv).rgb * 0.78;

    float kick = uOnsets.x;
    float snare = uOnsets.y;
    float voc = vocalGlow();
    float angNorm = fract(a / 6.2831853 + 0.5);
    float waveR0 = 0.20 + waveL(angNorm) * (0.24 + 0.36 * kick);
    float glow = (0.0042 / (abs(r - waveR0) + 0.0024)) * (0.40 + 1.25 * kick + 0.55 * downbeatFlash());
    float waveGlow = (0.0030 / (abs(vUv.y - 0.5 - waveR(vUv.x) * (0.28 + 0.14 * voc)) + 0.0020)) * (0.35 + 1.05 * snare + 0.90 * voc);
    float kickRing = smoothstep(0.016, 0.0, abs(r - (0.12 + 0.22 * (1.0 - kick)))) * kick * 1.30;

    float lum = mix(1.0, 1.15, uPalMix);
    vec3 ink = palCol(angNorm + uTime * 0.1, angNorm, lum) * (glow * 0.70 + kickRing)
             + palCol(uTime * 0.25 + 0.5, vUv.x, mix(1.0, 1.15, uPalMix)) * waveGlow * 0.75
             + melodyOrb(p, palCol(fract(0.86 + uMelody.x * 0.2), clamp(0.65 + 0.35 * uMelody.x, 0.0, 1.0), 1.3));
    fragColor = vec4(clamp(prevCol + ink * 0.75, 0.0, 1.0), 1.0);
}
""",
    // 9: Winamp AVS 3D Knot (rotation warp + Kick core halo + Snare strobe + Melody star)
    COMMON_HEADER + """
void main() {
    vec2 p = (vUv - 0.5) * vec2(uRes.x / uRes.y, 1.0);
    vec2 pd = vUv - 0.5;
    vec3 prevCol = texture(uPrev, vPrevUv).rgb * 0.76;
    float lp = length(pd);
    float kick = uOnsets.x;
    float snare = uOnsets.y;
    float aura = smoothstep(0.45, 0.04, lp) * fft(lp) * (0.04 + 0.30 * kick + 0.35 * vocalGlow());
    float kickRing = smoothstep(0.016, 0.0, abs(lp - (0.14 + 0.22 * (1.0 - kick)))) * (kick + 0.50 * downbeatFlash()) * 1.15;
    float snareCross = smoothstep(0.012, 0.0, min(abs(p.x), abs(p.y))) * smoothstep(0.45, 0.0, length(p)) * snare * 1.25;
    vec3 bg = palCol(uTime * 0.08, lp * 1.8, 1.0) * (aura + kickRing)
            + palCol(0.55, 0.8, 1.2) * snareCross
            + melodyOrb(p, palCol(fract(0.84 + uMelody.x * 0.2), 0.85, 1.25));
    fragColor = vec4(clamp(prevCol + bg, 0.0, 1.0), 1.0);
}
""",
    // 10: Winamp MilkDrop Mandala (Chebyshev 8-petal star + Kick bloom + Snare starburst + Melody jewel)
    COMMON_HEADER + """
void main() {
    vec2 p = (vUv - 0.5) * vec2(uRes.x / uRes.y, 1.0);
    float r = length(p);
    vec2 v = p / max(r, 0.0001);
    float a = atan(p.y, p.x);
    float c2 = v.x * v.x - v.y * v.y;
    float s2 = 2.0 * v.x * v.y;
    float c4 = c2 * c2 - s2 * s2;
    float s4 = 2.0 * c2 * s2;
    float s8 = 2.0 * c4 * s4;
    float c8 = c4 * c4 - s4 * s4;

    float kick = uOnsets.x;
    float snare = uOnsets.y;
    float petals = (s8 * cos(uTime * 1.1) + c8 * sin(uTime * 1.1)) * 0.08 * (0.4 + 1.1 * kick);
    float spec = fft(clamp(r * 0.9, 0.0, 1.0));
    float ring1 = smoothstep(0.024, 0.0, abs(r - (0.20 + petals + spec * 0.18 + kick * 0.06))) * (0.30 + 1.20 * kick + 0.65 * vocalGlow());
    float ring2 = smoothstep(0.020, 0.0, abs(r - (0.40 - petals + waveL(fract(a / 6.283)) * 0.12))) * (0.25 + 1.15 * snare + 0.45 * downbeatFlash());
    float cx = abs(c4 * cos(uTime * 0.7) + s4 * sin(uTime * 0.7));
    float cx2 = cx * cx;
    float cx4 = cx2 * cx2;
    float star = (cx4 * cx4) * smoothstep(0.55, 0.05, r) * (0.12 + 1.30 * kick + 0.60 * vocalGlow());

    vec3 ink = palCol(a / 6.283 + uTime * 0.08, clamp(r * 1.4, 0.0, 1.0), mix(1.0, 1.2, uPalMix))
             * (ring1 + ring2 + star)
             + melodyOrb(p, palCol(0.88, clamp(0.6 + 0.4 * uMelody.x, 0.0, 1.0), 1.3));
    vec3 prevCol = texture(uPrev, vPrevUv).rgb * 0.74;
    fragColor = vec4(clamp(prevCol + ink * 0.75, 0.0, 1.0), 1.0);
}
""",
    // 11: Winamp AVS Matrix Spectrum (Crisp emerald pulse + Kick surge + Snare scanline + Melody glyph beacon)
    COMMON_HEADER + """
void main() {
    highp vec2 uv = vUv;
    vec2 p = (uv - 0.5) * vec2(uRes.x / uRes.y, 1.0);
    vec3 prevCol = texture(uPrev, vPrevUv).rgb * 0.72;
    float kick = uOnsets.x;
    float snare = uOnsets.y;
    float cols = 40.0;
    float cx = floor(uv.x * cols) / cols;
    float inCol = fract(uv.x * cols);
    float amp = fft(cx + 0.01);
    float rain = fract(uv.y * 12.0 + uTime * (1.0 + amp * 2.2) + sin(cx * 31.0));
    float bar = step(uv.y, 0.08 + amp * 0.82) * step(0.18, inCol) * step(inCol, 0.82);
    float cell = step(0.25, fract(uv.y * 28.0));
    float lum = bar * cell * (0.20 + 0.55 * (1.0 - rain) + 1.05 * kick + 0.55 * vocalGlow() * (1.0 - abs(uv.x - 0.5)));
    float scan = smoothstep(0.016, 0.0, abs(uv.y - (0.35 + 0.30 * uMood.z))) * (snare + 0.45 * downbeatFlash()) * 1.45;

    vec3 col = palCol(amp, clamp(amp + cx * 0.25, 0.0, 1.0), lum * mix(1.0, 1.25, uPalMix))
             + vec3(0.75, 1.0, 0.88) * scan
             + melodyOrb(p, palCol(0.85, clamp(0.65 + 0.35 * uMelody.x, 0.0, 1.0), 1.3));
    fragColor = vec4(clamp(prevCol * 0.65 + col, 0.0, 1.0), 1.0);
}
""",
    // 12: MilkDrop Hyperspace Tunnel (Warp punch on Kick + rib strobe on Snare + lead starship beacon on Melody)
    COMMON_HEADER + """
void main() {
    vec2 p = (vUv - 0.5) * vec2(uRes.x / uRes.y, 1.0);
    float r = max(length(p), 0.015);
    float a = atan(p.y, p.x);
    float kick = uOnsets.x;
    float snare = uOnsets.y;
    float z = 0.35 / r + uTime * (1.1 + 1.8 * kick);
    float u = fract(a / 6.2831853 + 0.5 + 0.06 * sin(z * 0.6));
    float spec = fft(abs(u - 0.5) * 2.0);
    float grid = abs(fract(z * 1.5) - 0.5);
    float spoke = abs(fract(u * 16.0) - 0.5);
    float line = smoothstep(0.055, 0.0, min(grid, spoke));
    float strobe = smoothstep(0.04, 0.0, grid) * snare * 1.35;
    float mask = (line + spec * 0.55 + strobe) * smoothstep(0.01, 0.28, r);
    vec3 tunnelCol = palCol(z * 0.08 + 0.55 + uHigh * 0.2, fract(z * 0.12), mix(1.0, 1.18, uPalMix)) * mask;
    vec3 vocHorizon = palCol(0.88, 0.85, 1.3) * exp(-r * 6.5) * vocalGlow() * 0.85;
    vec3 mel = melodyOrb(p, palCol(0.90, clamp(0.65 + 0.35 * uMelody.x, 0.0, 1.0), 1.3));
    vec3 prevCol = texture(uPrev, vPrevUv).rgb * 0.66;
    fragColor = vec4(clamp(prevCol * 0.42 + tunnelCol * (0.28 + 1.25 * kick + 0.45 * downbeatFlash()) + vocHorizon + mel, 0.0, 1.0), 1.0);
}
""",
    // 13: Vinyl Groove Radial (Spinning LP center + Kick shockwave + Snare rim + Melody groove arc)
    COMMON_HEADER + """
void main() {
    vec2 p = (vUv - 0.5) * vec2(uRes.x / uRes.y, 1.0);
    float r = length(p);
    float a = atan(p.y, p.x);
    float normA = fract(a / 6.2831853 + 0.5);
    float spec = fft(abs(normA - 0.5) * 2.0);
    float kick = uOnsets.x;
    float snare = uOnsets.y;

    vec3 col = vec3(0.012, 0.010, 0.020);
    if (r < 0.28) {
        float groove = 0.5 + 0.5 * sin(r * 280.0);
        float sh = max(0.0, cos(a * 2.0 - uTime * 1.8));
        float sh2 = sh * sh;
        float sheen = (sh2 * sh2 * sh) * 0.22;
        col = vec3(0.04 + groove * 0.04 + sheen);
        if (r < 0.095) {
            float lblAng = a - uTime * 2.2;
            float stripe = step(0.0, sin(lblAng * 2.0)) * 0.15;
            vec3 lbl = mix(vec3(0.95, 0.38 + stripe, 0.12), palCol(0.5 + 0.5 * sin(lblAng), 0.5 + 0.5 * sin(lblAng), 1.0), uPalMix);
            col = lbl * (0.55 + 0.75 * kick);
        }
        if (r < 0.016) col = vec3(0.02);
    } else {
        float outerR = 0.29 + spec * 0.28 + kick * 0.05;
        float bar = smoothstep(0.012, 0.0, r - outerR) * step(0.285, r);
        float ray = 0.5 + 0.5 * cos(normA * 64.0 * 6.28318);
        vec3 barCol = palCol(0.04 + spec * 0.32 + uMood.w * 0.2, clamp(spec, 0.0, 1.0), 0.55 + 0.85 * kick);
        col += barCol * bar * (0.50 + 0.50 * smoothstep(0.2, 0.8, ray));
        float shock = smoothstep(0.018, 0.0, abs(r - (0.30 + (1.0 - kick) * 0.22))) * kick * 1.45;
        float snareRim = smoothstep(0.012, 0.0, abs(r - 0.285)) * snare * 1.35;
        col += mix(vec3(0.0, 0.9, 1.0), palCol(0.9, 0.9, 1.2), uPalMix) * (shock + snareRim);
    }
    col += melodyOrb(p, palCol(0.88, clamp(0.6 + 0.4 * uMelody.x, 0.0, 1.0), 1.25));
    vec3 prevCol = texture(uPrev, vPrevUv).rgb * 0.65;
    fragColor = vec4(clamp(max(col, prevCol * 0.75), 0.0, 1.0), 1.0);
}
""",
    // 14: GLES 3.2 Compute Galaxy backdrop vortex (Kick supernova core + Snare cyan rim + Melody star)
    COMMON_HEADER + """
void main() {
    vec2 p = (vUv - 0.5) * vec2(uRes.x / uRes.y, 1.0);
    float r = length(vUv - 0.5);
    vec3 prevCol = texture(uPrev, vPrevUv).rgb * 0.74;
    float kick = uOnsets.x;
    float snare = uOnsets.y;
    float core = exp(-r * (8.5 - 4.0 * kick)) * (0.06 + 1.15 * kick);
    float rim = smoothstep(0.022, 0.0, abs(r - (0.24 + 0.12 * snare))) * snare * 0.85;
    vec3 nebula = palCol(uTime * 0.05 + r, r * 2.0, core * mix(1.0, 1.35, uPalMix))
                + palCol(0.48, 0.65, 1.2) * rim
                + melodyOrb(p, palCol(0.88, clamp(0.6 + 0.4 * uMelody.x, 0.0, 1.0), 1.15));
    fragColor = vec4(clamp(prevCol + nebula * 0.60, 0.0, 1.0), 1.0);
}
""",
    // 15: Locomotion White Dot Tunnel (Iconic white tube + vermilion dots + Kick slam + Snare pop + Melody dot)
    COMMON_HEADER + """
void main() {
    highp vec2 p = vPrevUv;
    vec2 ps = (vUv - 0.5) * vec2(uRes.x / uRes.y, 1.0);
    float r = max(length(p), 0.04);
    float d = 1.0 / r;
    float kick = uOnsets.x;
    float snare = uOnsets.y;
    highp float z = d * 0.85 + uTime * 2.45;
    float ang = atan(p.y, p.x);
    float uAng = fract(ang / 6.2831853 + 0.5);
    float twist = uAng * 3.0 + 0.14 * sin(z * 0.12 - uTime * 0.35);

    float rowSpec = fft(0.15 + 0.28 * mod(floor(twist), 3.0));
    float du = (fract(twist) - 0.5) * 2.22;
    float dz = (fract(z * 1.05) - 0.5) * 0.95;
    float stretch = 1.0 + kick * 1.65 + uBass * 0.25;
    float dotR = length(vec2(du * (1.0 + 0.26 * kick), dz / stretch));
    float dotSize = 0.13 + 0.045 * rowSpec + 0.08 * kick;
    float aa = 0.024 + d * 0.004;
    float dotMask = 1.0 - smoothstep(dotSize - aa, dotSize + aa, dotR);

    float shade = 0.88 + 0.07 * clamp(p.y * d, -1.0, 1.0) + 0.10 * snare;
    vec3 whiteWall = vec3(0.92, 0.94, 0.89) * shade;
    vec3 wallCol = mix(whiteWall, mix(vec3(0.95, 0.96, 0.93), palCol(0.08, 0.08, 0.45), 0.14), uPalMix);
    vec3 dotCol = palCol(0.42 + 0.45 * kick + 0.15 * snare + 0.10 * downbeatFlash(), 0.50 + 0.45 * rowSpec, 0.90 + 0.45 * kick + 0.35 * vocalGlow());

    float fog = clamp((d - 6.0) / 11.0, 0.0, 1.0);
    vec3 hazeCol = mix(vec3(0.94, 0.96, 0.92), wallCol, 0.5);
    vec3 col = mix(wallCol, dotCol, dotMask * (1.0 - fog * 0.80));
    col = mix(col, hazeCol, fog);
    vec2 mPos = vec2(uMelody.w * 0.45, mix(-0.28, 0.30, uMelody.x));
    float md = length(ps - mPos);
    float melSpot = exp(-md * 14.0) * (uMelody.y * 0.55 + uMelody.z * 0.55);
    col = mix(col, palCol(0.05, 0.95, 1.25), clamp(melSpot, 0.0, 0.75));
    fragColor = vec4(clamp(col, 0.0, 1.0), 1.0);
}
""",
    // 16: Locomotion Amber Radial Blocks (Black curved tube + amber blocks + Kick density + Snare rim + Melody flare)
    COMMON_HEADER + """
uniform float uWarpZoom;
void main() {
    highp vec2 p = vPrevUv;
    vec2 ps = (vUv - 0.5) * vec2(uRes.x / uRes.y, 1.0);
    float r = max(length(p), 0.04);
    float d = 1.0 / r;
    float kick = uOnsets.x;
    float snare = uOnsets.y;
    highp float z = d * 0.90 + uTime * 2.15;
    float ang = atan(p.y, p.x);
    float uAng = fract(ang / 6.2831853 + 0.5);
    float colPos = uAng * 32.0;
    float segU = floor(colPos);
    float fx = fract(colPos);

    highp float zCoord = z * uWarpZoom;
    float segZ = mod(floor(zCoord), 64.0);
    float fz = fract(zCoord);

    // FP16-safe zero-trig hash
    vec2 h2 = fract(vec2(segU * 0.1031, segZ * 0.1371));
    h2 += dot(h2, h2.yx + 1.919);
    float h = fract((h2.x + h2.y) * h2.x);

    float band = fft(abs(uAng - 0.5) * 2.0);
    float activeBlock = step(0.24 - 0.14 * band - 0.20 * kick, h);

    float aa = 0.025 + d * 0.005;
    float gapU = 0.12;
    float gapZ = 0.10 + 0.06 * fract(h * 7.13);
    float boxU = smoothstep(gapU - aa, gapU + aa, fx) * smoothstep(gapU - aa, gapU + aa, 1.0 - fx);
    float boxZ = smoothstep(gapZ - aa, gapZ + aa, fz) * smoothstep(gapZ - aa, gapZ + aa, 1.0 - fz);
    float mask = activeBlock * boxU * boxZ;

    float shade = 0.40 + 0.30 * band + 0.95 * kick + 0.55 * snare + 0.35 * vocalGlow();
    vec3 blockCol = palCol(0.35 + 0.50 * h + 0.20 * band, 0.45 + 0.50 * h, shade);
    vec3 blackBg = vec3(0.012, 0.010, 0.008);
    vec3 fogCore = palCol(0.22, 0.22, 0.22 + 0.70 * kick + 0.55 * vocalGlow());

    float fog = clamp((d - 5.5) / 10.5, 0.0, 1.0);
    vec3 col = mix(blackBg, blockCol, mask * (1.0 - fog * 0.68));
    col = mix(col, fogCore, fog);
    col += melodyOrb(ps, palCol(0.90, 0.95, 1.2)) * 0.85;
    fragColor = vec4(clamp(col, 0.0, 1.0), 1.0);
}
""",
    // 17: Pulse Studio Analyzer (MiniMeters 3-pane pro deck with 4-stem K/S/H/M strips + Melody spectrum cursor)
    COMMON_HEADER + """
void main() {
    vec2 uv = vUv;
    vec3 bg = vec3(0.020, 0.030, 0.055);
    vec3 col = bg;
    float aspect = uRes.x / uRes.y;

    float divY = smoothstep(0.004, 0.0, abs(uv.y - 0.42));
    float divX = smoothstep(0.003, 0.0, abs(uv.x - 0.50)) * step(0.42, uv.y);
    col += vec3(0.14, 0.22, 0.34) * (divY + divX);

    if (uv.y > 0.42) {
        if (uv.x < 0.50) {
            vec2 g = (uv - vec2(0.255, 0.69)) * vec2(aspect, 1.0);
            float r = length(g);
            float ring1 = smoothstep(0.004, 0.0, abs(r - 0.20));
            float ring2 = smoothstep(0.003, 0.0, abs(r - 0.11));
            float diag1 = smoothstep(0.003, 0.0, abs(g.x - g.y)) * step(r, 0.20);
            float diag2 = smoothstep(0.003, 0.0, abs(g.x + g.y)) * step(r, 0.20);
            float crossH = smoothstep(0.0025, 0.0, abs(g.y)) * step(r, 0.20);
            float crossV = smoothstep(0.0025, 0.0, abs(g.x)) * step(r, 0.20);
            col += vec3(0.08, 0.26, 0.22) * (ring1 + ring2 * 0.6 + (diag1 + diag2) * 0.55 + (crossH + crossV) * 0.35);
            col += palCol(0.32, 0.5, 0.25) * smoothstep(0.21, 0.0, r) * (0.20 + uOnsets.x * 0.85);
        } else {
            float px = (uv.x - 0.53) / 0.43;
            float py = (uv.y - 0.46) / 0.48;
            if (px >= 0.0 && px <= 1.0 && py >= 0.0 && py <= 1.0) {
                float seg = smoothstep(0.06, 0.16, fract(px * 36.0));
                if (py > 0.72) {
                    float lvl = clamp(uVuData.x * 1.35, 0.0, 1.0);
                    float pk = clamp(uVuData.z * 1.35, 0.0, 1.0);
                    float fill = step(px, lvl) * seg;
                    float pip = step(abs(px - pk), 0.015);
                    col += palCol(px, px, 0.10) * seg + palCol(px, px, 1.0) * (fill * 0.95 + pip);
                } else if (py > 0.48 && py < 0.66) {
                    float lvl = clamp(uVuData.y * 1.35, 0.0, 1.0);
                    float pk = clamp(uVuData.w * 1.35, 0.0, 1.0);
                    float fill = step(px, lvl) * seg;
                    float pip = step(abs(px - pk), 0.015);
                    col += palCol(px, px, 0.10) * seg + palCol(px, px, 1.0) * (fill * 0.95 + pip);
                } else if (py > 0.25 && py < 0.39) {
                    float cNorm = clamp(uOnsets.w * 0.5 + 0.5, 0.0, 1.0);
                    float track = step(abs(px - 0.5), 0.006);
                    float pip = smoothstep(0.032, 0.008, abs(px - cNorm));
                    col += vec3(0.07, 0.11, 0.18) + vec3(0.35, 0.45, 0.58) * track;
                    col += mix(vec3(1.0, 0.25, 0.25), palCol(0.15, 0.75, 1.1), step(0.45, cNorm)) * pip;
                } else if (py < 0.18) {
                    // 4-stem meters: Kick / Snare / Hi-Hat / Main Melody
                    float b = px < 0.25 ? uOnsets.x : (px < 0.50 ? uOnsets.y : (px < 0.75 ? uOnsets.z : uMelody.y));
                    float gap = step(0.04, fract(px * 4.0)) * step(fract(px * 4.0), 0.92);
                    col += palCol(px, px, 0.12 + 1.15 * b) * gap;
                }
            }
        }
    } else {
        float sx = (uv.x - 0.03) / 0.94;
        float sy = (uv.y - 0.04) / 0.35;
        if (sx >= 0.0 && sx <= 1.0 && sy >= 0.0 && sy <= 1.0) {
            float grid = smoothstep(0.02, 0.0, abs(fract(sy * 4.0) - 0.5)) * 0.08;
            col += vec3(0.15, 0.25, 0.36) * grid;
            float colIdx = floor(sx * 64.0);
            float bx = (colIdx + 0.5) / 64.0;
            float amp = clamp(fft(bx), 0.0, 1.0);
            float colMask = smoothstep(0.08, 0.20, fract(sx * 64.0)) * smoothstep(0.08, 0.20, 1.0 - fract(sx * 64.0));
            float segMask = smoothstep(0.08, 0.22, fract(sy * 20.0));
            float on = step(sy, amp) * colMask * segMask;
            float peakCap = step(abs(sy - amp), 0.035) * colMask;
            float melLine = smoothstep(0.014, 0.0, abs(sx - (0.35 + 0.45 * uMelody.x))) * (0.20 + 0.80 * uMelody.y);
            col += palCol(sy, sy, 0.95) * on + palCol(0.95, 0.95, 1.2) * (peakCap + melLine * 0.45);
        }
    }
    fragColor = vec4(clamp(col, 0.0, 1.0), 1.0);
}
""",
    // 18: GLava Radial Spectrum (Hollow bass circle + 64 radial bars + Kick ring + Snare halo + Melody core orb)
    COMMON_HEADER + """
void main() {
    vec2 p = (vUv - 0.5) * vec2(uRes.x / uRes.y, 1.0);
    float r = length(p);
    float ang = atan(p.y, p.x);
    float uAng = fract(ang / 6.2831853 + 0.5);
    float kick = uOnsets.x;
    float snare = uOnsets.y;

    float barPos = uAng * 64.0;
    float barId = floor(barPos);
    float fx = fract(barPos);
    float spec = fft(abs(barId / 32.0 - 1.0));

    float innerR = 0.155 + 0.065 * kick;
    float barTop = innerR + 0.025 + spec * 0.26;
    float barGap = smoothstep(0.10, 0.22, fx) * smoothstep(0.10, 0.22, 1.0 - fx);
    float barBody = step(innerR + 0.012, r) * smoothstep(barTop + 0.010, barTop - 0.005, r) * barGap;

    float voc = vocalGlow();
    float ring = smoothstep(0.016, 0.0, abs(r - innerR)) * (0.28 + 1.25 * kick + 0.55 * downbeatFlash());
    float snareHalo = smoothstep(0.018, 0.0, abs(r - (innerR + 0.24))) * snare * 1.25;
    float outerHalo = exp(-abs(r - barTop) * 18.0) * spec * (0.20 + 0.50 * kick);
    float centerVocGlow = smoothstep(innerR, 0.0, r) * exp(-r * 6.0) * voc * 0.75;

    float tBar = clamp((r - innerR) / 0.28, 0.0, 1.0);
    vec3 barCol = palCol(0.15 + 0.78 * tBar, tBar, 0.65 + 0.65 * kick);
    vec3 ringCol = palCol(0.55 + 0.25 * kick, 0.5 + 0.4 * snare, 1.20);

    vec3 prevCol = texture(uPrev, vPrevUv).rgb * 0.65;
    vec3 bg = vec3(0.010, 0.014, 0.032) + ringCol * (outerHalo + snareHalo + centerVocGlow);
    vec3 col = bg + barCol * barBody + ringCol * ring
             + melodyOrb(p, palCol(0.88, clamp(0.6 + 0.4 * uMelody.x, 0.0, 1.0), 1.3));
    col = max(col, prevCol * 0.78);
    fragColor = vec4(clamp(col, 0.0, 1.0), 1.0);
}
""",
    // 19: GLMViz Waterfall Spectrogram (64x128 ring-buffer heatmap + Kick/Snare divider + Melody pitch cursor)
    COMMON_HEADER + """
void main() {
    vec2 uv = vUv;
    vec3 col = vec3(0.014, 0.016, 0.036);
    float kick = uOnsets.x;
    float snare = uOnsets.y;

    if (uv.y >= 0.20) {
        float histSpan = (uv.y - 0.20) / 0.80;
        float texT = fract(uHistRow - histSpan * 0.98 - (1.0 / 128.0));
        float energy = texture(uSpecHist, vec2(uv.x, texT)).r;
        float eCurve = clamp(energy * (1.22 - 0.22 * energy), 0.0, 1.0);
        vec3 heat = palCol(clamp(eCurve, 0.0, 1.0), clamp(eCurve, 0.0, 1.0), 0.10 + 1.05 * eCurve);
        float freqTick = smoothstep(0.003, 0.0, abs(fract(uv.x * 6.0) - 0.5)) * 0.08;
        col = heat + vec3(0.14, 0.20, 0.30) * freqTick;
    } else {
        float sy = uv.y / 0.19;
        float amp = clamp(fft(uv.x), 0.0, 1.0);
        float fill = step(sy, amp) * 0.42;
        float line = smoothstep(0.055, 0.0, abs(sy - amp));
        float div = smoothstep(0.008, 0.0, abs(uv.y - 0.20)) * (0.35 + 1.25 * max(kick, snare));
        float melX = clamp(0.28 + 0.55 * uMelody.x, 0.05, 0.95);
        float melMark = exp(-abs(uv.x - melX) * 65.0) * (0.15 + 0.85 * uMelody.y);
        vec3 traceCol = palCol(0.45 + 0.5 * amp, amp, 1.0 + 0.25 * kick);
        col += traceCol * (fill + line * 1.15) + palCol(0.15, 0.85, 1.15) * div + vec3(1.0, 0.9, 0.45) * melMark;
    }
    fragColor = vec4(clamp(col, 0.0, 1.0), 1.0);
}
""",
    // 20: CRT Vector Oscilloscope (Phosphor persistence + Kick center pulse + Snare reticle glint + Melody indicator)
    COMMON_HEADER + """
void main() {
    vec2 p = vUv - 0.5;
    float scan = 0.90 + 0.10 * sin(vUv.y * uRes.y * 3.14159);
    float vig = 1.0 - smoothstep(0.42, 0.78, length(p));
    vec3 prev = texture(uPrev, vPrevUv).rgb * 0.78;
    vec3 grid = vec3(0.010, 0.032, 0.022) * (0.65 + 0.35 * vig);
    vec3 reticle = palCol(0.18, 0.18, 0.08 + 0.35 * uOnsets.y) * smoothstep(0.0028, 0.0, min(abs(p.x), abs(p.y)));
    float kickBloom = exp(-length(p) * 8.0) * uOnsets.x * 0.28;
    float melEdge = exp(-length(vUv - vec2(0.95, mix(0.18, 0.84, uMelody.x))) * 32.0) * (0.15 + uMelody.y);
    vec3 col = max(prev * scan, grid + reticle) * vig
             + palCol(0.32, 0.45, 1.1) * (kickBloom + melEdge * 0.45);
    fragColor = vec4(clamp(col, 0.0, 1.0), 1.0);
}
""",
    // 21: Onset Rhythm World (High-contrast Kick wave + Snare octagon + Hi-Hat sky + Hero Melody orb)
    COMMON_HEADER + """
void main() {
    vec2 p = (vUv - 0.5) * vec2(uRes.x / uRes.y, 1.0);
    float r = length(p);
    float ang = atan(p.y, p.x);

    float kick = uOnsets.x;
    float snare = uOnsets.y;
    float hihat = uOnsets.z;

    // Layer 1 (Kick): Calm off-beat -> explosive ripple & sub-core on Kick
    float kickWave = smoothstep(0.024, 0.0, abs(fract(r * 4.2 - uTime * 0.85) - 0.5)) * kick * 1.35 * smoothstep(0.95, 0.05, r);
    float kickCore = exp(-r * (13.0 - 7.5 * kick)) * (0.04 + 1.55 * kick * kick);

    // Layer 2 (Snare): Crisp octagonal prism burst strictly on Snare
    float sAng = ang + uTime * 0.55;
    float octR = 0.24 + 0.14 * snare + 0.03 * cos(sAng * 8.0);
    float snareRing = smoothstep(0.020 + 0.016 * snare, 0.0, abs(r - octR)) * snare * 1.60;

    // Layer 3 (Hi-Hat): FP16-safe sparkles strictly gated on Hi-Hat
    vec2 cell = floor(p * 18.0 + vec2(uTime * 0.8, -uTime * 0.6));
    vec2 h2 = fract(cell * vec2(0.1031, 0.1371));
    h2 += dot(h2, h2.yx + 1.919);
    float star = step(0.86 - 0.14 * hihat, fract((h2.x + h2.y) * h2.x));
    vec2 cf = fract(p * 18.0 + vec2(uTime * 0.8, -uTime * 0.6)) - 0.5;
    float spark = star * smoothstep(0.26, 0.02, length(cf)) * hihat * hihat * 1.55 * smoothstep(0.15, 0.55, r);

    vec3 kickCol = palCol(0.08, 0.18, 1.15);
    vec3 snareCol = palCol(0.55, 0.62, 1.25);
    vec3 hatCol = palCol(0.92, 0.95, 1.25);
    vec3 mel = melodyOrb(p, palCol(0.85, clamp(0.6 + 0.4 * uMelody.x, 0.0, 1.0), 1.3));

    vec3 prev = texture(uPrev, vPrevUv).rgb * 0.70;
    vec3 ink = kickCol * (kickWave + kickCore) + snareCol * snareRing + hatCol * spark + mel;
    vec3 col = max(prev, vec3(0.008, 0.008, 0.020)) + ink;
    fragColor = vec4(clamp(col, 0.0, 1.0), 1.0);
}
""",
    // 22: WhiteCap 3D Ridge Terrain (16-slice occlusion + Kick pulse + Snare sky flash + Melody sun)
    COMMON_HEADER + """
void main() {
    vec2 p = (vUv - 0.5) * vec2(uRes.x / uRes.y, 1.0);
    float kick = uOnsets.x;
    float snare = uOnsets.y;
    float skyGrad = smoothstep(0.08, 0.90, vUv.y);
    vec3 col = mix(vec3(0.010, 0.012, 0.028), palCol(fract(uMood.w + 0.12), 0.15, 0.16 + 0.35 * snare), skyGrad * 0.45);
    float dusk = exp(-abs(vUv.y - 0.74) * 14.0) * (0.08 + 1.00 * kick + 0.85 * vocalGlow());
    col += palCol(uMood.w, 0.65, 0.65) * dusk;
    col += melodyOrb(p, palCol(fract(uMood.w + 0.85), clamp(0.65 + 0.35 * uMelody.x, 0.0, 1.0), 1.25));

    // 16 back-to-front perspective slices with hidden-line occlusion
    for (int i = 15; i >= 0; i--) {
        float z = float(i) / 15.0;
        float halfW = mix(0.47, 0.24, z);
        float dx = (vUv.x - 0.5) / halfW;
        if (abs(dx) <= 1.0) {
            float sx = dx * 0.5 + 0.5;
            float rowY = fract(uHistRow - (1.0 + float(i) * 4.5) / 128.0);
            float amp = texture(uSpecHist, vec2(sx, rowY)).r;
            float taper = sin(sx * 3.14159);
            float baseY = mix(0.14, 0.72, z);
            float ridgeY = baseY + amp * taper * mix(0.24, 0.10, z) * (0.78 + 0.45 * kick);
            if (vUv.y < ridgeY) {
                col = vec3(0.010, 0.012, 0.026) * (1.0 - 0.35 * z);
            }
            float edge = smoothstep(0.012, 0.0, abs(vUv.y - ridgeY));
            vec3 lineCol = palCol(fract(uMood.w + z * 0.35), clamp(amp + 0.15, 0.0, 1.0), 0.48 + 0.85 * amp + 0.55 * kick);
            col += lineCol * edge * (1.15 - 0.35 * z);
        }
    }
    fragColor = vec4(clamp(col, 0.0, 1.0), 1.0);
}
""",
    // 23: G-Force FlowField Ribbon (Crisp fluid trails + Kick swell + Snare flash + Melody orb)
    COMMON_HEADER + """
void main() {
    vec2 p = (vUv - 0.5) * vec2(uRes.x / uRes.y, 1.0);
    vec3 prev = texture(uPrev, vPrevUv).rgb * 0.76;
    float kick = uOnsets.x;
    float snare = uOnsets.y;
    float w1 = 0.22 * waveL(vUv.x) + 0.12 * waveR(fract(vUv.x * 1.5));
    float d1 = abs(vUv.y - 0.5 - w1);
    float voc = vocalGlow();
    float glow1 = (0.0038 / (d1 + 0.0026)) * (0.32 + 1.15 * kick + 0.85 * voc);

    float w2 = 0.16 * sin(vUv.x * 12.566 + uTime * 2.0) * (0.35 + snare + voc * 0.35) * waveL(vUv.x);
    float d2 = abs(vUv.y - 0.5 - w2);
    float glow2 = (0.0028 / (d2 + 0.0026)) * (0.28 + 1.20 * snare + 0.50 * downbeatFlash());

    float flowMag = clamp(length(vFlow) * 0.75, 0.0, 1.0);
    float spec = fft(vUv.x);
    vec3 c1 = palCol(fract(uMood.w + vUv.x * 0.28 + uTime * 0.04), clamp(spec + 0.25, 0.0, 1.0), 1.0);
    vec3 c2 = palCol(fract(uMood.w + 0.45 + flowMag * 0.3), flowMag, 0.95);
    vec3 mel = melodyOrb(p, palCol(0.88, clamp(0.6 + 0.4 * uMelody.x, 0.0, 1.0), 1.3));
    vec3 col = prev + c1 * glow1 + c2 * (glow2 + flowMag * 0.04 * (0.25 + kick)) + mel;
    fragColor = vec4(clamp(col, 0.0, 1.0), 1.0);
}
""",
    // 24: Cymatics Chladni Plate (Standing-wave modes steered by Main Melody Pitch + Kick slam + Snare shimmer)
    COMMON_HEADER + """
void main() {
    vec2 p = (vUv - 0.5) * vec2(uRes.x / uRes.y, 1.0);
    float r = length(p);
    float plateR = 0.46;
    vec3 prev = texture(uPrev, vPrevUv).rgb * 0.72;
    float kick = uOnsets.x;
    float snare = uOnsets.y;

    float px = p.x * 6.9115;
    float py = p.y * 6.9115;
    float n = 2.0 + floor(uMelody.x * 5.0 + 0.5) + 0.25 * sin(uTime * 0.30);
    float m = 4.0 + floor(uMood.w * 5.0) + 0.25 * cos(uTime * 0.26);
    float c1 = cos(n * px) * cos(m * py) - cos(m * px) * cos(n * py);
    float nodal = smoothstep(0.16 + 0.14 * kick, 0.0, abs(c1));

    // FP16-safe micro sand grain modulation
    vec2 gCell = floor(vUv * 180.0);
    vec2 gh = fract(gCell * vec2(0.1031, 0.1371));
    gh += dot(gh, gh.yx + 1.919);
    float grain = 0.65 + 0.55 * fract((gh.x + gh.y) * gh.x);

    float plateMask = smoothstep(plateR + 0.008, plateR - 0.008, r);
    float rimGlow = smoothstep(0.015, 0.0, abs(r - plateR)) * (0.12 + 1.45 * kick);
    float centerPulse = exp(-r * 7.0) * (0.04 + 1.35 * kick * kick);

    vec3 sandCol = palCol(fract(uMood.w + 0.10), clamp(nodal * 0.8 + uMelody.x * 0.2, 0.0, 1.0), 1.0);
    vec3 rimCol = palCol(fract(uMood.w + 0.55), 0.75, 1.2);
    vec3 ink = sandCol * nodal * grain * plateMask * (0.28 + 0.85 * snare + 0.75 * vocalGlow())
             + rimCol * (rimGlow + centerPulse * 0.55)
             + melodyOrb(p, palCol(0.90, 0.85, 1.25)) * 0.75;
    vec3 col = max(prev, vec3(0.008, 0.007, 0.014)) + ink;
    fragColor = vec4(clamp(col, 0.0, 1.0), 1.0);
}
""",
    // 25: Vinyl 33 1/3 RPM Platter (Spinning LP + Kick halo/stylus slam + Snare strobe rim + Melody groove glow)
    COMMON_HEADER + """
void main() {
    vec2 p = (vUv - 0.5) * vec2(uRes.x / uRes.y, 1.0);
    float r = length(p);
    float ang = atan(p.y, p.x);
    float rot = ang - uTime * 3.49066;
    float kick = uOnsets.x;
    float snare = uOnsets.y;

    float aNorm = abs(fract(ang / 6.28318 + 0.5) * 2.0 - 1.0);
    float outerSpec = fft(aNorm * 0.85);
    float halo = exp(-max(0.0, r - 0.455) * 16.0) * (0.08 + 1.25 * kick + 0.45 * outerSpec) * step(0.445, r);
    vec3 col = vec3(0.010, 0.010, 0.018) + palCol(fract(uMood.w), outerSpec, 1.05) * halo;

    if (r >= 0.418 && r <= 0.455) {
        float strobe = smoothstep(0.2, 0.6, sin(rot * 48.0)) * smoothstep(0.010, 0.004, abs(r - 0.436));
        col = vec3(0.18, 0.20, 0.24) + palCol(fract(uMood.w + 0.08), 0.8, 0.55 + 1.15 * snare) * strobe;
    }

    if (r >= 0.135 && r < 0.418) {
        float waveD = waveL(clamp((r - 0.135) / 0.283, 0.0, 1.0)) * 0.06;
        float grooves = 0.5 + 0.5 * sin((r + waveD) * 420.0 + sin(rot * 2.0) * 0.6);
        float sheen = abs(sin(ang * 2.0 + 0.68));
        float spec = sheen * sheen * sheen * sheen;
        vec3 baseVinyl = vec3(0.032, 0.033, 0.042) + vec3(0.028, 0.030, 0.040) * grooves;
        vec3 hiCol = palCol(fract(uMood.w + 0.15), clamp(spec, 0.0, 1.0), 0.35 + 0.70 * kick);
        float melR = mix(0.16, 0.39, uMelody.x);
        float melArc = smoothstep(0.018, 0.0, abs(r - melR)) * (0.12 + 1.10 * vocalGlow() + 0.65 * uMelody.z);
        col = baseVinyl + hiCol * spec * (0.55 + 0.45 * grooves) + palCol(0.88, 0.9, 1.25) * melArc;
    }

    if (r < 0.135) {
        vec3 lblCol = palCol(fract(uMood.w + sin(rot) * 0.04), clamp(0.45 + 0.35 * sin(rot), 0.0, 1.0), 0.55 + 0.65 * kick);
        float ring = smoothstep(0.005, 0.0, abs(r - 0.105)) + smoothstep(0.004, 0.0, abs(r - 0.055));
        float spinMark = smoothstep(0.82, 0.95, cos(rot)) * smoothstep(0.025, 0.0, abs(r - 0.080));
        col = lblCol * (0.65 + 0.25 * ring) + vec3(0.95, 0.90, 0.80) * spinMark * 0.45;
        if (r < 0.015) {
            col = vec3(0.78, 0.80, 0.84) * (1.0 - r * 28.0);
        }
    }

    vec2 pivot = vec2(0.49, 0.33);
    vec2 head = vec2(0.25, -0.05 + 0.02 * sin(uTime * 0.4));
    vec2 pa = p - pivot;
    vec2 ba = head - pivot;
    float tArm = clamp(dot(pa, ba) / dot(ba, ba), 0.0, 1.0);
    float dArm = length(pa - ba * tArm);
    if (dArm < 0.009) {
        col = vec3(0.62, 0.64, 0.70) * (1.0 - dArm * 65.0);
    }
    float pivotCap = smoothstep(0.048, 0.042, length(p - pivot));
    col = mix(col, vec3(0.32, 0.34, 0.40), pivotCap);
    float stylusGlow = exp(-length(p - head) * 42.0) * (0.20 + 1.35 * kick + 0.75 * uMelody.z);
    col += palCol(0.08, 0.9, 1.3) * stylusGlow;

    fragColor = vec4(clamp(col, 0.0, 1.0), 1.0);
}
""",
    // 26: Stem: Melody Constellation (High-contrast Kick slam + Snare beams + Hi-Hat sky + Hero Melody orb)
    COMMON_HEADER + """
void main() {
    vec2 p = (vUv - 0.5) * vec2(uRes.x / uRes.y, 1.0);
    vec3 prev = texture(uPrev, vPrevUv).rgb * 0.70;

    float kick = uOnsets.x;
    float snare = uOnsets.y;
    float hat = uOnsets.z;
    float melPitch = uMelody.x;
    float melStr = uMelody.y;
    float melOnset = uMelody.z;
    float melPan = uMelody.w;

    // Actor 1 (Kick): Calm horizon at rest -> unmistakable full-stage sub-bass slam & bottom wave on Kick
    float horizon = smoothstep(0.010, 0.0, abs(p.y + 0.34)) * (0.025 + 1.45 * kick);
    float floorMask = step(p.y, -0.34);
    float floorPulse = floorMask * exp(-(-0.34 - p.y) * 5.0) * kick * kick * 1.10;
    float edgeDist = max(abs(p.x) / (uRes.x / uRes.y), abs(p.y) * 2.0);
    float bassRim = smoothstep(0.45, 0.98, edgeDist) * kick * kick * 0.52;
    vec3 kickCol = palCol(0.06, 0.25, 1.0) * (horizon + floorPulse + bassRim);

    // Actor 2 (Snare): Zero noise off-beat -> razor-sharp twin trusses & center cyan-white flash on Snare
    float sDist = abs(abs(p.x) - (0.42 + 0.16 * snare));
    float snareBeam = smoothstep(0.022 + 0.014 * snare, 0.0, sDist) * smoothstep(0.48, 0.05, abs(p.y)) * snare * 1.70;
    float snareHoriz = smoothstep(0.018, 0.0, abs(p.y)) * snare * exp(-abs(p.x) * 1.3) * 1.55;
    vec3 snareCol = palCol(0.45, 0.60, 1.2) * (snareBeam + snareHoriz);

    // Actor 3 (Hi-Hat): Upper sky FP16-safe glints triggered strictly on hat onsets
    vec2 cell = floor(p * 18.0 + vec2(uTime * 0.4, 0.0));
    vec2 hh = fract(cell * vec2(0.1031, 0.1371));
    hh += dot(hh, hh.yx + 1.919);
    float star = step(0.84 - 0.14 * hat, fract((hh.x + hh.y) * hh.x));
    vec2 cf = fract(p * 18.0 + vec2(uTime * 0.4, 0.0)) - 0.5;
    float skyMask = smoothstep(-0.05, 0.25, p.y);
    float hatGlint = star * smoothstep(0.24, 0.02, length(cf)) * skyMask * hat * hat * 1.60;
    vec3 hatCol = palCol(0.72, 0.78, 1.2) * hatGlint;

    // Actor 4 (Main Melody): Single brightest hero orb & pitch beam steered by Pitch (Y) and Pan (X)
    vec2 mPos = vec2(melPan * 0.62, mix(-0.34, 0.36, melPitch));
    float mDist = length(p - mPos);
    float cometHalo = exp(-mDist * 8.5) * (0.04 + 1.25 * melStr + 0.90 * melOnset);
    float cometCore = exp(-mDist * 26.0) * (0.08 + 1.50 * melStr + 0.85 * melOnset);
    float pitchRibbon = exp(-abs(p.y - mPos.y) * 28.0) * exp(-abs(p.x - mPos.x) * 2.2) * melStr * 0.55;
    float ringR = 0.045 + 0.18 * (1.0 - melOnset);
    float noteRing = smoothstep(0.016, 0.0, abs(mDist - ringR)) * melOnset * 1.65;
    vec3 melCol = palCol(fract(0.82 + melPitch * 0.20), clamp(0.65 + 0.35 * melPitch, 0.0, 1.0), 1.3)
                * (cometHalo + cometCore + pitchRibbon + noteRing);

    vec3 col = max(prev, vec3(0.006, 0.007, 0.014)) + kickCol + snareCol + hatCol + melCol;
    fragColor = vec4(clamp(col, 0.0, 1.0), 1.0);
}
""",
    // 27: Stem: 4-Instrument Stage (Kick Reactor + Snare Hex Prism + Melody Beacon + Hi-Hat Crown)
    COMMON_HEADER + """
void main() {
    vec2 p = (vUv - 0.5) * vec2(uRes.x / uRes.y, 1.0);
    float r = length(p);
    float ang = atan(p.y, p.x);
    vec3 prev = texture(uPrev, vPrevUv).rgb * 0.70;

    float kick = uOnsets.x;
    float snare = uOnsets.y;
    float hat = uOnsets.z;
    float melPitch = uMelody.x;
    float melStr = uMelody.y;
    float melOnset = uMelody.z;
    float melPan = uMelody.w;

    // 1. Sub-Bass Kick Reactor Core + outward shockwave ring (dim at rest, explosive on kick)
    float core = exp(-r * (14.0 - 8.5 * kick)) * (0.03 + 1.65 * kick * kick);
    float kickRing = smoothstep(0.020 + 0.018 * kick, 0.0, abs(r - (0.10 + 0.24 * (1.0 - kick)))) * kick * 1.55;
    vec3 kickCol = palCol(0.06, 0.18, 1.2) * (core + kickRing);

    // 2. Snare Hexagonal Crystal Prism Cage (strictly gated by snare hits)
    float sAng = ang + uTime * 0.45;
    float hexR = 0.24 + 0.14 * snare + 0.025 * cos(sAng * 6.0);
    float snareCage = smoothstep(0.018 + 0.016 * snare, 0.0, abs(r - hexR)) * snare * 1.65;
    vec3 snareCol = palCol(0.48, 0.56, 1.2) * snareCage;

    // 3. Hi-Hat Radial Perimeter Crown (24 crisp ticks, strictly gated)
    float crownTick = smoothstep(0.58, 0.92, cos(ang * 24.0 + uTime * 0.35));
    float crownBand = smoothstep(0.030, 0.005, abs(r - 0.435));
    vec3 hatCol = palCol(0.70, 0.74, 1.2) * crownTick * crownBand * hat * hat * 1.55;

    // 4. Main Melody Beacon (steered cleanly by Pitch Y and Stereo Pan X)
    vec2 mPos = vec2(melPan * 0.58, mix(-0.34, 0.36, melPitch));
    float dMel = length(p - mPos);
    float melGlow = exp(-dMel * 9.0) * (0.04 + 1.25 * melStr + 0.90 * melOnset);
    float melCore = exp(-dMel * 26.0) * (0.08 + 1.45 * melStr);
    float melBurst = smoothstep(0.015, 0.0, abs(dMel - (0.035 + 0.14 * (1.0 - melOnset)))) * melOnset * 1.55;
    vec3 melCol = palCol(fract(0.88 + melPitch * 0.15), clamp(0.75 + 0.25 * melPitch, 0.0, 1.0), 1.35)
                * (melGlow + melCore + melBurst);

    vec3 col = max(prev, vec3(0.006, 0.007, 0.014)) + kickCol + snareCol + hatCol + melCol;
    fragColor = vec4(clamp(col, 0.0, 1.0), 1.0);
}
""",
    // 28: WMP: Spikes & Amoeba (adapted from MIT now-playing/src/vis/scenes/spikes.ts)
    COMMON_HEADER + """
void main() {
    vec2 p = (vUv - 0.5) * vec2(uRes.x / uRes.y, 1.0);
    float r = length(p);
    float ang = atan(p.y, p.x + 0.0001);
    vec3 prev = texture(uPrev, vPrevUv).rgb * 0.74;

    float kick = uOnsets.x;
    float snare = uOnsets.y;
    float hat = uOnsets.z;

    // Scrambled 48-spike radial starburst with irregular jitter lengths
    float spin = uTime * 0.22 + kick * 0.15;
    float aWrap = fract((ang + spin) / 6.2831853);
    float sector = floor(aWrap * 48.0);
    float localA = abs(fract(aWrap * 48.0) - 0.5);
    float scram = fract(sector * 7.0 / 48.0);
    float jitter = 0.65 + 0.55 * abs(sin(sector * 12.989 + 4.14));
    float f = fft(scram) * jitter;
    float spikeLen = 0.10 + f * (0.28 + 0.22 * kick) + 0.10 * snare;
    float rayMask = smoothstep(0.075, 0.012, localA / max(r * 3.2, 0.18));
    float spike = rayMask * step(0.05, r) * smoothstep(spikeLen + 0.018, spikeLen - 0.025, r);

    // Inner organic amoeba membrane envelope
    float wob = sin(ang * 3.0 + uTime * 0.8) * 0.018 * (0.3 + uMid)
              + cos(ang * 5.0 - uTime * 1.1) * 0.012 * (0.3 + uBass);
    float memR = 0.11 + 0.07 * kick + wob;
    float amoebaRing = smoothstep(0.014 + 0.008 * snare, 0.0, abs(r - memR)) * (0.25 + 1.25 * snare + 0.75 * vocalGlow());
    float core = exp(-r * 13.0) * (0.04 + 1.35 * kick * kick + 0.70 * vocalGlow());

    vec3 spikeCol = palCol(0.55 + 0.35 * scram, clamp(f + 0.25, 0.0, 1.0), 1.25) * spike * (0.45 + 0.90 * f);
    vec3 ringCol = palCol(0.88, 0.85, 1.3) * (amoebaRing + core + hat * exp(-abs(r - 0.42) * 36.0) * 0.9);
    vec3 mel = melodyOrb(p, palCol(0.95, clamp(0.65 + 0.35 * uMelody.x, 0.0, 1.0), 1.35));

    vec3 col = max(prev, vec3(0.008, 0.008, 0.016)) + spikeCol + ringCol + mel;
    fragColor = vec4(clamp(col, 0.0, 1.0), 1.0);
}
""",
    // 29: WMP: Particle Sheet (adapted from MIT now-playing/src/vis/scenes/particle.ts)
    COMMON_HEADER + """
void main() {
    vec2 p = (vUv - 0.5) * vec2(uRes.x / uRes.y, 1.0);
    vec3 prev = texture(uPrev, vUv).rgb * 0.72;
    float kick = uOnsets.x;
    float snare = uOnsets.y;

    // Project camera-tilted perspective 2.5D plane (magenta far -> violet -> blue -> cyan near)
    float fovY = clamp(0.46 - p.y, 0.05, 1.2);
    float depth = clamp(0.28 / fovY, 0.25, 4.2);
    vec2 gridUv = vec2(p.x * depth * 0.85 + sin(uTime * 0.25) * 0.08, depth * 0.65 - uTime * 0.18);

    float fx = fft(clamp(abs(p.x) * 1.15, 0.02, 0.96));
    float ripple = sin(depth * 4.5 - uTime * (2.0 + 1.8 * kick)) * (0.03 + 0.08 * kick);
    float heightLift = fx * 0.18 + ripple;
    vec2 cell = gridUv * 12.0 + vec2(0.0, heightLift * 6.0);
    vec2 cf = fract(cell) - 0.5;
    float dDot = length(cf);
    float dotMask = smoothstep(0.24 + 0.10 * snare, 0.04, dDot);

    float horizonFade = smoothstep(0.46, 0.12, p.y) * smoothstep(-0.55, -0.10, p.y);
    float depthT = clamp((depth - 0.30) / 3.4, 0.0, 1.0);
    float energy = 0.16 + fx * 1.05 + kick * 0.90 + snare * 0.55 + vocalGlow() * 0.60;
    vec3 sheetCol = palCol(1.0 - depthT, 1.0 - depthT, 1.25) * dotMask * horizonFade * energy;
    vec3 mel = melodyOrb(p, palCol(0.95, clamp(0.60 + 0.40 * uMelody.x, 0.0, 1.0), 1.35));

    vec3 col = max(prev, vec3(0.008, 0.006, 0.018)) + sheetCol + mel;
    fragColor = vec4(clamp(col, 0.0, 1.0), 1.0);
}
""",
    // 30: WMP: Energy Bliss (Windows XP Media Center luminous aurora ribbons)
    COMMON_HEADER + """
void main() {
    vec2 p = (vUv - 0.5) * vec2(uRes.x / uRes.y, 1.0);
    vec3 prev = texture(uPrev, vPrevUv).rgb * 0.78;
    float kick = uOnsets.x;
    float snare = uOnsets.y;

    float wL = waveL(vUv.x);
    float wR = waveR(vUv.x);
    float f = fft(fract(abs(p.x) * 1.1));
    float r1 = sin(p.x * 3.8 - uTime * 1.2) * (0.08 + 0.14 * kick) + wL * 0.28 + mix(-0.18, 0.18, uMelody.x);
    float r2 = cos(p.x * 2.9 + uTime * 0.9) * (0.09 + 0.12 * uMid) + wR * 0.24 - 0.05;
    float r3 = sin(p.x * 5.2 + uTime * 1.6) * (0.05 + 0.12 * snare) + (f - 0.25) * 0.20;

    float g1 = exp(-abs(p.y - r1) * 18.0) * (0.16 + 1.20 * kick + 1.05 * vocalGlow());
    float g2 = exp(-abs(p.y - r2) * 20.0) * (0.14 + 0.95 * uMid + 0.85 * snare);
    float g3 = exp(-abs(p.y - r3) * 26.0) * (0.12 + 1.15 * snare + 0.55 * downbeatFlash() + 0.65 * uHigh);

    vec3 col = max(prev, vec3(0.004, 0.008, 0.022));
    col += palCol(0.45, 0.45, 1.2) * g1;
    col += palCol(0.65, 0.70, 1.2) * g2;
    col += palCol(0.92, 0.95, 1.3) * g3;
    col += melodyOrb(p, palCol(0.92, clamp(0.65 + 0.35 * uMelody.x, 0.0, 1.0), 1.35));
    fragColor = vec4(clamp(col, 0.0, 1.0), 1.0);
}
""",
    // 31: Winamp: Geiss Vector Plasma (10 classic Geiss warp maps + 4 waveforms, BSD 3-Clause geissomatik/geiss)
    COMMON_HEADER + """
void main() {
    vec2 p = (vUv - 0.5) * vec2(uRes.x / uRes.y, 1.0);
    float r = length(p);
    float ang = atan(p.y, p.x + 0.0001);
    float kick = uOnsets.x;
    float snare = uOnsets.y;

    // 10 classic Ryan Geiss GenerateChunkOfNewMap() vector warp transforms
    float gMode = mod(floor(uTime * 0.08), 10.0);
    float scale1 = 0.986 - 0.032 * kick;
    float rot = 0.012 + 0.028 * snare;
    if (gMode < 0.5) {
        scale1 = 0.986 - 0.030 * kick + 0.020 * sin(ang * 5.0 + uTime * 0.45);
    } else if (gMode < 1.5) {
        scale1 = 0.982 - 0.030 * kick - p.y * p.y * 0.24; // horizontal tunnel
        rot = 0.004 * sin(uTime * 0.4);
    } else if (gMode < 2.5) {
        scale1 = 0.982 - 0.030 * kick - p.x * p.x * 0.16; // vertical tunnel
        rot = -0.004 * cos(uTime * 0.4);
    } else if (gMode < 3.5) {
        scale1 = 1.015 - 0.034 * kick - r * sqrt(max(r, 0.001)) * 0.16; // continuous black hole
        rot = 0.018 + 0.022 * snare;
    } else if (gMode < 4.5) {
        scale1 = 0.96 - 0.025 * kick + 0.035 * cos(p.y * 10.0 - uTime * 0.6); // split-world cosine warp
        rot = 0.025 * sin(p.x * 8.0 + uTime * 0.4);
    } else if (gMode < 5.5) {
        float band = floor(mod(r * 18.0, 4.0));
        scale1 = 0.975 - 0.030 * kick - band * 0.016; // concentric phonic rings
    } else if (gMode < 6.5) {
        scale1 = 1.025 - 0.034 * kick - 0.16 * r; // inward/outward vortex
        rot = 0.026 + 0.030 * snare;
    } else if (gMode < 7.5) {
        float dx = floor(abs(p.x) * 8.0);
        float dy = floor(abs(p.y) * 8.0);
        scale1 = 0.965 - 0.026 * kick - (dx + dy) * 0.004; // diced crystal grid
    } else if (gMode < 8.5) {
        scale1 = 0.972 - 0.030 * kick + 0.026 * sin(sqrt(max(r, 0.001)) * 18.0 - uTime * 1.4); // radial wave
    } else {
        rot = 0.020 + 0.018 * sin(ang * 3.0 + uTime * 0.5) + 0.032 * snare; // 3-fold petal swirl
    }
    float cr = cos(rot), sr = sin(rot);
    vec2 wp = vec2(p.x * cr - p.y * sr, p.x * sr + p.y * cr) * scale1;
    vec2 geissUv = clamp(wp / vec2(uRes.x / uRes.y, 1.0) + 0.5, 0.002, 0.998);
    vec3 prev = texture(uPrev, mix(vPrevUv, geissUv, 0.76)).rgb * 0.79;

    // 4 classic Geiss center waveform drawings (scope, circular, twin rails, XY cross)
    float wMode = mod(floor(uTime * 0.11), 4.0);
    float wDist = 1.0;
    if (wMode < 0.5) {
        float w = waveL(vUv.x) * (0.28 + 0.25 * kick) + waveR(1.0 - vUv.x) * 0.14;
        wDist = abs(p.y - w);
    } else if (wMode < 1.5) {
        float wAng = fract(ang / 6.2831853 + 0.5);
        float w = waveL(wAng) * (0.14 + 0.16 * kick);
        wDist = abs(r - (0.24 + w));
    } else if (wMode < 2.5) {
        float w1 = 0.18 + waveL(vUv.x) * (0.18 + 0.16 * kick);
        float w2 = -0.18 + waveR(vUv.x) * (0.18 + 0.16 * snare);
        wDist = min(abs(p.y - w1), abs(p.y - w2));
    } else {
        float w1 = waveL(vUv.x) * (0.24 + 0.22 * kick);
        float w2 = waveR(vUv.y) * (0.24 + 0.22 * snare);
        wDist = min(abs(p.y - w1), abs(p.x - w2));
    }
    float scope = smoothstep(0.016 + 0.010 * snare, 0.0, wDist) * (0.32 + 1.15 * snare + 0.75 * kick + 0.85 * vocalGlow());
    float spark = exp(-r * (14.0 - 7.0 * kick)) * (0.04 + 1.25 * kick * kick + 0.55 * downbeatFlash());
    float palShift = fract(ang / 6.2831853 + r * 0.5 + uTime * 0.06);
    vec3 draw = palCol(palShift, clamp(scope + spark, 0.0, 1.0), 1.35) * (scope + spark);
    vec3 mel = melodyOrb(p, palCol(fract(0.85 + uMelody.x * 0.2), clamp(0.65 + 0.35 * uMelody.x, 0.0, 1.0), 1.3));

    vec3 col = max(prev, vec3(0.006, 0.006, 0.012)) + draw + mel;
    fragColor = vec4(clamp(col, 0.0, 1.0), 1.0);
}
""",
    // 32: Classic: GOOM Flow (clean-room GOOM 2k4-inspired swirling tentacle flow)
    COMMON_HEADER + """
void main() {
    vec2 p = (vUv - 0.5) * vec2(uRes.x / uRes.y, 1.0);
    float r = length(p);
    float ang = atan(p.y, p.x + 0.0001);
    float kick = uOnsets.x;
    float snare = uOnsets.y;
    vec3 prev = texture(uPrev, vPrevUv).rgb * 0.76;

    // 4 flowing GOOM tentacles spiraling radially outward from center core
    float f = fft(clamp(r * 1.4, 0.01, 0.98));
    float voc = vocalGlow();
    float twist = sin(r * 9.0 - uTime * (1.8 + 1.2 * kick) + ang * 4.0) * 0.5 + 0.5;
    float tendril = pow(max(twist, 0.001), 4.0) * smoothstep(0.75, 0.04, r) * (0.14 + 0.90 * f + 0.90 * kick + 0.75 * voc);
    float ringR = 0.09 + 0.22 * (1.0 - kick);
    float shock = smoothstep(0.020 + 0.014 * kick, 0.0, abs(r - ringR)) * (kick + 0.50 * downbeatFlash()) * 1.50;
    float snareArc = smoothstep(0.016, 0.0, abs(r - (0.22 + 0.10 * sin(ang * 6.0 + uTime * 2.0)))) * snare * 1.35;

    vec3 goomCol = palCol(0.25, clamp(tendril * 0.7, 0.0, 1.0), 1.25) * tendril
                 + palCol(0.85, 0.92, 1.35) * (shock + snareArc);
    vec3 mel = melodyOrb(p, palCol(0.95, clamp(0.65 + 0.35 * uMelody.x, 0.0, 1.0), 1.3));

    vec3 col = max(prev, vec3(0.008, 0.005, 0.012)) + goomCol + mel;
    fragColor = vec4(clamp(col, 0.0, 1.0), 1.0);
}
""",
    // 33: Winamp 2.x: Classic Analyzer (19-band green->yellow->red LED bars + classic scope)
    COMMON_HEADER + """
void main() {
    vec2 uv = vUv;
    vec3 prev = texture(uPrev, uv).rgb * 0.68;
    float kick = uOnsets.x;
    float snare = uOnsets.y;

    float barIdx = floor(uv.x * 19.0);
    float barLocalX = fract(uv.x * 19.0);
    float binU = clamp((barIdx + 0.5) / 19.0, 0.02, 0.95);
    float spec = clamp(fft(binU) * (1.0 + (binU < 0.22 ? 0.55 * kick : 0.25 * snare)), 0.02, 1.0);

    float inBar = step(0.14, barLocalX) * step(barLocalX, 0.86);
    float yNorm = clamp((uv.y - 0.06) / 0.62, 0.0, 1.0);
    float segY = fract(yNorm * 16.0);
    float segGap = step(0.18, segY) * step(uv.y, 0.68) * step(0.06, uv.y);
    float lit = step(yNorm, spec) * inBar * segGap;
    float capY = step(abs(yNorm - spec), 0.032) * inBar * step(0.06, uv.y);

    vec3 barCol = palCol(0.35, clamp(yNorm, 0.0, 1.0), 1.25) * lit
                + vec3(0.95, 0.98, 1.0) * capY * (0.65 + 0.70 * snare);

    // Classic Winamp top mini oscilloscope deck
    float w = waveL(uv.x) * (0.14 + 0.10 * kick);
    float scopeY = 0.83 + w;
    float scopeMask = smoothstep(0.014, 0.002, abs(uv.y - scopeY)) * (0.45 + 0.95 * snare + 0.40 * kick);
    vec3 scopeCol = vec3(0.25, 1.0, 0.45) * scopeMask;
    vec2 p = (uv - 0.5) * vec2(uRes.x / uRes.y, 1.0);
    vec3 mel = melodyOrb(p, vec3(0.95, 0.90, 0.55)) * 0.60;

    vec3 col = max(prev, vec3(0.010, 0.012, 0.018)) + barCol + scopeCol + mel;
    fragColor = vec4(clamp(col, 0.0, 1.0), 1.0);
}
""",
    // 34: WMP: Classic Suite (MIT now-playing feedback shader powering 18 WMP 7-10 presets)
    COMMON_HEADER + """
uniform vec4 uWmpCfg;
uniform vec4 uWmpCfg2;

vec2 wmpRotate(vec2 p, float a) {
    float c = cos(a), s = sin(a);
    return vec2(c * p.x - s * p.y, s * p.x + c * p.y);
}

vec2 applyWmpShift(vec2 uv) {
    float aspect = uRes.x / max(uRes.y, 1.0);
    vec2 p = uv - 0.5;
    p.x *= aspect;
    float uShift = uWmpCfg.x;
    float uSeed = uWmpCfg.w;
    float kick = uOnsets.x;
    float s = uWmpCfg2.x * (0.55 + 0.45 * kick);
    float r = length(p);
    float a = atan(p.y, p.x + 0.0001);
    a += uTime * 0.04;
    r *= 0.996;

    if (uShift < 0.5) {
        a += r * (0.55 + uBass * 0.35) * s + uTime * 0.05;
        r *= 0.992 - 0.022 * kick;
        p = vec2(cos(a), sin(a)) * r;
    } else if (uShift < 1.5) {
        float slices = max(uWmpCfg2.y, 3.0);
        float seg = 6.2831853 / slices;
        a = abs(mod(a + 6.2831853, seg) - seg * 0.5);
        r *= 0.992 - 0.020 * kick;
        p = wmpRotate(vec2(cos(a), sin(a)) * r, uTime * 0.03);
    } else if (uShift < 2.5) {
        vec2 nrm = p / max(r, 0.0001);
        p += nrm * (0.012 * s * (0.6 + uBass * 0.4 + kick)) * sin(a * 3.0 + uTime * 0.4);
        p *= 0.994;
    } else if (uShift < 3.5) {
        p *= 0.985 - (0.015 * uBass + 0.028 * kick) * s;
    } else if (uShift < 4.5) {
        float tiles = 3.0 + floor(uSeed * 2.0);
        p = (fract(p * tiles + 0.5) - 0.5) / tiles;
        p = wmpRotate(p * 0.994, uTime * 0.025);
    } else if (uShift < 5.5) {
        a += sin(r * 3.0 - uTime * 0.35) * 0.18 * s;
        r *= 0.992 - 0.018 * kick;
        p = vec2(cos(a), sin(a)) * r;
    } else if (uShift < 6.5) {
        p = wmpRotate(p, 0.22 * s * (0.35 - r) + uTime * 0.03) * (0.994 - 0.018 * kick);
    } else if (uShift < 7.5) {
        p.y += 0.008 * s;
    } else if (uShift < 8.5) {
        p.y -= 0.008 * s;
    } else if (uShift < 9.5) {
        p.x -= 0.008 * s;
    } else if (uShift < 10.5) {
        p.x += 0.008 * s;
    } else if (uShift < 11.5) {
        float t = a + r * 1.8 + uTime * 0.08 + uSeed;
        r = pow(max(r, 0.001), 0.94);
        p = vec2(cos(t), sin(t)) * r * 0.994;
    } else if (uShift < 12.5) {
        p *= 0.988 - 0.016 * kick;
    } else if (uShift < 13.5) {
        p.x += sin(p.y * 3.5 + uTime * 0.35) * 0.006 * s;
        p.y += cos(p.x * 3.0 - uTime * 0.25) * 0.006 * s;
        p *= 0.995;
    } else if (uShift < 14.5) {
        p += 0.004 * s * vec2(sin(uv.y * 6.0 + uTime * 0.3), cos(uv.x * 5.0 - uTime * 0.25));
        p *= 0.995;
    } else if (uShift < 15.5) {
        p.y += 0.010 * s * smoothstep(0.15, 0.7, r);
        p *= 0.994;
    } else if (uShift < 16.5) {
        p *= 0.990 + 0.006 * sin(a * 2.0 + uTime * 0.3) - 0.016 * kick;
    } else {
        a += uTime * 0.06 * s;
        r *= 0.994;
        p = vec2(cos(a), sin(a)) * r;
    }
    p.x /= aspect;
    return clamp(p + 0.5, 0.002, 0.998);
}

float wmpInject(vec2 uv) {
    float aspect = uRes.x / max(uRes.y, 1.0);
    vec2 p = (uv - 0.5) * vec2(aspect, 1.0);
    float r = length(p);
    float a = atan(p.y, p.x + 0.0001);
    float uDraw = uWmpCfg.y;
    float uSeed = uWmpCfg.w;
    float kick = uOnsets.x;
    float snare = uOnsets.y;
    float energy = uBass * 0.30 + kick * 0.72 + snare * 0.48 + vocalGlow() * 0.42;
    float ink = 0.0;

    if (uDraw < 0.5) {
        float blob = 0.0;
        for (int i = 0; i < 5; i++) {
            float fi = float(i);
            float ang = fi * 1.2566 + uTime * 0.25 + uSeed;
            float rad = 0.14 + 0.05 * sin(uTime * 0.35 + fi) + kick * 0.12;
            vec2 c = vec2(cos(ang), sin(ang)) * rad;
            blob += smoothstep(0.11 + snare * 0.06, 0.0, length(p - c));
        }
        ink = blob * 0.45;
    } else if (uDraw < 1.5) {
        ink = smoothstep(0.06 + 0.02 * snare, 0.0, abs(r - (0.20 + kick * 0.14))) * (0.25 + energy);
    } else if (uDraw < 2.5) {
        float sweep = abs(fract(a / 6.2831853 - uTime * 0.15) - 0.5);
        ink = smoothstep(0.08, 0.0, sweep - 0.42) * (0.25 + energy);
        ink += smoothstep(0.04, 0.0, abs(r - (0.28 + 0.08 * kick))) * (0.25 + 0.5 * snare);
    } else if (uDraw < 4.5) {
        float burst = 0.0;
        for (int i = 0; i < 5; i++) {
            float ang = float(i) * 1.2566 + uTime * 0.3;
            vec2 dir = vec2(cos(ang), sin(ang));
            float proj = clamp(dot(p, dir), 0.0, 0.48 + 0.12 * kick);
            burst += smoothstep(0.032 + 0.015 * snare, 0.0, length(p - dir * proj));
        }
        ink = burst * (0.18 + energy * 0.55);
    } else if (uDraw < 7.5) {
        vec2 gp = floor(p * 6.5);
        vec2 cf = fract(p * 6.5) - 0.5;
        vec2 h = fract(gp * vec2(0.1031, 0.1371) + uSeed);
        h += dot(h, h.yx + 1.919);
        float n = fract((h.x + h.y) * h.x);
        ink = smoothstep(0.15 + 0.08 * snare, 0.0, length(cf)) * n * (0.15 + uHigh * 0.45 + 0.70 * uOnsets.z);
    } else if (uDraw < 9.5) {
        float smoke = 0.5 + 0.5 * sin(r * 5.0 - uTime * 0.6 + a);
        ink = smoke * smoothstep(0.68, 0.10, r) * (0.16 + energy * 0.65);
    } else if (uDraw < 10.5) {
        float ribbon = sin(p.x * 2.6 + uTime * 0.5) * (0.08 + uMid * 0.10) + waveL(uv.x) * 0.14;
        ink = smoothstep(0.05 + 0.02 * snare, 0.0, abs(p.y - ribbon)) * (0.25 + energy * 0.60);
    } else if (uDraw < 13.5) {
        float w = waveL(uv.x) * (0.15 + 0.20 * kick);
        ink = smoothstep(0.036 + 0.015 * snare, 0.0, abs(p.y - w)) * (0.35 + energy * 0.55);
    } else if (uDraw < 14.5) {
        vec2 q = wmpRotate(p, 0.5 + uTime * 0.1);
        float facet = abs(sin(q.x * 6.0) * sin(q.y * 5.0));
        ink = pow(max(facet, 0.001), 4.0) * (0.18 + uHigh * 0.35 + 0.75 * snare);
    } else if (uDraw < 15.5) {
        float lane = abs(p.y + 0.08 * sin(p.x * 2.5 + uTime * 0.4));
        ink = smoothstep(0.05 + 0.02 * kick, 0.0, lane) * (0.20 + energy * 0.55);
    } else if (uDraw < 16.5) {
        float angN = fract(a / 6.2831853 + 0.5);
        float jag1 = (sin(a * 9.0 + uTime * 1.4) + 0.7 * sin(a * 17.0 - uTime * 1.0)) * (0.014 + uHigh * 0.024);
        float w1 = waveL(angN) + 0.55 * waveL(fract(angN * 3.0 + 0.13));
        float t1 = 0.28 + w1 * (0.11 + 0.16 * kick) + jag1;
        ink = smoothstep(0.016, 0.0, abs(r - t1)) * (0.35 + energy * 0.75);
        float w2 = waveR(fract(angN + 0.37));
        ink += smoothstep(0.014, 0.0, abs(r - (0.17 + w2 * 0.10))) * (0.25 + snare * 0.75);
    } else if (uDraw < 17.5) {
        float streak = pow(max(abs(sin(a * 14.0 + uTime * 0.25 + uSeed * 6.0)), 0.001), 5.0);
        float f = fft(fract(abs(a) / 3.14159));
        ink = streak * smoothstep(0.72, 0.04, r) * (0.12 + f * 0.45 + 0.55 * snare)
            + smoothstep(0.14 + 0.06 * kick, 0.0, r) * (0.20 + 0.90 * kick);
    } else if (uDraw < 18.5) {
        float fan = pow(max(0.5 + 0.5 * cos(a * 6.0 - uTime * 0.4), 0.001), 3.0) * smoothstep(0.75, 0.05, r);
        float tTop = 0.28 + waveL(uv.x) * (0.10 + 0.10 * kick);
        float tBot = -0.28 + waveR(uv.x) * (0.10 + 0.10 * snare);
        ink = fan * (0.14 + 0.45 * kick)
            + smoothstep(0.018, 0.0, min(abs(p.y - tTop), abs(p.y - tBot))) * (0.35 + energy * 0.65);
    } else if (uDraw < 19.5) {
        float spin = uTime * 0.25 + r * 3.0;
        vec2 rp = vec2(p.x * cos(spin) - p.y * sin(spin), p.x * sin(spin) + p.y * cos(spin));
        vec2 cf = fract(rp * 7.0) - 0.5;
        ink = smoothstep(0.16, 0.02, length(cf)) * (0.15 + energy * 0.75);
    } else {
        float wobble = sin(p.x * 1.6 + uTime * 0.35) * 0.10 + waveL(uv.x) * 0.09;
        float band = exp(-pow(max(abs(p.y + wobble) * 3.2, 0.001), 2.0));
        float stripe = 0.86 + 0.14 * sin(uv.x * 140.0);
        ink = band * stripe * (0.18 + energy * 0.65);
    }
    return ink;
}

void main() {
    vec2 uvShift = applyWmpShift(vUv);
    vec3 prev = texture(uPrev, uvShift).rgb * clamp(uWmpCfg.z * 0.82 - 0.04, 0.66, 0.84);

    float ink = wmpInject(vUv) * uWmpCfg2.z;
    float uDraw = uWmpCfg.y;
    vec2 p = (vUv - 0.5) * vec2(uRes.x / max(uRes.y, 1.0), 1.0);
    float look = clamp(0.28 + uBass * 0.15 + uOnsets.x * 0.20, 0.04, 0.96);
    if (uDraw > 17.5 && uDraw < 18.5) {
        look = mix(0.92, 0.28, smoothstep(0.0, 0.09, min(abs(p.y - 0.28), abs(p.y + 0.28))));
    } else if (uDraw > 18.5 && uDraw < 19.5) {
        look = fract(atan(p.y, p.x + 0.0001) / 6.2831853 + length(p) * 1.2 + uTime * 0.05);
    } else if (uDraw > 19.5) {
        look = clamp(0.92 - abs(p.y) * 2.3, 0.04, 0.96);
    }
    vec3 inkCol = palCol(look, look, 1.3);
    vec3 mel = melodyOrb(p, palCol(0.95, clamp(0.60 + 0.40 * uMelody.x, 0.0, 1.0), 1.3));
    vec3 col = max(prev, vec3(0.006, 0.007, 0.014)) + inkCol * ink + mel;
    fragColor = vec4(clamp(col, 0.0, 1.0), 1.0);
}
"""
)
