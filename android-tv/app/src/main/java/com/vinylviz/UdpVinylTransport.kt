package com.vinylviz

import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.SocketTimeoutException
import java.util.concurrent.atomic.AtomicBoolean

/**
 * LAN UDP transport listening on port 5000 for VIN1 packets and returning LED1 packets on 5001.
 */
class UdpVinylTransport(
    private val audioPort: Int = 5000,
    private val ledPort: Int = 5001,
    private val onAudioPacket: (ByteArray, Int) -> Unit,
    private val onControlResponse: (String) -> Unit = {},
) {
    private val running = AtomicBoolean(false)
    private var rxSocket: DatagramSocket? = null
    private var txSocket: DatagramSocket? = null
    private var rxThread: Thread? = null

    @Volatile var lastSender: InetAddress? = null
        private set
    @Volatile var lastPacketMs: Long = 0L
        private set

    fun start() {
        if (!running.compareAndSet(false, true)) return
        txSocket = DatagramSocket()
        rxThread = Thread({
            val sock = DatagramSocket(audioPort).apply {
                soTimeout = 300
                receiveBufferSize = 131072
            }
            rxSocket = sock
            val buf = ByteArray(4096)
            val pkt = DatagramPacket(buf, buf.size)
            while (running.get()) {
                try {
                    sock.receive(pkt)
                    if (pkt.length > 4 && buf[0] == 'R'.code.toByte() && buf[1] == 'S'.code.toByte() &&
                        buf[2] == 'P'.code.toByte() && buf[3] == '1'.code.toByte()) {
                        lastSender = pkt.address
                        onControlResponse(String(buf, 4, pkt.length - 4, Charsets.UTF_8))
                    } else if (pkt.length > 12) {
                        lastSender = pkt.address
                        lastPacketMs = System.currentTimeMillis()
                        onAudioPacket(buf, pkt.length)
                    }
                } catch (_: SocketTimeoutException) {
                } catch (_: Exception) {
                    if (!running.get()) break
                }
            }
            sock.close()
        }, "UdpVinylRx").apply {
            priority = Thread.MAX_PRIORITY
            start()
        }
    }

    fun sendLedPacket(pkt: ByteArray, len: Int = pkt.size): Boolean {
        val dst = lastSender ?: return false
        val s = txSocket ?: return false
        val sendLen = len.coerceIn(0, pkt.size)
        return try {
            s.send(DatagramPacket(pkt, sendLen, dst, ledPort))
            true
        } catch (_: Exception) {
            false
        }
    }

    fun sendControlCommand(cmd: String): Boolean {
        val dst = lastSender ?: return false
        val s = txSocket ?: return false
        val payload = ("CMD1" + cmd).toByteArray(Charsets.UTF_8)
        return try {
            s.send(DatagramPacket(payload, payload.size, dst, ledPort))
            true
        } catch (_: Exception) {
            false
        }
    }

    fun stop() {
        if (!running.compareAndSet(true, false)) return
        try { rxSocket?.close() } catch (_: Exception) {}
        try { txSocket?.close() } catch (_: Exception) {}
        rxThread?.join(500)
    }
}
