package com.androksi.core

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.SecureRandom

/**
 * Port of Flowseal/tg-ws-proxy tests/test_fake_tls.py — verifies the Kotlin
 * Fake TLS implementation byte-for-byte against the same protocol shapes the
 * Python reference and its tests use.
 */
class FakeTlsTests {

    private val rng = SecureRandom()

    private fun randomBytes(n: Int): ByteArray = ByteArray(n).also { rng.nextBytes(it) }

    private val secret: ByteArray = hexToBytes("00112233445566778899aabbccddeeff")!!

    // ---------------------------------------------------------------- helpers

    /** Sign a ClientHello record the way an ee client does: HMAC tag in random. */
    private fun signClientHello(body: ByteArray, sec: ByteArray, timestamp: Long): ByteArray {
        val digest = FakeTls.hmacSha256(sec, body)
        val clientRandom = digest.copyOfRange(0, FakeTls.CLIENT_RANDOM_LEN)
        for (i in 0 until 4) {
            val tsByte = ((timestamp ushr (8 * i)) and 0xFF).toInt()
            clientRandom[28 + i] = (clientRandom[28 + i].toInt() xor tsByte).toByte()
        }
        val out = body.copyOf()
        System.arraycopy(clientRandom, 0, out, FakeTls.CLIENT_RANDOM_OFFSET, FakeTls.CLIENT_RANDOM_LEN)
        return out
    }

    /** Minimal well-formed ClientHello (517 bytes, like the Python `_client_hello`). */
    private fun clientHello(
        sec: ByteArray = secret,
        timestamp: Long = System.currentTimeMillis() / 1000,
        sessionId: ByteArray? = null,
    ): ByteArray {
        val body = ByteArray(517)
        body[0] = 0x16
        body[1] = 0x03
        body[2] = 0x01
        val len = 517 - 5
        body[3] = ((len ushr 8) and 0xFF).toByte()
        body[4] = (len and 0xFF).toByte()
        body[5] = 0x01
        body[43] = 0x20
        val sid = sessionId ?: randomBytes(FakeTls.SESSION_ID_LEN)
        System.arraycopy(sid, 0, body, FakeTls.SESSION_ID_OFFSET, FakeTls.SESSION_ID_LEN)
        return signClientHello(body, sec, timestamp)
    }

    /** Structured ClientHello with cipher suites + key shares (Python `_structured_client_hello`). */
    private fun structuredClientHello(
        suites: IntArray = intArrayOf(0x1301, 0x1302, 0x1303, 0xc02b, 0xc02f),
        shares: List<Pair<Int, Int>> = listOf(
            FakeTls.GROUP_X25519_MLKEM768 to FakeTls.MLKEM768_CLIENT_SHARE_LEN,
            FakeTls.GROUP_X25519 to FakeTls.X25519_KEY_LEN,
        ),
        sec: ByteArray = secret,
    ): ByteArray {
        val keyShareList = ByteArrayOutputStream()
        for ((group, length) in shares) {
            keyShareList.write((group ushr 8) and 0xFF)
            keyShareList.write(group and 0xFF)
            keyShareList.write((length ushr 8) and 0xFF)
            keyShareList.write(length and 0xFF)
            keyShareList.write(randomBytes(length))
        }
        val ksList = keyShareList.toByteArray()

        val extensions = ByteArrayOutputStream().apply {
            // empty server_name extension
            write(0x00); write(0x00); write(0x00); write(0x00)
            // key_share
            write((FakeTls.EXT_KEY_SHARE ushr 8) and 0xFF); write(FakeTls.EXT_KEY_SHARE and 0xFF)
            write(((2 + ksList.size) ushr 8) and 0xFF); write((2 + ksList.size) and 0xFF)
            write(((2 + ksList.size) ushr 8) and 0xFF); write((2 + ksList.size) and 0xFF)
            write(ksList)
            // supported_versions
            write(0x00); write(FakeTls.EXT_SUPPORTED_VERSIONS and 0xFF)
            write(0x00); write(0x03)
            write(0x02)
            write(0x03); write(0x04)
        }.toByteArray()

        val hello = ByteArrayOutputStream().apply {
            write(0x03); write(0x03)
            // The random field must be ZEROED here: the HMAC tag is computed
            // over the record with the random zeroed, then the signed value
            // replaces it (signClientHello below).
            write(ByteArray(FakeTls.CLIENT_RANDOM_LEN))
            write(0x20)
            write(randomBytes(FakeTls.SESSION_ID_LEN))
            write(((2 * suites.size) ushr 8) and 0xFF); write((2 * suites.size) and 0xFF)
            for (s in suites) {
                write((s ushr 8) and 0xFF); write(s and 0xFF)
            }
            write(0x01); write(0x00)
            write(((extensions.size) ushr 8) and 0xFF); write((extensions.size) and 0xFF)
            write(extensions)
        }.toByteArray()

        val message = ByteArrayOutputStream().apply {
            write(0x01)
            write((hello.size ushr 16) and 0xFF)
            write((hello.size ushr 8) and 0xFF)
            write(hello.size and 0xFF)
            write(hello)
        }.toByteArray()

        val record = ByteArrayOutputStream().apply {
            write(0x16); write(0x03); write(0x01)
            write((message.size ushr 8) and 0xFF); write(message.size and 0xFF)
            write(message)
        }.toByteArray()

        return signClientHello(record, sec, System.currentTimeMillis() / 1000)
    }

