package com.vinylviz

import android.content.Context
import android.util.Log
import java.io.File
import java.nio.ByteBuffer
import java.util.concurrent.locks.ReentrantReadWriteLock

/**
 * Thread-safe JNI wrapper around native libavs (grandchild/vis_avs, BSD 3-Clause),
 * running authentic Winamp AVS binary and JSON presets via portable WDL-EEL2.
 *
 * Uses a dedicated background render worker with lock-free triple-buffered direct RGBA buffers
 * so the worker never overwrites the buffer currently being uploaded by glTexSubImage2D.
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
    private val lifeLock = ReentrantReadWriteLock()
    @Volatile private var nativePtr = 0L
    @Volatile var presetIndex = 0
        private set
    @Volatile private var pendingLoadIdx = -1

    // Async background render thread & race-free 3-slot triple buffer
    private val workerLock = Object()
    private val bufLock = Any()
    @Volatile private var workerRunning = false
    private var workerThread: Thread? = null
    private val bufs = arrayOfNulls<ByteBuffer>(3)
    private var bufW = 0
    private var bufH = 0
    private var glBufIdx = 0
    private var readyBufIdx = 1
    private var writeBufIdx = 2
    private var readyGen = 0L
    private var lastConsumedGen = 0L
    @Volatile private var reqW = 640
    @Volatile private var reqH = 360
    @Volatile private var reqBeat = false
    @Volatile private var reqMouseX = 0.5f
    @Volatile private var reqMouseY = 0.5f
    @Volatile private var reqMouseDown = false
    @Volatile private var lastRequestNs = 0L

    init {
        val names = context.assets.list("avs")?.sorted() ?: emptyList()
        val list = ArrayList<File>(names.size)
        val seenNames = HashSet<String>(names.size)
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
            seenNames.add(name.lowercase())
        }
        listOfNotNull(
            context.getExternalFilesDir("avs"),
            File("/sdcard/VinylViz/avs")
        ).forEach { userDir ->
            try {
                if (userDir.exists() && userDir.isDirectory) {
                    userDir.listFiles()
                        ?.filter { it.isFile && it.name.endsWith(".avs", ignoreCase = true) }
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
        pendingLoadIdx = presetIndex
    }

    fun stepPreset(dir: Int) {
        if (presetFiles.isEmpty()) return
        presetIndex = (presetIndex + dir + presetFiles.size) % presetFiles.size
        pendingLoadIdx = presetIndex
    }

    fun feedPcm(pcm: ShortArray, frames: Int, agcMult: Float = 1.0f) {
        val rl = lifeLock.readLock()
        rl.lock()
        try {
            val ptr = nativePtr
            if (ptr != 0L) nativeAddPcm16(ptr, pcm, frames, agcMult)
        } finally {
            rl.unlock()
        }
    }

    private fun ensureWorkerStarted() {
        if (workerRunning || !nativeLoaded || presetFiles.isEmpty()) return
        workerRunning = true
        workerThread = Thread({
            while (workerRunning) {
                val active = (System.nanoTime() - lastRequestNs) < 1_500_000_000L
                if (!active) {
                    synchronized(workerLock) {
                        if (workerRunning && (System.nanoTime() - lastRequestNs) >= 1_500_000_000L) {
                            try {
                                workerLock.wait(250L)
                            } catch (_: InterruptedException) {
                            }
                        }
                    }
                    continue
                }

                val rl = lifeLock.readLock()
                rl.lock()
                try {
                    var ptr = nativePtr
                    if (ptr == 0L) {
                        ptr = nativeCreate(avsDir.absolutePath)
                        if (ptr == 0L) {
                            try { Thread.sleep(100L) } catch (_: InterruptedException) { break }
                            continue
                        }
                        nativePtr = ptr
                        if (presetFiles.isNotEmpty()) {
                            pendingLoadIdx = presetIndex.mod(presetFiles.size)
                        }
                    }

                    val loadIdx = pendingLoadIdx
                    if (loadIdx >= 0 && loadIdx < presetFiles.size) {
                        pendingLoadIdx = -1
                        nativeLoadPreset(ptr, presetFiles[loadIdx].absolutePath)
                    }

                    val w = (reqW and 3.inv()).coerceAtLeast(16)
                    val h = (reqH and 1.inv()).coerceAtLeast(16)
                    val targetIdx: Int
                    val targetBuf: ByteBuffer
                    synchronized(bufLock) {
                        if (w != bufW || h != bufH || bufs[0] == null) {
                            val cap = w * h * 4
                            for (i in 0..2) bufs[i] = ByteBuffer.allocateDirect(cap)
                            bufW = w
                            bufH = h
                            glBufIdx = 0
                            readyBufIdx = 1
                            writeBufIdx = 2
                            readyGen = 0L
                            lastConsumedGen = 0L
                        }
                        targetIdx = writeBufIdx
                        targetBuf = bufs[targetIdx]!!
                    }

                    val beat = reqBeat
                    reqBeat = false
                    nativeSetMouse(ptr, reqMouseX, reqMouseY, reqMouseDown)
                    targetBuf.rewind()
                    val ok = nativeRenderRgba(ptr, targetBuf, w, h, beat)
                    if (ok) {
                        synchronized(bufLock) {
                            if (w == bufW && h == bufH) {
                                // Swap write slot with ready slot; glBufIdx is untouched while GL reads it
                                val oldReady = readyBufIdx
                                readyBufIdx = targetIdx
                                writeBufIdx = oldReady
                                readyGen++
                            }
                        }
                    }
                } finally {
                    rl.unlock()
                }
                try {
                    Thread.sleep(2L)
                } catch (_: InterruptedException) {
                    break
                }
            }
        }, "VinylAvsRender").apply {
            priority = Thread.NORM_PRIORITY
            start()
        }
    }

    /**
     * Non-blocking call from the GL thread: wakes/updates the async AVS worker and returns a
     * dedicated triple-buffer direct RGBA ByteBuffer that will NOT be overwritten until the
     * next call to [requestFrameAndGetFront].
     */
    fun requestFrameAndGetFront(
        width: Int,
        height: Int,
        isBeat: Boolean,
        mouseX: Float,
        mouseY: Float,
        mouseDown: Boolean,
    ): ByteBuffer? {
        if (!nativeLoaded || presetFiles.isEmpty()) return null
        reqW = width
        reqH = height
        if (isBeat) reqBeat = true
        reqMouseX = mouseX
        reqMouseY = mouseY
        reqMouseDown = mouseDown
        lastRequestNs = System.nanoTime()
        if (!workerRunning) ensureWorkerStarted()
        synchronized(workerLock) {
            workerLock.notifyAll()
        }
        synchronized(bufLock) {
            if (readyGen != lastConsumedGen && bufW == (width and 3.inv()) && bufH == (height and 1.inv())) {
                lastConsumedGen = readyGen
                val oldGl = glBufIdx
                glBufIdx = readyBufIdx
                readyBufIdx = oldGl
                val buf = bufs[glBufIdx]
                buf?.rewind()
                return buf
            }
        }
        return null
    }

    fun destroy() {
        workerRunning = false
        synchronized(workerLock) {
            workerLock.notifyAll()
        }
        workerThread?.join(600L)
        workerThread = null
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

    private external fun nativeCreate(basePath: String): Long
    private external fun nativeLoadPreset(ptr: Long, path: String): Boolean
    private external fun nativeAddPcm16(ptr: Long, pcm: ShortArray, frames: Int, agcMult: Float)
    private external fun nativeSetMouse(ptr: Long, x: Float, y: Float, down: Boolean)
    private external fun nativeRenderRgba(
        ptr: Long,
        outRgba: ByteBuffer,
        width: Int,
        height: Int,
        isBeat: Boolean,
    ): Boolean
    private external fun nativeDestroy(ptr: Long)
}
