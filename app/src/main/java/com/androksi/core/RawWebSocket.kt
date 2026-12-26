package com.androksi.core

import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.security.SecureRandom

/**
 * Minimal blocking WebSocket client (RFC 6455) over plain streams — just what
 * the MTProto bridge needs: binary frames out (masked, as browsers/clients do),
 * frames in (ping/pong/close handled), fragmentation reassembled.
 *
 * Mirrors proxy/raw_websocket.py from the reference implementation.
 */
class RawWebSocket(
    private val input: InputStream,
    private val output: OutputStream,
    private val raw: java.net.Socket? = null,
    private val stream: java.net.Socket? = null,
) : java.io.Closeable {

    fun timeout(ms: Int) { stream?.soTimeout = ms }


    companion object {
        const val OP_CONT = 0x0
        const val OP_TEXT = 0x1
        const val OP_BINARY = 0x2
        const val OP_CLOSE = 0x8
        const val OP_PING = 0x9
        const val OP_PONG = 0xA

        private const val MAX_FRAME = 8 * 1024 * 1024
        private val rng = SecureRandom()

        /** Close-reason codes -> human readable (subset of the reference list). */
        private val CLOSE_REASONS = mapOf(
            1000 to "normal", 1001 to "going away", 1002 to "protocol error",
            1003 to "unsupported data", 1006 to "abnormal closure",
            1007 to "invalid payload", 1008 to "policy violation",
            1009 to "too big", 1010 to "missing extension",
            1011 to "internal error", 1012 to "service restart",
            1013 to "try again later", 1014 to "bad gateway",
        )

        fun describeClose(code: Int): String = CLOSE_REASONS[code] ?: "code $code"
    }

    @Volatile
    var closed = false
        private set

    /**
     * Close code sent by the peer in the last CLOSE frame (-1 = none seen).
     * Diagnostics: the frontend's code tells apart protocol errors, policy
     * violations and server failures when a session is rejected.
     */
    @Volatile
    var lastCloseCode: Int = -1
        private set

    /** Round-trip time of the last ping/pong exchange in milliseconds (-1 = unknown). */
    @Volatile
    var lastPongRttMs: Long = -1
        private set

    private val pendingPingPayload = java.util.concurrent.atomic.AtomicReference<ByteArray?>()

    @Volatile
    private var pendingPingTimeMs = 0L

    private val writeLock = Any()
    // ------------------------------------------------------------------ write

    fun send(data: ByteArray) {
        if (closed) throw IOException("WebSocket closed")
        synchronized(writeLock) {
            output.write(buildFrame(OP_BINARY, data))
            output.flush()
        }
    }

    fun sendBatch(parts: List<ByteArray>) {
        if (parts.isEmpty()) return
        if (closed) throw IOException("WebSocket closed")
        synchronized(writeLock) {
            for (p in parts) output.write(buildFrame(OP_BINARY, p))
            output.flush()
        }
    }

    fun sendPing() {
        if (closed) return
        val payload = ByteArray(4)
        rng.nextBytes(payload)
        pendingPingPayload.set(payload)
        pendingPingTimeMs = System.currentTimeMillis()
        synchronized(writeLock) {
            output.write(buildFrame(OP_PING, payload))
            output.flush()
        }
    }

    fun sendClose() {
        if (closed) return
        closed = true
        try {
            synchronized(writeLock) {
                output.write(buildFrame(OP_CLOSE, ByteArray(0)))
                output.flush()
            }
        } catch (_: IOException) {
        }
    }

    private fun buildFrame(opcode: Int, data: ByteArray): ByteArray {
        val len = data.size
        val extLen = when {
            len < 126 -> 0
            len < 65536 -> 2
            else -> 8
        }
        val headerLen = 2 + extLen
        val frame = ByteArray(headerLen + 4 + len)
        frame[0] = (0x80 or opcode).toByte() // FIN + opcode
        when (extLen) {
            0 -> frame[1] = (0x80 or len).toByte()
            2 -> {
                frame[1] = (0x80 or 126).toByte()
                frame[2] = ((len ushr 8) and 0xFF).toByte()
                frame[3] = (len and 0xFF).toByte()
            }
            else -> {
                frame[1] = (0x80 or 127).toByte()
                // NOTE: len must be Long here — JVM masks Int shift counts mod 32,
                // so `int ushr 56` would silently become `int ushr 24`.
                val lenLong = len.toLong()
                for (i in 0 until 8) frame[2 + i] = ((lenLong ushr (56 - 8 * i)) and 0xFF).toByte()
            }
        }
        val maskKey = ByteArray(4).also(rng::nextBytes)
        var at = headerLen
        System.arraycopy(maskKey, 0, frame, at, 4)
        at += 4
        for (i in data.indices) {
            frame[at + i] = (data[i].toInt() xor maskKey[i and 3].toInt()).toByte()
        }
        return frame
    }

    // Server-to-client is a byte stream. Deliver partial data frames immediately,
    // including continuation frames, without allocating a frame-sized array.
    private var left = 0
    private var offset = 0
    private var finalFrame = true
    private var fragmented = false
    private var mask: ByteArray? = null
    @Volatile var lastRead = System.nanoTime()
        private set

    private fun octet(): Int = input.read().also { if (it < 0) throw EOFException() }

    private fun readPayload(buf: ByteArray): Int {
        val n = input.read(buf, 0, minOf(buf.size, left))
        if (n < 0) throw EOFException()
        mask?.let { key ->
            for (i in 0 until n) buf[i] = (buf[i].toInt() xor key[(offset + i) and 3].toInt()).toByte()
        }
        offset += n
        left -= n
        lastRead = System.nanoTime()
        return n
    }

    fun readChunk(buf: ByteArray): Int {
        require(buf.isNotEmpty())
        while (!closed) {
            if (left > 0) return readPayload(buf)
            val h = octet()
            val b = octet()
            val fin = h and 128 != 0
            val op = h and 15
            if (h and 112 != 0) throw IOException("Unsupported WebSocket extension")
            var n = b and 127
            if (n >= 126) {
                val count = if (n == 126) 2 else 8
                n = 0
                repeat(count) {
                    n = n * 256 + octet()
                    if (n > MAX_FRAME) throw IOException("Oversized WebSocket frame")
                }
            }
            mask = if (b and 128 != 0) ByteArray(4) { octet().toByte() } else null
            left = n
            offset = 0
            if (op < 8) {
                if (op !in OP_CONT..OP_BINARY || (op == OP_CONT) != fragmented)
                    throw IOException("Invalid continuation")
                fragmented = !fin
                finalFrame = fin
                continue
            }
            if (!fin || n > 125) throw IOException("Invalid control frame")
            val payload = ByteArray(n) { i ->
                (octet() xor (mask?.get(i and 3)?.toInt() ?: 0)).toByte()
            }
            left = 0
            lastRead = System.nanoTime()
            when (op) {
                OP_CLOSE -> {
                    lastCloseCode = if (n >= 2) ((payload[0].toInt() and 255) shl 8) or
                        (payload[1].toInt() and 255) else -1
                    return -1
                }
                OP_PING -> synchronized(writeLock) {
                    output.write(buildFrame(OP_PONG, payload))
                    output.flush()
                }
                OP_PONG -> if (pendingPingPayload.getAndSet(null)?.contentEquals(payload) == true) {
                    lastPongRttMs = (System.currentTimeMillis() - pendingPingTimeMs).coerceAtLeast(0)
                }
                else -> throw IOException("Invalid control opcode")
            }
        }
        return -1
    }

    /** Message-oriented adapter for diagnostic clients and tests. */
    fun recv(): ByteArray? {
        val buf = ByteArray(8192)
        val out = java.io.ByteArrayOutputStream()
        do {
            val n = readChunk(buf)
            if (n < 0) return null
            if (out.size() + n > MAX_FRAME) throw IOException("Oversized WebSocket message")
            out.write(buf, 0, n)
        } while (left > 0 || !finalFrame)
        return out.toByteArray()
    }

    override fun close() {
        closed = true
        // Closing the underlying socket first interrupts blocked TLS writes.
        if (raw != null) runCatching { raw?.close() }
        else {
            runCatching { input.close() }
            runCatching { output.close() }
        }
    }
}