    private fun splitRecords(data: ByteArray): List<Pair<Int, ByteArray>> {
        val records = mutableListOf<Pair<Int, ByteArray>>()
        var pos = 0
        while (pos < data.size) {
            val rtype = data[pos].toInt() and 0xFF
            val length = ((data[pos + 3].toInt() and 0xFF) shl 8) or (data[pos + 4].toInt() and 0xFF)
            records.add(rtype to data.copyOfRange(pos + 5, pos + 5 + length))
            pos += 5 + length
        }
        return records
    }

    /** Parse ServerHello record body: (cipher suite, extensions as (type, data)). */
    private fun serverHelloFields(record: ByteArray): Pair<Int, List<Pair<Int, ByteArray>>> {
        // record body (no TLS record header) = [msg type 1][msg len 3][version 2]
        // [random 32][sid len 1][sid N][cipher 2][compression 1][ext len 2][exts]
        var pos = 1 + 3 + 2 + 32
        pos += 1 + (record[pos].toInt() and 0xFF) // session id
        val cipher = ((record[pos].toInt() and 0xFF) shl 8) or (record[pos + 1].toInt() and 0xFF)
        pos += 2 + 1 // cipher + compression
        val extEnd = pos + 2 + ((record[pos].toInt() and 0xFF) shl 8 or (record[pos + 1].toInt() and 0xFF))
        pos += 2
        val extensions = mutableListOf<Pair<Int, ByteArray>>()
        while (pos < extEnd) {
            val extType = ((record[pos].toInt() and 0xFF) shl 8) or (record[pos + 1].toInt() and 0xFF)
            val extLen = ((record[pos + 2].toInt() and 0xFF) shl 8) or (record[pos + 3].toInt() and 0xFF)
            extensions.add(extType to record.copyOfRange(pos + 4, pos + 4 + extLen))
            pos += 4 + extLen
        }
        return cipher to extensions
    }

    private fun buildServerHello(hello: ByteArray, clientRandom: ByteArray? = null): ByteArray {
        val cr = clientRandom ?: randomBytes(FakeTls.CLIENT_RANDOM_LEN)
        return FakeTls.buildServerHello(
            secret, cr, randomBytes(FakeTls.SESSION_ID_LEN), FakeTls.parseClientHello(hello),
        )
    }

    private fun socketPair(): Pair<Socket, Socket> {
        val server = ServerSocket(0)
        val client = Socket()
        client.connect(InetSocketAddress("127.0.0.1", server.localPort), 2000)
        val accepted = server.accept()
        server.close()
        return client to accepted
    }

    // ------------------------------------------------- verify client hello

    @Test
    fun acceptsWellFormedHello() {
        val sid = randomBytes(FakeTls.SESSION_ID_LEN)
        val now = System.currentTimeMillis() / 1000
        val result = FakeTls.verifyClientHello(clientHello(timestamp = now, sessionId = sid), secret)
        assertNotNull(result)
        assertEquals(FakeTls.CLIENT_RANDOM_LEN, result!!.clientRandom.size)
        assertArrayEquals(sid, result.sessionId)
        assertEquals(now, result.timestamp)
    }

