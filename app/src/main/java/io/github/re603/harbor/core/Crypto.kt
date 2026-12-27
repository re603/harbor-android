package io.github.re603.harbor.core

import java.math.BigInteger
import java.security.AlgorithmParameters
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.PublicKey
import java.security.SecureRandom
import java.security.interfaces.ECPublicKey
import java.security.spec.ECFieldFp
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECParameterSpec
import java.security.spec.ECPoint
import java.security.spec.ECPublicKeySpec
import java.util.Base64
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/** The cryptographic building blocks of the Harbor protocol. Plain JVM code. */
object Crypto {
    private val random = SecureRandom()

    fun randomBytes(n: Int) = ByteArray(n).also { random.nextBytes(it) }

    fun randomId(): String = randomBytes(16).joinToString("") { "%02x".format(it) }

    fun isId(s: String) = s.length == 32 && s.all { it in '0'..'9' || it in 'a'..'f' }

    fun sha256(vararg parts: ByteArray): ByteArray {
        val md = MessageDigest.getInstance("SHA-256")
        for (p in parts) md.update(p)
        return md.digest()
    }

    fun hmac(key: ByteArray, vararg parts: ByteArray): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        for (p in parts) mac.update(p)
        return mac.doFinal()
    }

    /** HKDF-SHA256, output up to 32 bytes. */
    fun hkdf(ikm: ByteArray, salt: ByteArray, info: ByteArray): ByteArray {
        val prk = hmac(salt, ikm)
        return hmac(prk, info, byteArrayOf(1))
    }

    fun same(a: ByteArray, b: ByteArray) = MessageDigest.isEqual(a, b)

    fun b64(b: ByteArray): String = Base64.getEncoder().encodeToString(b)

    fun unb64(s: String): ByteArray = Base64.getDecoder().decode(s)

    fun utf8(s: String) = s.toByteArray(Charsets.UTF_8)

    /** Big-endian, unsigned, left-padded with zeros. */
    fun fixed(x: BigInteger, len: Int): ByteArray {
        val raw = x.toByteArray()
        val out = ByteArray(len)
        val start = if (raw.size > len) raw.size - len else 0
        val n = raw.size - start
        System.arraycopy(raw, start, out, len - n, n)
        return out
    }

    // ---- Pairing ----

    /** The long-term secret of a pair, made from the one-time key exchange at pairing. */
    fun pairSecret(pcId: String, phoneId: String, ephPc: ByteArray, ephPhone: ByteArray, shared: ByteArray): ByteArray =
        hkdf(shared, utf8("harbor-pair-v2"), utf8(pcId) + utf8(phoneId) + ephPc + ephPhone)

    /** What the PC sends to show it arrived at the same secret. */
    fun pairMac(psk: ByteArray): ByteArray = hmac(psk, utf8("paired"))

    // ---- P-256 key exchange and sessions ----

    private val ecSpec: ECParameterSpec by lazy {
        AlgorithmParameters.getInstance("EC").run {
            init(ECGenParameterSpec("secp256r1"))
            getParameterSpec(ECParameterSpec::class.java)
        }
    }

    fun ecGenerate(): KeyPair =
        KeyPairGenerator.getInstance("EC").run {
            initialize(ECGenParameterSpec("secp256r1"), random)
            generateKeyPair()
        }

    /** 0x04 || X || Y */
    fun ecPublicBytes(key: PublicKey): ByteArray {
        val w = (key as ECPublicKey).w
        val out = ByteArray(65)
        out[0] = 4
        fixed(w.affineX, 32).copyInto(out, 1)
        fixed(w.affineY, 32).copyInto(out, 33)
        return out
    }

    fun ecPublicFromBytes(b: ByteArray): PublicKey {
        require(b.size == 65 && b[0] == 4.toByte()) { "bad public key" }
        val x = BigInteger(1, b.copyOfRange(1, 33))
        val y = BigInteger(1, b.copyOfRange(33, 65))
        val curve = ecSpec.curve
        val p = (curve.field as ECFieldFp).p
        require(x < p && y < p) { "bad public key" }
        val left = y.multiply(y).mod(p)
        val right = x.multiply(x).multiply(x).add(curve.a.multiply(x)).add(curve.b).mod(p)
        require(left == right) { "bad public key" }
        return KeyFactory.getInstance("EC").generatePublic(ECPublicKeySpec(ECPoint(x, y), ecSpec))
    }

    fun ecdh(mine: PrivateKey, theirs: PublicKey): ByteArray =
        KeyAgreement.getInstance("ECDH").run {
            init(mine)
            doPhase(theirs, true)
            generateSecret()
        }

    class SessionKeys(val th: ByteArray, val ackMac: ByteArray, val pcKey: ByteArray, val phoneKey: ByteArray)

    fun sessionKeys(
        psk: ByteArray, pcId: String, phoneId: String,
        nonceA: ByteArray, nonceB: ByteArray, ephA: ByteArray, ephB: ByteArray, shared: ByteArray,
    ): SessionKeys {
        val th = sha256(utf8("harbor-session-v1"), utf8(pcId), utf8(phoneId), nonceA, nonceB, ephA, ephB)
        return SessionKeys(
            th = th,
            ackMac = hmac(psk, utf8("ack"), th),
            pcKey = hkdf(shared, psk, utf8("pc") + th),
            phoneKey = hkdf(shared, psk, utf8("phone") + th),
        )
    }
}
