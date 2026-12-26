package com.androksi.core

import java.io.ByteArrayOutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.security.SecureRandom
import java.util.Arrays
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Fake TLS ("ee" secret) support — a byte-faithful port of
 * Flowseal/tg-ws-proxy `proxy/fake_tls.py` + the `_read_client_init`
 * Fake TLS branch of `proxy/tg_ws_proxy.py`.
 *
 * Protocol overview (server side):
 *  1. The client opens a TCP connection and sends a TLS record whose first
 *     byte is 0x16 (handshake). Inside, the ClientHello carries an
 *     HMAC-SHA256(secret, record-with-zeroed-random) tag in its 32-byte
 *     "random" field: the first 28 bytes are the tag, the last 4 XOR a
 *     little-endian creation timestamp.
 *  2. The proxy verifies the HMAC and the timestamp (+-120s), refuses
 *     replays (see [ReplayCache]) and answers with a fixed flight:
 *     ServerHello + ChangeCipherSpec + one ApplicationData record, whose
 *     server_random field is HMAC(secret, client_random || flight).
 *  3. The client then carries the ordinary MTProto obfuscated handshake —
 *     and all subsequent session traffic — inside fake TLS ApplicationData
 *     records. [FakeTlsChannel] unwraps/wraps those records.
 *  4. Anything that fails verification (wrong secret, replay, a real TLS
 *     client) is relayed raw to the masking domain's :443, so an active
 *     prober sees the real site instead of a proxy.
 *
 * The ee link shown to the user is `ee` + 16-byte secret (hex) + masking
 * domain (ascii hex) — exactly what Telegram clients expect.
 */
object FakeTls {

    // ---- TLS record types / versions ------------------------------------
    const val RECORD_HANDSHAKE = 0x16
    const val RECORD_CCS = 0x14
    const val RECORD_APPDATA = 0x17

    // ---- ClientHello layout (record header + handshake header + random) --
    const val CLIENT_RANDOM_OFFSET = 11
    const val CLIENT_RANDOM_LEN = 32
    const val SESSION_ID_OFFSET = 44
    const val SESSION_ID_LEN = 32

    /** ClientHello timestamps must be within this many seconds of "now". */
    const val TIMESTAMP_TOLERANCE_S = 120L

    /** Bounds for the single ApplicationData record that follows the CCS. */
    const val APPDATA_MIN = 64
    const val APPDATA_MAX = 16384

    /**
     * Without a site profile stay near the 64-byte record telemt passed DPI
     * with, far from the 1900-2100 bytes of the classic MTProxy answer.
     */
    private val FALLBACK_APPDATA_RANGE = APPDATA_MIN..160

    // ---- TLS extensions / key share groups ------------------------------
    const val EXT_SERVER_NAME = 0x0000
    const val EXT_SUPPORTED_VERSIONS = 0x002b
    const val EXT_KEY_SHARE = 0x0033

    const val GROUP_X25519 = 0x001d
    const val GROUP_X25519_MLKEM768 = 0x11ec
    const val X25519_KEY_LEN = 32
    const val MLKEM768_CLIENT_SHARE_LEN = 1216
    const val MLKEM768_CIPHERTEXT_LEN = 1088

    /** TLS 1.3 suites in the order a typical server picks them. */
    private val CIPHER_PREFERENCE = intArrayOf(0x1301, 0x1303, 0x1302)

    /** ChangeCipherSpec frame: type + version 0x0303 + len 1 + byte 0x01. */
    val CCS_FRAME = byteArrayOf(0x14, 0x03, 0x03, 0x00, 0x01, 0x01)

    /** server_random field position inside the ServerHello record. */
    private const val SH_RANDOM_OFF = 11

    /**
     * A ClientHello passes the timestamp check on either side of its creation
     * (plus a second because the check truncates the clock); remembering its
     * random this long refuses any replay.
     */
    const val REPLAY_WINDOW_S = 2 * TIMESTAMP_TOLERANCE_S + 1

    /**
     * Only hellos that passed the HMAC check with the secret are stored, so
     * without the secret nobody can flood the cache to evict an entry early.
     */
    const val REPLAY_CACHE_SIZE = 65536

    private val rng = SecureRandom()

    // ------------------------------------------------------- profile state

    @Volatile
    var profiledAppdataLen: Int? = null
        private set

