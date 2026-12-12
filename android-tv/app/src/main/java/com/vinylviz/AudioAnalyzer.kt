package com.vinylviz

import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Lock-friendly stereo PCM16 DSP analyzer producing a 512x3 R8 audio texture
 * (row 0 = smoothed FFT spectrum, row 1 = left wave, row 2 = right wave)
 * plus Bass/Mid/High energies and beat onset pulse.
 *
 * Precomputes radix-2 FFT bit-reversal, twiddle factors, log-frequency bin LUT,
 * and log magnitude curve once at init, and computes snapshots off the GL thread.
 */
class AudioAnalyzer {
    companion object {
        const val TEX_WIDTH = 512
        const val TEX_HEIGHT = 3
        private const val FFT_SIZE = 512
        private const val LOG_LUT_SIZE = 1024
    }

    private val ringL = FloatArray(FFT_SIZE)
    private val ringR = FloatArray(FFT_SIZE)
    private var writeIdx = 0

    private val hann = FloatArray(FFT_SIZE) { i ->
        (0.5 * (1.0 - cos(2.0 * PI * i / (FFT_SIZE - 1)))).toFloat()
    }
    private val bitRev = IntArray(FFT_SIZE)
    private val twiddleRe = FloatArray(FFT_SIZE)
    private val twiddleIm = FloatArray(FFT_SIZE)
    private val logBin0 = IntArray(TEX_WIDTH)
    private val logBinFrac = FloatArray(TEX_WIDTH)
    private val logCurveLut = FloatArray(LOG_LUT_SIZE + 1)

    private val fftRe = FloatArray(FFT_SIZE)
    private val fftIm = FloatArray(FFT_SIZE)
    private val mags = FloatArray(FFT_SIZE / 2)
    private val smoothSpec = FloatArray(TEX_WIDTH)

    class Snapshot(
        val textureBytes: ByteArray = ByteArray(TEX_WIDTH * TEX_HEIGHT),
        val bands64: FloatArray = FloatArray(64),
        var metrics: FrameMetrics = FrameMetrics(0f, 0f, 0f, 0f, 0f),
    )

    private val slots = arrayOf(Snapshot(), Snapshot())
    @Volatile private var publishedIdx = 0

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
    @Volatile var gain = 1.4f

    private var avgBass = 0.05f
    private var holdPeakL = 0f
    private var holdPeakR = 0f
    private var avgKick = 0.05f
    private var avgSnare = 0.04f
    private var avgHihat = 0.03f
    private var curKick = 0f
    private var curSnare = 0f
    private var curHihat = 0f
    private val lock = Any()

    private val dspRunning = AtomicBoolean(false)
    private var dspThread: Thread? = null
    private val dspWakeLock = Object()
    @Volatile private var hasNewPcm = false

