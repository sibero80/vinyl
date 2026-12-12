package com.vinylviz.sendspin

import org.java_websocket.client.WebSocketClient
import org.java_websocket.handshake.ServerHandshake
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.ServerSocket
import java.net.URI
import java.nio.ByteBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.abs

class SendspinTest {

    private class TestNoiseInitiator(
        private val localStaticPriv: ByteArray,
        private val remoteStaticPub: ByteArray,
        prologue: ByteArray,
    ) {
        private val localStaticPub = SendspinPrimitives.x25519PublicKey(localStaticPriv)
        private var chainingKey: ByteArray
        private var handshakeHash: ByteArray
        private val cipher = NoiseCipherState(null)
        private var localEphemeralPriv: ByteArray? = null

        init {
            handshakeHash = SendspinPrimitives.sha256(SendspinPsk.PROTOCOL_NAME.toByteArray(Charsets.US_ASCII))
            chainingKey = handshakeHash.copyOf()
            mixHash(prologue)
            mixHash(localStaticPub)
            mixHash(remoteStaticPub)
        }

        private fun mixHash(data: ByteArray) {
            handshakeHash = SendspinPrimitives.sha256(handshakeHash, data)
        }

        private fun hkdf(ikm: ByteArray, outputs: Int): List<ByteArray> {
            val prk = SendspinPrimitives.hmacSha256(chainingKey, ikm)
            val t1 = SendspinPrimitives.hmacSha256(prk, byteArrayOf(0x01))
            val t2 = SendspinPrimitives.hmacSha256(prk, t1 + byteArrayOf(0x02))
            if (outputs == 2) return listOf(t1, t2)
            val t3 = SendspinPrimitives.hmacSha256(prk, t2 + byteArrayOf(0x03))
            return listOf(t1, t2, t3)
        }

        private fun mixKey(ikm: ByteArray) {
            val (ck, k) = hkdf(ikm, 2)
            chainingKey = ck
            cipher.rekey(k)
        }

        private fun mixKeyAndHash(ikm: ByteArray) {
            val (ck, tempH, k) = hkdf(ikm, 3)
            chainingKey = ck
            mixHash(tempH)
            cipher.rekey(k)
        }

        fun writeMessage1(payload: ByteArray): ByteArray {
            val (ePriv, ePub) = SendspinPrimitives.generateX25519KeyPair()
            localEphemeralPriv = ePriv
            mixHash(ePub)
            mixKey(ePub)
            mixKey(SendspinPrimitives.x25519Dh(ePriv, remoteStaticPub))
            mixKey(SendspinPrimitives.x25519Dh(localStaticPriv, remoteStaticPub))
            val ct = cipher.encryptWithAd(handshakeHash, payload)
            mixHash(ct)
            return ePub + ct
        }

        fun readMessage2(msg2: ByteArray, psk: ByteArray): Pair<ByteArray, NoiseTransport> {
            val re = msg2.copyOfRange(0, 32)
            val ct = msg2.copyOfRange(32, msg2.size)
            val ePriv = localEphemeralPriv!!
            mixHash(re)
            mixKey(re)
            mixKey(SendspinPrimitives.x25519Dh(ePriv, re))
            mixKey(SendspinPrimitives.x25519Dh(localStaticPriv, re))
            mixKeyAndHash(psk)
            val pt = cipher.decryptWithAd(handshakeHash, ct)
            mixHash(ct)
            ePriv.fill(0)
            val (c1, c2) = hkdf(ByteArray(0), 2)
            cipher.destroy()
            // Initiator sends with c1, receives with c2
            val tr = NoiseTransport(
                recvCipher = NoiseCipherState(c2),
                sendCipher = NoiseCipherState(c1),
                handshakeHash = handshakeHash.copyOf(),
            )
            return pt to tr
        }
    }

    @Test
    fun sentinelPskIdMatchesSpecVector() {
        assertEquals("GFsV9tLaSQm9HcFWpKsgYQOr7wFTvNUtkmFwuVz3zoo", SendspinPsk.SENTINEL_PSK_ID)
    }

