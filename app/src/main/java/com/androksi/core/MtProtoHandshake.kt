package com.androksi.core

import java.security.SecureRandom

/**
 * MTProto proxy handshake handling — a byte-for-byte port of the reference
 * implementation (Flowseal/tg-ws-proxy, proxy/tg_ws_proxy.py + proxy/utils.py).
 *
 * Client -> proxy first 64 bytes ("dd" mode):
 *   [0]      = random (the dd prefix belongs to the secret)
 *   [8:40]   = client temp prekey (AES-256 key material)
 *   [40:56]  = client temp IV
 *   [56:64]  = AES-CTR-encrypted tail: proto tag (4B) + DC index (2B LE, signed) + 2B pad
 *
 * The proxy decrypts the tail with AES-256-CTR(key = SHA256(prekey || secret), iv = IV)
 * to learn the target DC and transport proto, then opens a fresh connection to the DC
 * and sends its own 64-byte "relay init" built the same way.
 */
object MtProtoHandshake {

    const val HANDSHAKE_LEN = 64
    const val SKIP_LEN = 8
    const val PREKEY_LEN = 32
    const val IV_LEN = 16
    const val PROTO_TAG_POS = 56
    const val DC_IDX_POS = 60

    val PROTO_TAG_ABRIDGED = byteArrayOf(0xEF.toByte(), 0xEF.toByte(), 0xEF.toByte(), 0xEF.toByte())
    val PROTO_TAG_INTERMEDIATE = byteArrayOf(0xEE.toByte(), 0xEE.toByte(), 0xEE.toByte(), 0xEE.toByte())
    val PROTO_TAG_SECURE = byteArrayOf(0xDD.toByte(), 0xDD.toByte(), 0xDD.toByte(), 0xDD.toByte())

    private val VALID_PROTO_TAGS = setOf(
        PROTO_TAG_ABRIDGED.toList(),
        PROTO_TAG_INTERMEDIATE.toList(),
        PROTO_TAG_SECURE.toList(),
    )

    // First byte values that would be confused with other protocols by DPI.
    private const val RESERVED_FIRST_BYTE = 0xEF

    private val RESERVED_STARTS = listOf(
        "HEAD".toByteArray(Charsets.ISO_8859_1),
        "POST".toByteArray(Charsets.ISO_8859_1),
        "GET ".toByteArray(Charsets.ISO_8859_1),
        PROTO_TAG_INTERMEDIATE,
        PROTO_TAG_SECURE,
        byteArrayOf(0x16, 0x03, 0x01, 0x02), // TLS record
        "OPTI".toByteArray(Charsets.ISO_8859_1),
    )

    private val RESERVED_CONTINUE = byteArrayOf(0, 0, 0, 0)

    data class Parsed(
        val dc: Int,
        val isMedia: Boolean,
        val protoTag: ByteArray,
        /** handshake[8:56] — 48 bytes of client key material (prekey+IV). */
        val clientDecPrekeyIv: ByteArray,
    ) {
        override fun equals(other: Any?): Boolean = this === other
        override fun hashCode(): Int = 0
    }

    /** Parse a 64-byte client handshake. Returns null on wrong secret/proto. */
    fun parse(handshake: ByteArray, secret: ByteArray): Parsed? {
        if (handshake.size < HANDSHAKE_LEN) return null
        val decPrekey = handshake.copyOfRange(SKIP_LEN, SKIP_LEN + PREKEY_LEN)
        val decIv = handshake.copyOfRange(SKIP_LEN + PREKEY_LEN, SKIP_LEN + PREKEY_LEN + IV_LEN)

        val decKey = sha256(decPrekey, secret)
        val decryptor = AesCtrStream(decKey, decIv)
        val decrypted = decryptor.update(handshake)

        val protoTag = decrypted.copyOfRange(PROTO_TAG_POS, PROTO_TAG_POS + 4)
        if (protoTag.toList() !in VALID_PROTO_TAGS) return null

        val dcIdxRaw = ((decrypted[DC_IDX_POS + 1].toInt() and 0xFF) shl 8) or
            (decrypted[DC_IDX_POS].toInt() and 0xFF)
        val dcIdxSigned = dcIdxRaw.toShort().toInt()
        val dc = if (dcIdxSigned < 0) -dcIdxSigned else dcIdxSigned
        if (dc <= 0 || dc > 100000) return null

        return Parsed(
            dc = dc,
            isMedia = dcIdxSigned < 0,
            protoTag = protoTag,
            clientDecPrekeyIv = handshake.copyOfRange(SKIP_LEN, SKIP_LEN + PREKEY_LEN + IV_LEN),
        )
    }

