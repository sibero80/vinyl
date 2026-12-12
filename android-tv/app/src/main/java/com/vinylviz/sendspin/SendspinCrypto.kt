package com.vinylviz.sendspin

import android.content.SharedPreferences
import org.bouncycastle.crypto.agreement.X25519Agreement
import org.bouncycastle.crypto.digests.SHA256Digest
import org.bouncycastle.crypto.generators.X25519KeyPairGenerator
import org.bouncycastle.crypto.macs.HMac
import org.bouncycastle.crypto.modes.ChaCha20Poly1305
import org.bouncycastle.crypto.params.AEADParameters
import org.bouncycastle.crypto.params.KeyParameter
import org.bouncycastle.crypto.params.X25519KeyGenerationParameters
import org.bouncycastle.crypto.params.X25519PrivateKeyParameters
import org.bouncycastle.crypto.params.X25519PublicKeyParameters
import org.json.JSONObject
import java.security.SecureRandom
import java.util.Base64

internal object Base64Url {
    private val encoder = Base64.getUrlEncoder().withoutPadding()
    private val decoder = Base64.getUrlDecoder()

    fun encode(data: ByteArray): String = encoder.encodeToString(data)

    fun decode(text: String): ByteArray = decoder.decode(text)
}

internal object Base32NoPad {
    private const val ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567"

    fun encode(data: ByteArray): String {
        if (data.isEmpty()) return ""
        val sb = StringBuilder((data.size * 8 + 4) / 5)
        var buffer = 0
        var bitsLeft = 0
        for (b in data) {
            buffer = (buffer shl 8) or (b.toInt() and 0xFF)
            bitsLeft += 8
            while (bitsLeft >= 5) {
                bitsLeft -= 5
                sb.append(ALPHABET[(buffer ushr bitsLeft) and 0x1F])
            }
        }
        if (bitsLeft > 0) {
            sb.append(ALPHABET[(buffer shl (5 - bitsLeft)) and 0x1F])
        }
        return sb.toString()
    }
}

internal object SendspinPrimitives {
    private val rng = SecureRandom()

    fun randomBytes(len: Int): ByteArray = ByteArray(len).also { rng.nextBytes(it) }

    fun generateX25519KeyPair(): Pair<ByteArray, ByteArray> {
        val gen = X25519KeyPairGenerator()
        gen.init(X25519KeyGenerationParameters(rng))
        val kp = gen.generateKeyPair()
        val priv = (kp.private as X25519PrivateKeyParameters).encoded
        val pub = (kp.public as X25519PublicKeyParameters).encoded
        return priv to pub
    }

    fun x25519PublicKey(privBytes: ByteArray): ByteArray =
        X25519PrivateKeyParameters(privBytes, 0).generatePublicKey().encoded

    fun x25519Dh(privBytes: ByteArray, pubBytes: ByteArray): ByteArray {
        val agreement = X25519Agreement()
        agreement.init(X25519PrivateKeyParameters(privBytes, 0))
        val out = ByteArray(agreement.agreementSize)
        agreement.calculateAgreement(X25519PublicKeyParameters(pubBytes, 0), out, 0)
        return out
    }

    fun sha256(vararg parts: ByteArray): ByteArray {
        val digest = SHA256Digest()
        for (p in parts) {
            digest.update(p, 0, p.size)
        }
        val out = ByteArray(digest.digestSize)
        digest.doFinal(out, 0)
        return out
    }

    fun hmacSha256(key: ByteArray, data: ByteArray): ByteArray {
        val hmac = HMac(SHA256Digest())
        hmac.init(KeyParameter(key))
        hmac.update(data, 0, data.size)
        val out = ByteArray(hmac.macSize)
        hmac.doFinal(out, 0)
        return out
    }

    fun chacha20Poly1305Encrypt(
        key: ByteArray,
        nonce12: ByteArray,
        ad: ByteArray,
        plaintext: ByteArray,
    ): ByteArray {
        val cipher = ChaCha20Poly1305()
        cipher.init(true, AEADParameters(KeyParameter(key), 128, nonce12, ad))
        val out = ByteArray(cipher.getOutputSize(plaintext.size))
        var len = cipher.processBytes(plaintext, 0, plaintext.size, out, 0)
        len += cipher.doFinal(out, len)
        return if (len == out.size) out else out.copyOf(len)
    }