    init {
        // Precompute bit-reversal indices
        var j = 0
        for (i in 0 until FFT_SIZE) {
            bitRev[i] = j
            var bit = FFT_SIZE shr 1
            while (bit > 0 && (j and bit) != 0) {
                j = j xor bit
                bit = bit shr 1
            }
            j = j xor bit
        }

        // Precompute radix-2 twiddle factors indexed by [half + k]
        var half = 1
        while (half < FFT_SIZE) {
            val len = half shl 1
            val stepAng = -2.0 * PI / len
            for (k in 0 until half) {
                val ang = stepAng * k
                twiddleRe[half + k] = cos(ang).toFloat()
                twiddleIm[half + k] = sin(ang).toFloat()
            }
            half = len
        }

        // Precompute log-spaced FFT bin mapping for 512 columns
        val specHalf = FFT_SIZE / 2
        for (x in 0 until TEX_WIDTH) {
            val t = x.toDouble() / (TEX_WIDTH - 1)
            val fBin = (specHalf - 1).toDouble().pow(t).toFloat()
            val b0 = fBin.toInt().coerceIn(1, specHalf - 2)
            logBin0[x] = b0
            logBinFrac[x] = (fBin - b0).coerceIn(0f, 1f)
        }

        // Precompute log magnitude compression curve
        val denom = ln(8.0)
        for (i in 0..LOG_LUT_SIZE) {
            val m = i.toDouble() / LOG_LUT_SIZE
            logCurveLut[i] = (ln(1.0 + m * 7.0) / denom).toFloat().coerceIn(0f, 1f)
        }
    }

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
                if (nowNs - lastComputeNs >= 8_000_000L) {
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

    fun latestSnapshot(): Snapshot = slots[publishedIdx]

    fun pushStereoPcm16(pcm: ShortArray, frameCount: Int) {
        synchronized(lock) {
            var idx = writeIdx
            for (i in 0 until frameCount) {
                val l = pcm[i * 2] / 32768f
                val r = pcm[i * 2 + 1] / 32768f
                ringL[idx] = l
                ringR[idx] = r
                idx = (idx + 1) and (FFT_SIZE - 1)
            }
            writeIdx = idx
        }
        synchronized(dspWakeLock) {
            hasNewPcm = true
            dspWakeLock.notify()
        }
    }

    fun computeSnapshot(): FrameMetrics {
        val nextIdx = 1 - publishedIdx
        val target = slots[nextIdx]
        val tex = target.textureBytes
        val outBands = target.bands64

        val g = gain
        var sqSum = 0f
        var sqL = 0f
        var sqR = 0f
        var lrDot = 0f
        var maxL = 0f
        var maxR = 0f
        synchronized(lock) {
            val start = writeIdx
            for (i in 0 until FFT_SIZE) {
                val p = (start + i) and (FFT_SIZE - 1)
                val l = (ringL[p] * g).coerceIn(-1f, 1f)
                val r = (ringR[p] * g).coerceIn(-1f, 1f)
                val mono = 0.5f * (l + r)
                sqSum += mono * mono
                sqL += l * l
                sqR += r * r
                lrDot += l * r
                maxL = max(maxL, abs(l))
                maxR = max(maxR, abs(r))
                val rev = bitRev[i]
                fftRe[rev] = mono * hann[i]
                fftIm[rev] = 0f
                tex[TEX_WIDTH + i] = ((l * 0.5f + 0.5f) * 255f).toInt().coerceIn(0, 255).toByte()
                tex[TEX_WIDTH * 2 + i] = ((r * 0.5f + 0.5f) * 255f).toInt().coerceIn(0, 255).toByte()
            }
        }

        val rms = sqrt(sqSum / FFT_SIZE)
        rmsLevel = rms
        fftRadix2(fftRe, fftIm)

        // Compute linear bin magnitudes once (256 sqrts total vs 1024)
        val half = FFT_SIZE / 2
        for (b in 0 until half) {
            val re = fftRe[b]
            val im = fftIm[b]
            mags[b] = sqrt(re * re + im * im)
        }

        // Map 256 linear FFT bins onto 512 log-spaced columns via LUTs
        val invScale = 1f / (FFT_SIZE * 0.12f)
        for (x in 0 until TEX_WIDTH) {
            val b0 = logBin0[x]
            val frac = logBinFrac[x]
            val m0 = mags[b0]
            val m1 = mags[b0 + 1]
            val mag = (m0 + (m1 - m0) * frac) * invScale
            val lutPos = (mag * LOG_LUT_SIZE).toInt().coerceIn(0, LOG_LUT_SIZE)
            val logMag = logCurveLut[lutPos]
            val prev = smoothSpec[x]
            val next = if (logMag > prev) prev * 0.35f + logMag * 0.65f else prev * 0.86f + logMag * 0.14f
            smoothSpec[x] = next
            tex[x] = (next * 255f).toInt().coerceIn(0, 255).toByte()
        }

        // Compute 64 bands + bass/mid/high + kick/snare/hihat onset buckets
        var bSum = 0f
        var mSum = 0f
        var hSum = 0f
        var kSum = 0f
        var sSum = 0f
        var hhSum = 0f
        for (i in 0 until 64) {
            val s0 = i * 8
            var peak = 0f
            for (k in 0 until 8) {
                peak = max(peak, smoothSpec[s0 + k])
            }
            outBands[i] = peak
            when {
                i < 12 -> bSum += peak
                i < 36 -> mSum += peak
                else -> hSum += peak
            }
            if (i <= 5) kSum += peak
            if (i in 14..32) sSum += peak
            if (i >= 44) hhSum += peak
        }

        val bVal = (bSum / 12f).coerceIn(0f, 1f)
        val mVal = (mSum / 24f).coerceIn(0f, 1f)
        val hVal = (hSum / 28f).coerceIn(0f, 1f)

        bass = bVal
        mid = mVal
        high = hVal

        avgBass = avgBass * 0.94f + bVal * 0.06f
        val hit = if (bVal > avgBass * 1.32f && bVal > 0.18f) min(1f, (bVal - avgBass) * 3.5f) else 0f
        val beatVal = max(beat * 0.84f, hit)
        beat = beatVal

        val rmsLVal = sqrt(sqL / FFT_SIZE).coerceIn(0f, 1f)
        val rmsRVal = sqrt(sqR / FFT_SIZE).coerceIn(0f, 1f)
        holdPeakL = max(holdPeakL * 0.965f, maxL).coerceIn(0f, 1f)
        holdPeakR = max(holdPeakR * 0.965f, maxR).coerceIn(0f, 1f)
        val corrVal = (lrDot / sqrt(sqL * sqR + 1e-6f)).coerceIn(-1f, 1f)

        val kickBand = (kSum / 6f).coerceIn(0f, 1f)
        val snareBand = (sSum / 19f).coerceIn(0f, 1f)
        val hihatBand = (hhSum / 20f).coerceIn(0f, 1f)

        avgKick = avgKick * 0.92f + kickBand * 0.08f
        val kHit = if (kickBand > avgKick * 1.28f && kickBand > 0.14f) min(1f, (kickBand - avgKick) * 3.8f) else 0f
        curKick = max(curKick * 0.80f, kHit)

        avgSnare = avgSnare * 0.93f + snareBand * 0.07f
        val sHit = if (snareBand > avgSnare * 1.25f && snareBand > 0.10f) min(1f, (snareBand - avgSnare) * 4.2f) else 0f
        curSnare = max(curSnare * 0.82f, sHit)

        avgHihat = avgHihat * 0.91f + hihatBand * 0.09f
        val hHit = if (hihatBand > avgHihat * 1.22f && hihatBand > 0.05f) min(1f, (hihatBand - avgHihat) * 4.8f) else 0f
        curHihat = max(curHihat * 0.78f, hHit)

        val fm = FrameMetrics(
            bVal, mVal, hVal, beatVal, rms,
            rmsLVal, rmsRVal, holdPeakL, holdPeakR, corrVal,
            curKick, curSnare, curHihat,
        )
        target.metrics = fm
        publishedIdx = nextIdx
        return fm
    }

    fun snapshot(outBands64: FloatArray? = null): FrameMetrics {
        val snap = slots[publishedIdx]
        if (outBands64 != null) {
            val n = min(outBands64.size, 64)
            System.arraycopy(snap.bands64, 0, outBands64, 0, n)
        }
        return snap.metrics
    }

    private fun fftRadix2(re: FloatArray, im: FloatArray) {
        val n = re.size
        var len = 2
        while (len <= n) {
            val half = len shr 1
            var i = 0
            while (i < n) {
                for (k in 0 until half) {
                    val wRe = twiddleRe[half + k]
                    val wIm = twiddleIm[half + k]
                    val idx1 = i + k
                    val idx2 = idx1 + half
                    val uRe = re[idx1]
                    val uIm = im[idx1]
                    val r2 = re[idx2]
                    val i2 = im[idx2]
                    val vRe = r2 * wRe - i2 * wIm
                    val vIm = r2 * wIm + i2 * wRe
                    re[idx1] = uRe + vRe
                    im[idx1] = uIm + vIm
                    re[idx2] = uRe - vRe
                    im[idx2] = uIm - vIm
                }
                i += len
            }
            len = len shl 1
        }
    }

    data class FrameMetrics(
        val bass: Float,
        val mid: Float,
        val high: Float,
        val beat: Float,
        val rms: Float,
        val rmsL: Float = rms,
        val rmsR: Float = rms,
        val peakL: Float = rms,
        val peakR: Float = rms,
        val corr: Float = 0.5f,
        val kick: Float = beat,
        val snare: Float = 0f,
        val hihat: Float = 0f,
    )
}