    @Test
    fun rejectsWrongSecret() {
        val other = randomBytes(16)
        assertNull(FakeTls.verifyClientHello(clientHello(), other))
    }

    @Test
    fun rejectsStaleTimestamp() {
        val stale = System.currentTimeMillis() / 1000 - 3600
        assertNull(FakeTls.verifyClientHello(clientHello(timestamp = stale), secret))
    }

    @Test
    fun rejectsFutureTimestamp() {
        val future = System.currentTimeMillis() / 1000 + 3600
        assertNull(FakeTls.verifyClientHello(clientHello(timestamp = future), secret))
    }

    @Test
    fun rejectsTamperedBody() {
        val hello = clientHello()
        hello[300] = (hello[300].toInt() xor 0xFF).toByte()
        assertNull(FakeTls.verifyClientHello(hello, secret))
    }

    @Test
    fun rejectsShortAndNonHandshakeRecords() {
        assertNull(FakeTls.verifyClientHello(byteArrayOf(0x16, 0x03, 0x01, 0x00, 0x10), secret))
        val wrongType = clientHello()
        wrongType[0] = 0x17
        assertNull(FakeTls.verifyClientHello(wrongType, secret))
        val wrongMsg = clientHello()
        wrongMsg[5] = 0x02
        assertNull(FakeTls.verifyClientHello(wrongMsg, secret))
    }

    // --------------------------------------------------- parse client hello

    @Test
    fun extractsSuitesAndKeyShares() {
        val suites = intArrayOf(0x1301, 0x1302, 0x1303, 0xc02b, 0xc02f)
        val shares = listOf(
            FakeTls.GROUP_X25519_MLKEM768 to FakeTls.MLKEM768_CLIENT_SHARE_LEN,
            FakeTls.GROUP_X25519 to FakeTls.X25519_KEY_LEN,
        )
        val info = FakeTls.parseClientHello(structuredClientHello(suites, shares))
        assertEquals(suites.toSet(), info.cipherSuites)
        assertEquals(shares.toMap(), info.keyShares)
    }

    @Test
    fun structuredHelloStillVerifies() {
        assertNotNull(FakeTls.verifyClientHello(structuredClientHello(), secret))
    }

    @Test
    fun malformedHelloYieldsEmptyInfo() {
        val empty = FakeTls.ClientHelloInfo()
        assertEquals(empty, FakeTls.parseClientHello(byteArrayOf(0x16, 0x03, 0x01, 0x00)))
        assertEquals(empty, FakeTls.parseClientHello(structuredClientHello().copyOfRange(0, 60)))
    }

    @Test
    fun unstructuredHelloDoesNotRaise() {
        FakeTls.parseClientHello(clientHello())
    }

    // --------------------------------------------------- build server hello

    @Test
    fun flightIsServerHelloCcsAndOneAppdataRecord() {
        val records = splitRecords(buildServerHello(structuredClientHello()))
        assertEquals(
            listOf(FakeTls.RECORD_HANDSHAKE, FakeTls.RECORD_CCS, FakeTls.RECORD_APPDATA),
            records.map { it.first },
        )
        assertArrayEquals(byteArrayOf(0x01), records[1].second)
    }

    @Test
    fun hmacCoversWholeFlight() {
        val clientRandom = randomBytes(FakeTls.CLIENT_RANDOM_LEN)
        val response = buildServerHello(structuredClientHello(), clientRandom)
        val zeroed = response.copyOf()
        java.util.Arrays.fill(zeroed, 11, 11 + 32, 0.toByte())
        val expected = FakeTls.hmacSha256(secret, clientRandom + zeroed)
        assertArrayEquals(expected, response.copyOfRange(11, 11 + 32))
    }

