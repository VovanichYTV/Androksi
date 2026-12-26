package com.androksi.core

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.SecureRandom
import java.util.concurrent.TimeUnit

/**
 * Protocol-level tests for the Androksi proxy core.
 *
 * These simulate a Telegram client speaking the MTProto proxy protocol and
 * verify the core's parsing, key derivation, packet splitting and WebSocket
 * framing. Compatibility with real Telegram DCs is verified separately in
 * [LiveTelegramTest].
 */
class CoreTests {

    private fun randomBytes(n: Int): ByteArray = ByteArray(n).also { SecureRandom().nextBytes(it) }

    // ---------------------------------------------------------------- helpers

    /** Builds a client-style 64-byte handshake like the Telegram client does. */
    private fun buildClientHandshake(secret: ByteArray, dcIdxSigned: Int, protoTag: ByteArray): ByteArray {
        val rnd = randomBytes(64)
        rnd[0] = 0xDD.toByte()
        val prekey = rnd.copyOfRange(8, 40)
        val iv = rnd.copyOfRange(40, 56)
        val key = sha256(prekey, secret)
        val enc = AesCtrStream(key, iv)
        val tail = ByteArray(8)
        System.arraycopy(protoTag, 0, tail, 0, 4)
        System.arraycopy(MtProtoHandshake.littleEndianInt16(dcIdxSigned), 0, tail, 4, 2)
        randomBytes(2).copyInto(tail, 6)
        // The tail sits at bytes [56..64) of the handshake, so the client
        // encrypts it with the keystream starting at offset 56 (mirrors the
        // reference _generate_relay_init for the proxy->Telegram direction).
        enc.skip(56)
        val encTail = enc.update(tail)
        System.arraycopy(encTail, 0, rnd, 56, 8)
        return rnd
    }

    // ------------------------------------------------------------ handshake

    @Test
    fun handshakeParseDcAndProto() {
        val secret = randomBytes(16)
        for ((dc, media, proto) in listOf(
            Triple(2, false, MtProtoHandshake.PROTO_TAG_SECURE),
            Triple(2, true, MtProtoHandshake.PROTO_TAG_ABRIDGED),
            Triple(4, false, MtProtoHandshake.PROTO_TAG_INTERMEDIATE),
            Triple(10002, false, MtProtoHandshake.PROTO_TAG_SECURE), // test DC
        )) {
            val dcIdx = if (media) -dc else dc
            val hs = buildClientHandshake(secret, dcIdx, proto)
            val parsed = MtProtoHandshake.parse(hs, secret)
            assertNotNull("parse failed for dc=$dc media=$media", parsed)
            assertEquals(dc, parsed!!.dc)
            assertEquals(media, parsed.isMedia)
            assertArrayEquals(proto, parsed.protoTag)
        }
    }

    @Test
    fun handshakeWrongSecretRejected() {
        val secret = randomBytes(16)
        val other = randomBytes(16)
        val hs = buildClientHandshake(secret, 2, MtProtoHandshake.PROTO_TAG_SECURE)
        assertNull(MtProtoHandshake.parse(hs, other))
    }

    @Test
    fun relayInitConstraintsAndTelegramSideDecode() {
        val proto = MtProtoHandshake.PROTO_TAG_SECURE
        val rnd = SecureRandom()
        repeat(50) {
            val init = MtProtoHandshake.generateRelayInit(proto, 2, rnd)
            assertEquals(64, init.size)
            // DPI-safety constraints from the reference.
            assertTrue("first byte must not be 0xEF", init[0].toInt() and 0xFF != 0xEF)
            val head4 = init.copyOfRange(0, 4)
            for (reserved in listOf("HEAD", "POST", "GET ", "OPTI")) {
                assertFalse("must not start with $reserved",
                    String(head4, Charsets.ISO_8859_1) == reserved)
            }
            assertFalse("bytes 4..8 must not be zero",
                init[4] == 0.toByte() && init[5] == 0.toByte() && init[6] == 0.toByte() && init[7] == 0.toByte())

            // Telegram-side decode: tail decrypted with AES-CTR(key=init[8:40], iv=init[40:56])
            // starting at keystream offset 56.
            val key = init.copyOfRange(8, 40)
            val iv = init.copyOfRange(40, 56)
            val dec = AesCtrStream(key, iv)
            dec.skip(56)
            val tailCipher = init.copyOfRange(56, 64)
            val tailPlain = dec.update(tailCipher)
            assertArrayEquals("proto tag in tail", proto, tailPlain.copyOfRange(0, 4))
            val dcIdx = MtProtoHandshake.readInt16Le(tailPlain, 4).toShort().toInt()
            assertEquals("dc idx in tail", 2, dcIdx)
        }
    }

