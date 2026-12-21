package com.vinylviz

import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.ReentrantReadWriteLock
import kotlin.math.min

/**
 * Triple-buffered, zero-allocation JNI wrapper around the native C++ DSP 2.0 engine
 * (`libvinylviz_dsp.so`):
 *  - Single complex stereo 2048-pt FFT (`L + i*R`, ~2x faster than dual real FFTs)
 *  - Complex inter-channel coherence vocal isolation & harmonic stereo pan
 *  - Causal 15-frame median HPSS + multi-frame lag SuperFlux (lag=2)
 *  - Clean pre-gain 5-band musical crossover (subBass, punchBass, lowMid, presence, brilliance)
 *  - Log-frequency spectral salience + 5-harmonic melody F0 tracker with velocity
 *  - Octave-balanced soft-Gaussian chromagram + Harte 6D HCDF (`chordChange`)
 *  - Fixed sample-clocked BPM comb filter + True Bar-1 downbeat scorer + `sectionDrop`
 *  - Rock/electronic continuous adaptive routing (`electronicScore`)
 */
class AudioAnalyzer {
    companion object {
        const val TEX_WIDTH = 512
        const val TEX_HEIGHT = 3
        const val METRICS_COUNT = 36
        val NOTE_NAMES = arrayOf("C", "C#", "D", "D#", "E", "F", "F#", "G", "G#", "A", "A#", "B")

        @Volatile var nativeLoaded = false
            private set

        init {
            var loaded = false
            var lastErr: Throwable? = null
            try {
                System.loadLibrary("vinylviz_dsp")
                loaded = true
            } catch (t: Throwable) {
                lastErr = t
                val hostLib = System.getProperty("vinylviz.dsp.hostlib")
                if (!hostLib.isNullOrBlank()) {
                    try {
                        System.load(hostLib)
                        loaded = true
                    } catch (t2: Throwable) {
                        lastErr = t2
                    }
                }
            }
            if (!loaded) {
                System.err.println("VinylVizDSP: failed to load libvinylviz_dsp (${lastErr?.message ?: "unknown error"}); DSP metrics will stay zero")
            }
            nativeLoaded = loaded
        }

        @JvmStatic private external fun nativeCreate(): Long
        @JvmStatic private external fun nativeDestroy(ptr: Long)
        @JvmStatic private external fun nativeSetParams(ptr: Long, packed12: FloatArray)
        @JvmStatic private external fun nativePushPcm16(ptr: Long, pcm: ShortArray, frameCount: Int)
        @JvmStatic private external fun nativeComputeSnapshot(
            ptr: Long,
            outTex: ByteArray,
            outBands64: FloatArray,
            outMetrics36: FloatArray,
            nowNs: Long,
        )
    }

    class FrameMetrics(
        var bass: Float = 0f,
        var mid: Float = 0f,
        var high: Float = 0f,
        var beat: Float = 0f,
        var rms: Float = 0f,
        var rmsL: Float = rms,
        var rmsR: Float = rms,
        var peakL: Float = rms,
        var peakR: Float = rms,
        var corr: Float = 0.5f,
        var kick: Float = beat,
        var snare: Float = 0f,
        var hihat: Float = 0f,
        var centroid: Float = 0.5f,
        var flatness: Float = 0.2f,
        var idleLevel: Float = 0f,
        var bpm: Float = 0f,
        var beatPhase: Float = 0f,
        var hype: Float = 0.35f,
        var chromaHue: Float = 0f,
        var dominantPitch: Int = 0,
        var melodyPitch: Float = 0.5f,
        var melodyStrength: Float = 0f,
        var melodyOnset: Float = 0f,
        var melodyPan: Float = 0f,
        var downbeat: Float = 0f,
        var vocalLevel: Float = 0f,
        var vocalOnset: Float = 0f,
        var subBass: Float = 0f,
        var chordChange: Float = 0f,
        var sectionDrop: Float = 0f,
        var melodyVelocity: Float = 0f,
        var electronicScore: Float = 0.5f,
        var punchBass: Float = 0f,
    ) {
        fun copy(): FrameMetrics = FrameMetrics().also { it.copyFrom(this) }

        fun copyFrom(src: FrameMetrics) {
            bass = src.bass
            mid = src.mid
            high = src.high
            beat = src.beat
            rms = src.rms
            rmsL = src.rmsL
            rmsR = src.rmsR
            peakL = src.peakL
            peakR = src.peakR
            corr = src.corr
            kick = src.kick
            snare = src.snare
            hihat = src.hihat
            centroid = src.centroid
            flatness = src.flatness
            idleLevel = src.idleLevel
            bpm = src.bpm
            beatPhase = src.beatPhase
            hype = src.hype
            chromaHue = src.chromaHue
            dominantPitch = src.dominantPitch
            melodyPitch = src.melodyPitch
            melodyStrength = src.melodyStrength
            melodyOnset = src.melodyOnset
            melodyPan = src.melodyPan
            downbeat = src.downbeat
            vocalLevel = src.vocalLevel
            vocalOnset = src.vocalOnset
            subBass = src.subBass
            chordChange = src.chordChange
            sectionDrop = src.sectionDrop
            melodyVelocity = src.melodyVelocity
            electronicScore = src.electronicScore
            punchBass = src.punchBass
        }

        fun loadFromArray(m: FloatArray) {
            bass = m[0]
            mid = m[1]
            high = m[2]
            beat = m[3]
            rms = m[4]
            rmsL = m[5]
            rmsR = m[6]
            peakL = m[7]
            peakR = m[8]
            corr = m[9]
            kick = m[10]
            snare = m[11]
            hihat = m[12]
            centroid = m[13]
            flatness = m[14]
            idleLevel = m[15]
            bpm = m[16]
            beatPhase = m[17]
            hype = m[18]
            chromaHue = m[19]
            dominantPitch = m[20].toInt().coerceIn(0, 11)
            melodyPitch = m[21]
            melodyStrength = m[22]
            melodyOnset = m[23]
            melodyPan = m[24]
            downbeat = m[25]
            vocalLevel = m[26]
            vocalOnset = m[27]
            subBass = m[30]
            chordChange = m[31]
            sectionDrop = m[32]
            melodyVelocity = m[33]
            electronicScore = m[34]
            punchBass = m[35]
        }
    }

