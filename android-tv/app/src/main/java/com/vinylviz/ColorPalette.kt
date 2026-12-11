package com.vinylviz

import android.graphics.Bitmap
import android.graphics.Color
import kotlin.math.abs

/**
 * Curated & album-art-adaptive color palettes driving both GLSL visualizers
 * and WS2812B SPI0 LED strips, plus genre -> palette/preset suggestions.
 */
object ColorPalette {
    @Volatile var albumPaletteVersion = 0
        private set

    data class PaletteDef(
        val name: String,
        val a: FloatArray,
        val b: FloatArray,
        val c: FloatArray,
        val useOverride: Boolean = true,
    )

    val dynamicAlbumPalette = PaletteDef(
        name = "Album Art (Auto)",
        a = floatArrayOf(1.00f, 0.25f, 0.65f),
        b = floatArrayOf(1.00f, 0.72f, 0.20f),
        c = floatArrayOf(0.15f, 0.88f, 1.00f),
        useOverride = true,
    )

    val PALETTES: List<PaletteDef> = listOf(
        PaletteDef(
            name = "Preset Native",
            a = floatArrayOf(1f, 0f, 0.8f),
            b = floatArrayOf(0f, 1f, 1f),
            c = floatArrayOf(1f, 1f, 0.2f),
            useOverride = false,
        ),
        dynamicAlbumPalette,
        PaletteDef(
            name = "Neon Synthwave",
            a = floatArrayOf(0.95f, 0.12f, 0.72f),
            b = floatArrayOf(0.45f, 0.18f, 1.00f),
            c = floatArrayOf(0.05f, 0.96f, 1.00f),
        ),
        PaletteDef(
            name = "Warm Vinyl Amber",
            a = floatArrayOf(0.88f, 0.14f, 0.06f),
            b = floatArrayOf(1.00f, 0.56f, 0.10f),
            c = floatArrayOf(1.00f, 0.90f, 0.48f),
        ),
        PaletteDef(
            name = "WMP Ocean Mist",
            a = floatArrayOf(0.04f, 0.16f, 0.62f),
            b = floatArrayOf(0.06f, 0.66f, 0.88f),
            c = floatArrayOf(0.58f, 0.98f, 0.95f),
        ),
        PaletteDef(
            name = "WMP Fire Storm",
            a = floatArrayOf(0.65f, 0.04f, 0.02f),
            b = floatArrayOf(1.00f, 0.36f, 0.02f),
            c = floatArrayOf(1.00f, 0.94f, 0.36f),
        ),
        PaletteDef(
            name = "Acid Phosphor CRT",
            a = floatArrayOf(0.02f, 0.55f, 0.18f),
            b = floatArrayOf(0.18f, 0.98f, 0.42f),
            c = floatArrayOf(0.65f, 1.00f, 0.86f),
        ),
        PaletteDef(
            name = "Velvet Midnight Jazz",
            a = floatArrayOf(0.24f, 0.10f, 0.58f),
            b = floatArrayOf(0.86f, 0.22f, 0.42f),
            c = floatArrayOf(0.98f, 0.76f, 0.28f),
        ),
        PaletteDef(
            name = "Arctic Aurora",
            a = floatArrayOf(0.06f, 0.92f, 0.62f),
            b = floatArrayOf(0.12f, 0.60f, 0.98f),
            c = floatArrayOf(0.72f, 0.28f, 0.98f),
        ),
        PaletteDef(
            name = "Psychedelic Sunset",
            a = floatArrayOf(0.98f, 0.18f, 0.45f),
            b = floatArrayOf(1.00f, 0.55f, 0.12f),
            c = floatArrayOf(0.55f, 0.15f, 0.95f),
        ),
        PaletteDef(
            name = "Monochrome Silver",
            a = floatArrayOf(0.32f, 0.36f, 0.44f),
            b = floatArrayOf(0.70f, 0.75f, 0.84f),
            c = floatArrayOf(0.98f, 0.99f, 1.00f),
        ),
    )

