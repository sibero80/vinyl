package com.vinylviz

import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tanh

/**
 * Lock-friendly stereo PCM16 DSP analyzer producing a 512x3 R8 audio texture
 * (row 0 = smoothed FFT spectrum, row 1 = left wave, row 2 = right wave)
 * plus Bass/Mid/High energies, stereo VU/correlation, and spectral-flux onsets.
 *
 * Uses a 2048-point radix-2 FFT (23.4 Hz/bin @ 48 kHz), gated slow AGC,
 * +3 dB/oct pink-noise tilt with configurable dB floor, Newtonian bar gravity,
 * 5-tap Monstercat spatial smoothing, and half-wave rectified per-bin spectral flux.
 */
class AudioAnalyzer {
    companion object {
        const val TEX_WIDTH = 512
        const val TEX_HEIGHT = 3
        private const val FFT_SIZE = 2048
        private const val SPEC_BINS = FFT_SIZE / 2
        private const val SAMPLE_RATE = 48000f
        val NOTE_NAMES = arrayOf("C", "C#", "D", "D#", "E", "F", "F#", "G", "G#", "A", "A#", "B")
    }

    private val ringL = FloatArray(FFT_SIZE)
    private val ringR = FloatArray(FFT_SIZE)
    private var writeIdx = 0

    private val workL = FloatArray(FFT_SIZE)
    private val workR = FloatArray(FFT_SIZE)

    private val hann = FloatArray(FFT_SIZE) { i ->
        (0.5 * (1.0 - cos(2.0 * PI * i / (FFT_SIZE - 1)))).toFloat()
    }
    private val bitRev = IntArray(FFT_SIZE)
    private val twiddleRe = FloatArray(FFT_SIZE)
    private val twiddleIm = FloatArray(FFT_SIZE)
    private val logBinStart = IntArray(TEX_WIDTH)
    private val logBinEnd = IntArray(TEX_WIDTH)
    private val logBinFrac = FloatArray(TEX_WIDTH)
    private val octavesFromRef = FloatArray(TEX_WIDTH)

    private val fftRe = FloatArray(FFT_SIZE)
    private val fftIm = FloatArray(FFT_SIZE)
    private val sideRe = FloatArray(FFT_SIZE)
    private val sideIm = FloatArray(FFT_SIZE)
    private val mags = FloatArray(SPEC_BINS)
    private val sideMags = FloatArray(SPEC_BINS)
    private val binEma = FloatArray(SPEC_BINS)
    private val harmMags = FloatArray(SPEC_BINS)
    private val percMags = FloatArray(SPEC_BINS)
    private val curPercLog = FloatArray(SPEC_BINS)
    private val prevPercLog = FloatArray(SPEC_BINS)
    private val harmCumSum = FloatArray(264)
    private val centerEma = FloatArray(SPEC_BINS)
    private val centerHarm = FloatArray(SPEC_BINS)
    private val centerCumSum = FloatArray(264)
    private val centerSal = FloatArray(256)
    private val centerHps = FloatArray(86)
    private val binPitchClass = IntArray(SPEC_BINS) { -1 }
    private val chromaRaw = FloatArray(12)
    private val chromaSmooth = FloatArray(12)
    private val salience = FloatArray(256)
    private val hpsScores = FloatArray(86)
    private val ossRing = FloatArray(256)
    private val ossWork = FloatArray(220)
    private val acCorr = FloatArray(188)
    private val smoothSpec = FloatArray(TEX_WIDTH)
    private val fallVel = FloatArray(TEX_WIDTH)
    private val displaySpec = FloatArray(TEX_WIDTH)

    // 2nd-order Butterworth 28 Hz turntable rumble HPF (DSP path only)
    private val hpfB0: Double
    private val hpfB1: Double
    private val hpfB2: Double
    private val hpfA1: Double
    private val hpfA2: Double
    private var hpfX1L = 0.0
    private var hpfX2L = 0.0
    private var hpfY1L = 0.0
    private var hpfY2L = 0.0
    private var hpfX1R = 0.0
    private var hpfX2R = 0.0
    private var hpfY1R = 0.0
    private var hpfY2R = 0.0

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
    @Volatile var rawRmsLevel = 0f
        private set
    @Volatile var agcMultiplier = 1.0f
        private set

    // Tunable live DSP parameters
    @Volatile var gain = 1.4f
    @Volatile var autoGainEnabled = true
    @Volatile var trebleTilt = 1.0f
    @Volatile var noiseFloorDb = -55f
    @Volatile var gravityStrength = 1.0f
    @Volatile var spatialSmooth = 0.35f
    @Volatile var onsetSensitivity = 1.0f
    @Volatile var audioTimeScale = 1.0f
    @Volatile var scopeTriggerEnabled = true
    @Volatile var ambientIdleEnabled = true
    @Volatile var rumbleFilterEnabled = true
    @Volatile var softKneeEnabled = true