    class Snapshot(
        val textureBytes: ByteArray = ByteArray(TEX_WIDTH * TEX_HEIGHT),
        val bands64: FloatArray = FloatArray(64),
        val metrics: FrameMetrics = FrameMetrics(),
        internal val slotIndex: Int = 0,
    )

    private val nativeLock = ReentrantReadWriteLock()
    @Volatile private var nativePtr: Long = if (nativeLoaded) nativeCreate() else 0L

    // Ref-counted 4-slot buffer pool so multiple concurrent readers never clobber or unpin each other
    private val slotLock = Any()
    private val slots = Array(4) { Snapshot(slotIndex = it) }
    private val slotRefs = IntArray(4)
    @Volatile private var publishedIdx = 0
    private val metricsScratch = FloatArray(METRICS_COUNT)
    private val paramsScratch = FloatArray(12)
    @Volatile private var paramsDirty = true

    val textureBytes: ByteArray
        get() = slots[publishedIdx].textureBytes

    @Volatile var bass = 0f
        private set
    @Volatile var mid = 0f
        private set
    @Volatile var high = 0f
        private set
    @Volatile var beat = 0f
        private set
    @Volatile var rmsLevel = 0f
        private set
    @Volatile var rawRmsLevel = 0f
        private set
    @Volatile var agcMultiplier = 1.0f
        private set

    @Volatile var lastKick = 0f
        private set
    @Volatile var lastSnare = 0f
        private set
    @Volatile var lastDownbeat = 0f
        private set
    @Volatile var lastVocalLevel = 0f
        private set
    @Volatile var lastVocalOnset = 0f
        private set
    @Volatile var lastHype = 0f
        private set
    @Volatile var lastSubBass = 0f
        private set
    @Volatile var lastChordChange = 0f
        private set
    @Volatile var lastSectionDrop = 0f
        private set
    @Volatile var lastElectronicScore = 0.5f
        private set

    // Tunable live DSP parameters
    @Volatile var gain = 1.4f
        set(v) { field = v; paramsDirty = true }
    @Volatile var autoGainEnabled = true
        set(v) { field = v; paramsDirty = true }
    @Volatile var trebleTilt = 1.0f
        set(v) { field = v; paramsDirty = true }
    @Volatile var noiseFloorDb = -55f
        set(v) { field = v; paramsDirty = true }
    @Volatile var gravityStrength = 1.0f
        set(v) { field = v; paramsDirty = true }
    @Volatile var spatialSmooth = 0.35f
        set(v) { field = v; paramsDirty = true }
    @Volatile var onsetSensitivity = 1.0f
        set(v) { field = v; paramsDirty = true }
    @Volatile var audioTimeScale = 1.0f
        set(v) { field = v; paramsDirty = true }
    @Volatile var scopeTriggerEnabled = true
        set(v) { field = v; paramsDirty = true }
    @Volatile var ambientIdleEnabled = true
        set(v) { field = v; paramsDirty = true }
    @Volatile var rumbleFilterEnabled = true
        set(v) { field = v; paramsDirty = true }
    @Volatile var softKneeEnabled = true
        set(v) { field = v; paramsDirty = true }

    private val dspRunning = AtomicBoolean(false)
    private var dspThread: Thread? = null
    private val dspWakeLock = Object()
    @Volatile private var hasNewPcm = false

