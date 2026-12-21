package com.vinylviz

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.util.Log
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.sin

/**
 * Handles AudioTrack HDMI 48 kHz stereo playback, incoming VIN1 packet decoding
 * with drift-compensated linear resampling, built-in demo synth, and LED1 sync output.
 */
class AudioEngine(
    context: Context,
    val analyzer: AudioAnalyzer,
) {
    enum class InputMode { AUTO, USB, UDP, SENDSPIN, DEMO }

    companion object {
        private const val OUT_RATE = 48000
        private const val RING_FRAMES = 65536     // ~1.48s stereo ring @ 44.1 kHz
        private const val TARGET_FILL = 22050     // ~500ms target jitter buffer
        private const val PREBUFFER_FRAMES = 18000 // ~408ms hysteresis before start/recovery
        private const val DELAY_FRAMES = 16384    // ~341ms @ 48 kHz for +/-200ms A/V sync offset
        private const val MIRROR_FRAMES = 32768   // ~682ms @ 48 kHz smooth playback-head tap
        private const val MIRROR_BLOCKS = MIRROR_FRAMES / 512
        private const val PIPELINE_LEAD_FRAMES = 2400L // 50ms lookahead cancels 21ms FFT half-window + 11ms peak-picker + 18ms GL VSync
    }

    private val appContext = context.applicationContext

    @Volatile var mode = InputMode.AUTO
    @Volatile var avSyncMs = 0
        set(value) {
            field = value.coerceIn(-200, 200)
        }
    @Volatile var activeSourceLabel = "DEMO SYNTH"
        private set
    @Volatile var activeRate = OUT_RATE
        private set
    @Volatile var ledSyncLabel = "LED: idle"
        private set
    @Volatile var debugSummary = "init"
        private set
    @Volatile var isExternalPlaying = false
        private set
    @Volatile var audioSubmittedFrames: Long = 0L
        private set
    @Volatile var audioPlaybackHeadFrames: Long = 0L
        private set
    @Volatile var audioBufferLatencyMs: Float = 0f
        private set
    @Volatile var demoTrackPosSec: Float = -1f
        private set
    @Volatile var externalPlayedSec: Float = -1f
        private set
    @Volatile var onControlResponse: ((String) -> Unit)? = null
    @Volatile var onPcmBlock: ((ShortArray, Int, Float) -> Unit)? = null

    @Volatile private var demoTrackPcm: ShortArray? = null

    val isUsbConnected: Boolean
        get() = usbTransport.isConnected

    private val running = AtomicBoolean(false)
    private var playThread: Thread? = null
    private var dspFeedThread: Thread? = null
    private var ledThread: Thread? = null

    private val mirrorPcm = ShortArray(MIRROR_FRAMES * 2)
    private val mirrorDemoSec = FloatArray(MIRROR_BLOCKS) { -1f }
    private val mirrorExtSec = FloatArray(MIRROR_BLOCKS) { -1f }
    private val mirrorLock = Any()
    @Volatile private var mirrorWriteFrame: Long = 0L
    @Volatile private var activeTrack: AudioTrack? = null

    private val ledLock = Object()
    private var ledBufWrite = ByteArray(8 + 300 * 3)
    private var ledBufSend = ByteArray(8 + 300 * 3)
    private var pendingLedLen = 0

    private val hwHeadLock = Any()
    private var hwHeadUnwrapped = 0L
    private var hwHeadLastRaw = 0L
    private var hwHeadInit = false

    private val sendspinResampler = CubicStereoResampler()
    private var lastSendspinRate = OUT_RATE

    private val ringL = FloatArray(RING_FRAMES)
    private val ringR = FloatArray(RING_FRAMES)
    private var ringW = 0
    private var ringRIdx = 0

    private class TimedPcmChunk(
        val playAtUs: Long,
        val frames: Int,
        val samples: ShortArray,
        var readFrame: Int = 0,
    )

    private val sendspinLock = Any()
    private val sendspinQueue = ArrayDeque<TimedPcmChunk>()
    @Volatile private var sendspinStreaming = false
    @Volatile private var lastSendspinMs = 0L
    @Volatile private var sendspinGain = 1.0f
    private var sendspinFadeGain = 0f
    private var ringFill = 0
    private var primed = false
    private var fadeGain = 0f
    private var rxPackets = 0
    private var rxFrames = 0
    private var ringOverflows = 0
    private var ringUnderruns = 0
    private var totalUnderruns = 0
    private var totalOverflows = 0
    private var lastRxMs = 0L
    private var maxRxGapMs = 0L
    private val ringLock = Any()

    @Volatile private var incomingRate = OUT_RATE
    @Volatile private var lastExternalMs = 0L

    private val usbTransport = UsbVinylTransport(
        context,
        { buf, len -> handleIncomingPacket(buf, len, true) },
        { json -> onControlResponse?.invoke(json) },
    ) { _ -> }
    private val udpTransport = UdpVinylTransport(
        5000, 5001,
        { buf, len -> handleIncomingPacket(buf, len, false) },
        { json -> onControlResponse?.invoke(json) },
    )

    fun start() {
        if (!running.compareAndSet(false, true)) return
        loadDemoTrackAsync()
        analyzer.startDspThread()
        usbTransport.start()
        udpTransport.start()
        playThread = Thread({ audioLoop() }, "VinylAudioPlay").apply {
            priority = Thread.MAX_PRIORITY
            start()
        }
        dspFeedThread = Thread({ dspFeedLoop() }, "VinylDspFeed").apply {
            priority = Thread.NORM_PRIORITY + 2
            start()
        }
        ledThread = Thread({ ledLoop() }, "VinylLedTx").apply {
            priority = Thread.NORM_PRIORITY
            start()
        }
    }

    fun stop() {
        if (!running.compareAndSet(true, false)) return
        synchronized(ledLock) {
            ledLock.notifyAll()
        }
        usbTransport.stop()
        udpTransport.stop()
        onPcmBlock = null
        dspFeedThread?.join(500)
        playThread?.join(800)
        ledThread?.join(500)
        analyzer.destroy()
    }

    fun cycleMode(): InputMode {
        val next = when (mode) {
            InputMode.AUTO -> InputMode.USB
            InputMode.USB -> InputMode.UDP
            InputMode.UDP -> InputMode.SENDSPIN
            InputMode.SENDSPIN -> InputMode.DEMO
            InputMode.DEMO -> InputMode.AUTO
        }
        setInputMode(next)
        return next
    }

    fun setInputMode(target: InputMode) {
        mode = target
        synchronized(ringLock) {
            ringW = 0; ringRIdx = 0; ringFill = 0; primed = false
            totalUnderruns = 0; totalOverflows = 0
        }
        if (target != InputMode.AUTO && target != InputMode.SENDSPIN) {
            synchronized(sendspinLock) {
                sendspinQueue.clear()
                sendspinFadeGain = 0f
                sendspinResampler.reset()
            }
        }
    }

    fun pushSendspinPcm(
        playAtLocalUs: Long,
        pcmBytes: ByteArray,
        offset: Int,
        length: Int,
        sampleRate: Int,
        channels: Int,
        bitDepth: Int,
    ) {
        val ch = channels.coerceIn(1, 2)
        val bytesPerSample = when (bitDepth) {
            24 -> 3
            else -> 2
        }
        val frameBytes = ch * bytesPerSample
        if (length < frameBytes || sampleRate <= 0) return
        val inFrames = length / frameBytes
        if (inFrames <= 0) return

        val stereoIn = ShortArray(inFrames * 2)
        var pos = offset
        for (i in 0 until inFrames) {
            val l = readPcmSample16(pcmBytes, pos, bytesPerSample)
            pos += bytesPerSample
            val r = if (ch == 2) {
                val v = readPcmSample16(pcmBytes, pos, bytesPerSample)
                pos += bytesPerSample
                v
            } else {
                l
            }
            stereoIn[i * 2] = l
            stereoIn[i * 2 + 1] = r
        }

        val outSamples: ShortArray
        val outFrames: Int
        if (sampleRate == OUT_RATE) {
            outSamples = stereoIn
            outFrames = inFrames
            lastSendspinRate = OUT_RATE
        } else {
            val res = synchronized(sendspinLock) {
                if (sampleRate != lastSendspinRate) {
                    sendspinResampler.reset()
                    lastSendspinRate = sampleRate
                }
                sendspinResampler.process(stereoIn, inFrames, sampleRate, OUT_RATE)
            }
            outSamples = res.first
            outFrames = res.second
        }
        if (outFrames <= 0) return

        synchronized(sendspinLock) {
            while (sendspinQueue.size >= 1500) {
                sendspinQueue.removeFirst()
            }
            sendspinQueue.addLast(TimedPcmChunk(playAtLocalUs, outFrames, outSamples))
        }
        lastSendspinMs = System.currentTimeMillis()
    }

    private fun readPcmSample16(buf: ByteArray, off: Int, bytesPerSample: Int): Short {
        return if (bytesPerSample == 3) {
            ((buf[off + 2].toInt() shl 8) or (buf[off + 1].toInt() and 0xFF)).toShort()
        } else {
            ((buf[off + 1].toInt() shl 8) or (buf[off].toInt() and 0xFF)).toShort()
        }
    }

    fun clearSendspinStream(fromLocalUs: Long?) {
        synchronized(sendspinLock) {
            if (fromLocalUs == null) {
                sendspinQueue.clear()
                sendspinFadeGain = 0f
                sendspinResampler.reset()
                return
            }
            while (sendspinQueue.isNotEmpty()) {
                val last = sendspinQueue.last()
                val endUs = last.playAtUs + (last.frames.toLong() * 1_000_000L) / OUT_RATE
                if (last.playAtUs >= fromLocalUs) {
                    sendspinQueue.removeLast()
                } else if (endUs > fromLocalUs) {
                    val keepFrames = (((fromLocalUs - last.playAtUs) * OUT_RATE) / 1_000_000L)
                        .toInt()
                        .coerceIn(0, last.frames)
                    if (keepFrames <= last.readFrame) {
                        sendspinQueue.removeLast()
                    } else {
                        val trimmed = last.samples.copyOf(keepFrames * 2)
                        sendspinQueue.removeLast()
                        sendspinQueue.addLast(TimedPcmChunk(last.playAtUs, keepFrames, trimmed, last.readFrame))
                    }
                    break
                } else {
                    break
                }
            }
            if (sendspinQueue.isEmpty()) sendspinFadeGain = 0f
        }
    }

    fun setSendspinStreaming(active: Boolean) {
        sendspinStreaming = active
        if (!active) {
            synchronized(sendspinLock) {
                if (sendspinQueue.isEmpty()) {
                    lastSendspinMs = 0L
                    sendspinFadeGain = 0f
                }
            }
        } else {
            lastSendspinMs = System.currentTimeMillis()
        }
    }

    fun setSendspinVolume(volume: Int, muted: Boolean) {
        sendspinGain = if (muted || volume <= 0) {
            0f
        } else {
            (volume.coerceIn(0, 100) / 100f).toDouble().pow(1.5).toFloat()
        }
    }

    fun sendControlCommand(cmd: String): Boolean {
        return if (usbTransport.isConnected) {
            usbTransport.sendControlCommand(cmd)
        } else {
            udpTransport.sendControlCommand(cmd)
        }
    }

    fun rescanUsb() {
        if (!usbTransport.isConnected) {
            usbTransport.scanAttached()
        }
    }

    private fun loadDemoTrackAsync() {
        Thread({
            val decoded = decodeDemoAsset("demo/vinyl_demo.ogg")
            if (decoded != null && decoded.size >= 4) {
                demoTrackPcm = decoded
                Log.i("VinylViz", "Loaded demo track: ${decoded.size / 2} frames @ ${OUT_RATE}Hz")
            }
        }, "VinylDemoLoader").apply {
            isDaemon = true
            start()
        }
    }

    private fun decodeDemoAsset(assetPath: String): ShortArray? {
        val extractor = MediaExtractor()
        var codec: MediaCodec? = null
        return try {
            val afd = appContext.assets.openFd(assetPath)
            afd.use { extractor.setDataSource(it.fileDescriptor, it.startOffset, it.length) }
            var audioTrack = -1
            var trackFormat: MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val fmt = extractor.getTrackFormat(i)
                val mime = fmt.getString(MediaFormat.KEY_MIME) ?: ""
                if (mime.startsWith("audio/")) {
                    audioTrack = i
                    trackFormat = fmt
                    break
                }
            }
            if (audioTrack < 0 || trackFormat == null) return null
            extractor.selectTrack(audioTrack)
            val mime = trackFormat.getString(MediaFormat.KEY_MIME) ?: return null
            var outRate = trackFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            var outCh = trackFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT)

            codec = MediaCodec.createDecoderByType(mime).apply {
                configure(trackFormat, null, null, 0)
                start()
            }

            val rawOut = ByteArrayOutputStream(2 * 1024 * 1024)
            val info = MediaCodec.BufferInfo()
            var inputDone = false
            var outputDone = false

            while (!outputDone && running.get()) {
                if (!inputDone) {
                    val inIdx = codec.dequeueInputBuffer(10000L)
                    if (inIdx >= 0) {
                        val ib = codec.getInputBuffer(inIdx)
                        val sz = if (ib != null) extractor.readSampleData(ib, 0) else -1
                        if (sz < 0) {
                            codec.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            codec.queueInputBuffer(inIdx, 0, sz, extractor.sampleTime, 0)
                            extractor.advance()
                        }
                    }
                }

                val outIdx = codec.dequeueOutputBuffer(info, 10000L)
                when {
                    outIdx >= 0 -> {
                        val ob = codec.getOutputBuffer(outIdx)
                        if (ob != null && info.size > 0) {
                            ob.position(info.offset)
                            ob.limit(info.offset + info.size)
                            val chunk = ByteArray(info.size)
                            ob.get(chunk)
                            rawOut.write(chunk)
                        }
                        codec.releaseOutputBuffer(outIdx, false)
                        if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                            outputDone = true
                        }
                    }
                    outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        val nf = codec.outputFormat
                        if (nf.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                            outRate = nf.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                        }
                        if (nf.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                            outCh = nf.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                        }
                    }
                }
            }

            val bytes = rawOut.toByteArray()
            val sampleCount = bytes.size / 2
            val srcCh = outCh.coerceIn(1, 2)
            val srcFrames = sampleCount / srcCh
            if (srcFrames < 2) return null

            val sbuf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
            val decoded = ShortArray(sampleCount)
            sbuf.get(decoded)

            if (outRate == OUT_RATE && srcCh == 2) {
                return decoded
            }
            val dstFrames = ((srcFrames.toLong() * OUT_RATE) / outRate.coerceAtLeast(8000)).toInt()
            val resampled = ShortArray(dstFrames * 2)
            val ratio = outRate.toDouble() / OUT_RATE.toDouble()
            for (i in 0 until dstFrames) {
                val pos = (i * ratio).coerceAtMost((srcFrames - 1).toDouble())
                val f0 = pos.toInt()
                val f1 = (f0 + 1).coerceAtMost(srcFrames - 1)
                val frac = (pos - f0).toFloat()
                val l0 = decoded[f0 * srcCh].toFloat()
                val l1 = decoded[f1 * srcCh].toFloat()
                val r0 = if (srcCh == 2) decoded[f0 * 2 + 1].toFloat() else l0
                val r1 = if (srcCh == 2) decoded[f1 * 2 + 1].toFloat() else l1
                resampled[i * 2] = (l0 + (l1 - l0) * frac).toInt().coerceIn(-32768, 32767).toShort()
                resampled[i * 2 + 1] = (r0 + (r1 - r0) * frac).toInt().coerceIn(-32768, 32767).toShort()
            }
            resampled
        } catch (t: Throwable) {
            Log.w("VinylViz", "Demo asset decode fallback: ${t.message}")
            null
        } finally {
            try { codec?.stop() } catch (_: Exception) {}
            try { codec?.release() } catch (_: Exception) {}
            try { extractor.release() } catch (_: Exception) {}
        }
    }

    fun sendLedFrame(pkt: ByteArray) {
        synchronized(ledLock) {
            if (ledBufWrite.size < pkt.size) {
                ledBufWrite = ByteArray(pkt.size)
                ledBufSend = ByteArray(pkt.size)
            }
            System.arraycopy(pkt, 0, ledBufWrite, 0, pkt.size)
            pendingLedLen = pkt.size
            ledLock.notify()
        }
    }

    private fun readUnwrappedHead(track: AudioTrack): Long {
        val raw = track.playbackHeadPosition.toLong() and 0xFFFFFFFFL
        synchronized(hwHeadLock) {
            if (!hwHeadInit) {
                hwHeadInit = true
                hwHeadUnwrapped = raw
                hwHeadLastRaw = raw
            } else if (raw != hwHeadLastRaw) {
                // Handle unsigned 32-bit rollover cleanly (wraps every ~24.8 hours at 48 kHz)
                val delta = (raw - hwHeadLastRaw) and 0xFFFFFFFFL
                if (delta < 0x80000000L) {
                    hwHeadUnwrapped += delta
                }
                hwHeadLastRaw = raw
            }
            return hwHeadUnwrapped
        }
    }

    private fun ledLoop() {
        while (running.get()) {
            var len: Int
            synchronized(ledLock) {
                while (running.get() && pendingLedLen == 0) {
                    try {
                        ledLock.wait(250)
                    } catch (_: InterruptedException) {
                        break
                    }
                }
                len = pendingLedLen
                if (len > 0) {
                    val tmp = ledBufSend
                    ledBufSend = ledBufWrite
                    ledBufWrite = tmp
                    pendingLedLen = 0
                }
            }
            if (len <= 0) continue
            val data = ledBufSend
            val usbActive = usbTransport.isConnected
            val sentUsb = usbActive && usbTransport.sendLedPacket(data, len)
            val sentUdp = !usbActive &&
                (System.currentTimeMillis() - udpTransport.lastPacketMs < 4000) &&
                udpTransport.sendLedPacket(data, len)
            ledSyncLabel = when {
                sentUsb -> "LED: USB Sync"
                sentUdp -> "LED: UDP Sync"
                else -> "LED: Standby"
            }
        }
    }

    private fun handleIncomingPacket(buf: ByteArray, len: Int, fromUsb: Boolean) {
        if (len < 12) return
        if (buf[0] != 'V'.code.toByte() || buf[1] != 'I'.code.toByte() ||
            buf[2] != 'N'.code.toByte() || buf[3] != '1'.code.toByte()) return

        if (mode == InputMode.DEMO) return
        if (mode == InputMode.USB && !fromUsb) return
        if (mode == InputMode.UDP && fromUsb) return
        if (mode == InputMode.AUTO && !fromUsb && usbTransport.isConnected) return

        val rate = (buf[6].toInt() and 0xFF) or ((buf[7].toInt() and 0xFF) shl 8)
        val frames = (buf[10].toInt() and 0xFF) or ((buf[11].toInt() and 0xFF) shl 8)
        if (frames <= 0 || len < 12 + frames * 4) return

        val nowMs = System.currentTimeMillis()
        incomingRate = if (rate in 8000..96000) rate else OUT_RATE
        activeRate = incomingRate
        lastExternalMs = nowMs
        activeSourceLabel = if (fromUsb) "USB BULK (${incomingRate}Hz)" else "LAN UDP (${incomingRate}Hz)"

        synchronized(ringLock) {
            if (lastRxMs > 0L) {
                maxRxGapMs = max(maxRxGapMs, nowMs - lastRxMs)
            }
            lastRxMs = nowMs
            rxPackets++
            rxFrames += frames
            for (i in 0 until frames) {
                val off = 12 + i * 4
                val l = ((buf[off].toInt() and 0xFF) or (buf[off + 1].toInt() shl 8)).toShort() / 32768f
                val r = ((buf[off + 2].toInt() and 0xFF) or (buf[off + 3].toInt() shl 8)).toShort() / 32768f
                if (ringFill >= RING_FRAMES - 2) {
                    // Drop oldest frame if overflowing
                    ringRIdx = (ringRIdx + 1) and (RING_FRAMES - 1)
                    ringFill--
                    ringOverflows++
                    totalOverflows++
                }
                ringL[ringW] = l
                ringR[ringW] = r
                ringW = (ringW + 1) and (RING_FRAMES - 1)
                ringFill++
            }
        }
    }

    private fun audioLoop() {
        val minBuf = AudioTrack.getMinBufferSize(
            OUT_RATE, AudioFormat.CHANNEL_OUT_STEREO, AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(32768)

        val track = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build()
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(OUT_RATE)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                    .build()
            )
            .setBufferSizeInBytes(minBuf)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()

        track.play()
        activeTrack = track

        val blockFrames = 512
        val outPcm = ShortArray(blockFrames * 2)
        val txPcm = ShortArray(blockFrames * 2)
        val delayedPcm = ShortArray(blockFrames * 2)
        val syncBuf = ShortArray(DELAY_FRAMES * 2)
        var syncW = 0
        var fracPos = 0.0
        var demoT = 0.0
        var demoFrameIdx = 0
        var extPlayedFrames = 0L
        var sendspinPlayedFrames = 0L
        var lastLogMs = System.currentTimeMillis()
        val notes = doubleArrayOf(110.0, 130.81, 164.81, 196.0, 220.0, 196.0, 164.81, 146.83)

        fun emitAligned(pcm: ShortArray, curDemoSec: Float, curExtSec: Float, outputGain: Float = 1f) {
            val g = outputGain.coerceIn(0f, 1f)
            val mutedZero = g <= 0.0001f
            synchronized(mirrorLock) {
                val mw = mirrorWriteFrame
                val mOff = (mw and (MIRROR_FRAMES - 1).toLong()).toInt()
                if (mutedZero) {
                    java.util.Arrays.fill(mirrorPcm, mOff * 2, mOff * 2 + blockFrames * 2, 0.toShort())
                } else {
                    System.arraycopy(pcm, 0, mirrorPcm, mOff * 2, blockFrames * 2)
                }
                val blkIdx = ((mw / blockFrames) and (MIRROR_BLOCKS - 1).toLong()).toInt()
                mirrorDemoSec[blkIdx] = curDemoSec
                mirrorExtSec[blkIdx] = curExtSec
                mirrorWriteFrame = mw + blockFrames
            }

            val writeSrc = if (g >= 0.999f) {
                pcm
            } else {
                for (k in txPcm.indices) {
                    txPcm[k] = (pcm[k] * g).toInt().coerceIn(-32767, 32767).toShort()
                }
                txPcm
            }

            for (i in 0 until blockFrames) {
                val wi = (syncW + i) and (DELAY_FRAMES - 1)
                syncBuf[wi * 2] = writeSrc[i * 2]
                syncBuf[wi * 2 + 1] = writeSrc[i * 2 + 1]
            }
            val baseW = syncW
            syncW = (syncW + blockFrames) and (DELAY_FRAMES - 1)

            val offMs = avSyncMs.coerceIn(-200, 200)
            if (offMs < 0) {
                // Delay audio so it matches TV video processing latency
                val delay = (abs(offMs) * OUT_RATE) / 1000
                val readBase = (baseW - delay + DELAY_FRAMES) and (DELAY_FRAMES - 1)
                for (i in 0 until blockFrames) {
                    val ri = (readBase + i) and (DELAY_FRAMES - 1)
                    delayedPcm[i * 2] = syncBuf[ri * 2]
                    delayedPcm[i * 2 + 1] = syncBuf[ri * 2 + 1]
                }
                track.write(delayedPcm, 0, delayedPcm.size)
            } else {
                track.write(writeSrc, 0, writeSrc.size)
            }
            audioSubmittedFrames = mirrorWriteFrame
            val head = readUnwrappedHead(track)
            audioPlaybackHeadFrames = head
            audioBufferLatencyMs = (((audioSubmittedFrames - head).coerceIn(0L, 48000L)) * 1000f) / OUT_RATE
        }

        while (running.get()) {
            val now = System.currentTimeMillis()
            val extLive = (mode == InputMode.AUTO || mode == InputMode.USB || mode == InputMode.UDP) &&
                (now - lastExternalMs < 1500)
            val sendspinHasQueued = synchronized(sendspinLock) { sendspinQueue.isNotEmpty() }
            val sendspinLive = !extLive &&
                (mode == InputMode.SENDSPIN || mode == InputMode.AUTO) &&
                (sendspinStreaming || sendspinHasQueued)
            isExternalPlaying = extLive || sendspinLive
            var logMsg: String? = null

            if (sendspinLive) {
                extPlayedFrames = 0L
                activeRate = OUT_RATE
                activeSourceLabel = "MUSIC ASSISTANT (48kHz)"

                val nowUs = System.nanoTime() / 1000L
                val headNow = readUnwrappedHead(track)
                val queuedUs = (((audioSubmittedFrames - headNow).coerceIn(0L, 24000L)) * 1_000_000L) / OUT_RATE
                val playSlotUs = nowUs + queuedUs + (if (avSyncMs < 0) abs(avSyncMs) * 1000L else 0L)
                val blockUs = (blockFrames.toLong() * 1_000_000L) / OUT_RATE

                outPcm.fill(0)
                var producedAudio = false
                synchronized(sendspinLock) {
                    while (sendspinQueue.isNotEmpty()) {
                        val headChunk = sendspinQueue.first()
                        val expectedUs = headChunk.playAtUs + (headChunk.readFrame.toLong() * 1_000_000L) / OUT_RATE
                        if (expectedUs >= playSlotUs - 45_000L) break
                        val staleFrames = (((playSlotUs - expectedUs) * OUT_RATE) / 1_000_000L).toInt()
                        val availInChunk = headChunk.frames - headChunk.readFrame
                        if (staleFrames >= availInChunk) {
                            sendspinQueue.removeFirst()
                            sendspinFadeGain = 0f
                        } else if (staleFrames > 0) {
                            headChunk.readFrame += staleFrames
                            sendspinFadeGain = 0f
                            break
                        } else {
                            break
                        }
                    }

                    val firstChunk = sendspinQueue.firstOrNull()
                    if (firstChunk == null) {
                        sendspinFadeGain = 0f
                    } else {
                        val expectedUs = firstChunk.playAtUs + (firstChunk.readFrame.toLong() * 1_000_000L) / OUT_RATE
                        val diffUs = expectedUs - playSlotUs
                        if (diffUs >= blockUs) {
                            sendspinFadeGain = 0f
                        } else {
                            var outIdx = 0
                            var consumeBudget = blockFrames
                            var repeatLastFrame = false

                            if (diffUs in 1L until blockUs && sendspinFadeGain < 0.05f) {
                                val padFrames = ((diffUs * OUT_RATE) / 1_000_000L).toInt().coerceIn(0, blockFrames - 1)
                                outIdx = padFrames
                                consumeBudget = blockFrames - padFrames
                            } else if (diffUs in 5_000L until blockUs) {
                                consumeBudget = blockFrames - 1
                                repeatLastFrame = true
                            } else if (diffUs in -45_000L..-5_000L) {
                                consumeBudget = blockFrames + 1
                            }

                            var lastL: Short = 0
                            var lastR: Short = 0
                            var consumed = 0
                            while (consumed < consumeBudget && sendspinQueue.isNotEmpty()) {
                                val c = sendspinQueue.first()
                                if (c.readFrame >= c.frames) {
                                    sendspinQueue.removeFirst()
                                    continue
                                }
                                sendspinFadeGain = (sendspinFadeGain + (1f / 128f)).coerceAtMost(1f)
                                val fade = sendspinFadeGain
                                val l = (c.samples[c.readFrame * 2] * fade).toInt().coerceIn(-32767, 32767).toShort()
                                val r = (c.samples[c.readFrame * 2 + 1] * fade).toInt().coerceIn(-32767, 32767).toShort()
                                c.readFrame++
                                consumed++
                                if (outIdx < blockFrames) {
                                    outPcm[outIdx * 2] = l
                                    outPcm[outIdx * 2 + 1] = r
                                    lastL = l
                                    lastR = r
                                    outIdx++
                                    producedAudio = true
                                }
                                if (c.readFrame >= c.frames) {
                                    sendspinQueue.removeFirst()
                                }
                            }
                            if (repeatLastFrame && outIdx < blockFrames) {
                                outPcm[outIdx * 2] = lastL
                                outPcm[outIdx * 2 + 1] = lastR
                            }
                        }
                    }
                }

                val curSendspinSec = if (producedAudio) {
                    val sec = sendspinPlayedFrames.toFloat() / OUT_RATE
                    sendspinPlayedFrames += blockFrames
                    sec
                } else {
                    -1f
                }
                emitAligned(outPcm, -1f, curSendspinSec, outputGain = sendspinGain)

                if (now - lastLogMs >= 2000L) {
                    val qLen = synchronized(sendspinLock) { sendspinQueue.size }
                    debugSummary = "src=$activeSourceLabel q=$qLen gain=${String.format("%.2f", sendspinGain)} streaming=$sendspinStreaming"
                    lastLogMs = now
                }
                continue
            }
            sendspinPlayedFrames = 0L

            if (extLive) {
                var available: Int
                var isPrimed: Boolean
                synchronized(ringLock) {
                    available = ringFill
                    if (!primed && available >= PREBUFFER_FRAMES) {
                        primed = true
                        fadeGain = 0f
                    } else if (primed && available < 2) {
                        primed = false
                        fadeGain = 0f
                        ringUnderruns++
                        totalUnderruns++
                    }
                    isPrimed = primed
                }
                if (!isPrimed) {
                    extPlayedFrames = 0L
                    outPcm.fill(0)
                    emitAligned(outPcm, -1f, -1f)
                } else {
                    // Smooth proportional drift correction keeps ring buffer near TARGET_FILL
                    val err = (available - TARGET_FILL).toDouble() / TARGET_FILL
                    val step = (incomingRate.toDouble() / OUT_RATE.toDouble()) * (1.0 + (err * 0.004).coerceIn(-0.008, 0.008))

                    synchronized(ringLock) {
                        for (i in 0 until blockFrames) {
                            if (ringFill < 3) {
                                if (primed) {
                                    primed = false
                                    fadeGain = 0f
                                    ringUnderruns++
                                    totalUnderruns++
                                }
                                outPcm[i * 2] = 0
                                outPcm[i * 2 + 1] = 0
                                continue
                            }
                            fadeGain = (fadeGain + (1f / 128f)).coerceAtMost(1f)
                            val im1 = (ringRIdx - 1 + RING_FRAMES) and (RING_FRAMES - 1)
                            val i0 = ringRIdx
                            val i1 = (i0 + 1) and (RING_FRAMES - 1)
                            val i2 = (i0 + 2) and (RING_FRAMES - 1)
                            val f = fracPos.toFloat()
                            val l0 = ringL[im1]; val l1 = ringL[i0]; val l2 = ringL[i1]; val l3 = ringL[i2]
                            val r0 = ringR[im1]; val r1 = ringR[i0]; val r2 = ringR[i1]; val r3 = ringR[i2]
                            val lc1 = 0.5f * (l2 - l0)
                            val lc2 = l0 - 2.5f * l1 + 2.0f * l2 - 0.5f * l3
                            val lc3 = 0.5f * (l3 - l0) + 1.5f * (l1 - l2)
                            val rc1 = 0.5f * (r2 - r0)
                            val rc2 = r0 - 2.5f * r1 + 2.0f * r2 - 0.5f * r3
                            val rc3 = 0.5f * (r3 - r0) + 1.5f * (r1 - r2)
                            val l = (((lc3 * f + lc2) * f + lc1) * f + l1) * fadeGain
                            val r = (((rc3 * f + rc2) * f + rc1) * f + r1) * fadeGain
                            outPcm[i * 2] = (l * 32767f).toInt().coerceIn(-32767, 32767).toShort()
                            outPcm[i * 2 + 1] = (r * 32767f).toInt().coerceIn(-32767, 32767).toShort()

                            fracPos += step
                            while (fracPos >= 1.0 && ringFill > 2) {
                                fracPos -= 1.0
                                ringRIdx = (ringRIdx + 1) and (RING_FRAMES - 1)
                                ringFill--
                            }
                        }
                        available = ringFill
                        isPrimed = primed
                    }
                    val curExtSec = extPlayedFrames.toFloat() / OUT_RATE
                    extPlayedFrames += blockFrames
                    emitAligned(outPcm, -1f, curExtSec)
                }

                if (now - lastLogMs >= 2000L) {
                    val elapsedSec = (now - lastLogMs).coerceAtLeast(1L) / 1000.0
                    synchronized(ringLock) {
                        val pkts = rxPackets
                        val pRate = String.format("%.1f", pkts / elapsedSec)
                        val maxGap = maxRxGapMs
                        val ur = ringUnderruns
                        val ovf = ringOverflows
                        logMsg = "src=$activeSourceLabel rxPkts=$pkts ($pRate/s) maxGap=${maxGap}ms fill=$available/$TARGET_FILL ur=$ur(tot=$totalUnderruns) ovf=$ovf(tot=$totalOverflows) primed=$isPrimed usb=${usbTransport.isConnected}"
                        debugSummary = logMsg!!
                        rxPackets = 0
                        rxFrames = 0
                        maxRxGapMs = 0L
                        ringOverflows = 0
                        ringUnderruns = 0
                    }
                    lastLogMs = now
                }
                logMsg?.let { Log.i("VinylViz", it) }
                continue
            } else {
                var idleAvail: Int
                extPlayedFrames = 0L
                synchronized(ringLock) {
                    primed = false
                    fadeGain = 0f
                    idleAvail = ringFill
                }
                if (now - lastLogMs >= 2000L) {
                    val elapsedSec = (now - lastLogMs).coerceAtLeast(1L) / 1000.0
                    synchronized(ringLock) {
                        val pkts = rxPackets
                        val pRate = String.format("%.1f", pkts / elapsedSec)
                        val maxGap = maxRxGapMs
                        val ur = ringUnderruns
                        val ovf = ringOverflows
                        debugSummary = "src=$activeSourceLabel rxPkts=$pkts ($pRate/s) maxGap=${maxGap}ms fill=$idleAvail/$TARGET_FILL ur=$ur(tot=$totalUnderruns) ovf=$ovf(tot=$totalOverflows) primed=false usb=${usbTransport.isConnected}"
                        rxPackets = 0
                        rxFrames = 0
                        maxRxGapMs = 0L
                        ringOverflows = 0
                        ringUnderruns = 0
                    }
                    lastLogMs = now
                }
                val demo = demoTrackPcm
                val usingDemoTrack = (mode == InputMode.DEMO) && demo != null && demo.size >= 4
                activeRate = OUT_RATE
                activeSourceLabel = when (mode) {
                    InputMode.DEMO -> if (usingDemoTrack) "DEMO TRACK" else "DEMO SYNTH"
                    InputMode.USB -> if (usbTransport.isConnected) "USB IDLE (SILENT)" else "WAIT USB"
                    InputMode.UDP -> "WAIT UDP"
                    InputMode.SENDSPIN -> "WAIT MUSIC ASST"
                    InputMode.AUTO -> "IDLE (WAITING FOR AUDIO)"
                }
                var curDemoSec = -1f
                if (mode != InputMode.DEMO) {
                    outPcm.fill(0)
                } else if (usingDemoTrack) {
                    val pcmDemo = demo!!
                    val totalDemoFrames = pcmDemo.size / 2
                    curDemoSec = demoFrameIdx.toFloat() / OUT_RATE
                    for (i in 0 until blockFrames) {
                        val f = (demoFrameIdx + i) % totalDemoFrames
                        outPcm[i * 2] = pcmDemo[f * 2]
                        outPcm[i * 2 + 1] = pcmDemo[f * 2 + 1]
                    }
                    demoFrameIdx = (demoFrameIdx + blockFrames) % totalDemoFrames
                } else {
                    // Built-in math synth fallback while demo track finishes decoding
                    val dt = 1.0 / OUT_RATE
                    for (i in 0 until blockFrames) {
                        val beatPos = (demoT * 2.0) % 1.0
                        val kickEnv = exp(-beatPos * 9.5)
                        val kickFreq = 46.0 + 88.0 * exp(-beatPos * 22.0)
                        val leadFreq = notes[(demoT * 2.0).toInt() % notes.size] * 2.0
                        val kick = 0.45 * kickEnv * sin(2.0 * PI * kickFreq * demoT)
                        val l = kick + 0.20 * sin(2.0 * PI * leadFreq * demoT) + 0.10 * sin(2.0 * PI * leadFreq * 1.5 * demoT)
                        val r = kick + 0.20 * sin(2.0 * PI * leadFreq * demoT + 0.7) + 0.10 * sin(2.0 * PI * leadFreq * 1.504 * demoT)
                        outPcm[i * 2] = (l * 24000.0).toInt().coerceIn(-32767, 32767).toShort()
                        outPcm[i * 2 + 1] = (r * 24000.0).toInt().coerceIn(-32767, 32767).toShort()
                        demoT += dt
                    }
                }
                emitAligned(outPcm, curDemoSec, -1f)
            }
        }

        activeTrack = null
        track.stop()
        track.release()
    }

    /**
     * Feeds AudioAnalyzer in steady 512-frame (~10.67ms) hops synchronized with the
     * interpolated AudioTrack playback head so visuals stay locked to HDMI audio output
     * rather than waking in quantized 85ms AudioTrack.write bursts.
     */
    private fun dspFeedLoop() {
        val blockFrames = 512
        val tapPcm = ShortArray(blockFrames * 2)
        var lastHwHead = -1L
        var anchorHead = 0L
        var anchorNs = 0L
        var dspCursor = -1L

        while (running.get()) {
            val tr = activeTrack
            val submitted = mirrorWriteFrame
            if (tr == null || submitted < blockFrames) {
                try {
                    Thread.sleep(5)
                } catch (_: InterruptedException) {
                    break
                }
                continue
            }

            val hwHead = readUnwrappedHead(tr)
            val nowNs = System.nanoTime()
            if (hwHead != lastHwHead) {
                lastHwHead = hwHead
                anchorHead = hwHead
                anchorNs = nowNs
            }

            val estHead = anchorHead + (((nowNs - anchorNs).coerceIn(0L, 120_000_000L) * OUT_RATE) / 1_000_000_000L)
            val delayFrames = if (avSyncMs > 0) (avSyncMs.toLong() * OUT_RATE) / 1000L else 0L
            val minValid = (submitted - MIRROR_FRAMES + 1024L).coerceAtLeast(0L)
            val headFrame = estHead.coerceIn(minValid, (submitted - 1L).coerceAtLeast(minValid))
            var headDemoSec: Float
            var headExtSec: Float
            synchronized(mirrorLock) {
                val hBlkIdx = ((headFrame / blockFrames) and (MIRROR_BLOCKS - 1).toLong()).toInt()
                headDemoSec = mirrorDemoSec[hBlkIdx]
                headExtSec = mirrorExtSec[hBlkIdx]
            }
            val headSubSec = (headFrame % blockFrames).toFloat() / OUT_RATE
            demoTrackPosSec = if (headDemoSec >= 0f) headDemoSec + headSubSec else -1f
            externalPlayedSec = if (headExtSec >= 0f) headExtSec + headSubSec else -1f

            val target = (estHead + PIPELINE_LEAD_FRAMES - delayFrames).coerceIn(minValid, submitted)

            if (dspCursor < 0L || abs(target - dspCursor) > 9600L || dspCursor < minValid) {
                dspCursor = (target - blockFrames).coerceAtLeast(minValid)
            }

            var hops = 0
            while (target - dspCursor >= blockFrames && hops < 2 && running.get()) {
                val readFrame = dspCursor
                synchronized(mirrorLock) {
                    val mOff = (readFrame and (MIRROR_FRAMES - 1).toLong()).toInt()
                    val firstFrames = (MIRROR_FRAMES - mOff).coerceAtMost(blockFrames)
                    System.arraycopy(mirrorPcm, mOff * 2, tapPcm, 0, firstFrames * 2)
                    if (firstFrames < blockFrames) {
                        System.arraycopy(mirrorPcm, 0, tapPcm, firstFrames * 2, (blockFrames - firstFrames) * 2)
                    }
                }

                analyzer.pushStereoPcm16(tapPcm, blockFrames)
                // Pass unclipped raw PCM + agcMultiplier so projectM sculpts in float without prior int16 clipping
                onPcmBlock?.invoke(tapPcm, blockFrames, analyzer.agcMultiplier.coerceIn(0.65f, 2.4f))
                dspCursor += blockFrames
                hops++
            }

            try {
                Thread.sleep(4)
            } catch (_: InterruptedException) {
                break
            }
        }
    }
}