    @Test
    fun mirrorsPostQuantumGroupWhenOffered() {
        val records = splitRecords(buildServerHello(structuredClientHello()))
        val (cipher, extensions) = serverHelloFields(records[0].second)
        assertEquals(
            listOf(FakeTls.EXT_SUPPORTED_VERSIONS, FakeTls.EXT_KEY_SHARE),
            extensions.map { it.first },
        )
        val keyShare = extensions[1].second
        val group = ((keyShare[0].toInt() and 0xFF) shl 8) or (keyShare[1].toInt() and 0xFF)
        val length = ((keyShare[2].toInt() and 0xFF) shl 8) or (keyShare[3].toInt() and 0xFF)
        assertEquals(FakeTls.GROUP_X25519_MLKEM768, group)
        assertEquals(FakeTls.MLKEM768_CIPHERTEXT_LEN + FakeTls.X25519_KEY_LEN, length)
        assertEquals(4 + length, keyShare.size)
        assertEquals(0x1301, cipher)
    }

    @Test
    fun fallsBackToX25519() {
        val hello = structuredClientHello(
            shares = listOf(FakeTls.GROUP_X25519 to FakeTls.X25519_KEY_LEN),
        )
        val records = splitRecords(buildServerHello(hello))
        val (_, extensions) = serverHelloFields(records[0].second)
        val keyShare = extensions[1].second
        val group = ((keyShare[0].toInt() and 0xFF) shl 8) or (keyShare[1].toInt() and 0xFF)
        val length = ((keyShare[2].toInt() and 0xFF) shl 8) or (keyShare[3].toInt() and 0xFF)
        assertEquals(FakeTls.GROUP_X25519, group)
        assertEquals(FakeTls.X25519_KEY_LEN, length)
        // real X25519 public keys are below 2^255
        assertEquals(0, keyShare[keyShare.size - 1].toInt() and 0x80)
    }

    @Test
    fun ignoresPostQuantumShareOfWrongSize() {
        val hello = structuredClientHello(
            shares = listOf(
                FakeTls.GROUP_X25519_MLKEM768 to 100,
                FakeTls.GROUP_X25519 to FakeTls.X25519_KEY_LEN,
            ),
        )
        val records = splitRecords(buildServerHello(hello))
        val (_, extensions) = serverHelloFields(records[0].second)
        val keyShare = extensions[1].second
        val group = ((keyShare[0].toInt() and 0xFF) shl 8) or (keyShare[1].toInt() and 0xFF)
        assertEquals(FakeTls.GROUP_X25519, group)
    }

    @Test
    fun picksCipherOfferedByClient() {
        val hello = structuredClientHello(suites = intArrayOf(0x1302, 0x1303))
        val records = splitRecords(buildServerHello(hello))
        val (cipher, _) = serverHelloFields(records[0].second)
        assertEquals(0x1303, cipher)
    }

    @Test
    fun echoesSessionIdAndBindsClientRandom() {
        val sessionId = randomBytes(FakeTls.SESSION_ID_LEN)
        val clientRandom = randomBytes(FakeTls.CLIENT_RANDOM_LEN)
        val response = FakeTls.buildServerHello(secret, clientRandom, sessionId)

        assertEquals(FakeTls.RECORD_HANDSHAKE, response[0].toInt() and 0xFF)
        assertArrayEquals(
            sessionId,
            response.copyOfRange(FakeTls.SESSION_ID_OFFSET, FakeTls.SESSION_ID_OFFSET + FakeTls.SESSION_ID_LEN),
        )

        val zeroed = response.copyOf()
        java.util.Arrays.fill(zeroed, 11, 11 + 32, 0.toByte())
        val expected = FakeTls.hmacSha256(secret, clientRandom + zeroed)
        assertArrayEquals(expected, response.copyOfRange(11, 11 + 32))
    }

    @Test
    fun paddingLengthVariesBetweenCalls() {
        val sizes = mutableSetOf<Int>()
        repeat(20) {
            sizes.add(
                FakeTls.buildServerHello(secret, randomBytes(32), randomBytes(32)).size,
            )
        }
        assertTrue("expected varied flight sizes, got $sizes", sizes.size > 1)
    }

    @Test
    fun usesProfiledAppdataLen() {
        try {
            FakeTls.setProfiledAppdataLen(3000)
            val records = splitRecords(buildServerHello(structuredClientHello()))
            assertEquals(3000, records[2].second.size)
        } finally {
            FakeTls.setProfiledAppdataLen(null)
        }
    }

