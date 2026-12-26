package com.androksi.core

import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.random.Random

/** Local deterministic peer. No real accounts, files, DCs or remote requests. */
class MediaRelayTest {
    private fun listener() = ServerSocket(0, 10, InetAddress.getByName("127.0.0.1"))
    private val secret = "0102030405060708090a0b0c0d0e0f10"
    private fun route(server: ServerSocket, via: Via = Via.WEB) =
        Route(via, "127.0.0.1", secure = false, port = server.localPort)

    private fun upgrade(s: Socket, suffix: ByteArray = byteArrayOf(), bad: Boolean = false) {
        s.soTimeout = 8000
        s.tcpNoDelay = true
        val input = s.getInputStream().bufferedReader()
        var key = ""
        while (true) {
            val line = input.readLine() ?: throw IOException("No upgrade")
            if (line.isBlank()) break
            if (line.startsWith("Sec-WebSocket-Key:")) key = line.substringAfter(":").trim()
        }
        val value = if (bad) "invalid" else B64.encode(MessageDigest.getInstance("SHA-1")
            .digest((key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").toByteArray()))
        s.getOutputStream().write(("HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\n" +
            "Connection: Upgrade\r\nSec-WebSocket-Accept: $value\r\n\r\n").toByteArray() + suffix)
    }

    private fun serverFrame(s: Socket, bytes: ByteArray) {
        val out = DataOutputStream(s.getOutputStream())
        out.writeByte(130)
        if (bytes.size < 126) out.writeByte(bytes.size)
        else { out.writeByte(127); out.writeLong(bytes.size.toLong()) }
        out.write(bytes)
    }

    private fun streams(init: ByteArray, client: Boolean): Pair<AesCtrStream, AesCtrStream> {
        val k = init.copyOfRange(8, 56)
        fun cipher(x: ByteArray): AesCtrStream {
            val key = x.copyOfRange(0, 32)
            return AesCtrStream(if (client) sha256(key, hexToBytes(secret)!!) else key, x.copyOfRange(32, 48))
        }
        return cipher(k).apply { skip(64) } to cipher(k.reversedArray())
    }

    private fun probe(s: Socket, corrupt: Boolean = false) {
        upgrade(s)
        val ws = RawWebSocket(s.getInputStream(), s.getOutputStream())
        val (read, send) = streams(ws.recv()!!, false)
        val query = read.update(ws.recv()!!)
        val reply = ByteBuffer.allocate(88).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(84).putLong(0).putLong(1).putInt(64).putInt(0x05162463)
            .put(query, 28, 16).array()
        if (corrupt) reply[31] = reply[31].inc()
        serverFrame(s, send.update(reply))
    }

    private fun task(block: () -> Unit): FutureTask<Unit> =
        FutureTask(block).also { thread(isDaemon = true, name = "test-dc") { it.run() } }

    @Test(timeout = 20000)
    fun silentRouteLosesAndEightMiBReturnUnchanged() {
        listener().use { silent -> listener().use { live ->
            val dead = task {
                silent.accept().use { s ->
                    upgrade(s)
                    val ws = RawWebSocket(s.getInputStream(), s.getOutputStream())
                    assertEquals(64, ws.recv()!!.size)
                    assertEquals(48, ws.recv()!!.size)
                    // Silent path accepted WS and received a synthetic probe only.
                    assertEquals(-1, s.getInputStream().read())
                }
            }
            val packet = ByteBuffer.allocate(512 * 1024 + 4).order(ByteOrder.LITTLE_ENDIAN)
                .putInt(512 * 1024).put(Random(41).nextBytes(512 * 1024)).array()
            val count = 16
            val remote = task {
                live.accept().use { probe(it) }
                live.accept().use { s ->
                    upgrade(s)
                    val ws = RawWebSocket(s.getInputStream(), s.getOutputStream())
                    val (read, send) = streams(ws.recv()!!, false)
                    repeat(count) {
                        val data = read.update(ws.recv()!!)
                        assertArrayEquals(packet, data)
                        serverFrame(s, send.update(data))
                    }
                }
            }
            val core = ProxyCore(ProxyConfig(port = 0, secretHex = secret, cfEnabled = false,
                bufferKb = 32, wsPoolSize = 0, verbose = true))
            core.routeOverride = { t ->
                check(t == Target(4, true))
                listOf(route(silent), route(live, Via.CF))
            }
            core.start()
            try {
                Socket("127.0.0.1", core.boundPort).use { client ->
                    client.soTimeout = 8000
                    client.tcpNoDelay = true
                    val init = MtProtoHandshake.generateRelayInit(MtProtoHandshake.PROTO_TAG_SECURE,
                        -4, clientSecret = hexToBytes(secret))
                    val (send, read) = streams(init, true)
                    val out = client.getOutputStream()
                    val input = DataInputStream(client.getInputStream())
                    val start = System.nanoTime()
                    out.write(init)
                    repeat(count) { i ->
                        val wire = send.update(packet)
                        out.write(wire, 0, 3)
                        out.write(wire, 3, wire.size - 3)
                        val reply = ByteArray(packet.size)
                        input.readFully(reply)
                        assertArrayEquals(packet, read.update(reply))
                        if (i == 0) println("First round trip with silent primary: " +
                            (System.nanoTime() - start) / 1_000_000 + " ms")
                    }
                    println("8 MiB each direction, including failover: " +
                        (System.nanoTime() - start) / 1_000_000 + " ms")
                }
                remote.get(2, TimeUnit.SECONDS)
                dead.get(2, TimeUnit.SECONDS)
                assertEquals(1L, core.stats.connectionsCf.get())
                assertEquals(0L, core.stats.connectionsWs.get())
                assertEquals(packet.size.toLong() * count, core.stats.bytesDown.get())
                assertEquals(core.stats.bytesDown.get(), core.stats.bytesUp.get())
                assertFalse(core.log.snapshot().any { it.message.contains(secret) })
            } finally { core.shutdown() }
        } }
    }

    @Test fun invalidReplyIsNotAWorkingRoute() {
        listener().use { wrong ->
            val task = task { wrong.accept().use { probe(it, true) } }
            val log = ProxyLog()
            RoutePlanner(ProxyConfig(secretHex = secret), CfDomainStore(log),
                ProxyStats(), log) { listOf(route(wrong)) }.use {
                assertNull(it.check(Target(2, false)))
            }
            task.get(2, TimeUnit.SECONDS)
        }
    }

    @Test fun websocketUpgradePreservesImmediateBytesAndRejectsBadAccept() {
        listener().use { srv ->
            val peer = task {
                srv.accept().use { upgrade(it, byteArrayOf(0x82.toByte(), 2, 1, 2)) }
                srv.accept().use { upgrade(it, bad = true) }
            }
            route(srv).dial().use { assertArrayEquals(byteArrayOf(1, 2), it.ws!!.recv()) }
            assertThrows(IOException::class.java) { route(srv).dial().close() }
            peer.get(2, TimeUnit.SECONDS)
        }
    }

    @Test fun malformedLengthsAreRejectedWithoutLargeAllocations() {
        val splitter = MsgSplitter(MsgSplitter.PROTO_PADDED_INTERMEDIATE)
        val huge = byteArrayOf(-1, -1, -1, 127)
        assertThrows(IOException::class.java) { splitter.split(huge, huge) }
        val ws = RawWebSocket(ByteArrayInputStream(byteArrayOf(-126, 127) + ByteArray(8) { -1 }),
            ByteArrayOutputStream())
        assertThrows(IOException::class.java) { ws.recv() }
    }

    @Test fun userDomainsAreNeverDecodedAsBundledNames() {
        val store = CfDomainStore(ProxyLog())
        store.userDomains = listOf("Example.COM", "x.net")
        assertEquals(listOf("example.com", "x.net"), store.userDomains)
        store.loadCached(listOf("cached.com"))
        assertTrue("cached.com" in store.domains())
    }

    @Test fun bindConflictAndStopReleasePort() {
        val p = ProxyCore(ProxyConfig(port = 0, secretHex = secret, cfEnabled = false))
        p.routeOverride = { emptyList() }
        p.start()
        val second = ProxyCore(ProxyConfig(port = p.boundPort, secretHex = secret, cfEnabled = false))
        second.routeOverride = { emptyList() }
        try {
            assertThrows(java.net.BindException::class.java) { second.start() }
            p.shutdown()
            second.start()
            assertTrue(second.running)
        } finally { p.shutdown(); second.shutdown() }
    }

    @Test fun obsoleteEntriesCannotCauseAnImmediateRetryLoop() {
        val c = ProxyCore(ProxyConfig(port = 0, secretHex = secret, cfEnabled = false))
        c.routeOverride = { emptyList() }
        c.start()
        val clients = ArrayList<Socket>()
        try {
            repeat(8) {
                clients += Socket("127.0.0.1", c.boundPort).apply {
                    getOutputStream().write(ByteArray(64))
                }
            }
            clients.first().soTimeout = 350
            assertThrows(java.net.SocketTimeoutException::class.java) { clients.first().getInputStream().read() }
            assertEquals(8L, c.stats.connectionsBad.get())
            assertEquals(0L, c.stats.connectionsTotal.get())
            assertEquals(1, c.log.snapshot().count { it.message.contains("отклонена") })
        } finally {
            c.shutdown()
            clients.forEach { it.close() }
        }
    }
    @Test fun manualRecheckRecoversImmediatelyAfterTemporaryFailure() {
        listener().use { local ->
            val t = Target(2, false)
            val peer = task {
                local.accept().use { probe(it, corrupt = true) }
                local.accept().use { probe(it) }
            }
            val log = ProxyLog()
            RoutePlanner(ProxyConfig(secretHex = secret, wsPoolSize = 0), CfDomainStore(log),
                ProxyStats(), log) { listOf(route(local)) }.use {
                assertNull(it.check(t))
                assertNull(it.lastCheck(t))
                val fresh = it.check(t)
                assertEquals("WebSocket", fresh?.via)
                assertEquals(fresh, it.lastCheck(t))
                assertNull(it.lastCheck(Target(4, true)))
            }
            peer.get(2, TimeUnit.SECONDS)
        }
    }
    @Test fun clearRelayRequiresOptInAndBothNormalAndPersonalRoutesKeepTls() {
        val log = ProxyLog()
        val store = CfDomainStore(log)
        for (enabled in listOf(false, true)) {
            val config = ProxyConfig(secretHex = secret, allowCfFallback80 = enabled,
                cfWorkerDomains = listOf("private.example.workers.dev"))
            RoutePlanner(config, store, ProxyStats(), log).use { planner ->
                val options = planner.candidates(Target(2, false), false)
                assertEquals(enabled, options.any { it.plainRelay })
                assertTrue(options.filter { it.via == Via.WORKER || it.via == Via.WEB }.all { it.secure })
                assertTrue(options.any { it.via == Via.CF && it.secure })
                assertTrue(options.filter { it.plainRelay }.all { it.port == 80 && it.via == Via.CF })
            }
        }
    }

    @Test fun normalRouteAlwaysHasPriorityOverOptedInFallback() {
        listener().use { primary -> listener().use { secondary ->
            val t = Target(2, false)
            val log = ProxyLog()
            val store = CfDomainStore(log)
            val backup = route(secondary, Via.CF).copy(base = store.domains().first())
            val cfg = ProxyConfig(secretHex = secret, wsPoolSize = 0, allowCfFallback80 = true)
            val peer = task { primary.accept().use { probe(it) } }
            RoutePlanner(cfg, store, ProxyStats(), log) { listOf(backup, route(primary)) }.use {
                assertEquals("WebSocket", it.check(t)?.via)
            }
            peer.get(2, TimeUnit.SECONDS)
            secondary.soTimeout = 350
            assertThrows(java.net.SocketTimeoutException::class.java) { secondary.accept().close() }
        } }
    }

    @Test fun optedInRelayRecoversAfterRejectedPrimaryReply() {
        listener().use { primary -> listener().use { secondary ->
            val t = Target(4, true)
            val log = ProxyLog()
            val store = CfDomainStore(log)
            val backup = route(secondary, Via.CF).copy(base = store.domains().first())
            val cfg = ProxyConfig(secretHex = secret, wsPoolSize = 0, allowCfFallback80 = true)
            val peer = task {
                primary.accept().use { probe(it, corrupt = true) }
                secondary.accept().use { probe(it) }
            }
            RoutePlanner(cfg, store, ProxyStats(), log) { listOf(route(primary), backup) }.use {
                assertEquals("CF · 80", it.check(t)?.via)
            }
            peer.get(2, TimeUnit.SECONDS)
        } }
    }
}
