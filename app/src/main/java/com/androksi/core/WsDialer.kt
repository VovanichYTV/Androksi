package com.androksi.core

import java.io.BufferedInputStream
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.security.MessageDigest
import java.security.SecureRandom
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

class WsHandshakeException(val status: Int) : IOException("HTTP $status")

/** One shared TLS session cache. The peer for SNI and verification is always
 * the DNS name, even when the TCP destination is a configured numeric IP. */
object WsDialer {
    private val factory by lazy { SSLSocketFactory.getDefault() as SSLSocketFactory }
    private val random = SecureRandom()

    fun dial(
        host: String, port: Int, sni: String, secure: Boolean,
        path: String = "/apiws", timeoutMs: Int = 3500,
        socket: Socket = Socket(),
    ): RawWebSocket {
        val deadline = System.nanoTime() + timeoutMs * 1_000_000L
        fun remaining(): Int {
            val left = (deadline - System.nanoTime()) / 1_000_000
            if (left <= 0) throw SocketTimeoutException()
            return left.toInt()
        }
        try {
            require(sni.matches(Regex("[a-zA-Z0-9.-]{1,253}")) && path.none { it <= ' ' })
            socket.tcpNoDelay = true
            socket.keepAlive = true
            socket.connect(InetSocketAddress(host, port), remaining())
            val stream = if (secure) {
                val ssl = factory.createSocket(socket, sni, port, true) as SSLSocket
                ssl.sslParameters = ssl.sslParameters.apply { endpointIdentificationAlgorithm = "HTTPS" }
                ssl.soTimeout = remaining()
                ssl.startHandshake()
                ssl
            } else socket

            val key = B64.encode(ByteArray(16).also(random::nextBytes))
            val output = stream.getOutputStream()
            output.write(("GET $path HTTP/1.1\r\nHost: $sni\r\nUpgrade: websocket\r\n" +
                "Connection: Upgrade\r\nSec-WebSocket-Key: $key\r\n" +
                "Sec-WebSocket-Version: 13\r\nSec-WebSocket-Protocol: binary\r\n\r\n")
                .toByteArray(Charsets.US_ASCII))
            output.flush()
            stream.soTimeout = remaining()

            // Read headers through the exact buffer used for subsequent frames.
            // A pipelined first frame must not be lost in a discarded Reader.
            val input = BufferedInputStream(stream.getInputStream(), 16 * 1024)
            var bytes = 0
            fun line(): String {
                val line = StringBuilder()
                while (++bytes <= 16384) {
                    if (bytes % 256 == 0) remaining()
                    when (val b = input.read()) {
                        -1 -> throw IOException("Incomplete upgrade")
                        10 -> return line.toString().trimEnd('\r')
                        else -> line.append(b.toChar())
                    }
                }
                throw IOException("Oversized upgrade")
            }
            val status = line().split(' ', limit = 3).getOrNull(1)?.toIntOrNull() ?: 0
            if (status != 101) throw WsHandshakeException(status)
            val headers = mutableMapOf<String, String>()
            while (true) {
                val header = line()
                if (header.isEmpty()) break
                headers[header.substringBefore(':').trim().lowercase()] = header.substringAfter(':').trim()
            }
            val expected = B64.encode(MessageDigest.getInstance("SHA-1")
                .digest((key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").toByteArray(Charsets.US_ASCII)))
            if (headers["sec-websocket-accept"] != expected ||
                !headers["upgrade"].equals("websocket", ignoreCase = true) ||
                headers["connection"]?.split(',')?.any { it.trim().equals("upgrade", true) } != true
            ) throw IOException("Invalid WebSocket upgrade")
            stream.soTimeout = 0
            return RawWebSocket(input, output, socket, stream)
        } catch (e: Exception) {
            runCatching { socket.close() }
            throw e
        }
    }
}