    // ---------------------------------------------------------------- crypto

    @Test
    fun aesCtrStreamRoundTripAndSkip() {
        val key = randomBytes(32)
        val iv = randomBytes(16)
        val data = randomBytes(1000)

        val enc = AesCtrStream(key, iv)
        val cipher = enc.update(data)
        assertFalse("cipher must differ from plaintext", cipher.contentEquals(data))

        val dec = AesCtrStream(key, iv)
        assertArrayEquals(data, dec.update(cipher))

        // skip() must be equivalent to encrypting a prefix first
        val enc2 = AesCtrStream(key, iv)
        enc2.update(randomBytes(64))
        val c2 = enc2.update(data)
        val decSkip = AesCtrStream(key, iv)
        decSkip.skip(64)
        assertArrayEquals(data, decSkip.update(c2))
    }

    @Test
    fun clientProxyKeySymmetry() {
        // Mirrors what a real Telegram client does around the 64-byte handshake.
        val secret = randomBytes(16)
        val prekeyIv = randomBytes(48)

        // client -> proxy direction
        val clientEnc = AesCtrStream(sha256(prekeyIv.copyOfRange(0, 32), secret), prekeyIv.copyOfRange(32, 48))
        clientEnc.skip(64) // past the client's own handshake
        val proxyDec = AesCtrStream(sha256(prekeyIv.copyOfRange(0, 32), secret), prekeyIv.copyOfRange(32, 48))
        proxyDec.skip(64)

        val msg = randomBytes(200)
        val wire = clientEnc.update(msg)
        assertArrayEquals(msg, proxyDec.update(wire))

        // proxy -> client direction
        val rev = prekeyIv.reversedArray()
        val proxyEnc = AesCtrStream(sha256(rev.copyOfRange(0, 32), secret), rev.copyOfRange(32, 48))
        val clientDec = AesCtrStream(sha256(rev.copyOfRange(0, 32), secret), rev.copyOfRange(32, 48))
        val reply = proxyEnc.update(msg)
        assertArrayEquals(msg, clientDec.update(reply))
    }

    @Test
    fun cryptoCtxFullBridgeSymmetry() {
        // Simulates: client sends -> cltDec -> tgEnc -> "telegram"; telegram replies -> tgDec -> cltEnc -> client.
        val secret = randomBytes(16)
        val prekeyIv = randomBytes(48)
        val relayInit = randomBytes(64)
        val ctx = CryptoCtx(prekeyIv, secret, relayInit)

        val data = randomBytes(500)

        // Client side (mirrors Telegram app):
        val clientToProxy = AesCtrStream(sha256(prekeyIv.copyOfRange(0, 32), secret), prekeyIv.copyOfRange(32, 48))
        clientToProxy.skip(64)
        val wireUp = clientToProxy.update(data)
        assertArrayEquals("cltDec", data, ctx.cltDec.update(wireUp))
        val toTelegram = ctx.tgEnc.update(data)

        // Telegram side decoding with raw relay key material (offset 64 after init):
        val tgDecSim = AesCtrStream(relayInit.copyOfRange(8, 40), relayInit.copyOfRange(40, 56))
        tgDecSim.skip(64)
        assertArrayEquals("tgEnc -> telegram", data, tgDecSim.update(toTelegram))

        // Telegram reply encrypted with reversed key material:
        val rev = relayInit.copyOfRange(8, 56).reversedArray()
        val tgEncSim = AesCtrStream(rev.copyOfRange(0, 32), rev.copyOfRange(32, 48))
        val replyWire = tgEncSim.update(data)
        assertArrayEquals("tgDec", data, ctx.tgDec.update(replyWire))
        val toClient = ctx.cltEnc.update(data)
        val clientDecSim = AesCtrStream(sha256(prekeyIv.reversedArray().copyOfRange(0, 32), secret),
            prekeyIv.reversedArray().copyOfRange(32, 48))
        assertArrayEquals("cltEnc -> client", data, clientDecSim.update(toClient))
    }

    // -------------------------------------------------------------- splitter