    /** True when the first bytes look like an HTTP request (browser probing the port). */
    fun looksLikeHttp(firstBytes: ByteArray): Boolean {
        if (firstBytes.size < 4) return false
        val s4 = String(firstBytes, 0, 4, Charsets.ISO_8859_1)
        return s4 == "GET " || s4 == "POST" || s4 == "HEAD" || s4 == "OPTI"
    }

    /**
     * Build the 64-byte relay-init packet sent to the Telegram DC.
     * Mirrors _generate_relay_init(): random key material with DPI-safe
     * constraints, tail carrying proto tag + signed DC index.
     */
    fun generateRelayInit(
        protoTag: ByteArray, dcIdxSigned: Int,
        rng: SecureRandom = SecureRandom(), clientSecret: ByteArray? = null,
    ): ByteArray {
        val rnd = ByteArray(HANDSHAKE_LEN)
        while (true) {
            rng.nextBytes(rnd)
            if (rnd[0].toInt() and 0xFF == RESERVED_FIRST_BYTE) continue
            if (RESERVED_STARTS.any { startsWith(rnd, it) }) continue
            if (startsWith(rnd, RESERVED_CONTINUE, 4)) continue
            break
        }

        val encKey = rnd.copyOfRange(SKIP_LEN, SKIP_LEN + PREKEY_LEN)
        val encIv = rnd.copyOfRange(SKIP_LEN + PREKEY_LEN, SKIP_LEN + PREKEY_LEN + IV_LEN)
        val encryptor = AesCtrStream(if (clientSecret == null) encKey else sha256(encKey, clientSecret), encIv)

        val dcBytes = littleEndianInt16(dcIdxSigned)
        val tailPlain = ByteArray(8)
        System.arraycopy(protoTag, 0, tailPlain, 0, 4)
        System.arraycopy(dcBytes, 0, tailPlain, 4, 2)
        val pad = ByteArray(2)
        rng.nextBytes(pad)
        System.arraycopy(pad, 0, tailPlain, 6, 2)

        encryptor.skip(PROTO_TAG_POS.toLong())
        encryptor.update(tailPlain).copyInto(rnd, PROTO_TAG_POS)
        return rnd
    }

    private fun startsWith(data: ByteArray, prefix: ByteArray, offset: Int = 0): Boolean {
        if (data.size < offset + prefix.size) return false
        for (i in prefix.indices) {
            if (data[offset + i] != prefix[i]) return false
        }
        return true
    }

    fun littleEndianInt16(value: Int): ByteArray =
        byteArrayOf((value and 0xFF).toByte(), ((value ushr 8) and 0xFF).toByte())

    fun readInt16Le(data: ByteArray, at: Int): Int =
        ((data[at + 1].toInt() and 0xFF) shl 8) or (data[at].toInt() and 0xFF)
}

/**
 * The four AES-CTR streams used by the bridge, mirroring _build_crypto_ctx():
 *  - cltDec: decrypt client -> proxy   (key = SHA256(prekey || secret), skip 64)
 *  - cltEnc: encrypt proxy -> client   (key = SHA256(reversed(prekey_iv) || secret))
 *  - tgEnc:  encrypt proxy -> telegram (raw relay-init key material, skip 64)
 *  - tgDec:  decrypt telegram -> proxy (reversed relay-init key material)
 */
class CryptoCtx(clientDecPrekeyIv: ByteArray, secret: ByteArray, relayInit: ByteArray) {

    private fun reversed48(src: ByteArray, from: Int): ByteArray =
        src.copyOfRange(from, from + 48).reversedArray()

    val cltDec: AesCtrStream
    val cltEnc: AesCtrStream
    val tgEnc: AesCtrStream
    val tgDec: AesCtrStream

    init {
        require(clientDecPrekeyIv.size == 48)
        require(relayInit.size == 64)

        val cltDecKey = sha256(clientDecPrekeyIv.copyOfRange(0, 32), secret)
        cltDec = AesCtrStream(cltDecKey, clientDecPrekeyIv.copyOfRange(32, 48))
        cltDec.skip(64) // past the client handshake

        val cltRev = clientDecPrekeyIv.reversedArray()
        val cltEncKey = sha256(cltRev.copyOfRange(0, 32), secret)
        cltEnc = AesCtrStream(cltEncKey, cltRev.copyOfRange(32, 48))

        val tgEncKey = relayInit.copyOfRange(8, 40)
        val tgEncIv = relayInit.copyOfRange(40, 56)
        tgEnc = AesCtrStream(tgEncKey, tgEncIv)
        tgEnc.skip(64) // past the relay init we send to the DC

        val tgRev = reversed48(relayInit, 8)
        tgDec = AesCtrStream(tgRev.copyOfRange(0, 32), tgRev.copyOfRange(32, 48))
    }
}