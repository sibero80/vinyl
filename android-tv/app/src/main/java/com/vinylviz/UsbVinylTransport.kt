package com.vinylviz

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import android.os.Build
import java.util.concurrent.atomic.AtomicBoolean

/**
 * USB Bulk IN/OUT transport for VinylBridge (VID 0x1209, PID 0x5649).
 */
class UsbVinylTransport(
    private val context: Context,
    private val onAudioPacket: (ByteArray, Int) -> Unit,
    private val onControlResponse: (String) -> Unit,
    private val onStatusChanged: (String) -> Unit,
) {
    companion object {
        const val TARGET_VID = 0x1209
        const val TARGET_PID = 0x5649
        private const val ACTION_USB_PERM = "com.vinylviz.USB_PERMISSION"
    }

    private val usbManager = context.getSystemService(Context.USB_SERVICE) as UsbManager
    private val running = AtomicBoolean(false)
    private var readerThread: Thread? = null
    private val epOutLock = Any()

    @Volatile private var conn: UsbDeviceConnection? = null
    @Volatile private var intf: UsbInterface? = null
    @Volatile private var epIn: UsbEndpoint? = null
    @Volatile private var epOut: UsbEndpoint? = null
    @Volatile var isConnected = false
        private set

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context, intent: Intent) {
            when (intent.action) {
                ACTION_USB_PERM -> {
                    val granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)
                    val dev = usbDeviceExtra(intent)
                    if (granted && dev != null) openDevice(dev)
                }
                UsbManager.ACTION_USB_DEVICE_ATTACHED -> {
                    val dev = usbDeviceExtra(intent)
                    if (dev != null && isMatch(dev)) connectOrRequest(dev)
                }
                UsbManager.ACTION_USB_DEVICE_DETACHED -> {
                    val dev = usbDeviceExtra(intent)
                    if (dev != null && isMatch(dev)) closeDevice()
                }
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun usbDeviceExtra(intent: Intent): UsbDevice? {
        return if (Build.VERSION.SDK_INT >= 33) {
            intent.getParcelableExtra(UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
        } else {
            intent.getParcelableExtra(UsbManager.EXTRA_DEVICE)
        }
    }

    fun start() {
        if (!running.compareAndSet(false, true)) return
        val filter = IntentFilter().apply {
            addAction(ACTION_USB_PERM)
            addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
            addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
        }
        if (Build.VERSION.SDK_INT >= 33) {
            context.registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            context.registerReceiver(receiver, filter)
        }
        scanAttached()
    }

    fun scanAttached() {
        val match = usbManager.deviceList.values.firstOrNull { isMatch(it) }
        if (match != null) {
            connectOrRequest(match)
        } else {
            onStatusChanged("USB: waiting for VinylBridge")
        }
    }

    private fun isMatch(d: UsbDevice): Boolean = d.vendorId == TARGET_VID && d.productId == TARGET_PID

    private fun connectOrRequest(dev: UsbDevice) {
        if (usbManager.hasPermission(dev)) {
            openDevice(dev)
        } else {
            onStatusChanged("USB: requesting permission")
            val flags = if (Build.VERSION.SDK_INT >= 31) {
                PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            } else {
                PendingIntent.FLAG_UPDATE_CURRENT
            }
            val permIntent = Intent(ACTION_USB_PERM).setPackage(context.packageName)
            val pi = PendingIntent.getBroadcast(context, 0, permIntent, flags)
            usbManager.requestPermission(dev, pi)
        }
    }

    @Synchronized
    private fun openDevice(dev: UsbDevice) {
        closeDevice()
        for (i in 0 until dev.interfaceCount) {
            val candidate = dev.getInterface(i)
            var foundIn: UsbEndpoint? = null
            var foundOut: UsbEndpoint? = null
            for (e in 0 until candidate.endpointCount) {
                val ep = candidate.getEndpoint(e)
                if (ep.type == UsbConstants.USB_ENDPOINT_XFER_BULK) {
                    if (ep.direction == UsbConstants.USB_DIR_IN) foundIn = ep
                    else foundOut = ep
                }
            }
            if (foundIn != null) {
                val c = usbManager.openDevice(dev) ?: return
                if (!c.claimInterface(candidate, true)) {
                    c.close()
                    return
                }
                conn = c
                intf = candidate
                epIn = foundIn
                epOut = foundOut
                isConnected = true
                onStatusChanged("USB: ${dev.productName ?: "VinylBridge"} active")
                readerThread = Thread({ readLoop() }, "UsbBulkReader").apply {
                    priority = Thread.MAX_PRIORITY
                    start()
                }
                Thread({
                    try { Thread.sleep(150) } catch (_: InterruptedException) {}
                    sendControlCommand("STATUS")
                }, "UsbInitStatus").start()
                return
            }
        }
    }

    private fun readLoop() {
        val buf = ByteArray(4096)
        var negCount = 0
        while (running.get() && isConnected) {
            val c = conn ?: break
            val ep = epIn ?: break
            val n = c.bulkTransfer(ep, buf, buf.size, 250)
            if (n > 4 && buf[0] == 'R'.code.toByte() && buf[1] == 'S'.code.toByte() &&
                buf[2] == 'P'.code.toByte() && buf[3] == '1'.code.toByte()) {
                negCount = 0
                val json = String(buf, 4, n - 4, Charsets.UTF_8)
                onControlResponse(json)
            } else if (n > 12) {
                negCount = 0
                onAudioPacket(buf, n)
            } else if (n < 0) {
                negCount++
                if (negCount >= 4) {
                    negCount = 0
                    if (usbManager.deviceList.values.none { isMatch(it) }) {
                        closeDevice()
                        break
                    }
                }
            }
        }
    }

    fun sendLedPacket(pkt: ByteArray, len: Int = pkt.size): Boolean {
        val c = conn ?: return false
        val ep = epOut ?: return false
        val sendLen = len.coerceIn(0, pkt.size)
        synchronized(epOutLock) {
            return c.bulkTransfer(ep, pkt, sendLen, 20) >= 0
        }
    }

    fun sendControlCommand(cmd: String): Boolean {
        val c = conn ?: return false
        val ep = epOut ?: return false
        val payload = ("CMD1" + cmd).toByteArray(Charsets.UTF_8)
        synchronized(epOutLock) {
            return c.bulkTransfer(ep, payload, payload.size, 150) >= 0
        }
    }

    @Synchronized
    private fun closeDevice() {
        isConnected = false
        try {
            intf?.let { conn?.releaseInterface(it) }
            conn?.close()
        } catch (_: Exception) {
        }
        conn = null
        intf = null
        epIn = null
        epOut = null
        onStatusChanged("USB: disconnected")
    }

    fun stop() {
        if (!running.compareAndSet(true, false)) return
        closeDevice()
        try {
            context.unregisterReceiver(receiver)
        } catch (_: Exception) {
        }
    }
}
