package com.androksi.core

import org.junit.Assert.assertArrayEquals
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.security.SecureRandom

/**
 * Alignment regression checks for [AesCtrStream]: CTR keystream depends only
 * on the byte position, so encrypting a stream in arbitrary chunks must equal
 * a single-shot encryption of the same stream. The bridge feeds the cipher in
 * many small chunks; a counter off-by-one at block boundaries would desync
 * every real session while single-shot tests stay green.
 */
class AesCtrAlignmentTest {

    private val rng = SecureRandom()
    private fun rnd(n: Int) = ByteArray(n).also { rng.nextBytes(it) }

    @Test
    fun chunkedEncryptionEqualsSingleShot() {
        val key = rnd(32)
        val iv = rnd(16)
        val plain = rnd(5000)
        val sizes = intArrayOf(1, 2, 3, 7, 15, 16, 17, 31, 32, 33, 64, 100, 255, 1024)

        val single = AesCtrStream(key, iv).update(plain)

        for (round in 0 until 5) {
            val stream = AesCtrStream(key, iv)
            val out = ByteArrayOutputStream()
            var off = 0
            while (off < plain.size) {
                val n = sizes[(off * 7 + round * 13 + 3) % sizes.size]
                val take = minOf(n, plain.size - off)
                out.write(stream.update(plain.copyOfRange(off, off + take)))
                off += take
            }
            assertArrayEquals("chunked != single-shot at round $round", single, out.toByteArray())
        }
    }

    @Test
    fun chunkedEqualsSingleShotAfterSkip() {
        val key = rnd(32)
        val iv = rnd(16)
        val skip = 64L
        val plain = rnd(3000)
        val stream = AesCtrStream(key, iv)
        stream.skip(skip)
        val single = stream.update(plain)

        val stream2 = AesCtrStream(key, iv)
        stream2.skip(skip)
        val out = ByteArrayOutputStream()
        var off = 0
        val sizes = intArrayOf(1, 5, 16, 17, 48, 64, 65)
        while (off < plain.size) {
            val n = sizes[(off * 3 + 1) % sizes.size]
            val take = minOf(n, plain.size - off)
            out.write(stream2.update(plain.copyOfRange(off, off + take)))
            off += take
        }
        assertArrayEquals(single, out.toByteArray())
    }

    /**
     * Cross-implementation check against the standard JCE CTR mode
     * (AES/CTR/NoPadding with a full 128-bit IV) — an independent,
     * standards-track implementation. The Python reference (cryptography
     * lib) implements the same standard CTR definition, so matching JCE
     * means matching the reference too.
     */
    @Test
    fun matchesStandardJceCtr() {
        val key = rnd(32)
        val iv = rnd(16)
        val plain = rnd(4096)

        val jce = javax.crypto.Cipher.getInstance("AES/CTR/NoPadding").apply {
            init(
                javax.crypto.Cipher.ENCRYPT_MODE,
                javax.crypto.spec.SecretKeySpec(key, "AES"),
                javax.crypto.spec.IvParameterSpec(iv),
            )
        }
        val expected = jce.doFinal(plain)

        val ours = AesCtrStream(key, iv).update(plain)
        assertArrayEquals("single-shot != JCE CTR", expected, ours)

        // chunked (as the bridge feeds it) must also match JCE
        val stream = AesCtrStream(key, iv)
        val out = ByteArrayOutputStream()
        var off = 0
        val sizes = intArrayOf(1, 7, 16, 17, 63, 64, 65, 512)
        while (off < plain.size) {
            val n = sizes[(off * 5 + 2) % sizes.size]
            val take = minOf(n, plain.size - off)
            out.write(stream.update(plain.copyOfRange(off, off + take)))
            off += take
        }
        assertArrayEquals("chunked != JCE CTR", expected, out.toByteArray())

        // skip(64) fast-forward (bridge: cltDec/tgEnc skip the handshake)
        // must equal encrypting 64 zero bytes first, then the payload.
        val skipStream = AesCtrStream(key, iv)
        skipStream.skip(64)
        val viaSkip = skipStream.update(plain)
        val viaZeros = AesCtrStream(key, iv).run {
            update(ByteArray(64))
            update(plain)
        }
        assertArrayEquals("skip(64) != encrypting 64 zero bytes first", viaZeros, viaSkip)
    }
}