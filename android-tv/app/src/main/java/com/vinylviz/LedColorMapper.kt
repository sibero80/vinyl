package com.vinylviz

import kotlin.math.abs
import kotlin.math.sin

/**
 * Generates synchronized LED1 packets matching the active shader preset palette,
 * FFT frequency spread, and beat pulse.
 */
class LedColorMapper(initialLedCount: Int = 60) {
    @Volatile var ledCount: Int = initialLedCount.coerceIn(1, 300)
        private set
    @Volatile var timbreColorEnabled: Boolean = true
    private var packet = ByteArray(8 + ledCount * 3)
    private var smoothRgb = FloatArray(ledCount * 3)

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
        initHeader()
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
            else -> 0.85f // MilkDrop Native .milk (projectM)
        }

        val timbreShift = if (timbreColorEnabled) (metrics.centroid - 0.5f) * 0.14f else 0f
        val overrideShift = if (timbreColorEnabled) (metrics.centroid - 0.5f) * 0.18f else 0f
        val shimmerDesat = if (timbreColorEnabled) metrics.flatness * 0.22f else 0f
        val bpmPulse = if (metrics.bpm > 1f) (1f - metrics.beatPhase) * 0.14f else 0f
        val idle = metrics.idleLevel.coerceIn(0f, 1f)

        val half = ledCount / 2f
        for (i in 0 until ledCount) {
            val norm = abs(i - half) / half // symmetric center-out
            val bandIdx = (norm * 48f).toInt().coerceIn(0, 63)
            val energy = (bands64[bandIdx] * 0.8f + metrics.beat * 0.45f + bpmPulse).coerceIn(0f, 1f)
            val valBright = (0.06f + energy * 0.94f).coerceIn(0f, 1f)

            val rgb = if (palette.useOverride) {
                val waveT = (norm * 0.85f + 0.15f * sin(timeSec * 1.1f + i * 0.12f) + overrideShift).coerceIn(0f, 1f)
                val prgb = ColorPalette.sampleRgb(palette, waveT)
                intArrayOf(
                    (prgb[0] * valBright * 255f).toInt(),
                    (prgb[1] * valBright * 255f).toInt(),
                    (prgb[2] * valBright * 255f).toInt(),
                )
            } else {
                val hue = (baseHue + timbreShift + norm * 0.28f + 0.08f * sin(timeSec * 0.9f + i * 0.1f))
                val sat = (0.85f - metrics.beat * 0.25f - shimmerDesat).coerceIn(0.35f, 1f)
                hsvToRgb(hue, sat, valBright)
            }

            if (idle > 0.01f) {
                val breath = 0.14f + 0.06f * sin(timeSec * 0.8f + i * 0.08f)
                val warmR = 255f * breath
                val warmG = 122f * breath
                val warmB = 28f * breath
                rgb[0] = (rgb[0] * (1f - idle) + warmR * idle).toInt()
                rgb[1] = (rgb[1] * (1f - idle) + warmG * idle).toInt()
                rgb[2] = (rgb[2] * (1f - idle) + warmB * idle).toInt()
            }

            val base = i * 3
            smoothRgb[base] = smoothRgb[base] * 0.45f + rgb[0] * 0.55f
            smoothRgb[base + 1] = smoothRgb[base + 1] * 0.45f + rgb[1] * 0.55f
            smoothRgb[base + 2] = smoothRgb[base + 2] * 0.45f + rgb[2] * 0.55f

            packet[8 + base] = smoothRgb[base].toInt().coerceIn(0, 255).toByte()
            packet[8 + base + 1] = smoothRgb[base + 1].toInt().coerceIn(0, 255).toByte()
            packet[8 + base + 2] = smoothRgb[base + 2].toInt().coerceIn(0, 255).toByte()
        }
        return packet
    }

    private fun hsvToRgb(hIn: Float, s: Float, v: Float): IntArray {
        var h = hIn % 1f
        if (h < 0f) h += 1f
        val i = (h * 6f).toInt()
        val f = h * 6f - i
        val p = v * (1f - s)
        val q = v * (1f - f * s)
        val t = v * (1f - (1f - f) * s)
        val (r, g, b) = when (i % 6) {
            0 -> Triple(v, t, p)
            1 -> Triple(q, v, p)
            2 -> Triple(p, v, t)
            3 -> Triple(p, q, v)
            4 -> Triple(t, p, v)
            else -> Triple(v, p, q)
        }
        return intArrayOf((r * 255f).toInt(), (g * 255f).toInt(), (b * 255f).toInt())
    }
}