    fun chacha20Poly1305Decrypt(
        key: ByteArray,
        nonce12: ByteArray,
        ad: ByteArray,
        ciphertext: ByteArray,
    ): ByteArray {
        val cipher = ChaCha20Poly1305()
        cipher.init(false, AEADParameters(KeyParameter(key), 128, nonce12, ad))
        val out = ByteArray(cipher.getOutputSize(ciphertext.size))
        var len = cipher.processBytes(ciphertext, 0, ciphertext.size, out, 0)
        len += cipher.doFinal(out, len)
        return if (len == out.size) out else out.copyOf(len)
    }
}

enum class PskCategory(val wire: String) {
    LONG_TERM("lt"),
    PAIRING("pr"),
    SENTINEL("sn");

    companion object {
        fun fromWire(v: String): PskCategory? = entries.firstOrNull { it.wire == v }
    }
}

object SendspinPsk {
    private const val PSK_ID_LABEL = "sendspin-psk-id-v1"
    private const val SENTINEL_LABEL = "sendspin-sentinel-psk-v1"
    const val SUITE_CHACHA = "25519_ChaChaPoly_SHA256"
    const val PROTOCOL_NAME = "Noise_KKpsk2_25519_ChaChaPoly_SHA256"

    val SENTINEL_PSK: ByteArray by lazy {
        SendspinPrimitives.sha256(SENTINEL_LABEL.toByteArray(Charsets.UTF_8))
    }

    val SENTINEL_PSK_ID: String by lazy {
        derivePskId(SENTINEL_PSK)
    }

    fun derivePskId(psk: ByteArray): String {
        require(psk.size == 32) { "Sendspin PSK must be 32 bytes" }
        return Base64Url.encode(
            SendspinPrimitives.sha256(PSK_ID_LABEL.toByteArray(Charsets.UTF_8), psk)
        )
    }

    fun formatPairingToken(clientPublicKey32: ByteArray, pairingPsk32: ByteArray): String {
        require(clientPublicKey32.size == 32 && pairingPsk32.size == 32)
        val combined = ByteArray(64)
        System.arraycopy(clientPublicKey32, 0, combined, 0, 32)
        System.arraycopy(pairingPsk32, 0, combined, 32, 32)
        return "SP:0" + Base32NoPad.encode(combined)
    }
}

class NoiseCipherState(private var key: ByteArray?) {
    private var nonce: Long = 0L

    val hasKey: Boolean get() = key != null

    fun rekey(newKey: ByteArray) {
        key = newKey.copyOf(32)
        nonce = 0L
    }

    private fun nextNonce(): ByteArray {
        if (nonce == -1L) throw IllegalStateException("Noise nonce exhausted")
        val n = nonce++
        val out = ByteArray(12)
        for (i in 0 until 8) {
            out[4 + i] = ((n ushr (8 * i)) and 0xFF).toByte()
        }
        return out
    }

    fun encryptWithAd(ad: ByteArray, plaintext: ByteArray): ByteArray {
        val k = key ?: return plaintext.copyOf()
        val ct = SendspinPrimitives.chacha20Poly1305Encrypt(k, nextNonce(), ad, plaintext)
        require(ct.size <= 65535) { "Noise message exceeds 65535 bytes" }
        return ct
    }

    fun decryptWithAd(ad: ByteArray, ciphertext: ByteArray): ByteArray {
        val k = key ?: return ciphertext.copyOf()
        return SendspinPrimitives.chacha20Poly1305Decrypt(k, nextNonce(), ad, ciphertext)
    }

    fun destroy() {
        key?.fill(0)
        key = null
    }
}

class NoiseTransport(
    private val recvCipher: NoiseCipherState,
    private val sendCipher: NoiseCipherState,
    val handshakeHash: ByteArray,
) {
    private val recvLock = Any()
    private val sendLock = Any()

    fun encrypt(plaintext: ByteArray): ByteArray = synchronized(sendLock) {
        sendCipher.encryptWithAd(ByteArray(0), plaintext)
    }

    fun decrypt(ciphertext: ByteArray): ByteArray = synchronized(recvLock) {
        recvCipher.decryptWithAd(ByteArray(0), ciphertext)
    }

    fun destroy() {
        synchronized(recvLock) { recvCipher.destroy() }
        synchronized(sendLock) { sendCipher.destroy() }
        handshakeHash.fill(0)
    }
}

/**
 * Responder implementation of Noise_KKpsk2_25519_ChaChaPoly_SHA256 for Sendspin v1.
 */
