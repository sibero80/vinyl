package com.vinylviz.sendspin

import org.java_websocket.WebSocket
import org.java_websocket.drafts.Draft_6455
import org.java_websocket.exceptions.InvalidDataException
import org.java_websocket.framing.CloseFrame
import org.java_websocket.handshake.ClientHandshake
import org.java_websocket.handshake.ServerHandshakeBuilder
import org.java_websocket.server.WebSocketServer
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.InetSocketAddress
import java.nio.ByteBuffer
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

data class SendspinMetadata(
    val title: String = "",
    val artist: String = "",
    val album: String = "",
    val durationMs: Long = 0L,
    val progressMs: Long = 0L,
    val playbackSpeed: Int = 1000,
    val progressTimestampLocalUs: Long = 0L,
) {
    fun currentProgressMs(nowLocalUs: Long): Long {
        if (progressTimestampLocalUs <= 0L || playbackSpeed == 0) {
            return if (durationMs > 0L) progressMs.coerceIn(0L, durationMs) else progressMs.coerceAtLeast(0L)
        }
        val elapsedMs = ((nowLocalUs - progressTimestampLocalUs) / 1000.0) * (playbackSpeed / 1000.0)
        val raw = (progressMs + elapsedMs).toLong().coerceAtLeast(0L)
        return if (durationMs > 0L) raw.coerceAtMost(durationMs) else raw
    }
}

data class SendspinStatus(
    val listening: Boolean = false,
    val port: Int = 8928,
    val connected: Boolean = false,
    val serverName: String = "",
    val paired: Boolean = false,
    val streaming: Boolean = false,
    val playbackState: String = "stopped",
    val clockOffsetMs: Double = 0.0,
    val lastError: String = "",
)

/**
 * Full Sendspin v1 Satellite Server (`_sendspin._tcp`, port 8928, `/sendspin`).
 *
 * Implements:
 * - Server-initiated WebSocket listener with Origin-header rejection per spec
 * - Noise_KKpsk2_25519_ChaChaPoly_SHA256 initial handshake + in-band re-handshake
 * - Sentinel (`sn`), Pairing PSK (`pr` / `client/pair-init` + `client/pair-finalize`), and Long-Term (`lt`) PSKs
 * - `player@v1` (48 kHz 16-bit stereo PCM), `metadata@v1`, and `controller@v1` roles
 * - 8-sample `client/time` bursts feeding the 2D Kalman clock filter
 */