    private var agcMult = 1.0f
    private var lastSnapshotNs = 0L
    private var silenceSec = 0f
    private var curIdleLevel = 0f
    private var smoothCentroid = 0.5f
    private var smoothFlatness = 0.2f
    private var smoothChromaHue = 0f
    private var domPitch = 0
    private var shortEnergy = 0.15f
    private var longEnergy = 0.15f
    private var smoothHype = 0.35f
    private var ossWrite = 0
    private var ossFilled = 0
    private var totalPushedFrames = 0L
    private var lastSnapFrames = 0L
    private var ossAccumFrames = 0L
    private var avgOssRaw = 0f
    private var ossPeak = 0f
    private var bpmEvalAccum = 0f
    private var estBpm = 0f
    private var bpmCandBpm = 0f
    private var bpmCandHits = 0
    private var beatPhase = 0f
    private var beatInBar = 0
    private var curDownbeat = 0f
    private var smoothMelPitch = 0.5f
    private var smoothMelStrength = 0f
    private var curMelOnset = 0f
    private var smoothMelPan = 0f
    private var smoothVocalLevel = 0f
    private var curVocalOnset = 0f
    private var prevRawVocal = 0f
    private var vocalRefracSec = 0f
    private var avgVocalScore = 14.0f
    private var prevMelBin = 24f
    private var avgHps = 0.5f
    private var peakHps = 2.0f
    private var prevRawMelStr = 0f
    private var lastLockedPitch = 0.5f
    private var melRefracSec = 0f
    private var holdPeakL = 0f
    private var holdPeakR = 0f
    private var avgKickFlux = 0.01f
    private var avgSnareFlux = 0.01f
    private var avgHihatFlux = 0.004f
    private var peakKickFlux = 0.08f
    private var peakSnareFlux = 0.05f
    private var prevKickFlux = 0f
    private var prev2KickFlux = 0f
    private var prevSnareFlux = 0f
    private var prev2SnareFlux = 0f
    private var kickRefracSec = 0f
    private var snareRefracSec = 0f
    private var curKick = 0f
    private var curSnare = 0f
    private var curHihat = 0f
    private val lock = Any()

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

        // Precompute log-spaced FFT bin mapping (28 Hz .. 18 kHz) and octave tilt LUT
        val binHz = SAMPLE_RATE.toDouble() / FFT_SIZE
        val fMin = 28.0
        val fMax = 18000.0
        val ratio = fMax / fMin
        for (x in 0 until TEX_WIDTH) {
            val t = x.toDouble() / (TEX_WIDTH - 1)
            val freq = fMin * ratio.pow(t)
            val fBin = freq / binHz
            val b0 = floor(fBin).toInt().coerceIn(1, SPEC_BINS - 2)
            logBinStart[x] = b0
            logBinFrac[x] = (fBin - b0).toFloat().coerceIn(0f, 1f)
            octavesFromRef[x] = (ln(freq / 250.0) / ln(2.0)).toFloat()
        }
        for (x in 0 until TEX_WIDTH) {
            if (x < TEX_WIDTH - 1) {
                val nextB = logBinStart[x + 1]
                logBinEnd[x] = (nextB - 1).coerceIn(logBinStart[x], SPEC_BINS - 1)
            } else {
                logBinEnd[x] = logBinStart[x]
            }
        }

        // Precompute 12-note pitch classes (46.9 Hz .. 6 kHz)
        for (b in 2..256) {
            val freq = b * (SAMPLE_RATE.toDouble() / FFT_SIZE)
            val midi = 69.0 + 12.0 * (ln(freq / 440.0) / ln(2.0))
            binPitchClass[b] = ((midi.roundToInt() % 12) + 12) % 12
        }

        // Precompute 28 Hz Butterworth HPF biquad coefficients
        val w0 = 2.0 * PI * 28.0 / 48000.0
        val cosW0 = cos(w0)
        val sinW0 = sin(w0)
        val alpha = sinW0 / (2.0 * 0.70710678)
        val a0 = 1.0 + alpha
        hpfB0 = ((1.0 + cosW0) * 0.5) / a0
        hpfB1 = -(1.0 + cosW0) / a0
        hpfB2 = hpfB0
        hpfA1 = (-2.0 * cosW0) / a0
        hpfA2 = (1.0 - alpha) / a0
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

    fun latestSnapshot(): Snapshot = slots[publishedIdx]

    fun pushStereoPcm16(pcm: ShortArray, frameCount: Int) {
        synchronized(lock) {
            var idx = writeIdx
            val useHpf = rumbleFilterEnabled
            for (i in 0 until frameCount) {
                val rawL = pcm[i * 2] / 32768.0
                val rawR = pcm[i * 2 + 1] / 32768.0
                val yL = hpfB0 * rawL + hpfB1 * hpfX1L + hpfB2 * hpfX2L - hpfA1 * hpfY1L - hpfA2 * hpfY2L
                hpfX2L = hpfX1L
                hpfX1L = rawL
                hpfY2L = hpfY1L
                hpfY1L = yL

                val yR = hpfB0 * rawR + hpfB1 * hpfX1R + hpfB2 * hpfX2R - hpfA1 * hpfY1R - hpfA2 * hpfY2R
                hpfX2R = hpfX1R
                hpfX1R = rawR
                hpfY2R = hpfY1R
                hpfY1R = yR

                ringL[idx] = (if (useHpf) yL else rawL).toFloat()
                ringR[idx] = (if (useHpf) yR else rawR).toFloat()
                idx = (idx + 1) and (FFT_SIZE - 1)
            }
            writeIdx = idx
            totalPushedFrames += frameCount
        }
        synchronized(dspWakeLock) {
            hasNewPcm = true
            dspWakeLock.notify()
        }
    }