    @Test
    fun splitterIntermediatePackets() {
        val splitter = MsgSplitter(MsgSplitter.PROTO_INTERMEDIATE)
        // Two fake intermediate-transport packets.
        fun pkt(payload: ByteArray): ByteArray {
            val out = ByteArray(4 + payload.size)
            val len = payload.size
            out[0] = (len and 0xFF).toByte()
            out[1] = ((len ushr 8) and 0xFF).toByte()
            out[2] = ((len ushr 16) and 0xFF).toByte()
            out[3] = ((len ushr 24) and 0x7F).toByte()
            payload.copyInto(out, 4)
            return out
        }
        val p1 = pkt(randomBytes(100))
        val p2 = pkt(randomBytes(50))
        val stream = p1 + p2

        // Feed in awkward chunks.
        val parts = ArrayList<ByteArray>()
        var off = 0
        while (off < stream.size) {
            val n = minOf(7, stream.size - off)
            val chunk = stream.copyOfRange(off, off + n)
            parts += splitter.split(chunk, chunk) // plain == cipher for the test (splitter only reads lengths)
            off += n
        }
        // 100+4 and 50+4 sized packets; chunking may merge/split boundaries,
        // total must match and each part must be packet-aligned except possibly tails.
        val total = parts.sumOf { it.size }
        assertEquals(stream.size, total)
    }

    @Test
    fun splitterExactPacketBoundaries() {
        val splitter = MsgSplitter(MsgSplitter.PROTO_INTERMEDIATE)
        val payload = randomBytes(20)
        val p = ByteArray(24)
        p[0] = 20
        payload.copyInto(p, 4)
        val parts = splitter.split(p, p)
        assertEquals(1, parts.size)
        assertArrayEquals(p, parts[0])

        // Two packets at once -> two parts.
        val splitter2 = MsgSplitter(MsgSplitter.PROTO_INTERMEDIATE)
        val both = p + p
        val parts2 = splitter2.split(both, both)
        assertEquals(2, parts2.size)
    }

    // ------------------------------------------------------------ websocket

    @Test
    fun webSocketFrameCodecOverLoopback() {
        val server = ServerSocket(0)
        val port = server.localPort
        val received = java.util.concurrent.ArrayBlockingQueue<ByteArray>(4)
        val t = Thread {
            val s = server.accept()
            val ws = RawWebSocket(s.getInputStream(), s.getOutputStream())
            while (true) {
                val d = ws.recv() ?: break
                received.put(d)
            }
        }
        t.isDaemon = true
        t.start()

        val client = Socket("127.0.0.1", port)
        val ws = RawWebSocket(client.getInputStream(), client.getOutputStream())

        ws.send("hello telegram".toByteArray())
        ws.sendBatch(listOf("part1".toByteArray(), "part2".toByteArray()))

        assertEquals("hello telegram", String(received.poll(3, TimeUnit.SECONDS) ?: ByteArray(0)))
        assertEquals("part1", String(received.poll(3, TimeUnit.SECONDS) ?: ByteArray(0)))
        assertEquals("part2", String(received.poll(3, TimeUnit.SECONDS) ?: ByteArray(0)))

        ws.close()
        server.close()
    }

    @Test
    fun webSocketPingAndClose() {
        val server = ServerSocket(0)
        val port = server.localPort
        val done = java.util.concurrent.CountDownLatch(1)
        val t = Thread {
            try {
                val s = server.accept()
                s.soTimeout = 5000
                val out = s.getOutputStream()
                // 1) unmasked ping frame
                out.write(buildRawFrame(0x9, randomBytes(4)))
                out.flush()
                // 2) data frame
                val wsOut = RawWebSocket(s.getInputStream(), out)
                wsOut.send("after-ping".toByteArray())
                // 3) close frame
                wsOut.sendClose()
                done.countDown()
                Thread.sleep(300)
                s.close()
            } catch (e: Exception) {
                done.countDown()
            }
        }
        t.isDaemon = true
        t.start()

        val client = Socket("127.0.0.1", port)
        client.soTimeout = 8000
        val ws = RawWebSocket(client.getInputStream(), client.getOutputStream())
        // recv() must silently answer the ping and return the data frame.
        val data = ws.recv()
        assertEquals("after-ping", String(data ?: ByteArray(0)))
        // Next frame is close -> recv returns null.
        assertNull(ws.recv())
        assertTrue(done.await(5, TimeUnit.SECONDS))
        client.close()
        server.close()
    }

