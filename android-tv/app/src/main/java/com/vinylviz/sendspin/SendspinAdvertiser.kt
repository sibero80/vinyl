package com.vinylviz.sendspin

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.util.Log

/**
 * Announces VinylViz on mDNS (`_sendspin._tcp.`) with TXT records `path=/sendspin`
 * and `name=<player>` so Music Assistant automatically discovers and connects to it.
 */
class SendspinAdvertiser(
    context: Context,
    private val onStatus: (registered: Boolean, message: String) -> Unit = { _, _ -> },
) {
    companion object {
        private const val TAG = "VinylVizSendspinNsd"
        const val SERVICE_TYPE = "_sendspin._tcp."

        fun truncateUtf8(str: String, maxBytes: Int): String = SendspinSatellite.truncateUtf8(str, maxBytes)
    }

    private val appContext = context.applicationContext
    private val nsdManager = appContext.getSystemService(Context.NSD_SERVICE) as? NsdManager
    private var multicastLock: WifiManager.MulticastLock? = null
    private var regListener: NsdManager.RegistrationListener? = null
    private var currentName: String = "VinylViz TV"
    private var currentPort: Int = 8928
    private var currentPath: String = "/sendspin"

    @Volatile
    var isAdvertising = false
        private set

    fun start(name: String, port: Int, path: String = "/sendspin") {
        stop()
        currentName = truncateUtf8(name.ifBlank { "VinylViz TV" }, 63)
        currentPort = port
        currentPath = path
        acquireMulticastLock()
        registerInternal()
    }

    fun refresh() {
        if (regListener == null) return
        unregisterInternal()
        registerInternal()
    }

    fun stop() {
        unregisterInternal()
        releaseMulticastLock()
        isAdvertising = false
    }

    private fun acquireMulticastLock() {
        if (multicastLock != null) return
        try {
            val wm = appContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            multicastLock = wm?.createMulticastLock("VinylVizSendspin")?.apply {
                setReferenceCounted(false)
                acquire()
            }
        } catch (t: Throwable) {
            Log.w(TAG, "MulticastLock unavailable: ${t.message}")
        }
    }

    private fun releaseMulticastLock() {
        try {
            if (multicastLock?.isHeld == true) {
                multicastLock?.release()
            }
        } catch (_: Throwable) {}
        multicastLock = null
    }

    private fun registerInternal() {
        val mgr = nsdManager ?: return
        val info = NsdServiceInfo().apply {
            serviceName = currentName
            serviceType = SERVICE_TYPE
            port = currentPort
            setAttribute("path", currentPath)
            setAttribute("name", truncateUtf8(currentName, 64))
        }
        val listener = object : NsdManager.RegistrationListener {
            override fun onRegistrationFailed(serviceInfo: NsdServiceInfo?, errorCode: Int) {
                isAdvertising = false
                Log.w(TAG, "NSD registration failed: $errorCode")
                onStatus(false, "mDNS err $errorCode")
            }

            override fun onUnregistrationFailed(serviceInfo: NsdServiceInfo?, errorCode: Int) {
                Log.w(TAG, "NSD unregistration failed: $errorCode")
            }

            override fun onServiceRegistered(serviceInfo: NsdServiceInfo?) {
                isAdvertising = true
                val registeredName = serviceInfo?.serviceName ?: currentName
                Log.i(TAG, "Registered mDNS $SERVICE_TYPE '$registeredName' on :$currentPort$currentPath")
                onStatus(true, "mDNS active ($registeredName)")
            }

            override fun onServiceUnregistered(serviceInfo: NsdServiceInfo?) {
                isAdvertising = false
            }
        }
        regListener = listener
        try {
            mgr.registerService(info, NsdManager.PROTOCOL_DNS_SD, listener)
        } catch (t: Throwable) {
            regListener = null
            isAdvertising = false
            Log.w(TAG, "registerService threw: ${t.message}")
            onStatus(false, "mDNS unavailable")
        }
    }

    private fun unregisterInternal() {
        val listener = regListener ?: return
        regListener = null
        try {
            nsdManager?.unregisterService(listener)
        } catch (_: Throwable) {}
        isAdvertising = false
    }
}