    fun extractPaletteFromBitmap(bmp: Bitmap) {
        val scaled = Bitmap.createScaledBitmap(bmp, 32, 32, true)
        val buckets = 12
        val weightSum = FloatArray(buckets)
        val rSum = FloatArray(buckets)
        val gSum = FloatArray(buckets)
        val bSum = FloatArray(buckets)
        val hsv = FloatArray(3)

        for (y in 0 until 32) {
            for (x in 0 until 32) {
                val px = scaled.getPixel(x, y)
                val r = Color.red(px)
                val g = Color.green(px)
                val b = Color.blue(px)
                Color.RGBToHSV(r, g, b, hsv)
                if (hsv[2] < 0.14f) continue
                val w = 0.2f + hsv[1] * 1.6f * hsv[2]
                val idx = ((hsv[0] / 360f) * buckets).toInt().coerceIn(0, buckets - 1)
                weightSum[idx] += w
                rSum[idx] += (r / 255f) * w
                gSum[idx] += (g / 255f) * w
                bSum[idx] += (b / 255f) * w
            }
        }
        if (scaled != bmp) scaled.recycle()

        val ranked = (0 until buckets).filter { weightSum[it] > 0.05f }
            .sortedByDescending { weightSum[it] }

        if (ranked.isEmpty()) return

        fun colorAt(idx: Int): FloatArray {
            val w = weightSum[idx].coerceAtLeast(0.001f)
            val col = floatArrayOf(rSum[idx] / w, gSum[idx] / w, bSum[idx] / w)
            val tmpHsv = FloatArray(3)
            Color.RGBToHSV((col[0] * 255).toInt(), (col[1] * 255).toInt(), (col[2] * 255).toInt(), tmpHsv)
            tmpHsv[1] = (tmpHsv[1] * 1.25f).coerceIn(0.45f, 1.0f)
            tmpHsv[2] = tmpHsv[2].coerceIn(0.55f, 1.0f)
            val boosted = Color.HSVToColor(tmpHsv)
            return floatArrayOf(Color.red(boosted) / 255f, Color.green(boosted) / 255f, Color.blue(boosted) / 255f)
        }

        val c0Idx = ranked[0]
        val c1Idx = ranked.firstOrNull { idx ->
            val d = abs(idx - c0Idx)
            d >= 2 && (buckets - d) >= 2
        } ?: ((c0Idx + 4) % buckets)
        val c2Idx = ranked.firstOrNull { idx ->
            val d0 = abs(idx - c0Idx)
            val d1 = abs(idx - c1Idx)
            d0 >= 2 && (buckets - d0) >= 2 && d1 >= 2 && (buckets - d1) >= 2
        } ?: ((c0Idx + 8) % buckets)

        dynamicAlbumPalette.a[0] = colorAt(c0Idx)[0]
        dynamicAlbumPalette.a[1] = colorAt(c0Idx)[1]
        dynamicAlbumPalette.a[2] = colorAt(c0Idx)[2]

        val colB = if (weightSum[c1Idx] > 0.05f) colorAt(c1Idx) else complementColor(dynamicAlbumPalette.a, 0.35f)
        val colC = if (weightSum[c2Idx] > 0.05f) colorAt(c2Idx) else complementColor(dynamicAlbumPalette.a, 0.68f)

        for (k in 0..2) {
            dynamicAlbumPalette.b[k] = colB[k]
            dynamicAlbumPalette.c[k] = colC[k]
        }
        albumPaletteVersion++
    }