    @Test
    fun profiledLenIsClamped() {
        try {
            FakeTls.setProfiledAppdataLen(10)
            assertEquals(FakeTls.APPDATA_MIN, FakeTls.profiledAppdataLen)
            FakeTls.setProfiledAppdataLen(1000000)
            assertEquals(FakeTls.APPDATA_MAX, FakeTls.profiledAppdataLen)
        } finally {
            FakeTls.setProfiledAppdataLen(null)
        }
    }

    @Test
    fun fallbackLenStaysInRange() {
        repeat(20) {
            val records = splitRecords(buildServerHello(structuredClientHello()))
            val len = records[2].second.size
            assertTrue("appdata len $len below floor", len >= FakeTls.APPDATA_MIN)
            assertTrue("appdata len $len above fallback range", len <= 160)
        }
    }

    @Test
    fun telegramFlightMatchesTelemtSize() {
        // telemt answered every Telegram client with exactly 1290 bytes when
        // the masking site's first encrypted record was below the 64-byte floor.
        try {
            FakeTls.setProfiledAppdataLen(30) // clamped to 64
            assertEquals(1290, buildServerHello(structuredClientHello()).size)
        } finally {
            FakeTls.setProfiledAppdataLen(null)
        }
    }

    // ----------------------------------------------- first appdata record len