    private fun buildRawFrame(opcode: Int, data: ByteArray): ByteArray {
        val frame = ByteArray(2 + data.size)
        frame[0] = (0x80 or opcode).toByte()
        frame[1] = data.size.toByte() // unmasked
        data.copyInto(frame, 2)
        return frame
    }

    // ------------------------------------------------------------- cf domains

    @Test
    fun cfDomainDecoderMatchesReference() {
        val store = CfDomainStore(ProxyLog())
        assertEquals("pclead.co.uk", store.decodeDomain("virkgj.com"))
        assertEquals("nothingthere.co.uk", store.decodeDomain("zaftuzsftqdq.com"))
        assertEquals("stopblocking.co.uk", store.decodeDomain("efabnxaowuzs.com"))
        // bundled list sanity via public API
        val domains = store.domains()
        assertTrue("bundled domains should decode", domains.contains("pclead.co.uk"))
        assertTrue(domains.size >= 20)
    }

    @Test
    fun secretHelpers() {
        val hex = generateSecretHex()
        assertEquals(32, hex.length)
        val bytes = hexToBytes(hex)
        assertNotNull(bytes)
        assertEquals(16, bytes!!.size)
        assertNull(hexToBytes("zz"))
    }

    // ------------------------------------------------- new: extended coverage

    @Test
    fun webSocketLargeFrames126And127() {
        val server = ServerSocket(0)
        val port = server.localPort
        val received = java.util.concurrent.ArrayBlockingQueue<ByteArray>(8)
        val t = Thread {
            val s = server.accept()
            val ws = RawWebSocket(s.getInputStream(), s.getOutputStream())
            while (true) {
                val d = ws.recv() ?: break
                received.put(d)
            }
        }
        t.isDaemon = true
        t.start()

        val client = Socket("127.0.0.1", port)
        val ws = RawWebSocket(client.getInputStream(), client.getOutputStream())

        val small = randomBytes(200)   // 126 extended-length path
        val big = randomBytes(70_000)  // 64-bit length path
        ws.send(small)
        ws.send(big)

        assertArrayEquals(small, received.poll(5, TimeUnit.SECONDS))
        assertArrayEquals(big, received.poll(5, TimeUnit.SECONDS))

        ws.close()
        server.close()
    }

    @Test
    fun splitterAbridgedPackets() {
        val splitter = MsgSplitter(MsgSplitter.PROTO_ABRIDGED)
        // Abridged transport: 1-byte header, payload = (first & 0x7F) * 4
        fun pkt(payloadLen: Int): ByteArray {
            val out = ByteArray(1 + payloadLen)
            out[0] = (payloadLen / 4).toByte()
            randomBytes(payloadLen).copyInto(out, 1)
            return out
        }
        val p1 = pkt(12)
        val p2 = pkt(8)
        val both = p1 + p2
        val parts = splitter.split(both, both)
        assertEquals(2, parts.size)
        assertArrayEquals(p1, parts[0])
        assertArrayEquals(p2, parts[1])
    }

    @Test
    fun wsPoolBorrowsWarmedConnection() {
        // Fake "Telegram": loopback server that answers WS upgrades.
        val server = ServerSocket(0)
        val port = server.localPort
        val accepted = java.util.concurrent.CountDownLatch(4)
        val serverThread = Thread {
            try {
                while (accepted.count > 0) {
                    val s = server.accept()
                    accepted.countDown()
                    Thread {
                        try {
                            val ws = RawWebSocket(s.getInputStream(), s.getOutputStream())
                            while (ws.recv() != null) { /* drain */ }
                        } catch (_: Exception) {
                        }
                    }.apply { isDaemon = true; start() }
                }
            } catch (_: Exception) {
            }
        }
        serverThread.isDaemon = true
        serverThread.start()

        val log = ProxyLog()
        val pool = WsPool(log) { dcNum, isMediaPool, domain, path ->
            try {
                val s = Socket("127.0.0.1", port)
                // No TLS here — the pool dialer is injected, so plain WS is fine.
                val ws = RawWebSocket(s.getInputStream(), s.getOutputStream())
                // Perform a WS upgrade against the fake server manually:
                ws.send("upgrade".toByteArray())
                ws
            } catch (_: Exception) {
                null
            }
        }

        // Queue starts empty -> borrow returns null and triggers a refill.
        assertNull(pool.borrow(2, false))
        // Wait for the refill thread to warm the pool.
        var borrowed: RawWebSocket? = null
        val deadline = System.currentTimeMillis() + 5000
        while (borrowed == null && System.currentTimeMillis() < deadline) {
            borrowed = pool.borrow(2, false)
            if (borrowed == null) Thread.sleep(100)
        }
        assertNotNull("pool should warm a connection in background", borrowed)
        borrowed!!.close()
        pool.closeAll()
        server.close()
    }