    @Test
    fun pairingTokenMatchesOfficialSpecVector() {
        val pub = ByteArray(32) { it.toByte() }
        val psk = ByteArray(32) { (it + 32).toByte() }
        val token = SendspinPsk.formatPairingToken(pub, psk)
        assertEquals(
            "SP:0AAAQEAYEAUDAOCAJBIFQYDIOB4IBCEQTCQKRMFYYDENBWHA5DYPSAIJCEMSCKJRHFAUSUKZMFUXC6MBRGIZTINJWG44DSOR3HQ6T4PY",
            token,
        )
    }

    @Test
    fun noiseKKpsk2RoundTripAndWrongPskRejected() {
        val (initPriv, initPub) = SendspinPrimitives.generateX25519KeyPair()
        val (respPriv, respPub) = SendspinPrimitives.generateX25519KeyPair()
        val prologue = "sendspin-test-prologue".toByteArray()

        val init = TestNoiseInitiator(initPriv, respPub, prologue)
        val resp = NoiseHandshakeResponder(respPriv, initPub, prologue)

        val metaJson = JSONObject()
            .put("psk_id", SendspinPsk.SENTINEL_PSK_ID)
            .put("psk_category", "sn")
            .toString()
            .toByteArray(Charsets.UTF_8)

        val msg1 = init.writeMessage1(metaJson)
        val respMeta = resp.readMessage1(msg1)
        assertArrayEquals(metaJson, respMeta)

        val (msg2, respTr) = resp.writeMessage2(SendspinPsk.SENTINEL_PSK)
        val (_, initTr) = init.readMessage2(msg2, SendspinPsk.SENTINEL_PSK)

        val ping = "ping-from-server".toByteArray()
        val ct1 = initTr.encrypt(ping)
        assertArrayEquals(ping, respTr.decrypt(ct1))

        val pong = "pong-from-client".toByteArray()
        val ct2 = respTr.encrypt(pong)
        assertArrayEquals(pong, initTr.decrypt(ct2))

        // Verify wrong PSK fails decryption of msg2
        val initBad = TestNoiseInitiator(initPriv, respPub, prologue)
        val respBad = NoiseHandshakeResponder(respPriv, initPub, prologue)
        val msg1Bad = initBad.writeMessage1(metaJson)
        respBad.readMessage1(msg1Bad)
        val (msg2Bad, _) = respBad.writeMessage2(SendspinPsk.SENTINEL_PSK)
        var failed = false
        try {
            initBad.readMessage2(msg2Bad, ByteArray(32) { 0x42 })
        } catch (_: Throwable) {
            failed = true
        }
        assertTrue("Expected wrong PSK to fail AEAD verification", failed)
    }

    @Test
    fun timeFilterConvergesOffsetAndDrift() {
        val tf = SendspinTimeFilter()
        // True relationship: serverUs = clientUs + 5_000_000 + clientUs * 120e-6 (120 ppm)
        val trueOffset = 5_000_000.0
        val trueDrift = 120e-6
        var t = 1_000_000L
        for (i in 0 until 120) {
            val offsetAtT = trueOffset + t * trueDrift
            val jitter = if (i % 5 == 0) 200.0 else -150.0
            tf.addMeasurement(offsetAtT + jitter, maxErrorUs = 1200.0, timeAddedUs = t)
            t += 2_000_000L
        }
        val queryClientUs = t + 500_000L
        val estimatedServer = tf.clientToServerUs(queryClientUs)
        val expectedServer = (queryClientUs + trueOffset + queryClientUs * trueDrift).toLong()
        assertTrue(
            "Estimated server time off by ${abs(estimatedServer - expectedServer)} us",
            abs(estimatedServer - expectedServer) < 3000L,
        )
        val roundTripClient = tf.serverToClientUs(expectedServer)
        assertTrue(
            "Round-trip client time off by ${abs(roundTripClient - queryClientUs)} us",
            abs(roundTripClient - queryClientUs) < 3000L,
        )
    }