    fun computeSnapshot(): FrameMetrics {
        val nowNs = System.nanoTime()
        val wallDtSec = if (lastSnapshotNs == 0L) {
            1f / 60f
        } else {
            ((nowNs - lastSnapshotNs) / 1e9f).coerceIn(0.004f, 0.05f)
        }
        lastSnapshotNs = nowNs

        val nextIdx = 1 - publishedIdx
        val target = slots[nextIdx]
        val tex = target.textureBytes
        val outBands = target.bands64

        val curFrames: Long
        synchronized(lock) {
            curFrames = totalPushedFrames
            val start = writeIdx
            val tail = FFT_SIZE - start
            System.arraycopy(ringL, start, workL, 0, tail)
            System.arraycopy(ringR, start, workR, 0, tail)
            if (start > 0) {
                System.arraycopy(ringL, 0, workL, tail, start)
                System.arraycopy(ringR, 0, workR, tail, start)
            }
        }
        val deltaFrames = if (lastSnapFrames == 0L) 0L else (curFrames - lastSnapFrames).coerceIn(0L, 4800L)
        lastSnapFrames = curFrames
        val dtSec = if (deltaFrames > 0L) (deltaFrames / SAMPLE_RATE).coerceIn(0.004f, 0.05f) else wallDtSec

        // Measure raw RMS for gated slow AGC
        var rawSqSum = 0f
        for (i in 0 until FFT_SIZE) {
            val m = 0.5f * (workL[i] + workR[i])
            rawSqSum += m * m
        }
        val rawRms = sqrt(rawSqSum / FFT_SIZE)
        rawRmsLevel = rawRms

        val gateRms = 0.008f
        val targetRms = 0.22f
        if (!autoGainEnabled) {
            agcMult += (1f - agcMult) * min(1f, dtSec * 4f)
        } else if (rawRms > gateRms) {
            val desired = (targetRms / rawRms).coerceIn(0.35f, 3.2f)
            val tau = if (desired < agcMult) 0.45f else 3.5f
            val alpha = 1f - exp(-dtSec / tau)
            agcMult += (desired - agcMult) * alpha
        } else {
            agcMult += (1f - agcMult) * (1f - exp(-dtSec / 8.0f))
        }
        agcMultiplier = agcMult

        if (ambientIdleEnabled) {
            if (rawRms <= 0.008f) {
                silenceSec = min(60f, silenceSec + dtSec)
            } else if (rawRms > 0.012f) {
                silenceSec = 0f
            }
            val targetIdle = if (silenceSec > 8f) ((silenceSec - 8f) / 5f).coerceIn(0f, 1f) else 0f
            val rate = if (targetIdle > curIdleLevel) dtSec * 0.6f else dtSec * 3.5f
            curIdleLevel += (targetIdle - curIdleLevel) * min(1f, rate)
        } else {
            silenceSec = 0f
            curIdleLevel += (0f - curIdleLevel) * min(1f, dtSec * 4f)
        }

        val effGain = (gain * agcMult).coerceIn(0.2f, 6.0f)

        var waveStart = FFT_SIZE - TEX_WIDTH
        if (scopeTriggerEnabled && rawRms > 0.01f) {
            var armed = false
            val hyst = -0.012f
            var bestStart = -1
            var prevM = 0.5f * (workL[512] + workR[512])
            for (i in 513..(FFT_SIZE - TEX_WIDTH)) {
                val curM = 0.5f * (workL[i] + workR[i])
                if (prevM <= hyst) armed = true
                if (armed && prevM < 0f && curM >= 0f) {
                    bestStart = i
                    armed = false
                }
                prevM = curM
            }
            if (bestStart >= 0) waveStart = bestStart
        }
        for (wIdx in 0 until TEX_WIDTH) {
            val l = tanh((workL[waveStart + wIdx] * effGain).toDouble()).toFloat()
            val r = tanh((workR[waveStart + wIdx] * effGain).toDouble()).toFloat()
            tex[TEX_WIDTH + wIdx] = ((l * 0.5f + 0.5f) * 255f).toInt().coerceIn(0, 255).toByte()
            tex[TEX_WIDTH * 2 + wIdx] = ((r * 0.5f + 0.5f) * 255f).toInt().coerceIn(0, 255).toByte()
        }

        // Unclipped pre-gain FFTs for Mid=(L+R)/2 and Side=(L-R)/2 so high user gain never distorts DSP
        val dspScale = agcMult.coerceIn(0.35f, 3.6f)
        var sqSum = 0f
        var sqL = 0f
        var sqR = 0f
        var lrDot = 0f
        var maxL = 0f
        var maxR = 0f
        for (i in 0 until FFT_SIZE) {
            val rawL = workL[i]
            val rawR = workR[i]
            val midSample = 0.5f * (rawL + rawR)
            val sideSample = 0.5f * (rawL - rawR)
            val rev = bitRev[i]
            val h = hann[i]
            fftRe[rev] = midSample * h
            fftIm[rev] = 0f
            sideRe[rev] = sideSample * h
            sideIm[rev] = 0f

            val l = (rawL * effGain).coerceIn(-1f, 1f)
            val r = (rawR * effGain).coerceIn(-1f, 1f)
            val mVis = 0.5f * (l + r)
            sqSum += mVis * mVis
            sqL += l * l
            sqR += r * r
            lrDot += l * r
            maxL = max(maxL, abs(l))
            maxR = max(maxR, abs(r))
        }

        val rms = sqrt(sqSum / FFT_SIZE)
        rmsLevel = rms
        fftRadix2(fftRe, fftIm)
        fftRadix2(sideRe, sideIm)

        for (b in 0 until SPEC_BINS) {
            val re = fftRe[b]
            val im = fftIm[b]
            mags[b] = sqrt(re * re + im * im) * dspScale
            val sre = sideRe[b]
            val sim = sideIm[b]
            sideMags[b] = sqrt(sre * sre + sim * sim) * dspScale
        }

        // Spectral centroid (180 Hz .. 4.8 kHz normalized 0..1) and flatness (93 Hz .. 9.4 kHz)
        var centW = 0f
        var centM = 0f
        for (b in 1..682) {
            val m = mags[b]
            centW += b * m
            centM += m
        }
        if (centM > 1e-4f) {
            val cHz = (centW / centM) * (SAMPLE_RATE / FFT_SIZE)
            val rawC = (ln(cHz.coerceIn(180f, 4800f) / 180f) / ln(4800f / 180f)).coerceIn(0f, 1f)
            smoothCentroid += (rawC - smoothCentroid) * (1f - exp(-dtSec / 0.6f))
        }
        var flatLogSum = 0f
        var flatLinSum = 0f
        for (b in 4..400) {
            val v = mags[b] + 1e-4f
            flatLogSum += ln(v)
            flatLinSum += v
        }
        val flatN = 397f
        val geoMean = exp(flatLogSum / flatN)
        val arithMean = flatLinSum / flatN
        val rawFlat = (geoMean / arithMean).coerceIn(0f, 1f)
        smoothFlatness += (rawFlat - smoothFlatness) * (1f - exp(-dtSec / 0.25f))

        // 12-note Chromagram (bins 2..256 -> C..B) & circular pitch-class hue
        chromaRaw.fill(0f)
        for (b in 2..256) {
            val pc = binPitchClass[b]
            if (pc >= 0) chromaRaw[pc] += mags[b]
        }
        var maxChroma = 1e-4f
        for (p in 0 until 12) {
            if (chromaRaw[p] > maxChroma) maxChroma = chromaRaw[p]
        }
        val chromaAlpha = 1f - exp(-dtSec / 0.35f)
        var bestPc = 0
        var bestPcVal = -1f
        var sinSum = 0.0
        var cosSum = 0.0
        for (p in 0 until 12) {
            val normC = (chromaRaw[p] / maxChroma).coerceIn(0f, 1f)
            val smC = chromaSmooth[p] + (normC - chromaSmooth[p]) * chromaAlpha
            chromaSmooth[p] = smC
            if (smC > bestPcVal) {
                bestPcVal = smC
                bestPc = p
            }
            val ang = (2.0 * PI * p) / 12.0
            sinSum += smC * sin(ang)
            cosSum += smC * cos(ang)
        }
        domPitch = bestPc
        val rawHue = (((atan2(sinSum, cosSum) / (2.0 * PI)) + 1.0) % 1.0).toFloat()
        var hueDiff = rawHue - smoothChromaHue
        if (hueDiff > 0.5f) hueDiff -= 1f
        if (hueDiff < -0.5f) hueDiff += 1f
        smoothChromaHue = ((smoothChromaHue + hueDiff * (1f - exp(-dtSec / 0.7f)) + 1f) % 1f)

        // Temporal HPSS harmonic + percussive separation & Mid-Side center-isolated Vocal + Melody tracker (117–1828 Hz)
        val emaA = 1f - exp(-dtSec / 0.045f)
        for (b in 0 until SPEC_BINS) {
            val m = mags[b]
            val ema = binEma[b] + (m - binEma[b]) * emaA
            binEma[b] = ema
            harmMags[b] = min(m, ema * 1.25f)
            percMags[b] = max(0f, m - 0.80f * ema)

            val cMag = max(0f, m - 0.90f * sideMags[b])
            val cEma = centerEma[b] + (cMag - centerEma[b]) * emaA
            centerEma[b] = cEma
            centerHarm[b] = min(cMag, cEma * 1.22f)
        }
        harmCumSum[0] = harmMags[0]
        centerCumSum[0] = centerHarm[0]
        for (b in 1..259) {
            harmCumSum[b] = harmCumSum[b - 1] + harmMags[b]
            centerCumSum[b] = centerCumSum[b - 1] + centerHarm[b]
        }
        for (b in 5..247) {
            val bLo = (b - 6).coerceAtLeast(0)
            val cnt = (b + 5 - bLo).toFloat()
            val env = (harmCumSum[b + 5] - harmCumSum[bLo]) / cnt
            salience[b] = max(0f, harmMags[b] - 1.45f * env)
            val cEnv = (centerCumSum[b + 5] - centerCumSum[bLo]) / cnt
            centerSal[b] = max(0f, centerHarm[b] - 1.38f * cEnv)
        }
        var bestBin = 24
        var bestWeighted = -1f
        var bestRawHps = 0f
        var bestVocBin = 14
        var bestVocWeighted = -1f
        var bestVocHps = 0f
        for (f in 5..78) {
            val hps = salience[f] + 0.58f * salience[f * 2] + 0.34f * salience[f * 3]
            hpsScores[f] = hps
            val freqBias = if (f >= 13) 1f + 0.45f * ((f - 13f) / 60f) else 0.72f
            val cont = if (abs(f - prevMelBin) <= 3f) 1.18f else 1f
            val weighted = hps * freqBias * cont
            if (weighted > bestWeighted) {
                bestWeighted = weighted
                bestBin = f
                bestRawHps = hps
            }

            // Vocal range 117..960 Hz (f=5..41) focuses on lead chest/head fundamentals + F1/F2 harmonics
            val vHps = centerSal[f] + 0.72f * centerSal[f * 2] + 0.50f * centerSal[f * 3]
            centerHps[f] = vHps
            val vocBandWeight = when {
                f in 6..28 -> 1.15f
                f in 29..42 -> 0.95f
                else -> 0.45f
            }
            val vWeighted = vHps * vocBandWeight * cont
            if (vWeighted > bestVocWeighted) {
                bestVocWeighted = vWeighted
                bestVocBin = f
                bestVocHps = vHps
            }
        }
        avgHps += (bestRawHps - avgHps) * (1f - exp(-dtSec / 2.2f))
        peakHps = max(peakHps * exp(-dtSec / 6.0f), bestRawHps)

        // Stereo Mid-Side vocal formant energy check (F1 250-900Hz + F2 900-2800Hz)
        var midVocE = 0f
        var sideVocE = 0f
        var f1CenterE = 0f
        var f2CenterE = 0f
        var f2SalSum = 0f
        for (b in 10..120) {
            midVocE += mags[b]
            sideVocE += sideMags[b]
            val cH = centerHarm[b]
            if (b <= 38) f1CenterE += cH else f2CenterE += cH
            if (b >= 36) f2SalSum += centerSal[b]
        }
        val centerDom = (max(0f, midVocE - 0.75f * sideVocE) / (midVocE + 0.5f * sideVocE + 1e-4f)).coerceIn(0f, 1f)
        val hasFormants = f2SalSum > 7.5f && f2CenterE > 0.16f * f1CenterE && f1CenterE > 25.0f
        val vocRawScore = if (rawRms > 0.012f && hasFormants && bestVocHps > 12.0f) {
            (0.45f * bestVocHps + 0.55f * f2SalSum) * (0.25f + 0.75f * centerDom)
        } else 0f
        avgVocalScore += (vocRawScore - avgVocalScore) * (1f - exp(-dtSec / 2.5f))
        val rawVocal = if (vocRawScore > 6.0f) {
            ((vocRawScore / (max(14.0f, avgVocalScore) + 8.0f)) * 0.85f).coerceIn(0f, 1f)
        } else 0f
        val vAlpha = if (rawVocal > smoothVocalLevel) 1f - exp(-dtSec / 0.045f) else 1f - exp(-dtSec / 0.22f)
        smoothVocalLevel += (rawVocal - smoothVocalLevel) * vAlpha
        vocalRefracSec = max(0f, vocalRefracSec - dtSec)
        val vHit = if (vocalRefracSec <= 0f && rawVocal > 0.30f && (rawVocal - prevRawVocal) > 0.16f) {
            vocalRefracSec = 0.14f
            (0.55f + 0.45f * rawVocal).coerceIn(0f, 1f)
        } else 0f
        prevRawVocal = rawVocal
        curVocalOnset = max(curVocalOnset * exp(-dtSec * 10.0f), vHit).let { if (it < 0.02f) 0f else it }

        val activeMelBin = if (rawVocal > 0.30f) bestVocBin else bestBin
        val melDelta = if (activeMelBin in 6..77) {
            val scores = if (rawVocal > 0.30f) centerHps else hpsScores
            val lH = scores[activeMelBin - 1]
            val cH = scores[activeMelBin]
            val rH = scores[activeMelBin + 1]
            val den = lH - 2f * cH + rH
            if (abs(den) > 1e-5f) (0.5f * (lH - rH) / den).coerceIn(-0.5f, 0.5f) else 0f
        } else 0f
        val refinedMelBin = activeMelBin + melDelta
        val melHz = (refinedMelBin * (SAMPLE_RATE / FFT_SIZE)).coerceIn(115f, 1950f)
        val rawMelPitch = (ln(melHz.coerceIn(120f, 1400f) / 120f) / ln(1400f / 120f)).coerceIn(0f, 1f)
        val rawMelStrBase = if (bestRawHps > 3.2f && bestRawHps > 0.24f * peakHps && rawRms > 0.012f) {
            ((bestRawHps / (avgHps + 3.0f)) * 0.68f).coerceIn(0f, 1f)
        } else 0f
        val rawMelStr = max(rawMelStrBase, smoothVocalLevel)

        melRefracSec = max(0f, melRefracSec - dtSec)
        var mHit = 0f
        if (rawMelStr > 0.30f) {
            if (melRefracSec <= 0f && ((rawMelStr - prevRawMelStr > 0.18f) || abs(rawMelPitch - lastLockedPitch) > 0.048f)) {
                mHit = (0.55f + 0.45f * rawMelStr).coerceIn(0f, 1f)
                lastLockedPitch = rawMelPitch
                melRefracSec = 0.16f
            }
            prevMelBin = refinedMelBin
            smoothMelPitch += (rawMelPitch - smoothMelPitch) * (1f - exp(-dtSec * 24f))
        }
        prevRawMelStr = rawMelStr
        val strAlpha = if (rawMelStr > smoothMelStrength) 1f - exp(-dtSec * 20f) else 1f - exp(-dtSec * 5f)
        smoothMelStrength += (rawMelStr - smoothMelStrength) * strAlpha
        curMelOnset = max(curMelOnset * exp(-dtSec * 11.0f), mHit).let { if (it < 0.02f) 0f else it }

        // 1-frequency Goertzel stereo pan estimator at tracked melody frequency
        if (rawMelStr > 0.15f) {
            val wGoertzel = 2.0 * PI * melHz / SAMPLE_RATE
            val coeff = 2.0 * cos(wGoertzel)
            var s1L = 0.0
            var s2L = 0.0
            var s1R = 0.0
            var s2R = 0.0
            for (i in (FFT_SIZE - 512) until FFT_SIZE) {
                val s0L = workL[i] + coeff * s1L - s2L
                s2L = s1L
                s1L = s0L
                val s0R = workR[i] + coeff * s1R - s2R
                s2R = s1R
                s1R = s0R
            }
            val pL = max(0.0, s1L * s1L + s2L * s2L - coeff * s1L * s2L)
            val pR = max(0.0, s1R * s1R + s2R * s2R - coeff * s1R * s2R)
            val ampL = sqrt(pL).toFloat()
            val ampR = sqrt(pR).toFloat()
            val rawPan = ((ampR - ampL) / (ampR + ampL + 1e-4f)).coerceIn(-1f, 1f)
            smoothMelPan += (rawPan - smoothMelPan) * (1f - exp(-dtSec / 0.09f))
        } else {
            smoothMelPan *= exp(-dtSec * 3f)
        }

        // Map 1024 linear FFT bins -> 512 log-spaced columns with pink-noise tilt, dB floor, and Newtonian gravity
        val dispGain = (effGain / dspScale).coerceIn(0.1f, 8.0f)
        val invNorm = dispGain / (FFT_SIZE * 0.25f)
        val floorDb = noiseFloorDb.coerceIn(-70f, -35f)
        val ceilDb = -6f
        val invDbRange = 1f / max(15f, ceilDb - floorDb)
        val tiltDbPerOct = 3.0f * trebleTilt.coerceIn(0f, 2f)
        val grav = gravityStrength.coerceIn(0f, 2f)
        val riseBlend = min(1f, dtSec * 42f)
        val expDecay = exp(-dtSec * 7.5f)

        for (x in 0 until TEX_WIDTH) {
            val b0 = logBinStart[x]
            val b1 = logBinEnd[x]
            val mag = if (b1 <= b0) {
                val m0 = mags[b0]
                val m1 = mags[b0 + 1]
                m0 + (m1 - m0) * logBinFrac[x]
            } else {
                var maxM = 0f
                var sumM = 0f
                var cnt = 0
                for (b in b0..b1) {
                    val mv = mags[b]
                    if (mv > maxM) maxM = mv
                    sumM += mv
                    cnt++
                }
                0.7f * maxM + 0.3f * (sumM / cnt)
            }

            val normMag = mag * invNorm
            val db = 8.6858896f * ln(normMag + 1e-6f)
            val tiltedDb = db + octavesFromRef[x] * tiltDbPerOct
            val targetVal = ((tiltedDb - floorDb) * invDbRange).coerceIn(0f, 1f)

            val prev = smoothSpec[x]
            val next = if (targetVal >= prev) {
                fallVel[x] = 0f
                prev + (targetVal - prev) * riseBlend
            } else if (grav <= 0.01f) {
                fallVel[x] = 0f
                targetVal + (prev - targetVal) * expDecay
            } else {
                fallVel[x] += (2.8f * grav) * dtSec
                max(targetVal, prev - fallVel[x] * dtSec - 0.18f * dtSec)
            }
            smoothSpec[x] = next.coerceIn(0f, 1f)
        }

        // 5-tap stride-2 Monstercat spatial smoothing -> texture row 0
        val sm = spatialSmooth.coerceIn(0f, 1f)
        for (x in 0 until TEX_WIDTH) {
            val sM2 = smoothSpec[(x - 4).coerceAtLeast(0)]
            val sM1 = smoothSpec[(x - 2).coerceAtLeast(0)]
            val s0 = smoothSpec[x]
            val sP1 = smoothSpec[(x + 2).coerceAtMost(TEX_WIDTH - 1)]
            val sP2 = smoothSpec[(x + 4).coerceAtMost(TEX_WIDTH - 1)]
            val avg5 = (sM2 + 2f * sM1 + 4f * s0 + 2f * sP1 + sP2) * 0.1f
            val rawSm = (s0 * (1f - sm) + avg5 * sm).coerceIn(0f, 1f)
            // CAVA soft-knee compressor prevents compressed loud masters from saturating visuals
            val out = if (softKneeEnabled) (rawSm * 1.62f / (0.62f + rawSm)).coerceIn(0f, 1f) else rawSm
            displaySpec[x] = out
            tex[x] = (out * 255f).toInt().coerceIn(0, 255).toByte()
        }

        // Compute 64 bands + bass/mid/high energies from smoothed spectrum
        var bSum = 0f
        var mSum = 0f
        var hSum = 0f
        for (i in 0 until 64) {
            val s0 = i * 8
            var peak = 0f
            for (k in 0 until 8) {
                peak = max(peak, displaySpec[s0 + k])
            }
            outBands[i] = peak
            when {
                i < 12 -> bSum += peak
                i < 36 -> mSum += peak
                else -> hSum += peak
            }
        }

        val bVal = (bSum / 12f).coerceIn(0f, 1f)
        val mVal = (mSum / 24f).coerceIn(0f, 1f)
        val hVal = (hSum / 28f).coerceIn(0f, 1f)

        bass = bVal
        mid = mVal
        high = hVal

        // Peak-picked, refractory-gated SuperFlux on HPSS percussive residual
        for (b in 0 until SPEC_BINS) {
            curPercLog[b] = ln(1f + percMags[b] * 0.28f)
        }
        var kickFluxSum = 0f
        var sBodySum = 0f
        var sWireSum = 0f
        var sWireActive = 0
        var hiOnlySum = 0f
        var hihatFlux = 0f
        for (b in 1 until SPEC_BINS - 1) {
            val prevMax = max(prevPercLog[b - 1], max(prevPercLog[b], prevPercLog[b + 1]))
            val df = max(0f, curPercLog[b] - prevMax)
            when (b) {
                1 -> kickFluxSum += 0.6f * df
                2 -> kickFluxSum += 1.4f * df
                3 -> kickFluxSum += 1.3f * df
                4 -> kickFluxSum += 0.9f * df
                5 -> kickFluxSum += 0.5f * df
                6 -> kickFluxSum += 0.25f * df
            }
            if (b in 6..18) sBodySum += df
            if (b in 65..260) {
                sWireSum += df
                if (df > 0.025f) sWireActive++
            }
            if (b in 280..679) hiOnlySum += df
            if (b in 213..682) hihatFlux += df
        }
        System.arraycopy(curPercLog, 0, prevPercLog, 0, SPEC_BINS)
        val kickFlux = kickFluxSum / 4.95f
        val sBody = sBodySum / 13f
        val sWireMean = sWireSum / 196f
        val sWireFrac = sWireActive / 196f
        val hiOnly = hiOnlySum / 400f
        val snareFlux = if (sWireFrac > 0.22f && sWireMean > 0.40f * hiOnly) {
            sqrt(max(0f, sBody * sWireMean)) * (sWireFrac * 2.5f)
        } else 0f
        hihatFlux /= 470f

        val fluxAlpha = 1f - exp(-dtSec / 1.0f)
        val pkDec = exp(-dtSec / 1.8f)
        avgKickFlux += (kickFlux - avgKickFlux) * fluxAlpha
        peakKickFlux = max(peakKickFlux * pkDec, kickFlux)
        avgSnareFlux += (snareFlux - avgSnareFlux) * fluxAlpha
        peakSnareFlux = max(peakSnareFlux * pkDec, snareFlux)
        avgHihatFlux += (hihatFlux - avgHihatFlux) * fluxAlpha

        kickRefracSec = max(0f, kickRefracSec - dtSec)
        snareRefracSec = max(0f, snareRefracSec - dtSec)

        val sens = onsetSensitivity.coerceIn(0.4f, 2.0f)
        val sensSqrt = sqrt(sens)
        val kGate = (1.75f / sens).coerceIn(1.20f, 3.0f)
        val kRatio = prevKickFlux / (avgKickFlux + 0.018f)
        val kIsPeak = (prevKickFlux >= prev2KickFlux) && (prevKickFlux > kickFlux)
        val kHit = if (kickRefracSec <= 0f && kIsPeak && kRatio > kGate &&
            prevKickFlux > (0.045f / sens) && prevKickFlux > (0.28f / sensSqrt) * peakKickFlux
        ) {
            kickRefracSec = 0.18f
            (0.55f + (kRatio - kGate) * 0.38f * sens).coerceIn(0f, 1f)
        } else 0f

        val sGate = (1.85f / sens).coerceIn(1.25f, 3.2f)
        val sRatio = prevSnareFlux / (avgSnareFlux + 0.007f)
        val sIsPeak = (prevSnareFlux >= prev2SnareFlux) && (prevSnareFlux > snareFlux)
        val sHit = if (snareRefracSec <= 0f && sIsPeak && sRatio > sGate &&
            prevSnareFlux > (0.015f / sens) && prevSnareFlux > (0.34f / sensSqrt) * peakSnareFlux
        ) {
            snareRefracSec = 0.20f
            (0.55f + (sRatio - sGate) * 0.38f * sens).coerceIn(0f, 1f)
        } else 0f

        prev2KickFlux = prevKickFlux
        prevKickFlux = kickFlux
        prev2SnareFlux = prevSnareFlux
        prevSnareFlux = snareFlux

        val hRatio = hihatFlux / (avgHihatFlux + 0.0012f)
        val hGate = (1.45f / sens).coerceIn(1.10f, 2.6f)
        val hHit = if (hRatio > hGate && hihatFlux > 0.0012f / sens) {
            ((hRatio - hGate) * 0.55f * sens).coerceIn(0f, 1f)
        } else 0f

        curKick = max(curKick * exp(-dtSec * 11.0f), kHit).let { if (it < 0.02f) 0f else it }
        curSnare = max(curSnare * exp(-dtSec * 13.0f), sHit).let { if (it < 0.02f) 0f else it }
        curHihat = max(curHihat * exp(-dtSec * 16.0f), hHit).let { if (it < 0.02f) 0f else it }

        // Sample-clocked 50 Hz autocorrelation tempo comb-filter (65–176 BPM) + 4-beat bar clock
        val ossRaw = kickFlux * 1.8f + snareFlux * 2.6f + hihatFlux * 0.5f
        avgOssRaw += (ossRaw - avgOssRaw) * (1f - exp(-dtSec / 0.50f))
        val ossClean = max(0f, ossRaw - avgOssRaw)
        ossPeak = max(ossPeak, ossClean)
        ossAccumFrames += deltaFrames
        while (ossAccumFrames >= 960L) {
            ossRing[ossWrite] = ossPeak
            ossWrite = (ossWrite + 1) and 255
            ossFilled = min(256, ossFilled + 1)
            ossAccumFrames -= 960L
            ossPeak = 0f
        }
        bpmEvalAccum += dtSec
        if (bpmEvalAccum >= 0.25f) {
            bpmEvalAccum = 0f
            if (ossFilled >= 110 && rawRms > 0.012f && curIdleLevel < 0.5f) {
                val winN = min(220, ossFilled)
                val startIdx = (ossWrite - winN + 256) and 255
                for (i in 0 until winN) {
                    ossWork[i] = ossRing[(startIdx + i) and 255]
                }

                val maxLag = min(184, winN - 16)
                for (lag in 16..maxLag) {
                    var sum = 0f
                    for (t in lag until winN) {
                        sum += ossWork[t] * ossWork[t - lag]
                    }
                    acCorr[lag] = max(0f, sum / (winN - lag))
                }
                var bestLag = 25
                var bestScore = -1f
                var scoreSum = 0f
                for (lag in 17..46) {
                    val c1 = acCorr[lag]
                    val c2 = if (lag * 2 <= maxLag) acCorr[lag * 2] else 0f
                    val c3 = if (lag * 3 <= maxLag) acCorr[lag * 3] else 0f
                    val c4 = if (lag * 4 <= maxLag) acCorr[lag * 4] else 0f
                    val bpmLag = 3000.0 / lag
                    val prior = exp(-0.5 * ((bpmLag - 118.0) / 48.0).pow(2)).toFloat()
                    val sc = (c1 + 0.75f * c2 + 0.35f * c3 + 0.65f * c4) * prior
                    scoreSum += sc
                    if (sc > bestScore) {
                        bestScore = sc
                        bestLag = lag
                    }
                }
                val meanScore = scoreSum / 30f
                if (bestScore > 1e-5f && bestScore > 1.35f * meanScore) {
                    val sL = acCorr[(bestLag - 1).coerceAtLeast(16)]
                    val sC = acCorr[bestLag]
                    val sR = acCorr[(bestLag + 1).coerceAtMost(maxLag)]
                    val denom = sL - 2f * sC + sR
                    val delta = if (abs(denom) > 1e-6f) (0.5f * (sL - sR) / denom).coerceIn(-0.5f, 0.5f) else 0f
                    val refinedLag = bestLag + delta
                    val candBpm = (3000f / refinedLag).coerceIn(65f, 176f)
                    if (estBpm <= 1f) {
                        estBpm = candBpm
                        bpmCandHits = 0
                    } else if (abs(candBpm - estBpm) / estBpm <= 0.10f) {
                        estBpm = estBpm * 0.90f + candBpm * 0.10f
                        bpmCandHits = 0
                    } else if (bpmCandHits == 0 || abs(candBpm - bpmCandBpm) / bpmCandBpm > 0.08f) {
                        bpmCandBpm = candBpm
                        bpmCandHits = 1
                    } else {
                        bpmCandBpm = bpmCandBpm * 0.6f + candBpm * 0.4f
                        bpmCandHits++
                        if (bpmCandHits >= 3) {
                            estBpm = bpmCandBpm
                            bpmCandHits = 0
                        }
                    }
                }
            }
        }
        if (curIdleLevel > 0.5f) {
            estBpm = 0f
            bpmCandHits = 0
            ossFilled = 0
            beatInBar = 0
            curDownbeat = 0f
        } else if (estBpm > 1f) {
            val nextPhase = beatPhase + dtSec * (estBpm / 60f)
            if (nextPhase >= 1f) {
                beatPhase = nextPhase % 1f
                beatInBar = (beatInBar + 1) and 3
                if (beatInBar == 0) curDownbeat = 1f
            } else {
                beatPhase = nextPhase
            }
            if (kHit > 0.50f) {
                val err = if (beatPhase > 0.5f) beatPhase - 1f else beatPhase
                beatPhase = ((beatPhase - err * 0.28f) + 1f) % 1f
                if (beatInBar == 0 && abs(err) < 0.25f) {
                    curDownbeat = max(curDownbeat, kHit)
                }
            }
        }
        curDownbeat = (curDownbeat * exp(-dtSec * 6.5f)).let { if (it < 0.02f) 0f else it }

        val beatHit = max(curKick, curSnare * 0.55f)
        val beatVal = max(beat * exp(-dtSec * 10f), beatHit)
        beat = beatVal

        // Verse vs Chorus Hype / Drop macro envelope (1.8s fast vs 16s baseline)
        val curE = rms + 0.35f * (bVal + mVal)
        shortEnergy += (curE - shortEnergy) * (1f - exp(-dtSec / 1.8f))
        longEnergy += (curE - longEnergy) * (1f - exp(-dtSec / 16.0f))
        val hypeRatio = shortEnergy / (longEnergy + 0.04f)
        val rawHype = ((hypeRatio - 0.85f) * 1.15f + beatVal * 0.18f).coerceIn(0f, 1f)
        smoothHype += (rawHype - smoothHype) * (1f - exp(-dtSec / 0.8f))

        val rmsLVal = sqrt(sqL / FFT_SIZE).coerceIn(0f, 1f)
        val rmsRVal = sqrt(sqR / FFT_SIZE).coerceIn(0f, 1f)
        val peakDecay = exp(-dtSec * 2.2f)
        holdPeakL = max(holdPeakL * peakDecay, maxL).coerceIn(0f, 1f)
        holdPeakR = max(holdPeakR * peakDecay, maxR).coerceIn(0f, 1f)
        val corrVal = (lrDot / sqrt(sqL * sqR + 1e-6f)).coerceIn(-1f, 1f)

        val fm = FrameMetrics(
            bVal, mVal, hVal, beatVal, rms,
            rmsLVal, rmsRVal, holdPeakL, holdPeakR, corrVal,
            curKick, curSnare, curHihat,
            smoothCentroid, smoothFlatness, curIdleLevel, estBpm, beatPhase,
            smoothHype, smoothChromaHue, domPitch,
            smoothMelPitch, smoothMelStrength, curMelOnset, smoothMelPan, curDownbeat,
            smoothVocalLevel, curVocalOnset,
        )
        lastKick = curKick
        lastSnare = curSnare
        lastDownbeat = curDownbeat
        lastVocalLevel = smoothVocalLevel
        lastVocalOnset = curVocalOnset
        lastHype = smoothHype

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
        val centroid: Float = 0.5f,
        val flatness: Float = 0.2f,
        val idleLevel: Float = 0f,
        val bpm: Float = 0f,
        val beatPhase: Float = 0f,
        val hype: Float = 0.35f,
        val chromaHue: Float = 0f,
        val dominantPitch: Int = 0,
        val melodyPitch: Float = 0.5f,
        val melodyStrength: Float = 0f,
        val melodyOnset: Float = 0f,
        val melodyPan: Float = 0f,
        val downbeat: Float = 0f,
        val vocalLevel: Float = 0f,
        val vocalOnset: Float = 0f,
    )
}