    private fun record(rtype: Int, length: Int): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(rtype)
        out.write(0x03); out.write(0x03)
        out.write((length ushr 8) and 0xFF); out.write(length and 0xFF)
        out.write(ByteArray(length))
        return out.toByteArray()
    }

    @Test
    fun findsRecordAfterServerHelloAndCcs() {
        val flight = record(FakeTls.RECORD_HANDSHAKE, 122) +
            record(FakeTls.RECORD_CCS, 1) +
            record(FakeTls.RECORD_APPDATA, 27) +
            record(FakeTls.RECORD_APPDATA, 3000)
        assertEquals(27, FakeTls.firstAppdataRecordLen(flight))
    }

    @Test
    fun needsMoreDataUntilHeaderArrives() {
        val partial = record(FakeTls.RECORD_HANDSHAKE, 122) + record(FakeTls.RECORD_CCS, 1)
        assertNull(FakeTls.firstAppdataRecordLen(partial))
        assertNull(FakeTls.firstAppdataRecordLen(partial + byteArrayOf(0x17, 0x03)))
    }

    @Test
    fun alertMeansNoProfile() {
        assertEquals(0, FakeTls.firstAppdataRecordLen(record(0x15, 2)))
    }

    // ------------------------------------------------------- record wrapping

    @Test
    fun shortPayloadBecomesOneRecord() {
        val wrapped = FakeTls.wrapTlsRecord("hello".toByteArray())
        assertArrayEquals(
            byteArrayOf(0x17, 0x03, 0x03, 0x00, 0x05) + "hello".toByteArray(),
            wrapped,
        )
    }

    @Test
    fun longPayloadIsChunkedToTheRecordLimit() {
        val payload = randomBytes(FakeTls.APPDATA_MAX + 100)
        val wrapped = FakeTls.wrapTlsRecord(payload)

        val records = splitRecords(wrapped)
        assertEquals(2, records.size)
        for ((_, data) in records) {
            assertTrue(data.size <= FakeTls.APPDATA_MAX)
        }
        assertArrayEquals(payload, records[0].second + records[1].second)
    }

    @Test
    fun emptyPayloadProducesNoRecords() {
        assertEquals(0, FakeTls.wrapTlsRecord(ByteArray(0)).size)
    }

    // ---------------------------------------------------------- replay cache

    @Test
    fun secondSightingWithinWindowIsAReplay() {
        val cache = FakeTls.ReplayCache(windowSeconds = 10, maxSize = 8)
        assertTrue(cache.firstSeen("a".toByteArray()))
        assertFalse(cache.firstSeen("a".toByteArray()))
        assertTrue(cache.firstSeen("b".toByteArray()))
    }

    @Test
    fun entriesExpireAfterTheWindow() {
        var now = 100L
        val cache = FakeTls.ReplayCache(windowSeconds = 10, maxSize = 8, nowSeconds = { now })
        cache.firstSeen("a".toByteArray())
        now = 110L
        assertTrue(cache.firstSeen("a".toByteArray()))
    }

    @Test
    fun sizeIsBoundedByDroppingOldest() {
        val cache = FakeTls.ReplayCache(windowSeconds = 10, maxSize = 2)
        cache.firstSeen("a".toByteArray())
        cache.firstSeen("b".toByteArray())
        cache.firstSeen("c".toByteArray())
        assertEquals(2, cache.size())
        assertTrue(cache.firstSeen("a".toByteArray()))
    }

    @Test
    fun windowCoversTheWholeTimestampTolerance() {
        assertTrue(FakeTls.REPLAY_WINDOW_S >= 2 * FakeTls.TIMESTAMP_TOLERANCE_S)
    }

    @Test
    fun repeatInAFullCacheIsStillAReplay() {
        val cache = FakeTls.ReplayCache(windowSeconds = 10, maxSize = 2)
        cache.firstSeen("a".toByteArray())
        cache.firstSeen("b".toByteArray())
        assertFalse(cache.firstSeen("a".toByteArray()))
        assertFalse(cache.firstSeen("b".toByteArray()))
    }

    @Test
    fun fullCacheEvictsOldestEntryForANewKey() {
        val cache = FakeTls.ReplayCache(windowSeconds = 10, maxSize = 2)
        assertTrue(cache.firstSeen("a".toByteArray()))
        assertTrue(cache.firstSeen("b".toByteArray()))
        assertTrue(cache.firstSeen("c".toByteArray()))
        assertFalse(cache.firstSeen("b".toByteArray()))
        assertFalse(cache.firstSeen("c".toByteArray()))
    }

    @Test
    fun entryIsStillAReplayJustBeforeExpiry() {
        var now = 100L
        val cache = FakeTls.ReplayCache(windowSeconds = 10, maxSize = 8, nowSeconds = { now })
        cache.firstSeen("a".toByteArray())
        now = 109L // window expires at 110
        assertFalse(cache.firstSeen("a".toByteArray()))
    }

    // ----------------------------------------------------- site profiling

    @Test
    fun probeAppdataLenMeasuresLocalServer() {
        val server = ServerSocket(0)
        val port = server.localPort
        val responder = Thread {
            try {
                val s = server.accept()
                // Read the probe ClientHello (a few KB), then answer with a
                // synthetic first flight: handshake + CCS + appdata(27).
                val input = DataInputStream(s.getInputStream())
                val hdr = ByteArray(5)
                input.readFully(hdr)
                val recLen = ((hdr[3].toInt() and 0xFF) shl 8) or (hdr[4].toInt() and 0xFF)
                input.readFully(ByteArray(recLen))
                val flight = record(FakeTls.RECORD_HANDSHAKE, 122) +
                    record(FakeTls.RECORD_CCS, 1) +
                    record(FakeTls.RECORD_APPDATA, 27)
                s.getOutputStream().write(flight)
                s.getOutputStream().flush()
                Thread.sleep(200)
                s.close()
            } catch (_: Exception) {
            }
        }
        responder.isDaemon = true
        responder.start()
        try {
            val len = FakeTls.probeAppdataLen("127.0.0.1", port, timeoutMs = 3000)
            assertEquals(27, len)
        } finally {
            server.close()
        }
    }

    @Test
    fun probeAppdataLenUnreachableSiteGivesNoProfile() {
        val server = ServerSocket(0)
        val port = server.localPort
        server.close() // nothing listening
        assertNull(FakeTls.probeAppdataLen("127.0.0.1", port, timeoutMs = 1000))
    }

    @Test
    fun probeClientHelloIsWellFormedTls() {
        val hello = FakeTls.buildProbeClientHello("www.example.com")
        assertEquals(0x16, hello[0].toInt() and 0xFF)
        assertEquals(0x01, hello[5].toInt())
        // The record length header must match the payload size.
        val recLen = ((hello[3].toInt() and 0xFF) shl 8) or (hello[4].toInt() and 0xFF)
        assertEquals(hello.size - 5, recLen)
        val info = FakeTls.parseClientHello(hello)
        assertTrue(info.cipherSuites.contains(0x1301))
        assertEquals(FakeTls.X25519_KEY_LEN, info.keyShares[FakeTls.GROUP_X25519])
    }

    // ------------------------------------------------------ fake TLS channel

    @Test
    fun channelUnwrapsRecordsAndSkipsCcs() {
        val (clientSock, serverSock) = socketPair()
        val channel = FakeTlsChannel(serverSock)
        try {
            val out = clientSock.getOutputStream()
            out.write(FakeTls.CCS_FRAME)
            out.write(FakeTls.wrapTlsRecord("HELLO".toByteArray()))
            out.write(FakeTls.wrapTlsRecord("WORLD".toByteArray()))
            out.flush()

            assertArrayEquals("HELLO".toByteArray(), channel.readExactly(5))
            // Partial reads must not lose record leftovers.
            val buf2 = ByteArray(2)
            assertEquals(2, channel.read(buf2))
            assertArrayEquals("WO".toByteArray(), buf2.copyOfRange(0, 2))
            // "RLD" is still pending from the same record.
            val buf8 = ByteArray(8)
            assertEquals(3, channel.read(buf8))
            assertArrayEquals("RLD".toByteArray(), buf8.copyOfRange(0, 3))
        } finally {
            channel.close()
            clientSock.close()
        }
    }

    @Test
    fun channelWrapsOutgoingData() {
        val (clientSock, serverSock) = socketPair()
        val channel = FakeTlsChannel(serverSock)
        try {
            channel.write("BYE".toByteArray())
            val expected = FakeTls.wrapTlsRecord("BYE".toByteArray())
            val received = DataInputStream(clientSock.getInputStream()).readNBytes(expected.size)
            assertArrayEquals(expected, received)
        } finally {
            channel.close()
            clientSock.close()
        }
    }

    @Test
    fun channelReadsUntilEofThenAlertEndsSession() {
        val (clientSock, serverSock) = socketPair()
        val channel = FakeTlsChannel(serverSock)
        try {
            val out = clientSock.getOutputStream()
            out.write(FakeTls.wrapTlsRecord("AB".toByteArray()))
            out.flush()
            clientSock.close() // FIN

            assertArrayEquals("AB".toByteArray(), channel.readExactly(2))
            // EOF after the client closed.
            assertEquals(-1, channel.read(ByteArray(16)))
        } finally {
            channel.close()
        }

        // A TLS alert record also ends the session (read == -1).
        val (clientSock2, serverSock2) = socketPair()
        val channel2 = FakeTlsChannel(serverSock2)
        try {
            clientSock2.getOutputStream().write(record(0x15, 2))
            clientSock2.getOutputStream().flush()
            assertEquals(-1, channel2.read(ByteArray(16)))
        } finally {
            channel2.close()
            clientSock2.close()
        }
    }

    // ----------------------------------------------------------- ee secret

    @Test
    fun eeSecretFormat() {
        val ee = FakeTls.eeSecret("00112233445566778899aabbccddeeff", "www.microsoft.com")
        assertTrue(ee.startsWith("ee"))
        val domainHex = "www.microsoft.com".toByteArray(Charsets.US_ASCII)
            .joinToString("") { "%02x".format(it) }
        assertEquals("ee00112233445566778899aabbccddeeff$domainHex", ee)
    }

    @Test
    fun proxyLinkUsesEeWhenFakeTlsEnabled() {
        val config = ProxyConfig(secretHex = "a".repeat(32), fakeTlsDomain = "example.com")
        val link = config.proxyLink()
        assertTrue(link.contains("secret=ee${"a".repeat(32)}"))
        assertTrue(link.contains(FakeTls.eeSecret("a".repeat(32), "example.com").substring(2)))

        val plain = ProxyConfig(secretHex = "a".repeat(32))
        assertEquals("tg://proxy?server=${plain.host}&port=${plain.port}&secret=dd${"a".repeat(32)}", plain.proxyLink())
    }

    // ------------------------------------------- full ee session end-to-end

    /** Client-style 64-byte handshake (same construction as CoreTests). */
    private fun clientHandshake(sec: ByteArray, dcIdxSigned: Int, protoTag: ByteArray): ByteArray {
        val rnd = randomBytes(64)
        rnd[0] = 0xDD.toByte()
        val prekey = rnd.copyOfRange(8, 40)
        val iv = rnd.copyOfRange(40, 56)
        val key = sha256(prekey, sec)
        val enc = AesCtrStream(key, iv)
        val tail = ByteArray(8)
        System.arraycopy(protoTag, 0, tail, 0, 4)
        System.arraycopy(MtProtoHandshake.littleEndianInt16(dcIdxSigned), 0, tail, 4, 2)
        randomBytes(2).copyInto(tail, 6)
        enc.skip(56)
        val encTail = enc.update(tail)
        System.arraycopy(encTail, 0, rnd, 56, 8)
        return rnd
    }

    /**
     * The whole ee pipeline on a loopback socket pair, mirroring exactly what
     * ProxyCore.handleClient does: signed ClientHello -> verify -> server
     * hello flight -> client checks the flight HMAC -> 64-byte MTProto
     * handshake inside an appdata record -> FakeTlsChannel unwraps it ->
     * MtProtoHandshake.parse yields the DC.
     */
    @Test
    fun fullEeHandshakeEndToEnd() {
        val (clientSock, serverSock) = socketPair()
        try {
            // --- client sends the signed ClientHello ---
            val hello = structuredClientHello(sec = secret)
            clientSock.getOutputStream().write(hello)
            clientSock.getOutputStream().flush()

            // --- server side: read the record, verify, answer (handleClient logic) ---
            val cin = DataInputStream(serverSock.getInputStream())
            val hdr = ByteArray(5)
            cin.readFully(hdr)
            assertEquals(0x16, hdr[0].toInt() and 0xFF)
            val recLen = ((hdr[3].toInt() and 0xFF) shl 8) or (hdr[4].toInt() and 0xFF)
            val body = ByteArray(recLen)
            cin.readFully(body)
            val clientHello = hdr + body

            val result = FakeTls.verifyClientHello(clientHello, secret)
            assertNotNull("server must accept the client's hello", result)

            val serverHello = FakeTls.buildServerHello(
                secret, result!!.clientRandom, result.sessionId, FakeTls.parseClientHello(clientHello),
            )
            serverSock.getOutputStream().write(serverHello)
            serverSock.getOutputStream().flush()

            // --- client verifies the flight: server_random = HMAC(secret, client_random || flight) ---
            val resp = ByteArray(serverHello.size)
            DataInputStream(clientSock.getInputStream()).readFully(resp)
            val zeroed = resp.copyOf()
            java.util.Arrays.fill(zeroed, 11, 11 + 32, 0.toByte())
            val expected = FakeTls.hmacSha256(secret, result.clientRandom + zeroed)
            assertArrayEquals(expected, resp.copyOfRange(11, 11 + 32))
            // session id echoed back
            assertArrayEquals(
                result.sessionId,
                resp.copyOfRange(FakeTls.SESSION_ID_OFFSET, FakeTls.SESSION_ID_OFFSET + FakeTls.SESSION_ID_LEN),
            )

            // --- client sends the MTProto handshake inside an appdata record ---
            val hs = clientHandshake(secret, 2, MtProtoHandshake.PROTO_TAG_SECURE)
            clientSock.getOutputStream().write(FakeTls.wrapTlsRecord(hs))
            clientSock.getOutputStream().flush()

            // --- server reads it through the fake TLS channel and parses ---
            val channel = FakeTlsChannel(serverSock)
            val handshake = channel.readExactly(MtProtoHandshake.HANDSHAKE_LEN)
            assertArrayEquals(hs, handshake)
            val parsed = MtProtoHandshake.parse(handshake, secret)
            assertNotNull("handshake inside the fake TLS record must parse", parsed)
            assertEquals(2, parsed!!.dc)
            assertFalse(parsed.isMedia)

            // --- server -> client direction wraps in records; client unwraps ---
            channel.write("ping".toByteArray())
            val received = DataInputStream(clientSock.getInputStream()).readNBytes(5 + 4)
            assertArrayEquals(
                byteArrayOf(0x17, 0x03, 0x03, 0x00, 0x04) + "ping".toByteArray(),
                received,
            )
        } finally {
            try { serverSock.close() } catch (_: Exception) {}
            try { clientSock.close() } catch (_: Exception) {}
        }
    }
}