class NoiseHandshakeResponder(
    private val localStaticPriv: ByteArray,
    private val remoteStaticPub: ByteArray,
    prologue: ByteArray,
    private val ephemeralKeyGen: () -> Pair<ByteArray, ByteArray> = { SendspinPrimitives.generateX25519KeyPair() },
) {
    private val localStaticPub = SendspinPrimitives.x25519PublicKey(localStaticPriv)
    private var chainingKey: ByteArray
    private var handshakeHash: ByteArray
    private val cipher = NoiseCipherState(null)
    private var remoteEphemeral: ByteArray? = null
    private var step = 0

    init {
        val nameBytes = SendspinPsk.PROTOCOL_NAME.toByteArray(Charsets.US_ASCII)
        handshakeHash = SendspinPrimitives.sha256(nameBytes)
        chainingKey = handshakeHash.copyOf()
        mixHash(prologue)
        mixHash(remoteStaticPub)
        mixHash(localStaticPub)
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

    private fun decryptAndHash(ct: ByteArray): ByteArray {
        val pt = cipher.decryptWithAd(handshakeHash, ct)
        mixHash(ct)
        return pt
    }

    private fun encryptAndHash(pt: ByteArray): ByteArray {
        val ct = cipher.encryptWithAd(handshakeHash, pt)
        mixHash(ct)
        return ct
    }

    /**
     * Reads Noise message 1 (`-> e, es, ss`) and returns its decrypted UTF-8 payload.
     */
    fun readMessage1(msg1: ByteArray): ByteArray {
        check(step == 0) { "Already read message 1" }
        require(msg1.size in 48..65535) { "Invalid Noise msg1 size: ${msg1.size}" }
        val re = msg1.copyOfRange(0, 32)
        remoteEphemeral = re
        mixHash(re)
        mixKey(re) // required by Noise psk modifier on `e`
        mixKey(SendspinPrimitives.x25519Dh(localStaticPriv, re))
        mixKey(SendspinPrimitives.x25519Dh(localStaticPriv, remoteStaticPub))
        val payload = decryptAndHash(msg1.copyOfRange(32, msg1.size))
        step = 1
        return payload
    }

    /**
     * Writes Noise message 2 (`<- e, ee, se, psk`) using the selected 32-byte PSK
     * and splits into responder `(recv, send)` transport cipher states.
     */
    fun writeMessage2(psk: ByteArray, payload: ByteArray = "{}".toByteArray(Charsets.UTF_8)): Pair<ByteArray, NoiseTransport> {
        check(step == 1) { "Must read message 1 before writing message 2" }
        require(psk.size == 32) { "PSK must be 32 bytes" }
        val re = remoteEphemeral ?: error("Missing remote ephemeral")
        val (ePriv, ePub) = ephemeralKeyGen()
        mixHash(ePub)
        mixKey(ePub) // required by Noise psk modifier on `e`
        mixKey(SendspinPrimitives.x25519Dh(ePriv, re))
        mixKey(SendspinPrimitives.x25519Dh(ePriv, remoteStaticPub))
        mixKeyAndHash(psk)
        val ct = encryptAndHash(payload)
        ePriv.fill(0)

        val (c1, c2) = hkdf(ByteArray(0), 2)
        cipher.destroy()
        // Initiator -> Responder = c1 (our recv), Responder -> Initiator = c2 (our send)
        val transport = NoiseTransport(
            recvCipher = NoiseCipherState(c1),
            sendCipher = NoiseCipherState(c2),
            handshakeHash = handshakeHash.copyOf(),
        )
        step = 2
        val msg2 = ByteArray(32 + ct.size)
        System.arraycopy(ePub, 0, msg2, 0, 32)
        System.arraycopy(ct, 0, msg2, 32, ct.size)
        return msg2 to transport
    }
}

interface SendspinIdentityStore {
    val staticPrivateKey: ByteArray
    val staticPublicKey: ByteArray
    val clientId: String
    val pairingPsk: ByteArray
    val pairingToken: String
    fun getLongTermPsk(serverId: String): ByteArray?
    fun selectPsk(serverId: String, pskId: String, category: PskCategory): Pair<ByteArray, PskCategory>?
    fun saveLongTermPsk(serverId: String, psk: ByteArray)
    fun pairedServerCount(): Int
}

class InMemoryIdentityStore(
    override val staticPrivateKey: ByteArray = SendspinPrimitives.generateX25519KeyPair().first,
    override val pairingPsk: ByteArray = SendspinPrimitives.randomBytes(32),
) : SendspinIdentityStore {
    override val staticPublicKey: ByteArray = SendspinPrimitives.x25519PublicKey(staticPrivateKey)
    override val clientId: String = Base64Url.encode(staticPublicKey)
    override val pairingToken: String = SendspinPsk.formatPairingToken(staticPublicKey, pairingPsk)
    private val pairingPskId = SendspinPsk.derivePskId(pairingPsk)
    private val paired = LinkedHashMap<String, ByteArray>()

    @Synchronized
    override fun getLongTermPsk(serverId: String): ByteArray? = paired[serverId]?.copyOf()

    @Synchronized
    override fun selectPsk(serverId: String, pskId: String, category: PskCategory): Pair<ByteArray, PskCategory>? {
        return when (category) {
            PskCategory.SENTINEL -> {
                if (pskId == SendspinPsk.SENTINEL_PSK_ID) SendspinPsk.SENTINEL_PSK to PskCategory.SENTINEL else null
            }
            PskCategory.PAIRING -> {
                if (pskId == pairingPskId) pairingPsk.copyOf() to PskCategory.PAIRING else null
            }
            PskCategory.LONG_TERM -> {
                val lt = paired[serverId]
                if (lt != null && SendspinPsk.derivePskId(lt) == pskId) lt.copyOf() to PskCategory.LONG_TERM else null
            }
        }
    }

    @Synchronized
    override fun saveLongTermPsk(serverId: String, psk: ByteArray) {
        paired.remove(serverId)
        paired[serverId] = psk.copyOf(32)
        while (paired.size > 16) {
            val oldest = paired.entries.iterator().next().key
            paired.remove(oldest)
        }
    }

    @Synchronized
    override fun pairedServerCount(): Int = paired.size
}

class PrefsIdentityStore(private val prefs: SharedPreferences) : SendspinIdentityStore {
    override val staticPrivateKey: ByteArray
    override val staticPublicKey: ByteArray
    override val clientId: String
    override val pairingPsk: ByteArray
    override val pairingToken: String
    private val pairingPskId: String
    private val paired = LinkedHashMap<String, ByteArray>()

    init {
        val privStr = prefs.getString("sendspin_static_priv", null)
        staticPrivateKey = if (!privStr.isNullOrBlank()) {
            Base64Url.decode(privStr)
        } else {
            val priv = SendspinPrimitives.generateX25519KeyPair().first
            prefs.edit().putString("sendspin_static_priv", Base64Url.encode(priv)).apply()
            priv
        }
        staticPublicKey = SendspinPrimitives.x25519PublicKey(staticPrivateKey)
        clientId = Base64Url.encode(staticPublicKey)

        val pairStr = prefs.getString("sendspin_pairing_psk", null)
        pairingPsk = if (!pairStr.isNullOrBlank()) {
            Base64Url.decode(pairStr)
        } else {
            val psk = SendspinPrimitives.randomBytes(32)
            prefs.edit().putString("sendspin_pairing_psk", Base64Url.encode(psk)).apply()
            psk
        }
        pairingToken = SendspinPsk.formatPairingToken(staticPublicKey, pairingPsk)
        pairingPskId = SendspinPsk.derivePskId(pairingPsk)

        val jsonStr = prefs.getString("sendspin_paired_servers", null)
        if (!jsonStr.isNullOrBlank()) {
            try {
                val obj = JSONObject(jsonStr)
                val keys = obj.keys()
                while (keys.hasNext()) {
                    val sid = keys.next()
                    val v = obj.optString(sid, "")
                    if (v.isNotBlank()) {
                        val b = Base64Url.decode(v)
                        if (b.size == 32) paired[sid] = b
                    }
                }
            } catch (_: Exception) {}
        }
    }

    @Synchronized
    override fun getLongTermPsk(serverId: String): ByteArray? = paired[serverId]?.copyOf()

    @Synchronized
    override fun selectPsk(serverId: String, pskId: String, category: PskCategory): Pair<ByteArray, PskCategory>? {
        return when (category) {
            PskCategory.SENTINEL -> {
                if (pskId == SendspinPsk.SENTINEL_PSK_ID) SendspinPsk.SENTINEL_PSK to PskCategory.SENTINEL else null
            }
            PskCategory.PAIRING -> {
                if (pskId == pairingPskId) pairingPsk.copyOf() to PskCategory.PAIRING else null
            }
            PskCategory.LONG_TERM -> {
                val lt = paired[serverId]
                if (lt != null && SendspinPsk.derivePskId(lt) == pskId) lt.copyOf() to PskCategory.LONG_TERM else null
            }
        }
    }

    @Synchronized
    override fun saveLongTermPsk(serverId: String, psk: ByteArray) {
        paired.remove(serverId)
        paired[serverId] = psk.copyOf(32)
        while (paired.size > 16) {
            val oldest = paired.entries.iterator().next().key
            paired.remove(oldest)
        }
        val obj = JSONObject()
        for ((k, v) in paired) {
            obj.put(k, Base64Url.encode(v))
        }
        prefs.edit().putString("sendspin_paired_servers", obj.toString()).apply()
    }

    @Synchronized
    override fun pairedServerCount(): Int = paired.size
}
