package com.vinylviz

import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.sin

/**
 * Generates synchronized LED1 packets matching the active shader preset palette,
 * selectable WLED/LedFx strip patterns, chromagram harmony, and beat phase.
 */
class LedColorMapper(initialLedCount: Int = 60) {
    companion object {
        val PATTERN_NAMES = listOf(
            "Center Spectrum",
            "Beat Waterfall",
            "Bass + Sparkle",
            "Dual Stereo VU",
            "Chord Mood Wash",
            "Melody + Stems",
            "Screen Ambilight",
        )
    }

    @Volatile var ledCount: Int = initialLedCount.coerceIn(1, 300)
        private set
    @Volatile var timbreColorEnabled: Boolean = true
    @Volatile var patternIndex: Int = 0

    private var packet = ByteArray(8 + ledCount * 3)
    private var smoothRgb = FloatArray(ledCount * 3)
    private var waterfallRgb = FloatArray(ledCount * 3)
    private var sparkleVal = FloatArray(ledCount)
    private var rngState = 0x5EED1234
    private val tmpRgb = IntArray(3)
    private val kRgb = IntArray(3)
    private val mRgb = IntArray(3)
    private val palScratch = FloatArray(3)
    private val palScratch2 = FloatArray(3)
    private val screenRgb = FloatArray(16 * 9 * 3)
    @Volatile private var hasScreenRgb = false

    @Synchronized
    fun updateScreenRgb16x9(rgb16x9: FloatArray) {
        val n = minOf(rgb16x9.size, screenRgb.size)
        System.arraycopy(rgb16x9, 0, screenRgb, 0, n)
        hasScreenRgb = n >= 16 * 9 * 3
    }

    init {
        initHeader()
    }

    private fun initHeader() {
        packet[0] = 'L'.code.toByte()
        packet[1] = 'E'.code.toByte()
        packet[2] = 'D'.code.toByte()
        packet[3] = '1'.code.toByte()
        packet[4] = 0
        packet[5] = 220.toByte()
        packet[6] = (ledCount and 0xFF).toByte()
        packet[7] = ((ledCount shr 8) and 0xFF).toByte()
    }

    @Synchronized
    fun setLedCount(count: Int) {
        val clamped = count.coerceIn(1, 300)
        if (clamped == ledCount) return
        ledCount = clamped
        packet = ByteArray(8 + clamped * 3)
        smoothRgb = FloatArray(clamped * 3)
        waterfallRgb = FloatArray(clamped * 3)
        sparkleVal = FloatArray(clamped)
        initHeader()
    }

    private fun nextRandInt(): Int {
        var x = rngState
        x = x xor (x shl 13)
        x = x xor (x ushr 17)
        x = x xor (x shl 5)
        rngState = x
        return x and 0x7FFFFFFF
    }

