package com.androksi.core

import java.io.EOFException
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.SecureRandom

/**
 * A single unauthenticated req_pq_multi. A TLS handshake or HTTP 101 alone
 * tells us nothing about the path between the relay and Telegram.
 * Never completes an authorization, uses an account or sends client traffic.
 * https://core.telegram.org/mtproto/auth_key
 */
internal object TelegramProbe {
    private val random = SecureRandom()

    fun run(
        signedDc: Int,
        send: (ByteArray) -> Unit,
        read: (ByteArray) -> Int,
        clientSecret: ByteArray? = null,
    ) {
        val init = MtProtoHandshake.generateRelayInit(
            MtProtoHandshake.PROTO_TAG_SECURE, signedDc, clientSecret = clientSecret,
        )
        fun stream(material: ByteArray): AesCtrStream {
            val key = material.copyOfRange(0, 32)
            return AesCtrStream(if (clientSecret == null) key else sha256(key, clientSecret),
                material.copyOfRange(32, 48))
        }
        val material = init.copyOfRange(8, 56)
        val enc = stream(material).apply { skip(64) }
        val dec = stream(material.reversedArray())
        val nonce = ByteArray(16).also(random::nextBytes)
        val now = System.currentTimeMillis()
        val messageId = ((now / 1000L) shl 32) or (((now % 1000) shl 32) / 1000 and -4L)
        val request = ByteBuffer.allocate(48).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(44).putLong(0).putLong(messageId).putInt(20)
            .putInt(0xbe7e8ef1.toInt()).put(nonce).putInt(random.nextInt()).array()
        send(init)
        send(enc.update(request))
        val buffer = ByteArray(4096)
        var received = 0
        var expected = 4
        val chunk = ByteArray(4096)
        while (received < expected) {
            val n = read(chunk)
            if (n <= 0) throw EOFException()
            if (n > buffer.size - received) throw IOException("Oversized MTProto reply")
            dec.update(chunk.copyOf(n)).copyInto(buffer, received)
            received += n
            if (received >= 4 && expected == 4) {
                val len = ByteBuffer.wrap(buffer).order(ByteOrder.LITTLE_ENDIAN).int
                if (len !in 64..4092) throw IOException("Invalid MTProto reply")
                expected = len + 4
            }
        }
        val data = ByteBuffer.wrap(buffer).order(ByteOrder.LITTLE_ENDIAN)
        val bodySize = data.getInt(20)
        if (data.getLong(4) != 0L || bodySize !in 44..(expected - 24) ||
            data.getInt(24) != 0x05162463 || !nonce.contentEquals(buffer.copyOfRange(28, 44))
        ) throw IOException("Unexpected MTProto response")
    }
}
