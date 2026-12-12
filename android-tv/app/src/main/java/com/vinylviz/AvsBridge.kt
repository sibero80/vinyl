package com.vinylviz

import android.content.Context
import android.util.Log
import java.io.File
import java.nio.ByteBuffer

/**
 * JNI wrapper around native libavs (grandchild/vis_avs, BSD 3-Clause),
 * running authentic Winamp AVS binary and JSON presets via portable WDL-EEL2 + SIMDe NEON.
 */
class AvsBridge(context: Context) {
    companion object {
        @Volatile var nativeLoaded = false
            private set

        init {
            try {
                try {
                    System.loadLibrary("avs")
                } catch (_: Throwable) {
                    // Optional native library built via scripts/build-libavs-android.sh
                }
                System.loadLibrary("avs_jni")
                nativeLoaded = nativeIsAvailable()
            } catch (t: Throwable) {
                Log.w("VinylVizAVS", "libavs native load failed: ${t.message}")
            }
        }

        @JvmStatic
        private external fun nativeIsAvailable(): Boolean
    }

    private val avsDir = File(context.filesDir, "avs").apply { mkdirs() }
    private val presetFiles: List<File>
    @Volatile private var nativePtr = 0L
    @Volatile var presetIndex = 0
        private set
    @Volatile private var pendingLoadIdx = -1

    init {
        val names = context.assets.list("avs")?.sorted() ?: emptyList()
        val list = ArrayList<File>(names.size)
        for (name in names) {
            if (!name.endsWith(".avs", ignoreCase = true)) continue
            val out = File(avsDir, name)
            context.assets.open("avs/$name").use { inp ->
                val bytes = inp.readBytes()
                if (!out.exists() || out.length() != bytes.size.toLong()) {
                    out.writeBytes(bytes)
                }
            }
            list.add(out)
        }
        presetFiles = list
    }

    val presetCount: Int get() = presetFiles.size

    fun currentPresetDisplayName(): String {
        if (presetFiles.isEmpty()) return "None"
        val raw = presetFiles[presetIndex.mod(presetFiles.size)].nameWithoutExtension
        val stripped = raw.replace(Regex("^\\d+_"), "").replace('_', ' ')
        return if (stripped.length > 36) stripped.take(33) + "..." else stripped
    }

    fun setPresetIndex(idx: Int) {
        if (presetFiles.isEmpty()) return
        presetIndex = idx.mod(presetFiles.size)
        pendingLoadIdx = presetIndex
    }

    fun stepPreset(dir: Int) {
        if (presetFiles.isEmpty()) return
        presetIndex = (presetIndex + dir + presetFiles.size) % presetFiles.size
        pendingLoadIdx = presetIndex
    }

    fun feedPcm(pcm: ShortArray, frames: Int) {
        val ptr = nativePtr
        if (ptr != 0L) nativeAddPcm16(ptr, pcm, frames)
    }

    fun renderToRgba(outBuf: ByteBuffer, width: Int, height: Int, isBeat: Boolean): Boolean {
        if (!nativeLoaded || presetFiles.isEmpty()) return false
        var ptr = nativePtr
        if (ptr == 0L) {
            ptr = nativeCreate(avsDir.absolutePath)
            if (ptr == 0L) return false
            nativePtr = ptr
            pendingLoadIdx = presetIndex.mod(presetFiles.size)
        }
        val loadIdx = pendingLoadIdx
        if (loadIdx >= 0 && loadIdx < presetFiles.size) {
            pendingLoadIdx = -1
            nativeLoadPreset(ptr, presetFiles[loadIdx].absolutePath)
        }
        return nativeRenderRgba(ptr, outBuf, width, height, isBeat)
    }

    fun destroy() {
        val ptr = nativePtr
        nativePtr = 0L
        if (ptr != 0L) nativeDestroy(ptr)
    }

    private external fun nativeCreate(basePath: String): Long
    private external fun nativeLoadPreset(ptr: Long, path: String): Boolean
    private external fun nativeAddPcm16(ptr: Long, pcm: ShortArray, frames: Int)
    private external fun nativeRenderRgba(
        ptr: Long,
        outRgba: ByteBuffer,
        width: Int,
        height: Int,
        isBeat: Boolean,
    ): Boolean
    private external fun nativeDestroy(ptr: Long)
}