    @Test
    fun satelliteReassemblesFragmentedType1Json() {
        val port = ServerSocket(0).use { it.localPort }
        val store = InMemoryIdentityStore()
        val sat = SendspinSatellite(identityStore = store, port = port)
        val metaLatch = CountDownLatch(1)
        var receivedMeta: SendspinMetadata? = null

        sat.listener = object : SendspinSatellite.Listener {
            override fun onPcmChunk(
                playAtLocalUs: Long,
                pcmBytes: ByteArray,
                offset: Int,
                length: Int,
                sampleRate: Int,
                channels: Int,
                bitDepth: Int,
            ) {}
            override fun onStreamClear(fromLocalUs: Long?) {}
            override fun onStreamState(streaming: Boolean) {}
            override fun onVolumeChanged(volume: Int, muted: Boolean) {}
            override fun onMetadataChanged(meta: SendspinMetadata) {
                receivedMeta = meta
                metaLatch.countDown()
            }
            override fun onStatusChanged(status: SendspinStatus) {}
        }

        sat.start()
        try {
            val (srvPriv, srvPub) = SendspinPrimitives.generateX25519KeyPair()
            val srvId = Base64Url.encode(srvPub)
            val doneHandshake = CountDownLatch(1)
            var tr: NoiseTransport? = null

            val client = object : WebSocketClient(URI("ws://127.0.0.1:$port/sendspin")) {
                var cInitRaw: ByteArray? = null
                var noiseInit: TestNoiseInitiator? = null

                override fun onOpen(handshakedata: ServerHandshake?) {}

                override fun onMessage(message: String) {
                    val raw = message.toByteArray(Charsets.UTF_8)
                    val obj = JSONObject(message)
                    when (obj.optString("type")) {
                        "client/init" -> {
                            cInitRaw = raw
                            val sInit = JSONObject()
                                .put("type", "server/init")
                                .put("payload", JSONObject().put("server_id", srvId).put("version", 1))
                                .toString()
                            send(sInit)
                            val prologue = raw + sInit.toByteArray(Charsets.UTF_8)
                            val respPub = Base64Url.decode(obj.getJSONObject("payload").getString("client_id"))
                            val ni = TestNoiseInitiator(srvPriv, respPub, prologue)
                            noiseInit = ni
                            val meta1 = JSONObject()
                                .put("psk_id", SendspinPsk.SENTINEL_PSK_ID)
                                .put("psk_category", "sn")
                                .toString()
                                .toByteArray(Charsets.UTF_8)
                            val msg1 = ni.writeMessage1(meta1)
                            send(
                                JSONObject()
                                    .put("type", "noise/handshake")
                                    .put("payload", JSONObject().put("data", Base64Url.encode(msg1)))
                                    .toString()
                            )
                        }
                        "noise/handshake" -> {
                            val msg2 = Base64Url.decode(obj.getJSONObject("payload").getString("data"))
                            val (_, established) = noiseInit!!.readMessage2(msg2, SendspinPsk.SENTINEL_PSK)
                            tr = established
                            doneHandshake.countDown()
                        }
                    }
                }

                override fun onMessage(bytes: ByteBuffer) {}
                override fun onClose(code: Int, reason: String?, remote: Boolean) {}
                override fun onError(ex: Exception?) {}
            }

            client.connectBlocking(5, TimeUnit.SECONDS)
            assertTrue("Noise handshake timed out", doneHandshake.await(5, TimeUnit.SECONDS))
            val activeTr = tr!!

            val metaJson = JSONObject()
                .put("type", "server/state")
                .put(
                    "payload",
                    JSONObject().put(
                        "metadata",
                        JSONObject()
                            .put("title", "Money")
                            .put("artist", "Pink Floyd")
                            .put("album", "Dark Side of the Moon")
                    )
                )
                .toString()
                .toByteArray(Charsets.UTF_8)

            val split = metaJson.size / 2
            val frag1 = byteArrayOf(1, 2, 0) + metaJson.copyOfRange(0, split) // first=1, last=0, origType=0
            val frag2 = byteArrayOf(1, 1) + metaJson.copyOfRange(split, metaJson.size) // first=0, last=1
            client.send(activeTr.encrypt(frag1))
            client.send(activeTr.encrypt(frag2))

            assertTrue("Fragmented metadata not received", metaLatch.await(5, TimeUnit.SECONDS))
            assertEquals("Money", receivedMeta?.title)
            assertEquals("Pink Floyd", receivedMeta?.artist)
            client.closeBlocking()
        } finally {
            sat.stop()
        }
    }
}
