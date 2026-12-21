package com.vinylviz

/**
 * Curated color palettes driving both GLSL visualizers
 * and WS2812B SPI0 LED strips.
 */
object ColorPalette {
    data class PaletteDef(
        val name: String,
        val a: FloatArray,
        val b: FloatArray,
        val c: FloatArray,
        val useOverride: Boolean = true,
    )

    val PALETTES: List<PaletteDef> = listOf(
        PaletteDef(
            name = "Preset Native",
            a = floatArrayOf(1f, 0f, 0.8f),
            b = floatArrayOf(0f, 1f, 1f),
            c = floatArrayOf(1f, 1f, 0.2f),
            useOverride = false,
        ),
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

    fun sampleRgb(def: PaletteDef, tIn: Float, out: FloatArray) {
        val t = tIn.coerceIn(0f, 1f)
        if (t < 0.5f) {
            val u = t * 2f
            out[0] = def.a[0] + (def.b[0] - def.a[0]) * u
            out[1] = def.a[1] + (def.b[1] - def.a[1]) * u
            out[2] = def.a[2] + (def.b[2] - def.a[2]) * u
        } else {
            val u = (t - 0.5f) * 2f
            out[0] = def.b[0] + (def.c[0] - def.b[0]) * u
            out[1] = def.b[1] + (def.c[1] - def.b[1]) * u
            out[2] = def.b[2] + (def.c[2] - def.b[2]) * u
        }
    }

    fun sampleRgb(def: PaletteDef, tIn: Float): FloatArray {
        val out = FloatArray(3)
        sampleRgb(def, tIn, out)
        return out
    }
}