class SendspinSatellite(
    private val identityStore: SendspinIdentityStore,
    var clientName: String = "VinylViz TV",
    val port: Int = 8928,
    private val softwareVersion: String = "4.2.0",
    private val clockUs: () -> Long = { System.nanoTime() / 1000L },
    private val log: (String) -> Unit = {},
) {
    companion object {
        fun truncateUtf8(str: String, maxBytes: Int): String {
            val bytes = str.toByteArray(Charsets.UTF_8)
            if (bytes.size <= maxBytes) return str
            var end = 0
            var total = 0
            while (end < str.length) {
                val cp = str.codePointAt(end)
                val cc = Character.charCount(cp)
                val cBytes = str.substring(end, end + cc).toByteArray(Charsets.UTF_8).size
                if (total + cBytes > maxBytes) break
                total += cBytes
                end += cc
            }
            return str.substring(0, end)
        }
    }
    interface Listener {
        fun onPcmChunk(
            playAtLocalUs: Long,
            pcmBytes: ByteArray,
            offset: Int,
            length: Int,
            sampleRate: Int,
            channels: Int,
            bitDepth: Int,
        )
        fun onStreamClear(fromLocalUs: Long?)
        fun onStreamState(streaming: Boolean)
        fun onVolumeChanged(volume: Int, muted: Boolean)
        fun onMetadataChanged(meta: SendspinMetadata)
        fun onStatusChanged(status: SendspinStatus)
    }

    @Volatile
    var listener: Listener? = null

    @Volatile
    var available: Boolean = true
        set(value) {
            if (field != value) {
                field = value
                activeSession?.let { sendClientState(it) }
            }
        }

    @Volatile
    var currentVolume: Int = 100
        private set

    @Volatile
    var currentMuted: Boolean = false
        private set

    @Volatile
    var status: SendspinStatus = SendspinStatus(port = port)
        private set

    private class SessionState(val conn: WebSocket) {
        val sendLock = Any()
        val timeFilter = SendspinTimeFilter()
        @Volatile var inTransport = false
        @Volatile var transport: NoiseTransport? = null
        var clientInitRawBytes: ByteArray? = null
        var serverId: String = ""
        var serverPubKey: ByteArray? = null
        var serverName: String = ""
        var matchedCategory: PskCategory = PskCategory.SENTINEL
        var activated = false
        var activeRoles: Set<String> = emptySet()
        var activities: Set<String> = emptySet()
        var initialStateSent = false
        var pairingIndex = 0
        var pendingPairLtp: ByteArray? = null

        // Stream format from stream/start
        @Volatile var streamActive = false
        @Volatile var streamRate = 48000
        @Volatile var streamChannels = 2
        @Volatile var streamBitDepth = 16
        @Volatile var groupState = "stopped"

        // Reassembly for binary Type 1 fragments
        var fragActive = false
        var fragOrigType = 0
        val fragOut = ByteArrayOutputStream()

        // 8-sample clock sync burst tracking
        val burstLock = Any()
        var burstActive = false
        var burstSentCount = 0
        var bestBurstMaxErrorUs = Long.MAX_VALUE
        var bestBurstOffsetUs = 0.0
        var bestBurstTimeUs = 0L
        var burstPendingT1Us = 0L
    }

    private var server: WebSocketServer? = null
    private var scheduler: ScheduledExecutorService? = null
    @Volatile
    private var activeSession: SessionState? = null
    private val sessions = HashMap<WebSocket, SessionState>()
    private val sessionsLock = Any()
    @Volatile
    private var lastMeta = SendspinMetadata()

    @Synchronized
    fun start() {
        if (server != null) return
        val wsServer = object : WebSocketServer(InetSocketAddress("0.0.0.0", port)) {
            override fun onWebsocketHandshakeReceivedAsServer(
                conn: WebSocket,
                draft: org.java_websocket.drafts.Draft,
                request: ClientHandshake,
            ): ServerHandshakeBuilder {
                val builder = super.onWebsocketHandshakeReceivedAsServer(conn, draft, request)
                val origin = request.getFieldValue("Origin")
                if (!origin.isNullOrBlank()) {
                    throw InvalidDataException(CloseFrame.PROTOCOL_ERROR, "Origin header forbidden")
                }
                val rawPath = (request.resourceDescriptor ?: "/").substringBefore('?')
                if (rawPath != "/sendspin") {
                    throw InvalidDataException(CloseFrame.POLICY_VALIDATION, "Invalid path")
                }
                return builder
            }

            override fun onOpen(conn: WebSocket, handshake: ClientHandshake) {
                val sess = SessionState(conn)
                synchronized(sessionsLock) {
                    sessions[conn] = sess
                }
                sendClientInit(sess)
            }

            override fun onMessage(conn: WebSocket, message: String) {
                val sess = synchronized(sessionsLock) { sessions[conn] } ?: return
                if (sess.inTransport) {
                    log("Cleartext frame received in transport mode; closing")
                    conn.close(CloseFrame.PROTOCOL_ERROR)
                    return
                }
                try {
                    handleCleartextJson(sess, message)
                } catch (t: Throwable) {
                    log("Handshake text error: ${t.message}")
                    conn.close(CloseFrame.PROTOCOL_ERROR)
                }
            }

            override fun onMessage(conn: WebSocket, bytes: ByteBuffer) {
                val sess = synchronized(sessionsLock) { sessions[conn] } ?: return
                val tr = sess.transport
                if (!sess.inTransport || tr == null) {
                    log("Binary frame before Noise transport; closing")
                    conn.close(CloseFrame.PROTOCOL_ERROR)
                    return
                }
                val arr = ByteArray(bytes.remaining())
                bytes.get(arr)
                val plain = try {
                    tr.decrypt(arr)
                } catch (t: Throwable) {
                    log("Noise AEAD decrypt error: ${t.message}")
                    updateStatus(lastError = "Decrypt error")
                    conn.close(CloseFrame.POLICY_VALIDATION)
                    return
                }
                try {
                    handleTransportMessage(sess, plain)
                } catch (t: Throwable) {
                    log("Transport dispatch error: ${t.message}")
                }
            }

            override fun onClose(conn: WebSocket, code: Int, reason: String, remote: Boolean) {
                val sess = synchronized(sessionsLock) { sessions.remove(conn) }
                sess?.transport?.destroy()
                if (sess != null && activeSession === sess) {
                    activeSession = null
                    lastMeta = SendspinMetadata()
                    listener?.onStreamState(false)
                    listener?.onMetadataChanged(lastMeta)
                    updateStatus(
                        connected = false,
                        serverName = "",
                        paired = false,
                        streaming = false,
                        playbackState = "stopped",
                        clockOffsetMs = 0.0,
                    )
                }
            }

            override fun onError(conn: WebSocket?, ex: Exception) {
                log("WebSocket error: ${ex.message}")
                if (conn == null) {
                    updateStatus(lastError = ex.message ?: "Bind failed")
                }
            }

            override fun onStart() {
                updateStatus(listening = true, lastError = "")
                log("Sendspin listening on ws://0.0.0.0:$port/sendspin (client_id=${identityStore.clientId})")
            }
        }
        wsServer.isReuseAddr = true
        wsServer.connectionLostTimeout = 30
        wsServer.start()
        server = wsServer

        val sched = Executors.newSingleThreadScheduledExecutor { r ->
            Thread(r, "VinylSendspinSync").apply { isDaemon = true }
        }
        sched.scheduleWithFixedDelay({
            val s = activeSession ?: return@scheduleWithFixedDelay
            if (s.inTransport && s.activated && "player@v1" in s.activeRoles) {
                startTimeBurst(s)
            }
        }, 4L, 5L, TimeUnit.SECONDS)
        scheduler = sched
    }

    @Synchronized
    fun stop() {
        scheduler?.shutdownNow()
        scheduler = null
        val list = synchronized(sessionsLock) {
            val copy = sessions.keys.toList()
            copy
        }
        for (ws in list) {
            try { ws.close(CloseFrame.NORMAL) } catch (_: Throwable) {}
        }
        try { server?.stop(400) } catch (_: Throwable) {}
        server = null
        activeSession = null
        updateStatus(listening = false, connected = false, serverName = "", streaming = false, playbackState = "stopped")
    }

    fun sendControllerCommand(command: String) {
        val s = activeSession ?: return
        if (!s.inTransport || "controller@v1" !in s.activeRoles) return
        val payload = JSONObject().put(
            "controller",
            JSONObject().put("command", command)
        )
        sendEncryptedJson(s, "client/command", payload)
    }

    fun setLocalVolume(volume: Int, muted: Boolean) {
        currentVolume = volume.coerceIn(0, 100)
        currentMuted = muted
        activeSession?.let { s ->
            if (s.initialStateSent) sendClientState(s)
        }
    }

    private fun updateStatus(
        listening: Boolean = status.listening,
        connected: Boolean = status.connected,
        serverName: String = status.serverName,
        paired: Boolean = status.paired,
        streaming: Boolean = status.streaming,
        playbackState: String = status.playbackState,
        clockOffsetMs: Double = status.clockOffsetMs,
        lastError: String = status.lastError,
    ) {
        val next = SendspinStatus(
            listening = listening,
            port = port,
            connected = connected,
            serverName = serverName,
            paired = paired,
            streaming = streaming,
            playbackState = playbackState,
            clockOffsetMs = clockOffsetMs,
            lastError = lastError,
        )
        status = next
        listener?.onStatusChanged(next)
    }

    private fun sendClientInit(sess: SessionState) {
        val msg = JSONObject()
            .put("type", "client/init")
            .put(
                "payload",
                JSONObject()
                    .put("client_id", identityStore.clientId)
                    .put("version", 1)
                    .put("suite", SendspinPsk.SUITE_CHACHA)
            )
            .toString()
        val raw = msg.toByteArray(Charsets.UTF_8)
        sess.clientInitRawBytes = raw
        synchronized(sess.sendLock) {
            if (sess.conn.isOpen) sess.conn.send(msg)
        }
    }

    private fun handleCleartextJson(sess: SessionState, text: String) {
        val rawBytes = text.toByteArray(Charsets.UTF_8)
        val root = JSONObject(text)
        val type = root.optString("type", "")
        val payload = root.optJSONObject("payload") ?: JSONObject()

        when (type) {
            "server/init" -> {
                if (payload.optInt("version", -1) != 1) {
                    sess.conn.close(CloseFrame.PROTOCOL_ERROR)
                    return
                }
                val sid = payload.optString("server_id", "")
                val pub = Base64Url.decode(sid)
                if (pub.size != 32) {
                    sess.conn.close(CloseFrame.PROTOCOL_ERROR)
                    return
                }
                val cInit = sess.clientInitRawBytes ?: run {
                    sess.conn.close(CloseFrame.PROTOCOL_ERROR)
                    return
                }
                sess.serverId = sid
                sess.serverPubKey = pub
                val prologue = ByteArray(cInit.size + rawBytes.size)
                System.arraycopy(cInit, 0, prologue, 0, cInit.size)
                System.arraycopy(rawBytes, 0, prologue, cInit.size, rawBytes.size)
                sess.clientInitRawBytes = prologue // stash prologue until msg1 arrives
            }

            "noise/handshake" -> {
                val prologue = sess.clientInitRawBytes ?: error("Missing init prologue")
                val rPub = sess.serverPubKey ?: error("Missing server_id")
                val msg1Bytes = Base64Url.decode(payload.getString("data"))

                val hs = NoiseHandshakeResponder(
                    localStaticPriv = identityStore.staticPrivateKey,
                    remoteStaticPub = rPub,
                    prologue = prologue,
                )
                val pt1 = hs.readMessage1(msg1Bytes)
                val meta1 = JSONObject(String(pt1, Charsets.UTF_8))
                val pskId = meta1.getString("psk_id")
                val catStr = meta1.getString("psk_category")
                val cat = PskCategory.fromWire(catStr) ?: error("Invalid psk_category $catStr")

                val matched = identityStore.selectPsk(sess.serverId, pskId, cat)
                val (selectedPsk, actualCat) = matched ?: (SendspinPsk.SENTINEL_PSK to PskCategory.SENTINEL)
                val (msg2Bytes, transport) = hs.writeMessage2(selectedPsk)

                val reply = JSONObject()
                    .put("type", "noise/handshake")
                    .put("payload", JSONObject().put("data", Base64Url.encode(msg2Bytes)))
                    .toString()
                synchronized(sess.sendLock) {
                    if (sess.conn.isOpen) sess.conn.send(reply)
                }
                sess.matchedCategory = actualCat
                sess.transport = transport
                sess.inTransport = true
                sess.clientInitRawBytes = null
            }

            "server/error" -> {
                log("server/error: $payload")
                sess.conn.close(CloseFrame.NORMAL)
            }
        }
    }

    private fun handleTransportMessage(sess: SessionState, plain: ByteArray) {
        if (plain.isEmpty()) return
        val msgType = plain[0].toInt() and 0xFF
        if (msgType == 1) {
            if (plain.size < 2) {
                sess.conn.close(CloseFrame.PROTOCOL_ERROR)
                return
            }
            val flags = plain[1].toInt() and 0xFF
            if ((flags and 0xFC) != 0) {
                sess.conn.close(CloseFrame.PROTOCOL_ERROR)
                return
            }
            val isFirst = (flags and 0x02) != 0
            val isLast = (flags and 0x01) != 0
            if (isFirst) {
                if (sess.fragActive || plain.size < 3) {
                    sess.conn.close(CloseFrame.PROTOCOL_ERROR)
                    return
                }
                val orig = plain[2].toInt() and 0xFF
                if (orig == 1) {
                    sess.conn.close(CloseFrame.PROTOCOL_ERROR)
                    return
                }
                sess.fragActive = true
                sess.fragOrigType = orig
                sess.fragOut.reset()
                sess.fragOut.write(orig)
                sess.fragOut.write(plain, 3, plain.size - 3)
            } else {
                if (!sess.fragActive) {
                    sess.conn.close(CloseFrame.PROTOCOL_ERROR)
                    return
                }
                sess.fragOut.write(plain, 2, plain.size - 2)
            }
            if (sess.fragOut.size() > 4 * 1024 * 1024) {
                sess.conn.close(CloseFrame.TOOBIG)
                return
            }
            if (isLast) {
                sess.fragActive = false
                val combined = sess.fragOut.toByteArray()
                sess.fragOut.reset()
                dispatchFrame(sess, combined[0].toInt() and 0xFF, combined, 1, combined.size - 1)
            }
            return
        }

        if (sess.fragActive) {
            sess.conn.close(CloseFrame.PROTOCOL_ERROR)
            return
        }
        dispatchFrame(sess, msgType, plain, 1, plain.size - 1)
    }

    private fun dispatchFrame(sess: SessionState, msgType: Int, buf: ByteArray, off: Int, len: Int) {
        when (msgType) {
            0 -> {
                val jsonText = String(buf, off, len, Charsets.UTF_8)
                handleEncryptedJson(sess, jsonText)
            }
            4 -> {
                // Binary audio chunk: i64_be timestamp_us + u32_be send_ahead_us + PCM bytes
                if (len < 12) return
                val tsUs = readInt64Be(buf, off)
                val localPlayUs = sess.timeFilter.serverToClientUs(tsUs)
                listener?.onPcmChunk(
                    playAtLocalUs = localPlayUs,
                    pcmBytes = buf,
                    offset = off + 12,
                    length = len - 12,
                    sampleRate = sess.streamRate,
                    channels = sess.streamChannels,
                    bitDepth = sess.streamBitDepth,
                )
            }
            // Ignore artwork (8..11) and visualizer (16..23) gracefully
        }
    }

    private fun handleEncryptedJson(sess: SessionState, text: String) {
        val root = JSONObject(text)
        val type = root.optString("type", "")
        val payload = root.optJSONObject("payload") ?: JSONObject()

        when (type) {
            "server/hello" -> {
                sess.serverName = payload.optString("name", "Music Assistant")
                sendClientHello(sess)
            }

            "server/activate" -> {
                handleServerActivate(sess, payload)
            }

            "noise/handshake" -> {
                // In-band re-handshake: prologue is prior transport's handshakeHash
                val oldTr = sess.transport ?: return
                val rPub = sess.serverPubKey ?: return
                val msg1Bytes = Base64Url.decode(payload.getString("data"))
                val hs = NoiseHandshakeResponder(
                    localStaticPriv = identityStore.staticPrivateKey,
                    remoteStaticPub = rPub,
                    prologue = oldTr.handshakeHash,
                )
                val pt1 = hs.readMessage1(msg1Bytes)
                val meta1 = JSONObject(String(pt1, Charsets.UTF_8))
                val pskId = meta1.getString("psk_id")
                val catStr = meta1.getString("psk_category")
                val cat = PskCategory.fromWire(catStr) ?: error("Invalid re-handshake psk_category $catStr")
                val (selectedPsk, actualCat) = identityStore.selectPsk(sess.serverId, pskId, cat)
                    ?: error("Re-handshake lookup miss for psk_category=$catStr")
                val (msg2Bytes, newTr) = hs.writeMessage2(selectedPsk)

                // Reply encrypted under OLD keys, then promote sess.transport immediately
                sendEncryptedJson(
                    sess,
                    "noise/handshake",
                    JSONObject().put("data", Base64Url.encode(msg2Bytes))
                )
                synchronized(sess.sendLock) {
                    sess.transport = newTr
                    sess.matchedCategory = actualCat
                    oldTr.destroy()
                }
                updateStatus(paired = actualCat == PskCategory.LONG_TERM)
            }

            "server/pair-finalize" -> {
                val ltp = sess.pendingPairLtp
                if (ltp != null && sess.serverId.isNotBlank()) {
                    identityStore.saveLongTermPsk(sess.serverId, ltp)
                    sess.pendingPairLtp = null
                    log("Paired with ${sess.serverName} (${sess.serverId.take(8)}...)")
                }
            }

            "server/time" -> {
                handleServerTime(sess, payload)
            }

            "stream/start" -> {
                val p = payload.optJSONObject("player")
                if (p != null) {
                    sess.streamRate = p.optInt("sample_rate", 48000)
                    sess.streamChannels = p.optInt("channels", 2)
                    sess.streamBitDepth = p.optInt("bit_depth", 16)
                    sess.streamActive = true
                    listener?.onStreamState(true)
                    updateStatus(
                        connected = true,
                        serverName = sess.serverName,
                        paired = sess.matchedCategory == PskCategory.LONG_TERM,
                        streaming = true,
                    )
                }
            }

            "stream/clear" -> {
                val roles = payload.optJSONArray("roles")
                val clearsPlayer = roles == null || (0 until roles.length()).any { roles.optString(it) == "player" }
                if (clearsPlayer) {
                    val fromLocal = if (payload.has("from_timestamp") && !payload.isNull("from_timestamp")) {
                        sess.timeFilter.serverToClientUs(payload.getLong("from_timestamp"))
                    } else {
                        null
                    }
                    listener?.onStreamClear(fromLocal)
                }
            }

            "stream/end" -> {
                val roles = payload.optJSONArray("roles")
                val endsPlayer = roles == null || (0 until roles.length()).any { roles.optString(it) == "player" }
                if (endsPlayer) {
                    sess.streamActive = false
                    listener?.onStreamState(false)
                    updateStatus(streaming = false)
                }
            }

            "server/command" -> {
                val p = payload.optJSONObject("player") ?: return
                val cmd = p.optString("command", "")
                when (cmd) {
                    "volume" -> {
                        currentVolume = p.optInt("volume", currentVolume).coerceIn(0, 100)
                        listener?.onVolumeChanged(currentVolume, currentMuted)
                        sendClientState(sess)
                    }
                    "mute" -> {
                        currentMuted = p.optBoolean("mute", currentMuted)
                        listener?.onVolumeChanged(currentVolume, currentMuted)
                        sendClientState(sess)
                    }
                }
            }

            "server/state" -> {
                val md = payload.optJSONObject("metadata")
                if (md != null) {
                    val prog = md.optJSONObject("progress")
                    val serverTs = if (md.has("timestamp") && !md.isNull("timestamp")) md.optLong("timestamp", 0L) else 0L
                    val tsLocalUs = if (serverTs != 0L && sess.timeFilter.snapshot.count > 0) {
                        sess.timeFilter.serverToClientUs(serverTs)
                    } else {
                        clockUs()
                    }
                    val defaultSpeed = if (sess.groupState == "playing") 1000 else 0
                    val speed = prog?.optInt("playback_speed", defaultSpeed) ?: defaultSpeed
                    val nextMeta = SendspinMetadata(
                        title = md.optString("title", ""),
                        artist = md.optString("artist", ""),
                        album = md.optString("album", ""),
                        durationMs = prog?.optLong("track_duration", 0L) ?: 0L,
                        progressMs = prog?.optLong("track_progress", 0L) ?: 0L,
                        playbackSpeed = speed,
                        progressTimestampLocalUs = tsLocalUs,
                    )
                    lastMeta = nextMeta
                    listener?.onMetadataChanged(nextMeta)
                }
            }

            "group/update" -> {
                val pb = payload.optString("playback_state", sess.groupState)
                sess.groupState = pb
                val isPlaying = (pb == "playing") && sess.streamActive
                updateStatus(playbackState = pb, streaming = isPlaying)
            }
        }
    }

    private fun handleServerActivate(sess: SessionState, payload: JSONObject) {
        val actArr = payload.optJSONArray("activities") ?: JSONArray()
        val acts = LinkedHashSet<String>()
        for (i in 0 until actArr.length()) acts.add(actArr.optString(i))
        sess.activities = acts

        if (payload.has("active_roles") && !payload.isNull("active_roles")) {
            val rolesArr = payload.optJSONArray("active_roles")
            val roles = LinkedHashSet<String>()
            if (rolesArr != null) {
                for (i in 0 until rolesArr.length()) roles.add(rolesArr.optString(i))
            }
            sess.activeRoles = roles
        }
        sess.activated = true

        // Admit this session (replacing any old active session cleanly)
        val prev = activeSession
        if (prev != null && prev !== sess) {
            try {
                sendEncryptedJson(prev, "client/goodbye", JSONObject().put("reason", "another_server"))
                prev.conn.close(CloseFrame.NORMAL)
            } catch (_: Throwable) {}
        }
        activeSession = sess

        if ("pairing" in acts) {
            val pObj = payload.optJSONObject("pairing")
            val method = pObj?.optString("method", "") ?: ""
            sess.pairingIndex++
            if (method == "pairing_psk" && sess.matchedCategory == PskCategory.PAIRING) {
                val ltp = SendspinPrimitives.randomBytes(32)
                sess.pendingPairLtp = ltp
                sendEncryptedJson(
                    sess,
                    "client/pair-init",
                    JSONObject().put("pairing_index", sess.pairingIndex)
                )
                sendEncryptedJson(
                    sess,
                    "client/pair-finalize",
                    JSONObject().put("long_term_psk", Base64Url.encode(ltp))
                )
            } else {
                sendEncryptedJson(
                    sess,
                    "pair/abort",
                    JSONObject().put("reason", "method_not_supported")
                )
            }
        }

        if ("playback" in acts && "player@v1" in sess.activeRoles) {
            startTimeBurst(sess)
        } else if (sess.activeRoles.isNotEmpty() && !sess.initialStateSent) {
            sendClientState(sess)
            sess.initialStateSent = true
        }

        updateStatus(
            connected = true,
            serverName = sess.serverName,
            paired = sess.matchedCategory == PskCategory.LONG_TERM,
            streaming = sess.streamActive,
            playbackState = sess.groupState,
            clockOffsetMs = sess.timeFilter.snapshot.offsetUs / 1000.0,
            lastError = "",
        )
    }

    private fun sendClientHello(sess: SessionState) {
        val playerFmt48 = JSONObject()
            .put("codec", "pcm")
            .put("channels", 2)
            .put("sample_rate", 48000)
            .put("bit_depth", 16)
        val playerFmt44 = JSONObject()
            .put("codec", "pcm")
            .put("channels", 2)
            .put("sample_rate", 44100)
            .put("bit_depth", 16)
        val playerSupport = JSONObject()
            .put("supported_formats", JSONArray().put(playerFmt48).put(playerFmt44))
            .put("buffer_capacity", 1_048_576)
        val devInfo = JSONObject()
            .put("product_name", "VinylViz TV")
            .put("manufacturer", "VinylViz")
            .put("software_version", softwareVersion)
        val roles = JSONArray()
            .put("player@v1")
            .put("metadata@v1")
            .put("controller@v1")
        val payload = JSONObject()
            .put("name", truncateUtf8(clientName, 64))
            .put("device_info", devInfo)
            .put("supported_roles", roles)
            .put("player@v1_support", playerSupport)
            .put("supported_pair_methods", JSONObject().put("pairing_psk", JSONObject()))
            .put("unpaired_access", JSONObject().put("enabled", true))
        sendEncryptedJson(sess, "client/hello", payload)
    }

    private fun startTimeBurst(sess: SessionState) {
        synchronized(sess.burstLock) {
            if (sess.burstActive) return
            sess.burstActive = true
            sess.burstSentCount = 0
            sess.bestBurstMaxErrorUs = Long.MAX_VALUE
            sess.bestBurstOffsetUs = 0.0
            sess.bestBurstTimeUs = 0L
        }
        sendNextBurstTimePing(sess)
    }

    private fun sendNextBurstTimePing(sess: SessionState) {
        val t1 = clockUs()
        synchronized(sess.burstLock) {
            if (!sess.burstActive) return
            sess.burstPendingT1Us = t1
            sess.burstSentCount++
        }
        sendEncryptedJson(sess, "client/time", JSONObject().put("client_transmitted", t1))
    }

    private fun handleServerTime(sess: SessionState, payload: JSONObject) {
        val t4 = clockUs()
        val t1 = payload.optLong("client_transmitted", 0L)
        val t2 = payload.optLong("server_received", 0L)
        val t3 = payload.optLong("server_transmitted", 0L)
        val meas = ((t2 - t1) + (t3 - t4)) / 2.0
        val maxErr = (((t4 - t1) - (t3 - t2)) / 2L).coerceAtLeast(1L)

        var continueBurst = false
        var completedBestOffset: Double? = null
        var completedBestErr = 0.0
        var completedTimeUs = 0L

        synchronized(sess.burstLock) {
            if (sess.burstActive) {
                if (maxErr < sess.bestBurstMaxErrorUs) {
                    sess.bestBurstMaxErrorUs = maxErr
                    sess.bestBurstOffsetUs = meas
                    sess.bestBurstTimeUs = t4
                }
                if (sess.burstSentCount < 8) {
                    continueBurst = true
                } else {
                    sess.burstActive = false
                    completedBestOffset = sess.bestBurstOffsetUs
                    completedBestErr = sess.bestBurstMaxErrorUs.toDouble()
                    completedTimeUs = sess.bestBurstTimeUs
                }
            }
        }

        if (continueBurst) {
            sendNextBurstTimePing(sess)
        } else if (completedBestOffset != null) {
            sess.timeFilter.addMeasurement(completedBestOffset!!, completedBestErr, completedTimeUs)
            updateStatus(clockOffsetMs = sess.timeFilter.snapshot.offsetUs / 1000.0)
            if (!sess.initialStateSent && sess.activated) {
                sess.initialStateSent = true
                sendClientState(sess)
            }
        } else if (!sess.initialStateSent) {
            sess.timeFilter.addMeasurement(meas, maxErr.toDouble(), t4)
        }
    }

    private fun sendClientState(sess: SessionState) {
        val payload = JSONObject().put("available", available)
        if ("player@v1" in sess.activeRoles) {
            val playerObj = JSONObject()
                .put("volume", currentVolume.coerceIn(0, 100))
                .put("muted", currentMuted)
                .put("output_delay_ms", 0)
                .put("required_lead_time_ms", 120)
                .put("min_buffer_ms", 150)
                .put("supported_commands", JSONArray().put("volume").put("mute"))
            payload.put("player", playerObj)
        }
        sendEncryptedJson(sess, "client/state", payload)
    }

    private fun sendEncryptedJson(sess: SessionState, type: String, payload: JSONObject) {
        val jsonBytes = JSONObject().put("type", type).put("payload", payload).toString().toByteArray(Charsets.UTF_8)
        val frame = ByteArray(1 + jsonBytes.size)
        frame[0] = 0
        System.arraycopy(jsonBytes, 0, frame, 1, jsonBytes.size)
        synchronized(sess.sendLock) {
            val tr = sess.transport ?: return
            if (!sess.conn.isOpen) return
            val encrypted = tr.encrypt(frame)
            sess.conn.send(encrypted)
        }
    }

    private fun readInt64Be(b: ByteArray, off: Int): Long {
        var v = 0L
        for (i in 0 until 8) {
            v = (v shl 8) or (b[off + i].toLong() and 0xFFL)
        }
        return v
    }
}
