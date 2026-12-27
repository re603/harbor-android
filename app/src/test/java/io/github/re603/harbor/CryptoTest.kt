package io.github.re603.harbor

import io.github.re603.harbor.core.Crypto
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.math.BigInteger
import java.security.AlgorithmParameters
import java.security.KeyFactory
import java.security.spec.ECFieldFp
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECParameterSpec
import java.security.spec.ECPrivateKeySpec

class CryptoTest {
    private fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it) }

    private val spec: ECParameterSpec = AlgorithmParameters.getInstance("EC").run {
        init(ECGenParameterSpec("secp256r1"))
        getParameterSpec(ECParameterSpec::class.java)
    }

    /** d·G by plain double-and-add; only needed to turn the example's private keys into public ones. */
    private fun publicOf(d: BigInteger): ByteArray {
        val p = (spec.curve.field as ECFieldFp).p
        val a = spec.curve.a
        fun add(p1: Pair<BigInteger, BigInteger>?, p2: Pair<BigInteger, BigInteger>?): Pair<BigInteger, BigInteger>? {
            if (p1 == null) return p2
            if (p2 == null) return p1
            val (x1, y1) = p1
            val (x2, y2) = p2
            val l = if (x1 == x2) {
                if ((y1 + y2).mod(p).signum() == 0) return null
                (x1 * x1 * BigInteger.valueOf(3) + a) * (y1 * BigInteger.TWO).modInverse(p)
            } else {
                (y2 - y1) * (x2 - x1).modInverse(p)
            }.mod(p)
            val x3 = (l * l - x1 - x2).mod(p)
            return x3 to (l * (x1 - x3) - y1).mod(p)
        }
        var result: Pair<BigInteger, BigInteger>? = null
        var base: Pair<BigInteger, BigInteger>? = spec.generator.affineX to spec.generator.affineY
        for (i in 0 until d.bitLength()) {
            if (d.testBit(i)) result = add(result, base)
            base = add(base, base)
        }
        val (x, y) = result!!
        return byteArrayOf(4) + Crypto.fixed(x, 32) + Crypto.fixed(y, 32)
    }

    /** The worked example from the protocol description. */
    @Test
    fun pairingExample() {
        val pcId = "00112233445566778899aabbccddeeff"
        val phoneId = "ffeeddccbbaa99887766554433221100"
        val dPc = BigInteger(1, ByteArray(32) { (it + 1).toByte() })
        val dPhone = BigInteger(1, ByteArray(32) { (it + 101).toByte() })
        val ephPc = publicOf(dPc)
        val ephPhone = publicOf(dPhone)
        val factory = KeyFactory.getInstance("EC")
        val pcShared = Crypto.ecdh(factory.generatePrivate(ECPrivateKeySpec(dPc, spec)), Crypto.ecPublicFromBytes(ephPhone))
        val phoneShared = Crypto.ecdh(factory.generatePrivate(ECPrivateKeySpec(dPhone, spec)), Crypto.ecPublicFromBytes(ephPc))
        assertEquals(hex(pcShared), hex(phoneShared))
        val psk = Crypto.pairSecret(pcId, phoneId, ephPc, ephPhone, phoneShared)
        assertEquals("b3c7bd36d41a867c6370d089e8be9bd08d649d9de3dedbd34a8900498b0582da", hex(psk))
        assertEquals("55e3f0b36e0cef1bd572e04228f52d5bf390777e75dd207fd57d9dbb1cb03bcf", hex(Crypto.pairMac(psk)))
    }

    @Test
    fun hkdfMatchesRfc5869() {
        // RFC 5869 test case 1, first 32 bytes of the output.
        val ikm = ByteArray(22) { 0x0b }
        val salt = ByteArray(13) { it.toByte() }
        val info = ByteArray(10) { (0xf0 + it).toByte() }
        assertEquals(
            "3cb25f25faacd57a90434f64d0362f2a2d2d0a90cf1a5a4c5db02d56ecc4c5bf",
            hex(Crypto.hkdf(ikm, salt, info)),
        )
    }

    @Test
    fun ecdhAgreesAndRejectsBadPoints() {
        val k1 = Crypto.ecGenerate()
        val k2 = Crypto.ecGenerate()
        val p1 = Crypto.ecPublicBytes(k1.public)
        val p2 = Crypto.ecPublicBytes(k2.public)
        assertEquals(65, p1.size)
        val s1 = Crypto.ecdh(k1.private, Crypto.ecPublicFromBytes(p2))
        val s2 = Crypto.ecdh(k2.private, Crypto.ecPublicFromBytes(p1))
        assertEquals(32, s1.size)
        assertEquals(hex(s1), hex(s2))
        val bad = p1.clone().also { it[40] = (it[40] + 1).toByte() }
        val refused = runCatching { Crypto.ecPublicFromBytes(bad) }.isFailure
        assertTrue(refused)
    }

    @Test
    fun fixedWidthEncoding() {
        assertEquals("0001", hex(Crypto.fixed(BigInteger.ONE, 2)))
        assertEquals("ff00", hex(Crypto.fixed(BigInteger("65280"), 2)))
    }
}
