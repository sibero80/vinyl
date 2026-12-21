package com.vinylviz

import kotlin.math.roundToInt

/**
 * Stateful 4-point Catmull-Rom cubic Hermite stereo resampler.
 * Carries 3 history frames and fractional input phase continuously across chunk boundaries
 * to eliminate clicks and broadband FFT spikes on 44.1 <-> 48 kHz streams.
 */
class CubicStereoResampler {
    private var h0L = 0f; private var h0R = 0f
    private var h1L = 0f; private var h1R = 0f
    private var h2L = 0f; private var h2R = 0f
    private var phase = 0.0
    private var initialized = false

    fun reset() {
        h0L = 0f; h0R = 0f
        h1L = 0f; h1R = 0f
        h2L = 0f; h2R = 0f
        phase = 0.0
        initialized = false
    }

    private fun hermite(y0: Float, y1: Float, y2: Float, y3: Float, t: Float): Float {
        val c0 = y1
        val c1 = 0.5f * (y2 - y0)
        val c2 = y0 - 2.5f * y1 + 2.0f * y2 - 0.5f * y3
        val c3 = 0.5f * (y3 - y0) + 1.5f * (y1 - y2)
        return ((c3 * t + c2) * t + c1) * t + c0
    }

    /**
     * Resamples interleaved stereo [inPcm] ([inFrames] frames) at [inRate] -> [outRate].
     * Returns a newly sized interleaved ShortArray containing the resampled output frames.
     */
    fun process(inPcm: ShortArray, inFrames: Int, inRate: Int, outRate: Int): Pair<ShortArray, Int> {
        if (inFrames <= 0) return ShortArray(0) to 0
        if (inRate == outRate) {
            val out = ShortArray(inFrames * 2)
            System.arraycopy(inPcm, 0, out, 0, inFrames * 2)
            return out to inFrames
        }
        val step = inRate.toDouble() / outRate.toDouble()

        if (!initialized) {
            val s0L = inPcm[0].toFloat()
            val s0R = inPcm[1].toFloat()
            h0L = s0L; h0R = s0R
            h1L = s0L; h1R = s0R
            h2L = s0L; h2R = s0R
            phase = -1.0
            initialized = true
        }

        fun sampleL(idx: Int): Float = when (idx) {
            -3 -> h0L
            -2 -> h1L
            -1 -> h2L
            else -> inPcm[idx.coerceIn(0, inFrames - 1) * 2].toFloat()
        }

        fun sampleR(idx: Int): Float = when (idx) {
            -3 -> h0R
            -2 -> h1R
            -1 -> h2R
            else -> inPcm[idx.coerceIn(0, inFrames - 1) * 2 + 1].toFloat()
        }

        // Virtual stream index: [-3, -2, -1] are history, [0..inFrames-1] are current chunk.
        // Stop strictly before inFrames - 2.0 so floor(p) + 2 < inFrames always accesses real samples.
        val endLimit = inFrames - 2.0
        val startPhase = phase
        var exactOut = 0
        var pCount = startPhase
        while (pCount < endLimit) {
            exactOut++
            pCount += step
        }

        val out = ShortArray(exactOut * 2)
        var p = startPhase
        for (outIdx in 0 until exactOut) {
            val i = kotlin.math.floor(p).toInt()
            val t = (p - i).toFloat()
            val l = hermite(sampleL(i - 1), sampleL(i), sampleL(i + 1), sampleL(i + 2), t)
            val r = hermite(sampleR(i - 1), sampleR(i), sampleR(i + 1), sampleR(i + 2), t)
            out[outIdx * 2] = l.roundToInt().coerceIn(-32767, 32767).toShort()
            out[outIdx * 2 + 1] = r.roundToInt().coerceIn(-32767, 32767).toShort()
            p += step
        }
        phase = p - inFrames.toDouble()

        // Update 3-frame history tail
        if (inFrames >= 3) {
            h0L = inPcm[(inFrames - 3) * 2].toFloat(); h0R = inPcm[(inFrames - 3) * 2 + 1].toFloat()
            h1L = inPcm[(inFrames - 2) * 2].toFloat(); h1R = inPcm[(inFrames - 2) * 2 + 1].toFloat()
            h2L = inPcm[(inFrames - 1) * 2].toFloat(); h2R = inPcm[(inFrames - 1) * 2 + 1].toFloat()
        } else {
            for (k in 0 until inFrames) {
                h0L = h1L; h0R = h1R
                h1L = h2L; h1R = h2R
                h2L = inPcm[k * 2].toFloat(); h2R = inPcm[k * 2 + 1].toFloat()
            }
        }
        return out to exactOut
    }
}
