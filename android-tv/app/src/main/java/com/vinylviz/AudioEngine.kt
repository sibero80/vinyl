package com.vinylviz

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.util.Log
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.sin

/**
 * Handles AudioTrack HDMI 48 kHz stereo playback, incoming VIN1 packet decoding
 * with drift-compensated linear resampling, built-in demo synth, and LED1 sync output.
 */
class AudioEngine(
    context: Context,
    val analyzer: AudioAnalyzer,
) {
    enum class InputMode { AUTO, USB, UDP, DEMO }

    companion object {
        private const val OUT_RATE = 48000
        private const val RING_FRAMES = 65536     // ~1.48s stereo ring @ 44.1 kHz
        private const val TARGET_FILL = 22050     // ~500ms target jitter buffer
        private const val PREBUFFER_FRAMES = 18000 // ~408ms hysteresis before start/recovery
        private const val MONO_16K_CAP = 131072   // ~8.19s @ 16 kHz mono for Audio ID
    }

    @Volatile var mode = InputMode.AUTO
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
    @Volatile var onControlResponse: ((String) -> Unit)? = null
    @Volatile var onPcmBlock: ((ShortArray, Int) -> Unit)? = null

    val isUsbConnected: Boolean
        get() = usbTransport.isConnected

    private val running = AtomicBoolean(false)
    private var playThread: Thread? = null
    private var ledThread: Thread? = null

    private val ledLock = Object()
    private var pendingLedPkt: ByteArray? = null

    private val ringL = FloatArray(RING_FRAMES)
    private val ringR = FloatArray(RING_FRAMES)
    private var ringW = 0
    private var ringRIdx = 0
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

    // 16 kHz mono ring for Shazam Audio ID capture
    private val cap16k = ShortArray(MONO_16K_CAP)
    private var capWriteIdx = 0
    private var capWrittenTotal = 0L
    private var capLastSampleWallMs = 0L
    private var decimateAcc = 0L
    private var decimateCount = 0
    private val capLock = Any()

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
        analyzer.startDspThread()
        usbTransport.start()
        udpTransport.start()
        playThread = Thread({ audioLoop() }, "VinylAudioPlay").apply {
            priority = Thread.MAX_PRIORITY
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
        analyzer.stopDspThread()
        playThread?.join(800)
        ledThread?.join(500)
    }

    fun cycleMode(): InputMode {
        val next = when (mode) {
            InputMode.AUTO -> InputMode.USB
            InputMode.USB -> InputMode.UDP
            InputMode.UDP -> InputMode.DEMO
            InputMode.DEMO -> InputMode.AUTO
        }
        mode = next
        synchronized(ringLock) {
            ringW = 0; ringRIdx = 0; ringFill = 0; primed = false
            totalUnderruns = 0; totalOverflows = 0
        }
        return next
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

    fun capture16kClip(seconds: Int = 5): Pair<ShortArray, Long>? {
        val want = (seconds.coerceIn(3, 7)) * 16000
        synchronized(capLock) {
            if (capWrittenTotal < want) return null
            if (System.currentTimeMillis() - capLastSampleWallMs > 1500L) return null
            val out = ShortArray(want)
            val startIdx = (capWriteIdx - want + MONO_16K_CAP) and (MONO_16K_CAP - 1)
            for (i in 0 until want) {
                out[i] = cap16k[(startIdx + i) and (MONO_16K_CAP - 1)]
            }
            val clipStartMs = capLastSampleWallMs - (want * 1000L / 16000L)
            return Pair(out, clipStartMs)
        }
    }

    private fun push16kFrom48k(pcm: ShortArray, frames: Int) {
        val nowMs = System.currentTimeMillis()
        synchronized(capLock) {
            for (i in 0 until frames) {
                val mono = (pcm[i * 2].toInt() + pcm[i * 2 + 1].toInt()) / 2
                decimateAcc += mono
                decimateCount++
                if (decimateCount >= 3) {
                    val s = (decimateAcc / 3L).toInt().coerceIn(-32768, 32767).toShort()
                    cap16k[capWriteIdx] = s
                    capWriteIdx = (capWriteIdx + 1) and (MONO_16K_CAP - 1)
                    capWrittenTotal++
                    decimateAcc = 0L
                    decimateCount = 0
                }
            }
            capLastSampleWallMs = nowMs
        }
    }

    fun sendLedFrame(pkt: ByteArray) {
        synchronized(ledLock) {
            pendingLedPkt = pkt.copyOf()
            ledLock.notify()
        }
    }

    private fun ledLoop() {
        while (running.get()) {
            var pkt: ByteArray?
            synchronized(ledLock) {
                while (running.get() && pendingLedPkt == null) {
                    try {
                        ledLock.wait(250)
                    } catch (_: InterruptedException) {
                        break
                    }
                }
                pkt = pendingLedPkt
                pendingLedPkt = null
            }
            val data = pkt ?: continue
            val usbActive = usbTransport.isConnected
            val sentUsb = usbActive && usbTransport.sendLedPacket(data)
            val sentUdp = !usbActive &&
                (System.currentTimeMillis() - udpTransport.lastPacketMs < 4000) &&
                udpTransport.sendLedPacket(data)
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
        ).coerceAtLeast(16384)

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

        val blockFrames = 512
        val outPcm = ShortArray(blockFrames * 2)
        var fracPos = 0.0
        var demoT = 0.0
        var lastLogMs = System.currentTimeMillis()
        val notes = doubleArrayOf(110.0, 130.81, 164.81, 196.0, 220.0, 196.0, 164.81, 146.83)

        while (running.get()) {
            val now = System.currentTimeMillis()
            val extLive = (mode != InputMode.DEMO) && (now - lastExternalMs < 1500)
            isExternalPlaying = extLive
            var logMsg: String? = null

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
                    outPcm.fill(0)
                    analyzer.pushStereoPcm16(outPcm, blockFrames)
                    track.write(outPcm, 0, outPcm.size)
                } else {
                    // Smooth proportional drift correction keeps ring buffer near TARGET_FILL
                    val err = (available - TARGET_FILL).toDouble() / TARGET_FILL
                    val step = (incomingRate.toDouble() / OUT_RATE.toDouble()) * (1.0 + (err * 0.004).coerceIn(-0.008, 0.008))

                    synchronized(ringLock) {
                        for (i in 0 until blockFrames) {
                            if (ringFill < 2) {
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
                            val i0 = ringRIdx
                            val i1 = (i0 + 1) and (RING_FRAMES - 1)
                            val f = fracPos.toFloat()
                            val l = (ringL[i0] + (ringL[i1] - ringL[i0]) * f) * fadeGain
                            val r = (ringR[i0] + (ringR[i1] - ringR[i0]) * f) * fadeGain
                            outPcm[i * 2] = (l * 32767f).toInt().coerceIn(-32767, 32767).toShort()
                            outPcm[i * 2 + 1] = (r * 32767f).toInt().coerceIn(-32767, 32767).toShort()

                            fracPos += step
                            while (fracPos >= 1.0 && ringFill > 1) {
                                fracPos -= 1.0
                                ringRIdx = (ringRIdx + 1) and (RING_FRAMES - 1)
                                ringFill--
                            }
                        }
                        available = ringFill
                        isPrimed = primed
                    }
                    push16kFrom48k(outPcm, blockFrames)
                    analyzer.pushStereoPcm16(outPcm, blockFrames)
                    onPcmBlock?.invoke(outPcm, blockFrames)
                    track.write(outPcm, 0, outPcm.size)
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
                activeRate = OUT_RATE
                activeSourceLabel = when (mode) {
                    InputMode.DEMO -> "DEMO SYNTH"
                    InputMode.USB -> if (usbTransport.isConnected) "USB IDLE" else "WAIT USB -> DEMO"
                    InputMode.UDP -> "WAIT UDP -> DEMO"
                    InputMode.AUTO -> "AUTO (DEMO SYNTH)"
                }
                // Lush built-in demo synth when waiting or in DEMO mode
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

            analyzer.pushStereoPcm16(outPcm, blockFrames)
            onPcmBlock?.invoke(outPcm, blockFrames)
            track.write(outPcm, 0, outPcm.size)
        }

        track.stop()
        track.release()
    }
}