    @Synchronized
    fun buildPacket(
        presetIndex: Int,
        paletteIndex: Int,
        timeSec: Float,
        bands64: FloatArray,
        metrics: AudioAnalyzer.FrameMetrics,
    ): ByteArray {
        val palette = ColorPalette.PALETTES[paletteIndex.mod(ColorPalette.PALETTES.size)]
        val baseHue = when (presetIndex.mod(VisualizerRenderer.PRESET_NAMES.size)) {
            0 -> 0.82f  // MilkDrop Plasma
            1 -> 0.72f  // WMP Alchemy Nebula
            2 -> 0.56f  // WMP Bars & Waves
            3 -> 0.04f  // WMP Fire Storm
            4 -> 0.54f  // WMP Ocean Mist
            5 -> 0.36f  // WMP Phosphor Scope
            6 -> 0.88f  // WMP Battery Kaleidoscope
            7 -> 0.62f  // WMP Ambience Liquid
            8 -> 0.76f  // Winamp Geiss Classic
            9 -> 0.44f  // Winamp AVS 3D Knot
            10 -> 0.14f // Winamp MilkDrop Mandala
            11 -> 0.34f // Winamp AVS Matrix Spectrum
            12 -> 0.50f // MilkDrop Hyperspace Tunnel
            13 -> 0.07f // Vinyl Groove Radial
            14 -> 0.66f // GLES 3.2 Compute Particle Galaxy
            15 -> 0.01f // Locomotion White Dot Tunnel (vermilion red)
            16 -> 0.08f // Locomotion Amber Radial Blocks (amber gold)
            17 -> 0.38f // Pulse Studio Analyzer (emerald)
            18 -> 0.56f // GLava Radial Spectrum (cyan)
            19 -> 0.10f // GLMViz Waterfall Spectrogram (magma amber)
            20 -> 0.35f // CRT Vector Oscilloscope (phosphor green)
            21 -> 0.88f // Onset Rhythm World (synth magenta)
            22 -> 0.55f // WhiteCap 3D Ridge Terrain
            23 -> 0.62f // G-Force FlowField Ribbon
            24 -> 0.11f // Cymatics Chladni Plate
            25 -> 0.06f // Vinyl 33 1/3 RPM Platter
            26 -> 0.58f // Stem Melody Constellation
            27 -> 0.78f // Stem 4-Instrument Stage
            28 -> 0.14f // WMP: Spikes & Amoeba (gold starburst)
            29 -> 0.78f // WMP: Particle Sheet (magenta-cyan)
            30 -> 0.52f // WMP: Energy Bliss (aurora cyan)
            31 -> 0.70f // Winamp: Geiss Vector Plasma
            32 -> 0.08f // Classic: GOOM Flow (amber/crimson swirl)
            33 -> 0.34f // Winamp 2.x: Classic Analyzer (green->yellow->red)
            34 -> 0.60f // WMP: Classic Suite
            35 -> 0.42f // Winamp Native (AVS)
            else -> 0.85f // MilkDrop Native .milk (projectM)
        }

        val pat = patternIndex.coerceIn(0, PATTERN_NAMES.lastIndex)
        val timbreShift = if (timbreColorEnabled) (metrics.centroid - 0.5f) * 0.14f + metrics.chordChange * 0.10f else metrics.chordChange * 0.08f
        val overrideShift = if (timbreColorEnabled) (metrics.centroid - 0.5f) * 0.18f + metrics.chordChange * 0.12f else metrics.chordChange * 0.08f
        val shimmerDesat = if (timbreColorEnabled) metrics.flatness * 0.22f else 0f
        val bpmPulse = if (metrics.bpm > 1f) (1f - metrics.beatPhase) * 0.14f else 0f
        val dropFlash = metrics.sectionDrop.coerceIn(0f, 1f)
        val subB = metrics.subBass.coerceIn(0f, 1f)
        val idle = metrics.idleLevel.coerceIn(0f, 1f)
        val half = ledCount / 2f
        val midIdx = ledCount / 2

        if (pat == 1) {
            // Shift waterfall outward from center with trail decay
            for (i in 0 until midIdx - 1) {
                val dst = i * 3
                val src = (i + 1) * 3
                waterfallRgb[dst] = waterfallRgb[src] * 0.94f
                waterfallRgb[dst + 1] = waterfallRgb[src + 1] * 0.94f
                waterfallRgb[dst + 2] = waterfallRgb[src + 2] * 0.94f
            }
            for (i in (ledCount - 1) downTo (midIdx + 1)) {
                val dst = i * 3
                val src = (i - 1) * 3
                waterfallRgb[dst] = waterfallRgb[src] * 0.94f
                waterfallRgb[dst + 1] = waterfallRgb[src + 1] * 0.94f
                waterfallRgb[dst + 2] = waterfallRgb[src + 2] * 0.94f
            }
            val pulseE = (0.05f + metrics.kick * 0.85f + metrics.snare * 0.55f + subB * 0.35f + dropFlash * 0.45f).coerceIn(0f, 1f)
            if (palette.useOverride) {
                val t = ((metrics.chromaHue + metrics.chordChange * 0.22f + 0.10f * sin(timeSec * 0.9f)) % 1f + 1f) % 1f
                ColorPalette.sampleRgb(palette, t, palScratch)
                tmpRgb[0] = (palScratch[0] * pulseE * 255f).toInt()
                tmpRgb[1] = (palScratch[1] * pulseE * 255f).toInt()
                tmpRgb[2] = (palScratch[2] * pulseE * 255f).toInt()
            } else {
                val hue = baseHue + (if (timbreColorEnabled) metrics.chromaHue * 0.35f else 0f) + metrics.chordChange * 0.18f + metrics.snare * 0.12f
                fillHsvRgb(hue, (0.90f - metrics.kick * 0.25f - dropFlash * 0.30f).coerceIn(0.35f, 1f), pulseE, tmpRgb)
            }
            val c0 = (midIdx - 1).coerceAtLeast(0)
            val c1 = midIdx.coerceAtMost(ledCount - 1)
            for (c in c0..c1) {
                waterfallRgb[c * 3] = tmpRgb[0].toFloat()
                waterfallRgb[c * 3 + 1] = tmpRgb[1].toFloat()
                waterfallRgb[c * 3 + 2] = tmpRgb[2].toFloat()
            }
        } else if (pat == 2 || pat == 5) {
            for (i in 0 until ledCount) {
                sparkleVal[i] *= 0.80f
            }
            if (metrics.hihat > 0.28f || (pat == 2 && metrics.snare > 0.38f) || dropFlash > 0.5f) {
                val nSparks = if (dropFlash > 0.5f || metrics.hihat > 0.55f) 5 else 2
                for (s in 0 until nSparks) {
                    sparkleVal[nextRandInt() % ledCount] = 1.0f
                }
            }
        }

        for (i in 0 until ledCount) {
            val norm = abs(i - half) / max(1f, half)
            when (pat) {
                1 -> {
                    val b = i * 3
                    tmpRgb[0] = waterfallRgb[b].toInt().coerceIn(0, 255)
                    tmpRgb[1] = waterfallRgb[b + 1].toInt().coerceIn(0, 255)
                    tmpRgb[2] = waterfallRgb[b + 2].toInt().coerceIn(0, 255)
                }
                2 -> {
                    val washE = (0.10f + 0.45f * metrics.bass + 0.30f * subB + 0.20f * metrics.hype + 0.35f * dropFlash).coerceIn(0.08f, 1.0f)
                    if (palette.useOverride) {
                        ColorPalette.sampleRgb(palette, (norm * 0.7f + overrideShift).coerceIn(0f, 1f), palScratch)
                        tmpRgb[0] = (palScratch[0] * washE * 255f).toInt()
                        tmpRgb[1] = (palScratch[1] * washE * 255f).toInt()
                        tmpRgb[2] = (palScratch[2] * washE * 255f).toInt()
                    } else {
                        fillHsvRgb(baseHue + timbreShift + norm * 0.12f, 0.88f, washE, tmpRgb)
                    }
                    val sp = sparkleVal[i]
                    if (sp > 0.02f) {
                        tmpRgb[0] = (tmpRgb[0] + (255f * sp).toInt()).coerceAtMost(255)
                        tmpRgb[1] = (tmpRgb[1] + (240f * sp).toInt()).coerceAtMost(255)
                        tmpRgb[2] = (tmpRgb[2] + (210f * sp).toInt()).coerceAtMost(255)
                    }
                }
                3 -> {
                    val isLeft = i < midIdx
                    val sideLen = if (isLeft) max(1f, midIdx.toFloat()) else max(1f, (ledCount - midIdx).toFloat())
                    val pos = if (isLeft) (midIdx - 1 - i) / sideLen else (i - midIdx) / sideLen
                    val rms = if (isLeft) metrics.rmsL else metrics.rmsR
                    val peak = if (isLeft) metrics.peakL else metrics.peakR
                    val lit = pos <= rms * 1.25f
                    val isPeak = abs(pos - peak) < (1.5f / sideLen)
                    val bright = when {
                        isPeak -> 1.0f
                        lit -> 0.88f
                        else -> 0.04f
                    }
                    if (palette.useOverride) {
                        ColorPalette.sampleRgb(palette, pos.coerceIn(0f, 1f), palScratch)
                        tmpRgb[0] = (palScratch[0] * bright * 255f).toInt()
                        tmpRgb[1] = (palScratch[1] * bright * 255f).toInt()
                        tmpRgb[2] = (palScratch[2] * bright * 255f).toInt()
                    } else {
                        val vuHue = when {
                            pos < 0.60f -> 0.34f // emerald green
                            pos < 0.85f -> 0.10f // amber
                            else -> 0.0f         // red clip
                        }
                        fillHsvRgb(vuHue, 0.92f, bright, tmpRgb)
                    }
                }
                4 -> {
                    val wave = sin(timeSec * 0.7f + norm * 2.2f)
                    val bright = (0.20f + 0.35f * metrics.hype + 0.20f * bpmPulse + 0.15f * metrics.chordChange + 0.28f * dropFlash + 0.10f * wave).coerceIn(0.10f, 1.0f)
                    val t = (((metrics.chromaHue + metrics.chordChange * 0.18f + 0.12f * wave) % 1f) + 1f) % 1f
                    if (palette.useOverride) {
                        ColorPalette.sampleRgb(palette, t, palScratch)
                        tmpRgb[0] = (palScratch[0] * bright * 255f).toInt()
                        tmpRgb[1] = (palScratch[1] * bright * 255f).toInt()
                        tmpRgb[2] = (palScratch[2] * bright * 255f).toInt()
                    } else {
                        fillHsvRgb(metrics.chromaHue + metrics.chordChange * 0.14f + 0.08f * wave, (0.78f - shimmerDesat).coerceIn(0.35f, 0.95f), bright, tmpRgb)
                    }
                }
                5, 6 -> {
                    if (pat == 6 && hasScreenRgb) {
                        // Screen Ambilight: sample live 16x9 visual probe across LED strip X with vertical weight & beat lift
                        val fx = norm * 15f
                        val x0 = fx.toInt().coerceIn(0, 14)
                        val x1 = x0 + 1
                        val tx = fx - x0
                        var sr = 0f
                        var sg = 0f
                        var sb = 0f
                        var wTot = 0f
                        for (y in 2..6) {
                            val wy = if (y == 4) 1.5f else 1.0f
                            val o0 = (y * 16 + x0) * 3
                            val o1 = (y * 16 + x1) * 3
                            val r = screenRgb[o0] * (1f - tx) + screenRgb[o1] * tx
                            val g = screenRgb[o0 + 1] * (1f - tx) + screenRgb[o1 + 1] * tx
                            val b = screenRgb[o0 + 2] * (1f - tx) + screenRgb[o1 + 2] * tx
                            sr += r * wy
                            sg += g * wy
                            sb += b * wy
                            wTot += wy
                        }
                        val beatBoost = 1.05f + 0.36f * metrics.kick + 0.28f * metrics.snare + 0.28f * dropFlash
                        var rr = (sr / wTot) * beatBoost
                        var gg = (sg / wTot) * beatBoost
                        var bb = (sb / wTot) * beatBoost
                        // Subtle chroma stretch so Ambilight LEDs pop rather than washing white
                        val lum = 0.299f * rr + 0.587f * gg + 0.114f * bb
                        rr = max(0f, lum + (rr - lum) * 1.28f)
                        gg = max(0f, lum + (gg - lum) * 1.28f)
                        bb = max(0f, lum + (bb - lum) * 1.28f)
                        tmpRgb[0] = (rr * 255f).toInt().coerceIn(4, 255)
                        tmpRgb[1] = (gg * 255f).toInt().coerceIn(4, 255)
                        tmpRgb[2] = (bb * 255f).toInt().coerceIn(6, 255)
                    } else {
                        // Melody + Stems: dark rest floor -> warm Kick/Sub center bloom + cyan-white Snare edge bursts + Pitch/Pan Melody comet
                        val edgeDist = max(0f, norm - 0.72f) / 0.28f
                        val kickBloom = exp(-norm * (4.2f - 2.6f * metrics.kick - 0.8f * subB)) * (metrics.kick * 0.90f + subB * 0.28f)
                        val snareEdge = edgeDist * edgeDist * metrics.snare * 0.95f
                        val melIdx = (metrics.melodyPan * 0.45f + 0.5f) * max(1, ledCount - 1)
                        val dMel = abs(i - melIdx) / max(2.2f, ledCount * (0.06f + 0.06f * metrics.melodyOnset))
                        val melGlow = exp(-dMel * dMel) * (metrics.melodyStrength * 0.92f + metrics.melodyOnset * 0.65f)
                        val hiGlint = sparkleVal.getOrNull(i) ?: 0f

                        val rBase = 0.03f
                        var rr = rBase
                        var gg = rBase
                        var bb = rBase * 1.4f

                        if (palette.useOverride) {
                            ColorPalette.sampleRgb(palette, 0.10f, palScratch)
                            ColorPalette.sampleRgb(palette, (0.45f + 0.55f * metrics.melodyPitch).coerceIn(0f, 1f), palScratch2)
                            rr += palScratch[0] * kickBloom + palScratch2[0] * melGlow + 0.80f * snareEdge + 0.25f * hiGlint
                            gg += palScratch[1] * kickBloom + palScratch2[1] * melGlow + 0.95f * snareEdge + 0.25f * hiGlint
                            bb += palScratch[2] * kickBloom + palScratch2[2] * melGlow + 1.00f * snareEdge + 0.30f * hiGlint
                        } else {
                            fillHsvRgb(baseHue + metrics.chordChange * 0.10f, 0.90f, kickBloom.coerceIn(0f, 1f), kRgb)
                            fillHsvRgb((0.58f + metrics.melodyPitch * 0.30f) % 1f, 0.85f, melGlow.coerceIn(0f, 1f), mRgb)
                            rr += kRgb[0] / 255f + mRgb[0] / 255f + 0.80f * snareEdge + 0.25f * hiGlint
                            gg += kRgb[1] / 255f + mRgb[1] / 255f + 0.95f * snareEdge + 0.25f * hiGlint
                            bb += kRgb[2] / 255f + mRgb[2] / 255f + 1.00f * snareEdge + 0.30f * hiGlint
                        }
                        if (dropFlash > 0.05f) {
                            rr += dropFlash * 0.45f
                            gg += dropFlash * 0.42f
                            bb += dropFlash * 0.38f
                        }
                        tmpRgb[0] = (rr * 255f).toInt().coerceIn(0, 255)
                        tmpRgb[1] = (gg * 255f).toInt().coerceIn(0, 255)
                        tmpRgb[2] = (bb * 255f).toInt().coerceIn(0, 255)
                    }
                }
                else -> {
                    val bandIdx = (norm * 48f).toInt().coerceIn(0, 63)
                    val energy = (bands64[bandIdx] * 0.78f + metrics.beat * 0.42f + subB * 0.18f + bpmPulse + dropFlash * 0.35f).coerceIn(0f, 1f)
                    val valBright = (0.06f + energy * 0.94f).coerceIn(0f, 1f)
                    if (palette.useOverride) {
                        val waveT = (norm * 0.85f + 0.15f * sin(timeSec * 1.1f + i * 0.12f) + overrideShift).coerceIn(0f, 1f)
                        ColorPalette.sampleRgb(palette, waveT, palScratch)
                        tmpRgb[0] = (palScratch[0] * valBright * 255f).toInt()
                        tmpRgb[1] = (palScratch[1] * valBright * 255f).toInt()
                        tmpRgb[2] = (palScratch[2] * valBright * 255f).toInt()
                    } else {
                        val hue = (baseHue + timbreShift + norm * 0.28f + 0.08f * sin(timeSec * 0.9f + i * 0.1f))
                        val sat = (0.85f - metrics.beat * 0.22f - dropFlash * 0.28f - shimmerDesat).coerceIn(0.32f, 1f)
                        fillHsvRgb(hue, sat, valBright, tmpRgb)
                    }
                }
            }

            if (idle > 0.01f) {
                val breath = 0.14f + 0.06f * sin(timeSec * 0.8f + i * 0.08f)
                val warmR = 255f * breath
                val warmG = 122f * breath
                val warmB = 28f * breath
                tmpRgb[0] = (tmpRgb[0] * (1f - idle) + warmR * idle).toInt()
                tmpRgb[1] = (tmpRgb[1] * (1f - idle) + warmG * idle).toInt()
                tmpRgb[2] = (tmpRgb[2] * (1f - idle) + warmB * idle).toInt()
            }

            val base = i * 3
            val smoothAlpha = when (pat) {
                1, 2 -> 0.72f
                6 -> 0.65f
                else -> 0.55f
            }
            val oneMinus = 1f - smoothAlpha
            smoothRgb[base] = smoothRgb[base] * oneMinus + tmpRgb[0] * smoothAlpha
            smoothRgb[base + 1] = smoothRgb[base + 1] * oneMinus + tmpRgb[1] * smoothAlpha
            smoothRgb[base + 2] = smoothRgb[base + 2] * oneMinus + tmpRgb[2] * smoothAlpha

            packet[8 + base] = smoothRgb[base].toInt().coerceIn(0, 255).toByte()
            packet[8 + base + 1] = smoothRgb[base + 1].toInt().coerceIn(0, 255).toByte()
            packet[8 + base + 2] = smoothRgb[base + 2].toInt().coerceIn(0, 255).toByte()
        }
        return packet
    }

    private fun fillHsvRgb(hIn: Float, s: Float, v: Float, out: IntArray) {
        var h = hIn % 1f
        if (h < 0f) h += 1f
        val sector = (h * 6f).toInt()
        val f = h * 6f - sector
        val p = v * (1f - s)
        val q = v * (1f - f * s)
        val t = v * (1f - (1f - f) * s)
        val r: Float
        val g: Float
        val b: Float
        when (sector % 6) {
            0 -> { r = v; g = t; b = p }
            1 -> { r = q; g = v; b = p }
            2 -> { r = p; g = v; b = t }
            3 -> { r = p; g = q; b = v }
            4 -> { r = t; g = p; b = v }
            else -> { r = v; g = p; b = q }
        }
        out[0] = (r * 255f).toInt()
        out[1] = (g * 255f).toInt()
        out[2] = (b * 255f).toInt()
    }
}