    @Test
    fun dohParserExtractsIpv4() {
        val json = """{"Status":0,"TC":false,"RD":true,"RA":false,"AD":false,
            "Answer":[{"name":"kws2.web.telegram.org","type":1,"TTL":300,"data":"149.154.167.220"}]}"""
        assertEquals("149.154.167.220", Doh.parseFirstIp(json))
        assertNull(Doh.parseFirstIp("""{"Status":3,"Answer":[]}"""))
    }

    @Test
    fun workerPathFormat() {
        assertEquals(
            "/apiws?dst=149.154.167.51&dc=2",
            ProxyCore.workerPath(2, "149.154.167.51"),
        )
    }

    /**
     * Regression test for the mobile-network ANR (2026-12-12): a pool dial can
     * hang for tens of seconds on blocked networks; closeAll() (called from
     * stop/restart) must NOT wait for it — otherwise the caller (main thread)
     * freezes and Android shows "app not responding".
     */
    @Test
    fun poolCloseAllDoesNotWaitForStuckDial() {
        val log = ProxyLog()
        val dialStarted = java.util.concurrent.CountDownLatch(1)
        val releaseDial = java.util.concurrent.CountDownLatch(1)
        val pool = WsPool(log) { dcNum, isMediaPool, domain, path ->
            dialStarted.countDown()
            // Simulate a black-holed mobile network: dial hangs.
            releaseDial.await(15, TimeUnit.SECONDS)
            null
        }

        pool.scheduleRefill("2:false", 2, false)
        assertTrue("refill thread should start dialing", dialStarted.await(3, TimeUnit.SECONDS))

        // closeAll must return immediately even though the dial is still stuck.
        val t0 = System.currentTimeMillis()
        pool.closeAll()
        val elapsed = System.currentTimeMillis() - t0
        assertTrue("closeAll blocked for ${elapsed}ms — ANR regression", elapsed < 1000)

        releaseDial.countDown()
    }

    /**
     * Mobile-network fix: the direct-route circuit breaker must block the
     * direct path after a failure (so connections go to Cloudflare without
     * waiting for hanging dials), grow the cooldown exponentially, and reset
     * on success.
     */
    @Test
    fun directRouteGuardCooldown() {
        var nowMs = 1_000_000L
        val guard = DirectRouteGuard { nowMs }

        assertFalse(guard.isBlocked(2, false))

        // Failure #1 -> 30s cooldown.
        guard.markFailure(2, false)
        assertTrue(guard.isBlocked(2, false))
        assertEquals(30_000L, guard.blockedForMs(2, false))

        // Cooldown expires -> probe the direct route again.
        nowMs += 30_001
        assertFalse(guard.isBlocked(2, false))

        // Failure #2 -> 60s (exponential).
        guard.markFailure(2, false)
        assertEquals(60_000L, guard.blockedForMs(2, false))
        nowMs += 60_001

        // Failure #3 -> 120s.
        guard.markFailure(2, false)
        assertEquals(120_000L, guard.blockedForMs(2, false))

        // Success clears the state: next failure is back to the base 30s.
        nowMs += 120_001
        guard.markSuccess(2, false)
        assertFalse(guard.isBlocked(2, false))
        guard.markFailure(2, false)
        assertEquals(30_000L, guard.blockedForMs(2, false))

        // Media and non-media DCs are independent.
        assertFalse(guard.isBlocked(2, true))
        assertFalse(guard.isBlocked(4, false))

        // Cap at 5 minutes even after many consecutive failures.
        var now2 = 0L
        val guard2 = DirectRouteGuard { now2 }
        repeat(10) {
            guard2.markFailure(4, false)
            now2 += 400_000L // let each cooldown expire so failures accumulate
        }
        guard2.markFailure(4, false)
        assertEquals(300_000L, guard2.blockedForMs(4, false))
    }
}