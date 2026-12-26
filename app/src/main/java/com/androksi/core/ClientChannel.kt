package com.androksi.core

import java.io.IOException
import java.net.Socket

/**
 * Client-side transport abstraction used by the bridge.
 *
 * Two implementations:
 *  - [SocketChannel]: the plain "dd" mode — raw TCP bytes.
 *  - [FakeTlsChannel]: the "ee" mode — MTProto bytes wrapped in fake TLS
 *    ApplicationData records (see [FakeTls]); reads unwrap records, writes
 *    wrap them.
 *
 * The proxy core works exclusively through this interface, so the Fake TLS
 * handshake is invisible to the routing/bridging logic.
 */
interface ClientChannel {

    /** Reads up to [len] bytes into [buf] at [off]; -1 on EOF. */
    fun read(buf: ByteArray, off: Int, len: Int): Int

    /** Reads up to [buf].size bytes; -1 on EOF. */
    fun read(buf: ByteArray): Int = read(buf, 0, buf.size)

    /** Blocks until exactly [n] bytes are read; throws on EOF. */
    fun readExactly(n: Int): ByteArray

    /** Writes all bytes (flushed). */
    fun write(data: ByteArray, n: Int = data.size)

    /**
     * Read timeout for blocking reads in milliseconds (0 = block forever).
     * The bridge sets a short timeout so its reader thread can notice a
     * route-teardown flag within a second instead of blocking on the socket.
     */
    fun setSocketTimeoutMs(ms: Int)

    /** Closes the underlying connection. */
    fun close()
}

/** Plain TCP client channel ("dd" secret). */
class SocketChannel(private val socket: Socket) : ClientChannel {
    private val input = socket.getInputStream()
    private val output = socket.getOutputStream()

    override fun read(buf: ByteArray, off: Int, len: Int): Int = input.read(buf, off, len)

    override fun readExactly(n: Int): ByteArray {
        val out = ByteArray(n)
        var off = 0
        while (off < n) {
            val r = input.read(out, off, n - off)
            if (r < 0) throw IOException("stream closed after $off/$n bytes")
            off += r
        }
        return out
    }

    override fun write(data: ByteArray, n: Int) {
        output.write(data, 0, n)
        output.flush()
    }

    override fun setSocketTimeoutMs(ms: Int) {
        try { socket.soTimeout = ms } catch (_: IOException) {}
    }

    override fun close() {
        try { socket.close() } catch (_: IOException) {}
    }
}

/**
 * Fake TLS client channel ("ee" secret).
 *
 * After the [FakeTls] handshake succeeded, the client sends the MTProto
 * obfuscated handshake — and all following session data — inside TLS
 * ApplicationData records. This channel transparently unwraps them on read
 * and wraps outgoing data the same way, so DPI on the wire sees plausible
 * TLS application traffic.
 */
class FakeTlsChannel(private val socket: Socket) : ClientChannel {
    private val input = socket.getInputStream()
    private val output = socket.getOutputStream()

    // Leftover payload of the current ApplicationData record.
    private var payload = ByteArray(0)
    private var payloadPos = 0

    override fun read(buf: ByteArray, off: Int, len: Int): Int {
        if (len <= 0) return 0
        while (true) {
            val avail = payload.size - payloadPos
            if (avail > 0) {
                val n = minOf(avail, len)
                System.arraycopy(payload, payloadPos, buf, off, n)
                payloadPos += n
                if (payloadPos >= payload.size) {
                    payload = ByteArray(0)
                    payloadPos = 0
                }
                return n
            }
            // Fetch the next record from the wire.
            val hdr = readFully(5) ?: return -1
            val rtype = hdr[0].toInt() and 0xFF
            val recLen = ((hdr[3].toInt() and 0xFF) shl 8) or (hdr[4].toInt() and 0xFF)
            when {
                rtype == FakeTls.RECORD_CCS -> {
                    // ChangeCipherSpec: skipped (the reference ignores it too).
                    if (recLen > 0 && readFully(recLen) == null) return -1
                }
                rtype == FakeTls.RECORD_APPDATA -> {
                    payload = if (recLen > 0) readFully(recLen) ?: return -1 else ByteArray(0)
                    payloadPos = 0
                }
                else -> {
                    // Alert / unexpected handshake message after the fake
                    // handshake — the client is done (or probing); EOF.
                    return -1
                }
            }
        }
    }

    private fun readFully(n: Int): ByteArray? {
        val out = ByteArray(n)
        var off = 0
        while (off < n) {
            val r = input.read(out, off, n - off)
            if (r < 0) return null
            off += r
        }
        return out
    }

    override fun readExactly(n: Int): ByteArray {
        val out = ByteArray(n)
        var off = 0
        while (off < n) {
            val r = read(out, off, n - off)
            if (r < 0) throw IOException("Fake TLS stream closed after $off/$n bytes")
            off += r
        }
        return out
    }

    override fun write(data: ByteArray, n: Int) {
        output.write(FakeTls.wrapTlsRecord(if (n == data.size) data else data.copyOf(n)))
        output.flush()
    }

    override fun setSocketTimeoutMs(ms: Int) {
        try { socket.soTimeout = ms } catch (_: IOException) {}
    }

    override fun close() {
        try { socket.close() } catch (_: IOException) {}
    }
}