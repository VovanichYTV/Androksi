package com.androksi.core

import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.spec.SecretKeySpec

/** SHA-256 helper. */
internal fun sha256(vararg parts: ByteArray): ByteArray =
    MessageDigest.getInstance("SHA-256").run {
        for (p in parts) update(p)
        digest()
    }

/**
 * One provider-backed CTR stream per direction. Each byte passes through
 * Cipher.update once. Android can use its accelerated native AES here.
 * No doFinal between chunks: it would reset the stream position.
 */
class AesCtrStream(key: ByteArray, iv: ByteArray) {
    private val cipher = Cipher.getInstance("AES/CTR/NoPadding").apply {
        require(key.size == 32 && iv.size == 16)
        init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), javax.crypto.spec.IvParameterSpec(iv))
    }

    var pos: Long = 0L
        private set

    fun skip(n: Long) {
        require(n >= 0)
        var remaining = n
        val zeros = ByteArray(minOf(n, 4096L).toInt())
        while (remaining > 0) {
            val len = minOf(remaining, zeros.size.toLong()).toInt()
            cipher.update(zeros, 0, len)
            remaining -= len
        }
        pos += n
    }

    fun update(src: ByteArray): ByteArray = ByteArray(src.size).also { updateInto(src, it) }

    fun updateInto(src: ByteArray, dst: ByteArray, n: Int = src.size) {
        require(n in 0..minOf(src.size, dst.size))
        if (n == 0) return
        check(cipher.update(src, 0, n, dst, 0) == n) { "CTR provider buffered stream data" }
        pos += n
    }
}

/** Minimal Base64 (standard alphabet, with padding) — java.util.Base64 needs API 26. */
internal object B64 {
    private const val ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"

    fun encode(data: ByteArray): String {
        val sb = StringBuilder((data.size + 2) / 3 * 4)
        var i = 0
        while (i + 2 < data.size) {
            val n = (data[i].toInt() and 0xFF) shl 16 or ((data[i + 1].toInt() and 0xFF) shl 8) or (data[i + 2].toInt() and 0xFF)
            sb.append(ALPHABET[(n ushr 18) and 63]).append(ALPHABET[(n ushr 12) and 63])
                .append(ALPHABET[(n ushr 6) and 63]).append(ALPHABET[n and 63])
            i += 3
        }
        val rem = data.size - i
        if (rem == 1) {
            val n = (data[i].toInt() and 0xFF) shl 16
            sb.append(ALPHABET[(n ushr 18) and 63]).append(ALPHABET[(n ushr 12) and 63]).append("==")
        } else if (rem == 2) {
            val n = ((data[i].toInt() and 0xFF) shl 16) or ((data[i + 1].toInt() and 0xFF) shl 8)
            sb.append(ALPHABET[(n ushr 18) and 63]).append(ALPHABET[(n ushr 12) and 63])
                .append(ALPHABET[(n ushr 6) and 63]).append('=')
        }
        return sb.toString()
    }
}

internal fun generateSecretHex(rng: SecureRandom = SecureRandom()): String {
    val b = ByteArray(16)
    rng.nextBytes(b)
    return b.joinToString("") { "%02x".format(it) }
}

internal fun hexToBytes(hex: String): ByteArray? {
    if (hex.length % 2 != 0) return null
    val out = ByteArray(hex.length / 2)
    for (i in out.indices) {
        val hi = Character.digit(hex[2 * i], 16)
        val lo = Character.digit(hex[2 * i + 1], 16)
        if (hi < 0 || lo < 0) return null
        out[i] = ((hi shl 4) or lo).toByte()
    }
    return out
}