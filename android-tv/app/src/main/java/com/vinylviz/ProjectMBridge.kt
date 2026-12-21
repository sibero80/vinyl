package com.vinylviz

import android.content.Context
import android.util.Log
import java.io.File
import java.util.concurrent.locks.ReentrantReadWriteLock

/**
 * Thread-safe JNI wrapper around native libprojectM v4 (authentic Winamp MilkDrop preset engine).
 * Uses a ReadWriteLock to prevent JNI use-after-free during destroy()/EGL context teardown.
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
    private val textureDirs: List<String>
    private val failedIndices = HashSet<Int>()
    private val lifeLock = ReentrantReadWriteLock()
    @Volatile var skippedFailedCount = 0
        private set
    @Volatile private var nativePtr = 0L
    @Volatile var presetIndex = 0
        private set
    @Volatile private var pendingLoadIdx = -1
    @Volatile private var pendingSmooth = true
    private var curWidth = 1280
    private var curHeight = 720
    private var lastSyncFps = -1
    private var lastSyncSens = -1f
    private var lastSyncHardCut = false

    init {
        val texDir = File(context.filesDir, "milkdrop_textures").apply { mkdirs() }
        val texNames = context.assets.list("milkdrop_textures") ?: emptyArray()
        for (tex in texNames) {
            val out = File(texDir, tex)
            if (!out.exists()) {
                try {
                    context.assets.open("milkdrop_textures/$tex").use { inp ->
                        out.outputStream().use { outp -> inp.copyTo(outp) }
                    }
                } catch (_: Throwable) {}
            }
        }
        val tDirs = ArrayList<String>()
        if ((texDir.list()?.size ?: 0) > 0) tDirs.add(texDir.absolutePath)
        listOfNotNull(
            context.getExternalFilesDir("milkdrop_textures"),
            File("/sdcard/VinylViz/milkdrop_textures")
        ).forEach { extra ->
            try {
                if (extra.exists() && extra.isDirectory) tDirs.add(extra.absolutePath)
            } catch (_: Throwable) {}
        }
        textureDirs = tDirs

        val dir = File(context.filesDir, "milkdrop").apply { mkdirs() }
        val names = context.assets.list("milkdrop")?.sorted() ?: emptyList()
        val list = ArrayList<File>(names.size)
        val seenNames = HashSet<String>(names.size)
        for (name in names) {
            if (!name.endsWith(".milk", ignoreCase = true)) continue
            val out = File(dir, name)
            if (!out.exists()) {
                context.assets.open("milkdrop/$name").use { inp ->
                    out.outputStream().use { outp -> inp.copyTo(outp) }
                }
            }
            list.add(out)
            seenNames.add(name.lowercase())
        }
        listOfNotNull(
            context.getExternalFilesDir("milkdrop"),
            File("/sdcard/VinylViz/milkdrop")
        ).forEach { userDir ->
            try {
                if (userDir.exists() && userDir.isDirectory) {
                    userDir.listFiles()
                        ?.filter { it.isFile && it.name.endsWith(".milk", ignoreCase = true) }
                        ?.sortedBy { it.name.lowercase() }
                        ?.forEach { f ->
                            if (seenNames.add(f.name.lowercase())) list.add(f)
                        }
                }
            } catch (_: Throwable) {}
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
        pendingSmooth = true
        pendingLoadIdx = presetIndex
    }

    fun stepPreset(dir: Int, smooth: Boolean = true) {
        if (presetFiles.isEmpty()) return
        presetIndex = (presetIndex + dir + presetFiles.size) % presetFiles.size
        pendingSmooth = smooth
        pendingLoadIdx = presetIndex
    }

    /**
     * Called from GLSurfaceView.onSurfaceCreated(). If an old handle exists from a destroyed
     * EGL context, tears it down safely and creates a fresh projectM instance in the new context.
     */
    fun onGlContextCreated(width: Int, height: Int) {
        if (!nativeLoaded) return
        val wl = lifeLock.writeLock()
        wl.lock()
        try {
            val old = nativePtr
            nativePtr = 0L
            if (old != 0L) {
                try {
                    nativeDestroy(old)
                } catch (t: Throwable) {
                    Log.w("VinylVizPM", "destroy stale context handle ignored: ${t.message}")
                }
            }
            curWidth = width.coerceAtLeast(1)
            curHeight = height.coerceAtLeast(1)
            lastSyncFps = -1
            lastSyncSens = -1f
            val h = nativeCreate(curWidth, curHeight)
            nativePtr = h
            if (h != 0L) {
                if (textureDirs.isNotEmpty()) {
                    nativeSetTexturePaths(h, textureDirs.toTypedArray())
                }
                if (presetFiles.isNotEmpty()) {
                    nativeLoadPreset(h, presetFiles[presetIndex.mod(presetFiles.size)].absolutePath, false)
                }
            }
        } finally {
            wl.unlock()
        }
    }

    fun initOnGlThread(width: Int, height: Int) {
        if (!nativeLoaded) return
        if (nativePtr == 0L) {
            onGlContextCreated(width, height)
        } else {
            resize(width, height)
        }
    }

    fun resize(width: Int, height: Int) {
        curWidth = width.coerceAtLeast(1)
        curHeight = height.coerceAtLeast(1)
        val rl = lifeLock.readLock()
        rl.lock()
        try {
            val ptr = nativePtr
            if (ptr != 0L) nativeResize(ptr, curWidth, curHeight)
        } finally {
            rl.unlock()
        }
    }

    fun feedPcm(pcm: ShortArray, frames: Int) {
        val rl = lifeLock.readLock()
        rl.lock()
        try {
            val ptr = nativePtr
            if (ptr != 0L) nativeAddPcm16(ptr, pcm, frames)
        } finally {
            rl.unlock()
        }
    }

    fun feedSculptedPcm(
        pcm: ShortArray,
        frames: Int,
        agcMult: Float,
        subBass: Float,
        kick: Float,
        snare: Float,
        downbeat: Float,
        sectionDrop: Float,
        vocalLevel: Float,
        vocalOnset: Float,
        onsetSens: Float,
    ) {
        val rl = lifeLock.readLock()
        rl.lock()
        try {
            val ptr = nativePtr
            if (ptr != 0L) {
                nativeAddSculptedPcm16(
                    ptr, pcm, frames,
                    agcMult, subBass, kick, snare, downbeat,
                    sectionDrop, vocalLevel, vocalOnset, onsetSens
                )
            }
        } finally {
            rl.unlock()
        }
    }

    fun syncParams(fps: Int, onsetSensitivity: Float, hardCutEnabled: Boolean) {
        val clampedFps = fps.coerceIn(24, 120)
        val sens = (1.85f * onsetSensitivity).coerceIn(1.2f, 2.8f)
        if (kotlin.math.abs(clampedFps - lastSyncFps) < 3 &&
            kotlin.math.abs(sens - lastSyncSens) < 0.05f &&
            hardCutEnabled == lastSyncHardCut
        ) return
        val rl = lifeLock.readLock()
        rl.lock()
        try {
            val ptr = nativePtr
            if (ptr != 0L) {
                lastSyncFps = clampedFps
                lastSyncSens = sens
                lastSyncHardCut = hardCutEnabled
                nativeSetParams(ptr, clampedFps, sens, hardCutEnabled)
            }
        } finally {
            rl.unlock()
        }
    }

    fun updateMelodyTouch(
        enabled: Boolean,
        melodyPan: Float,
        melodyPitch: Float,
        melodyOnset: Float,
        melodyStrength: Float,
    ) {
        val rl = lifeLock.readLock()
        rl.lock()
        try {
            val ptr = nativePtr
            if (ptr == 0L) return
            if (!enabled) {
                nativeTouchMelody(ptr, 0.5f, 0.5f, false, false)
                return
            }
            val active = melodyStrength > 0.35f
            val onset = melodyOnset > 0.55f
            val x = (melodyPan * 0.42f + 0.5f).coerceIn(0.08f, 0.92f)
            val y = (0.15f + melodyPitch * 0.70f).coerceIn(0.10f, 0.90f)
            nativeTouchMelody(ptr, x, y, onset, active)
        } finally {
            rl.unlock()
        }
    }

    fun renderFrame(fboId: Int, width: Int, height: Int, frameTimeSec: Double = -1.0) {
        if (!nativeLoaded) return
        if (nativePtr == 0L) onGlContextCreated(width, height)
        val rl = lifeLock.readLock()
        rl.lock()
        try {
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
                nativeLoadPreset(ptr, presetFiles[loadIdx].absolutePath, pendingSmooth)
            }
            nativeRenderFrame(ptr, fboId, frameTimeSec)
            if (nativePollPresetFailed(ptr) && presetFiles.size > 1) {
                failedIndices.add(presetIndex.mod(presetFiles.size))
                skippedFailedCount++
                if (failedIndices.size < presetFiles.size) {
                    var nextIdx = (presetIndex + 1) % presetFiles.size
                    for (tries in 0 until presetFiles.size) {
                        if (nextIdx !in failedIndices) break
                        nextIdx = (nextIdx + 1) % presetFiles.size
                    }
                    presetIndex = nextIdx
                    pendingSmooth = false
                    pendingLoadIdx = nextIdx
                }
            }
        } finally {
            rl.unlock()
        }
    }

    fun destroy() {
        val wl = lifeLock.writeLock()
        wl.lock()
        try {
            val ptr = nativePtr
            nativePtr = 0L
            if (ptr != 0L) nativeDestroy(ptr)
        } finally {
            wl.unlock()
        }
    }

    private external fun nativeCreate(width: Int, height: Int): Long
    private external fun nativeResize(ptr: Long, width: Int, height: Int)
    private external fun nativeAddPcm16(ptr: Long, pcm: ShortArray, frames: Int)
    private external fun nativeAddSculptedPcm16(
        ptr: Long,
        pcm: ShortArray,
        frames: Int,
        agcMult: Float,
        subBass: Float,
        kick: Float,
        snare: Float,
        downbeat: Float,
        sectionDrop: Float,
        vocalLevel: Float,
        vocalOnset: Float,
        onsetSens: Float,
    )
    private external fun nativeRenderFrame(ptr: Long, fboId: Int, frameTimeSec: Double)
    private external fun nativeSetTexturePaths(ptr: Long, dirs: Array<String>)
    private external fun nativePollPresetFailed(ptr: Long): Boolean
    private external fun nativeSetParams(ptr: Long, fps: Int, beatSens: Float, hardCut: Boolean)
    private external fun nativeTouchMelody(ptr: Long, x: Float, y: Float, onset: Boolean, active: Boolean)
    private external fun nativeLoadPreset(ptr: Long, path: String, smooth: Boolean)
    private external fun nativeDestroy(ptr: Long)
}
