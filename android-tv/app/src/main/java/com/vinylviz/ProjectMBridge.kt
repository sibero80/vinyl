package com.vinylviz

import android.content.Context
import android.util.Log
import java.io.File

/**
 * JNI wrapper around native libprojectM v4 (authentic Winamp MilkDrop preset engine).
 */
class ProjectMBridge(context: Context) {
    companion object {
        @Volatile var nativeLoaded = false
            private set

        init {
            try {
                try {
                    System.loadLibrary("projectM-4")
                } catch (_: Throwable) {
                    // Optional native library built via scripts/build-projectm-android.sh
                }
                System.loadLibrary("projectm_jni")
                nativeLoaded = nativeIsAvailable()
            } catch (t: Throwable) {
                Log.w("VinylVizPM", "projectM native load failed: ${t.message}")
            }
        }

        @JvmStatic
        private external fun nativeIsAvailable(): Boolean
    }

    private val presetFiles: List<File>
    private val textureDir: File
    @Volatile private var nativePtr = 0L
    @Volatile var presetIndex = 0
        private set
    @Volatile private var pendingLoadIdx = -1
    private var curWidth = 1280
    private var curHeight = 720

    init {
        textureDir = File(context.filesDir, "milkdrop_textures").apply { mkdirs() }
        val texNames = context.assets.list("milkdrop_textures") ?: emptyArray()
        for (tex in texNames) {
            val out = File(textureDir, tex)
            if (!out.exists()) {
                try {
                    context.assets.open("milkdrop_textures/$tex").use { inp ->
                        out.outputStream().use { outp -> inp.copyTo(outp) }
                    }
                } catch (_: Throwable) {}
            }
        }
        val dir = File(context.filesDir, "milkdrop").apply { mkdirs() }
        val names = context.assets.list("milkdrop")?.sorted() ?: emptyList()
        val list = ArrayList<File>(names.size)
        for (name in names) {
            if (!name.endsWith(".milk", ignoreCase = true)) continue
            val out = File(dir, name)
            if (!out.exists()) {
                context.assets.open("milkdrop/$name").use { inp ->
                    out.outputStream().use { outp -> inp.copyTo(outp) }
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

    fun initOnGlThread(width: Int, height: Int) {
        if (!nativeLoaded) return
        curWidth = width.coerceAtLeast(1)
        curHeight = height.coerceAtLeast(1)
        if (nativePtr == 0L) {
            nativePtr = nativeCreate(curWidth, curHeight)
            if (nativePtr != 0L) {
                if ((textureDir.list()?.size ?: 0) > 0) {
                    nativeSetTexturePath(nativePtr, textureDir.absolutePath)
                }
                if (presetFiles.isNotEmpty()) {
                    nativeLoadPreset(nativePtr, presetFiles[presetIndex.mod(presetFiles.size)].absolutePath, false)
                }
            }
        } else {
            nativeResize(nativePtr, curWidth, curHeight)
        }
    }

    fun resize(width: Int, height: Int) {
        curWidth = width.coerceAtLeast(1)
        curHeight = height.coerceAtLeast(1)
        val ptr = nativePtr
        if (ptr != 0L) nativeResize(ptr, curWidth, curHeight)
    }

    fun feedPcm(pcm: ShortArray, frames: Int) {
        val ptr = nativePtr
        if (ptr != 0L) nativeAddPcm16(ptr, pcm, frames)
    }

    fun renderFrame(fboId: Int, width: Int, height: Int) {
        if (!nativeLoaded) return
        if (nativePtr == 0L) initOnGlThread(width, height)
        val ptr = nativePtr
        if (ptr == 0L) return
        if (width != curWidth || height != curHeight) {
            curWidth = width
            curHeight = height
            nativeResize(ptr, width, height)
        }
        val loadIdx = pendingLoadIdx
        if (loadIdx >= 0 && loadIdx < presetFiles.size) {
            pendingLoadIdx = -1
            nativeLoadPreset(ptr, presetFiles[loadIdx].absolutePath, true)
        }
        nativeRenderFrame(ptr, fboId)
    }

    fun destroy() {
        val ptr = nativePtr
        nativePtr = 0L
        if (ptr != 0L) nativeDestroy(ptr)
    }

    private external fun nativeCreate(width: Int, height: Int): Long
    private external fun nativeResize(ptr: Long, width: Int, height: Int)
    private external fun nativeAddPcm16(ptr: Long, pcm: ShortArray, frames: Int)
    private external fun nativeRenderFrame(ptr: Long, fboId: Int)
    private external fun nativeSetTexturePath(ptr: Long, dirPath: String)
    private external fun nativeLoadPreset(ptr: Long, path: String, smooth: Boolean)
    private external fun nativeDestroy(ptr: Long)
}