    fun startDspThread() {
        if (!dspRunning.compareAndSet(false, true)) return
        dspThread = Thread({
            var lastComputeNs = 0L
            while (dspRunning.get()) {
                synchronized(dspWakeLock) {
                    while (dspRunning.get() && !hasNewPcm) {
                        try {
                            dspWakeLock.wait(20)
                        } catch (_: InterruptedException) {
                            break
                        }
                    }
                    hasNewPcm = false
                }
                if (!dspRunning.get()) break
                val nowNs = System.nanoTime()
                if (nowNs - lastComputeNs >= 2_000_000L) {
                    computeSnapshot()
                    lastComputeNs = nowNs
                }
            }
        }, "VinylDsp").apply {
            priority = Thread.NORM_PRIORITY + 1
            start()
        }
    }

    fun stopDspThread() {
        if (!dspRunning.compareAndSet(true, false)) return
        synchronized(dspWakeLock) {
            dspWakeLock.notifyAll()
        }
        dspThread?.join(500)
        dspThread = null
    }

    fun destroy() {
        stopDspThread()
        val wl = nativeLock.writeLock()
        wl.lock()
        try {
            val ptr = nativePtr
            nativePtr = 0L
            if (ptr != 0L && nativeLoaded) {
                nativeDestroy(ptr)
            }
        } finally {
            wl.unlock()
        }
    }

    /**
     * Returns the latest published snapshot without allocation.
     * Prefer [acquireSnapshot] / [releaseSnapshot] for multi-field GL/LED reads.
     */
    fun latestSnapshot(): Snapshot = slots[publishedIdx]

    fun acquireSnapshot(): Snapshot {
        synchronized(slotLock) {
            val idx = publishedIdx
            slotRefs[idx]++
            return slots[idx]
        }
    }

    fun releaseSnapshot(snap: Snapshot) {
        synchronized(slotLock) {
            val idx = snap.slotIndex
            if (idx in slotRefs.indices && slotRefs[idx] > 0) {
                slotRefs[idx]--
            }
        }
    }

    fun pushStereoPcm16(pcm: ShortArray, frameCount: Int) {
        val rl = nativeLock.readLock()
        rl.lock()
        try {
            val ptr = nativePtr
            if (ptr != 0L && frameCount > 0) {
                nativePushPcm16(ptr, pcm, frameCount)
            }
        } finally {
            rl.unlock()
        }
        synchronized(dspWakeLock) {
            hasNewPcm = true
            dspWakeLock.notify()
        }
    }

    fun computeSnapshot(): FrameMetrics {
        val writeSlot = synchronized(slotLock) {
            val pub = publishedIdx
            var chosen = -1
            for (i in slots.indices) {
                if (i != pub && slotRefs[i] == 0) {
                    chosen = i
                    break
                }
            }
            if (chosen < 0) (pub + 1) % slots.size else chosen
        }
        val target = slots[writeSlot]

        val rl = nativeLock.readLock()
        rl.lock()
        try {
            val ptr = nativePtr
            if (ptr != 0L) {
                if (paramsDirty) {
                    paramsDirty = false
                    paramsScratch[0] = gain
                    paramsScratch[1] = if (autoGainEnabled) 1f else 0f
                    paramsScratch[2] = trebleTilt
                    paramsScratch[3] = noiseFloorDb
                    paramsScratch[4] = gravityStrength
                    paramsScratch[5] = spatialSmooth
                    paramsScratch[6] = onsetSensitivity
                    paramsScratch[7] = audioTimeScale
                    paramsScratch[8] = if (scopeTriggerEnabled) 1f else 0f
                    paramsScratch[9] = if (ambientIdleEnabled) 1f else 0f
                    paramsScratch[10] = if (rumbleFilterEnabled) 1f else 0f
                    paramsScratch[11] = if (softKneeEnabled) 1f else 0f
                    nativeSetParams(ptr, paramsScratch)
                }
                nativeComputeSnapshot(ptr, target.textureBytes, target.bands64, metricsScratch, System.nanoTime())
                target.metrics.loadFromArray(metricsScratch)
                bass = metricsScratch[0]
                mid = metricsScratch[1]
                high = metricsScratch[2]
                beat = metricsScratch[3]
                rmsLevel = metricsScratch[4]
                lastKick = metricsScratch[10]
                lastSnare = metricsScratch[11]
                lastDownbeat = metricsScratch[25]
                lastVocalLevel = metricsScratch[26]
                lastVocalOnset = metricsScratch[27]
                lastHype = metricsScratch[18]
                rawRmsLevel = metricsScratch[28]
                agcMultiplier = metricsScratch[29]
                lastSubBass = metricsScratch[30]
                lastChordChange = metricsScratch[31]
                lastSectionDrop = metricsScratch[32]
                lastElectronicScore = metricsScratch[34]
            }
        } finally {
            rl.unlock()
        }

        synchronized(slotLock) {
            publishedIdx = writeSlot
        }
        return target.metrics
    }

    fun snapshot(outBands64: FloatArray? = null): FrameMetrics {
        val snap = acquireSnapshot()
        try {
            if (outBands64 != null) {
                val n = min(outBands64.size, 64)
                System.arraycopy(snap.bands64, 0, outBands64, 0, n)
            }
            return snap.metrics
        } finally {
            releaseSnapshot(snap)
        }
    }
}