    private fun complementColor(rgb: FloatArray, shift: Float): FloatArray {
        val hsv = FloatArray(3)
        Color.RGBToHSV((rgb[0] * 255).toInt(), (rgb[1] * 255).toInt(), (rgb[2] * 255).toInt(), hsv)
        hsv[0] = (hsv[0] + shift * 360f) % 360f
        hsv[1] = 0.88f
        hsv[2] = 0.96f
        val c = Color.HSVToColor(hsv)
        return floatArrayOf(Color.red(c) / 255f, Color.green(c) / 255f, Color.blue(c) / 255f)
    }

    fun sampleRgb(def: PaletteDef, tIn: Float): FloatArray {
        val t = tIn.coerceIn(0f, 1f)
        return if (t < 0.5f) {
            val u = t * 2f
            floatArrayOf(
                def.a[0] + (def.b[0] - def.a[0]) * u,
                def.a[1] + (def.b[1] - def.a[1]) * u,
                def.a[2] + (def.b[2] - def.a[2]) * u,
            )
        } else {
            val u = (t - 0.5f) * 2f
            floatArrayOf(
                def.b[0] + (def.c[0] - def.b[0]) * u,
                def.b[1] + (def.c[1] - def.b[1]) * u,
                def.b[2] + (def.c[2] - def.b[2]) * u,
            )
        }
    }

    /**
     * Maps genre/artist cues to an appropriate palette index (or Album Art when cover exists).
     */
    fun suggestPaletteForGenre(genre: String?, hasAlbumArt: Boolean): Int {
        if (hasAlbumArt) return 1 // Album Art (Auto)
        val g = (genre ?: "").lowercase()
        return when {
            g.contains("rock") || g.contains("metal") || g.contains("punk") || g.contains("grunge") -> 5 // WMP Fire Storm
            g.contains("electronic") || g.contains("dance") || g.contains("synth") || g.contains("techno") || g.contains("house") || g.contains("edm") -> 2 // Neon Synthwave
            g.contains("jazz") || g.contains("blues") || g.contains("soul") || g.contains("vinyl") -> 7 // Velvet Midnight Jazz
            g.contains("ambient") || g.contains("chill") || g.contains("classical") || g.contains("soundtrack") -> 4 // WMP Ocean Mist
            g.contains("psychedelic") || g.contains("funk") || g.contains("disco") || g.contains("pop") -> 9 // Psychedelic Sunset
            g.contains("latin") || g.contains("reggae") || g.contains("salsa") || g.contains("folk") -> 3 // Warm Vinyl Amber
            else -> 8 // Arctic Aurora
        }
    }

    /**
     * Maps recognized song genre to the best matching preset index (0..13).
     */
    fun suggestPresetForGenre(genre: String?): Int {
        val g = (genre ?: "").lowercase()
        return when {
            g.contains("electronic") || g.contains("dance") || g.contains("techno") || g.contains("trance") -> 12 // Hyperspace Tunnel
            g.contains("synth") || g.contains("house") || g.contains("edm") -> 8 // Geiss Classic
            g.contains("rock") || g.contains("metal") || g.contains("hard") || g.contains("punk") -> 3 // WMP Fire Storm
            g.contains("alternative") || g.contains("indie") || g.contains("grunge") -> 2 // WMP Bars & Waves
            g.contains("jazz") || g.contains("blues") || g.contains("soul") || g.contains("r&b") -> 13 // Vinyl Groove Radial
            g.contains("classical") || g.contains("ambient") || g.contains("new age") -> 4 // WMP Ocean Mist
            g.contains("folk") || g.contains("acoustic") || g.contains("country") -> 7 // WMP Ambience Liquid
            g.contains("hip") || g.contains("rap") || g.contains("funk") -> 11 // AVS Matrix Spectrum
            g.contains("psychedelic") || g.contains("prog") -> 10 // MilkDrop Mandala
            g.contains("pop") || g.contains("disco") -> 1 // WMP Alchemy Nebula
            g.contains("latin") || g.contains("salsa") || g.contains("reggae") -> 6 // WMP Battery Kaleidoscope
            else -> 0 // MilkDrop Plasma Warp
        }
    }
}