    /** Set once at startup from the masking site's real first-flight size. */
    fun setProfiledAppdataLen(length: Int?) {
        profiledAppdataLen = length?.let { it.coerceIn(APPDATA_MIN, APPDATA_MAX) }
    }

    // ---------------------------------------------------------- HMAC utils

    fun hmacSha256(key: ByteArray, data: ByteArray): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        return mac.doFinal(data)
    }

    /** Constant-time comparison of [len] bytes (mirrors hmac.compare_digest). */
    private fun constantTimeEquals(a: ByteArray, aOff: Int, b: ByteArray, bOff: Int, len: Int): Boolean {
        var diff = 0
        for (i in 0 until len) {
            diff = diff or (a[aOff + i].toInt() xor b[bOff + i].toInt())
        }
        return diff == 0
    }

    // ------------------------------------------------- ClientHello parsing

    data class ClientHelloResult(
        val clientRandom: ByteArray,
        val sessionId: ByteArray,
        val timestamp: Long,
    ) {
        override fun equals(other: Any?): Boolean = this === other
        override fun hashCode(): Int = 0
    }

    /**
     * Offered cipher suites and key_share groups, extracted best-effort; a
     * malformed hello yields empty info so the caller falls back to the plain
     * X25519 / TLS_AES_128_GCM_SHA256 answer.
     */
    data class ClientHelloInfo(
        val cipherSuites: Set<Int> = emptySet(),
        val keyShares: Map<Int, Int> = emptyMap(),
    )

    /**
     * Verify a received ClientHello record. Returns null on wrong secret,
     * stale timestamp, malformed record or non-ClientHello content.
     */
    fun verifyClientHello(data: ByteArray, secret: ByteArray): ClientHelloResult? {
        val n = data.size
        // 5 (record hdr) + 6 (hs type+len+version) + 32 (random) = 43
        if (n < 43) return null
        if (data[0].toInt() and 0xFF != RECORD_HANDSHAKE) return null
        if (data[5].toInt() != 0x01) return null

        val clientRandom = data.copyOfRange(CLIENT_RANDOM_OFFSET, CLIENT_RANDOM_OFFSET + CLIENT_RANDOM_LEN)

        val zeroed = data.copyOf()
        Arrays.fill(zeroed, CLIENT_RANDOM_OFFSET, CLIENT_RANDOM_OFFSET + CLIENT_RANDOM_LEN, 0.toByte())

        val expected = hmacSha256(secret, zeroed)

        // The first 28 bytes of the random are the HMAC tag.
        if (!constantTimeEquals(expected, 0, clientRandom, 0, 28)) return null

        // The last 4 bytes XOR a little-endian creation timestamp.
        var timestamp = 0L
        for (i in 0 until 4) {
            val b = (clientRandom[28 + i].toInt() and 0xFF) xor (expected[28 + i].toInt() and 0xFF)
            timestamp = timestamp or (b.toLong() shl (8 * i))
        }

        val now = System.currentTimeMillis() / 1000
        if (kotlin.math.abs(now - timestamp) > TIMESTAMP_TOLERANCE_S) return null

        val sessionId = if (n >= SESSION_ID_OFFSET + SESSION_ID_LEN && data[43].toInt() == 0x20) {
            data.copyOfRange(SESSION_ID_OFFSET, SESSION_ID_OFFSET + SESSION_ID_LEN)
        } else {
            ByteArray(SESSION_ID_LEN)
        }
        return ClientHelloResult(clientRandom, sessionId, timestamp)
    }

    private fun readU16Be(data: ByteArray, at: Int): Int {
        if (at < 0 || at + 2 > data.size) throw IndexOutOfBoundsException("truncated ClientHello")
        return ((data[at].toInt() and 0xFF) shl 8) or (data[at + 1].toInt() and 0xFF)
    }

    /** Extract offered cipher suites and key_share groups from a ClientHello. */
    fun parseClientHello(data: ByteArray): ClientHelloInfo {
        return try {
            var pos = 5 + 4 + 2 + CLIENT_RANDOM_LEN // record hdr + hs hdr + version + random
            pos += 1 + (data[pos].toInt() and 0xFF) // session id

            val suitesLen = readU16Be(data, pos)
            pos += 2
            val suitesEnd = pos + suitesLen
            if (suitesEnd > data.size) return ClientHelloInfo()
            val suites = HashSet<Int>()
            var off = pos
            while (off + 1 < suitesEnd) {
                suites.add(readU16Be(data, off))
                off += 2
            }
            pos = suitesEnd

            pos += 1 + (data[pos].toInt() and 0xFF) // compression methods

            val extTotal = readU16Be(data, pos)
            pos += 2
            val extEnd = minOf(pos + extTotal, data.size)
            val keyShares = HashMap<Int, Int>()
            while (pos + 4 <= extEnd) {
                val extType = readU16Be(data, pos)
                val extLen = readU16Be(data, pos + 2)
                pos += 4
                if (extType == EXT_KEY_SHARE && pos + 2 <= extEnd) {
                    val sharesEnd = minOf(pos + 2 + readU16Be(data, pos), extEnd)
                    var sOff = pos + 2
                    while (sOff + 4 <= sharesEnd) {
                        val group = readU16Be(data, sOff)
                        val keyLen = readU16Be(data, sOff + 2)
                        sOff += 4 + keyLen
                        if (sOff <= sharesEnd && !keyShares.containsKey(group)) {
                            keyShares[group] = keyLen
                        }
                    }
                }
                pos += extLen
            }
            ClientHelloInfo(suites, keyShares)
        } catch (_: IndexOutOfBoundsException) {
            ClientHelloInfo()
        }
    }

    // --------------------------------------------------- ServerHello build

    private fun selectCipher(info: ClientHelloInfo): Int {
        for (suite in CIPHER_PREFERENCE) {
            if (suite in info.cipherSuites) return suite
        }
        return CIPHER_PREFERENCE[0]
    }

    /**
     * Reference behaviour for the (fake) X25519 public key: a random
     * field-element-shaped key with the top bit clear. The ee client never
     * derives keys from it — it only verifies the flight HMAC — so a real
     * key exchange is not needed (mirrors the Python fallback path).
     */
    private fun x25519PublicKey(random: SecureRandom): ByteArray {
        val key = ByteArray(X25519_KEY_LEN)
        random.nextBytes(key)
        key[X25519_KEY_LEN - 1] = (key[X25519_KEY_LEN - 1].toInt() and 0x7f).toByte()
        return key
    }

    private fun appdataLen(random: SecureRandom): Int {
        profiledAppdataLen?.let { return it }
        val range = FALLBACK_APPDATA_RANGE
        return range.first + random.nextInt(range.last - range.first + 1)
    }

    private fun u16(v: Int): ByteArray =
        byteArrayOf(((v shr 8) and 0xFF).toByte(), (v and 0xFF).toByte())

    private fun u24be(v: Int): ByteArray =
        byteArrayOf(((v shr 16) and 0xFF).toByte(), ((v shr 8) and 0xFF).toByte(), (v and 0xFF).toByte())

    /**
     * ServerHello + CCS + one ApplicationData record.
     *
     * Telegram clients parse exactly these three records and check the HMAC
     * over all of them, so the shape must stay fixed while sizes may vary.
     */
    fun buildServerHello(
        secret: ByteArray,
        clientRandom: ByteArray,
        sessionId: ByteArray,
        info: ClientHelloInfo = ClientHelloInfo(),
        random: SecureRandom = rng,
    ): ByteArray {
        // Mirror the hybrid post-quantum group when the client offers it, as
        // current browsers and servers do; the client never derives keys.
        val group: Int
        val keyExchange: ByteArray
        if (info.keyShares[GROUP_X25519_MLKEM768] == MLKEM768_CLIENT_SHARE_LEN) {
            group = GROUP_X25519_MLKEM768
            val pq = ByteArray(MLKEM768_CIPHERTEXT_LEN)
            random.nextBytes(pq)
            keyExchange = pq + x25519PublicKey(random)
        } else {
            group = GROUP_X25519
            keyExchange = x25519PublicKey(random)
        }

        val extensions = ByteArrayOutputStream().apply {
            // supported_versions: type, len=2, value 0x0304 (TLS 1.3)
            write(u16(EXT_SUPPORTED_VERSIONS))
            write(u16(2))
            write(byteArrayOf(0x03, 0x04))
            // key_share: type, len=4+kx, group, kx length, kx bytes
            write(u16(EXT_KEY_SHARE))
            write(u16(4 + keyExchange.size))
            write(u16(group))
            write(u16(keyExchange.size))
            write(keyExchange)
        }.toByteArray()

        val cipher = selectCipher(info)
        val body = ByteArrayOutputStream().apply {
            write(byteArrayOf(0x03, 0x03))   // legacy_version (TLS 1.2 shape)
            write(ByteArray(32))              // server_random placeholder, patched after HMAC
            write(sessionId.size)             // session id length byte
            write(sessionId)
            write(u16(cipher))
            write(0x00)                       // no compression
            write(u16(extensions.size))
            write(extensions)
        }.toByteArray()

        val message = ByteArrayOutputStream().apply {
            write(0x02)                       // handshake type: ServerHello
            write(u24be(body.size))
            write(body)
        }.toByteArray()

        val serverHello = ByteArrayOutputStream().apply {
            write(RECORD_HANDSHAKE)
            write(byteArrayOf(0x03, 0x03))
            write(u16(message.size))
            write(message)
        }.toByteArray()

        val appdataLen = appdataLen(random)
        val appdata = ByteArray(appdataLen)
        random.nextBytes(appdata)
        val appRecord = ByteArrayOutputStream().apply {
            write(RECORD_APPDATA)
            write(byteArrayOf(0x03, 0x03))
            write(u16(appdataLen))
            write(appdata)
        }.toByteArray()

        val response = serverHello + CCS_FRAME + appRecord

        // server_random = HMAC(secret, client_random || whole flight)
        val serverRandom = hmacSha256(secret, clientRandom + response)
        val result = response.copyOf()
        System.arraycopy(serverRandom, 0, result, SH_RANDOM_OFF, 32)
        return result
    }

    // ------------------------------------------------------ record wrapping

    /** Wrap [data] in ApplicationData TLS records (chunked at the record limit). */
    fun wrapTlsRecord(data: ByteArray): ByteArray {
        if (data.isEmpty()) return ByteArray(0)
        val out = ByteArrayOutputStream(data.size + (data.size + APPDATA_MAX - 1) / APPDATA_MAX * 5)
        var offset = 0
        while (offset < data.size) {
            val chunkLen = minOf(APPDATA_MAX, data.size - offset)
            out.write(RECORD_APPDATA)
            out.write(byteArrayOf(0x03, 0x03))
            out.write(u16(chunkLen))
            out.write(data, offset, chunkLen)
            offset += chunkLen
        }
        return out.toByteArray()
    }

    /**
     * Length of the first ApplicationData record in a server's first flight.
     * Returns null while more data is needed, 0 if the flight cannot contain
     * one (alert, TLS 1.2 handshake, garbage).
     */
    fun firstAppdataRecordLen(data: ByteArray): Int? {
        var pos = 0
        while (pos + 5 <= data.size) {
            val rtype = data[pos].toInt() and 0xFF
            val recLen = ((data[pos + 3].toInt() and 0xFF) shl 8) or (data[pos + 4].toInt() and 0xFF)
            if (rtype == RECORD_APPDATA) return recLen
            if (rtype != RECORD_HANDSHAKE && rtype != RECORD_CCS) return 0
            pos += 5 + recLen
        }
        return null
    }

    // -------------------------------------------------------- replay cache

    /**
     * Client randoms of accepted ClientHellos; a repeat is a replay probe.
     * One cache per proxy process on purpose: a hello accepted just before a
     * restart cannot be replayed right after it.
     */
    class ReplayCache(
        private val windowSeconds: Long = FakeTls.REPLAY_WINDOW_S,
        private val maxSize: Int = FakeTls.REPLAY_CACHE_SIZE,
        private val nowSeconds: () -> Long = { System.nanoTime() / 1_000_000_000L },
    ) {
        // Insertion order is expiry order, so stale entries are at the front.
        private val expiry = LinkedHashMap<String, Long>(64, 0.75f, false)

        @Synchronized
        fun firstSeen(clientRandom: ByteArray): Boolean {
            val now = nowSeconds()
            val it = expiry.entries.iterator()
            while (it.hasNext() && it.next().value <= now) {
                it.remove()
            }
            val key = clientRandom.joinToString("") { "%02x".format(it) }
            if (expiry.containsKey(key)) return false
            if (expiry.size >= maxSize) {
                val oldest = expiry.entries.iterator().next()
                expiry.remove(oldest.key)
            }
            expiry[key] = now + windowSeconds
            return true
        }

        @Synchronized
        fun clear() {
            expiry.clear()
        }

        @Synchronized
        fun size(): Int = expiry.size
    }

    // ------------------------------------------------- site profiling (probe)

    /**
     * A synthetic but well-formed TLS 1.3 ClientHello (SNI + X25519) used to
     * measure the masking site's first encrypted record length. It carries no
     * HMAC tag — the real site does not care; we only read its first flight.
     */
    fun buildProbeClientHello(domain: String, random: SecureRandom = rng): ByteArray {
        val nameBytes = domain.toByteArray(Charsets.US_ASCII)
        val sniExt = ByteArrayOutputStream().apply {
            write(u16(EXT_SERVER_NAME))
            write(u16(2 + 4 + nameBytes.size))
            write(u16(4 + nameBytes.size)) // server_name_list length
            write(u16(0))                  // host_name
            write(u16(nameBytes.size))
            write(nameBytes)
        }.toByteArray()

        val keyShare = ByteArray(X25519_KEY_LEN)
        random.nextBytes(keyShare)
        val ksExt = ByteArrayOutputStream().apply {
            write(u16(EXT_KEY_SHARE))
            write(u16(2 + 4 + X25519_KEY_LEN))
            write(u16(4 + X25519_KEY_LEN)) // client_shares length
            write(u16(GROUP_X25519))
            write(u16(X25519_KEY_LEN))
            write(keyShare)
        }.toByteArray()

        val svExt = ByteArrayOutputStream().apply {
            write(u16(EXT_SUPPORTED_VERSIONS))
            write(u16(2))
            write(byteArrayOf(0x03, 0x04))
        }.toByteArray()

        val extensions = sniExt + ksExt + svExt

        val sessionId = ByteArray(SESSION_ID_LEN)
        random.nextBytes(sessionId)
        val suites = intArrayOf(0x1301, 0x1303, 0x1302, 0xc02b, 0xc02f)
        val hello = ByteArrayOutputStream().apply {
            write(byteArrayOf(0x03, 0x03))
            val rnd = ByteArray(CLIENT_RANDOM_LEN)
            random.nextBytes(rnd)
            write(rnd)
            write(SESSION_ID_LEN)             // session id length byte
            write(sessionId)
            write(u16(2 * suites.size))
            for (s in suites) write(u16(s))
            write(byteArrayOf(0x01, 0x00)) // one compression method: null
            write(u16(extensions.size))
            write(extensions)
        }.toByteArray()

        val message = ByteArrayOutputStream().apply {
            write(0x01) // ClientHello
            write(u24be(hello.size))
            write(hello)
        }.toByteArray()

        return ByteArrayOutputStream().apply {
            write(RECORD_HANDSHAKE)
            write(byteArrayOf(0x03, 0x01))
            write(u16(message.size))
            write(message)
        }.toByteArray()
    }

    /**
     * Measure the first encrypted record the masking site sends after
     * ServerHello (its "profile"). Only the raw first flight is read; the TLS
     * handshake is never completed. Null when the site is unreachable or does
     * not answer with a TLS 1.3 flight.
     */
    fun probeAppdataLen(
        domain: String,
        port: Int = 443,
        timeoutMs: Int = 5000,
        random: SecureRandom = rng,
    ): Int? {
        var socket: Socket? = null
        try {
            val hello = buildProbeClientHello(domain, random)
            val s = Socket()
            socket = s
            s.connect(InetSocketAddress(domain, port), timeoutMs)
            s.soTimeout = timeoutMs
            s.tcpNoDelay = true
            val out = s.getOutputStream()
            out.write(hello)
            out.flush()
            val input = s.getInputStream()
            val flight = ByteArrayOutputStream()
            val buf = ByteArray(16384)
            val deadline = System.currentTimeMillis() + timeoutMs
            while (System.currentTimeMillis() < deadline) {
                val n = input.read(buf)
                if (n < 0) return null
                flight.write(buf, 0, n)
                val len = firstAppdataRecordLen(flight.toByteArray())
                if (len != null) return len.takeIf { it > 0 }
            }
            return null
        } catch (_: Exception) {
            return null
        } finally {
            try { socket?.close() } catch (_: Exception) {}
        }
    }

    /** The ee link secret: "ee" + secret hex + masking domain (ascii hex). */
    fun eeSecret(secretHex: String, domain: String): String {
        val domainHex = domain.toByteArray(Charsets.US_ASCII)
            .joinToString("") { "%02x".format(it) }
        return "ee$secretHex$domainHex"
    }
}