package com.androksi.core

/**
 * Splits a TCP stream of re-encrypted MTProto data into individual transport
 * packets so each can be sent as a separate WebSocket frame (as the reference
 * implementation does). Port of MsgSplitter from proxy/bridge.py.
 *
 * Performance: buffers are raw [ByteArray] (no per-byte boxing) and compaction
 * is a single [System.arraycopy]. The previous ArrayList<Byte> + removeAt(0)
 * version was O(n^2) with heavy GC pressure — it made uploads crawl and burned
 * CPU/battery on media-sized transfers.
 */
class MsgSplitter(private val protoType: Int) {

    companion object {
        const val PROTO_ABRIDGED = 0xEFEFEFEF.toInt()
        const val PROTO_INTERMEDIATE = 0xEEEEEEEE.toInt()
        const val PROTO_PADDED_INTERMEDIATE = 0xDDDDDDDD.toInt()

        fun protoTagToType(protoTag: ByteArray): Int {
            val full = (protoTag[0].toInt() and 0xFF) or
                ((protoTag[1].toInt() and 0xFF) shl 8) or
                ((protoTag[2].toInt() and 0xFF) shl 16) or
                ((protoTag[3].toInt() and 0xFF) shl 24)
            return when (full) {
                PROTO_INTERMEDIATE -> PROTO_INTERMEDIATE
                PROTO_PADDED_INTERMEDIATE -> PROTO_PADDED_INTERMEDIATE
                else -> PROTO_ABRIDGED
            }
        }
    }

    private var cipherBuf = ByteArray(4096)
    private var plainBuf = ByteArray(4096)
    private var cipherLen = 0
    private var plainLen = 0
    private var disabled = false

    /**
     * @param chunk ciphertext just produced (tg_enc output)
     * @param plain plaintext just decrypted (clt_dec output)
     * @return list of ciphertext slices, each aligned to an MTProto packet
     */
    fun split(chunk: ByteArray, plain: ByteArray, size: Int = chunk.size): List<ByteArray> {
        require(size in 0..minOf(chunk.size, plain.size))
        if (size == 0) return emptyList()
        if (disabled) return listOf(chunk.copyOf(size))
        ensureCapacity(size)
        System.arraycopy(chunk, 0, cipherBuf, cipherLen, size)
        cipherLen += size
        System.arraycopy(plain, 0, plainBuf, plainLen, size)
        plainLen += size

        val parts = ArrayList<ByteArray>(2)
        var offset = 0
        while (offset < cipherLen) {
            val packetLen = nextPacketLen(offset, cipherLen - offset) ?: break
            if (packetLen <= 0) {
                // Malformed framing — stop splitting, send the rest as-is.
                parts.add(cipherBuf.copyOfRange(offset, cipherLen))
                offset = cipherLen
                disabled = true
                break
            }
            parts.add(cipherBuf.copyOfRange(offset, offset + packetLen))
            offset += packetLen
        }

        if (offset > 0) {
            // Compact: drop the consumed head bytes with one fast native copy.
            val remC = cipherLen - offset
            System.arraycopy(cipherBuf, offset, cipherBuf, 0, remC)
            cipherLen = remC
            val remP = plainLen - offset
            System.arraycopy(plainBuf, offset, plainBuf, 0, remP)
            plainLen = remP
        }
        return parts
    }

    fun flush(): ByteArray? {
        if (cipherLen == 0) return null
        val tail = cipherBuf.copyOfRange(0, cipherLen)
        cipherLen = 0
        plainLen = 0
        return tail
    }

    private fun ensureCapacity(needed: Int) {
        val required = cipherLen + needed
        if (required > cipherBuf.size) {
            var newSize = cipherBuf.size
            while (newSize < required) newSize = newSize shl 1
            cipherBuf = cipherBuf.copyOf(newSize)
            plainBuf = plainBuf.copyOf(newSize)
        }
    }

    private fun nextPacketLen(offset: Int, avail: Int): Int? {
        if (avail <= 0) return null
        return when (protoType) {
            PROTO_ABRIDGED -> nextAbridgedLen(offset, avail)
            PROTO_INTERMEDIATE, PROTO_PADDED_INTERMEDIATE -> nextIntermediateLen(offset, avail)
            else -> 0
        }
    }

    private fun nextAbridgedLen(offset: Int, avail: Int): Int? {
        val first = plainBuf[offset].toInt() and 0xFF
        if (first == 0x7F || first == 0xFF) {
            if (avail < 4) return null
            val payloadLen = (plainBuf[offset + 1].toInt() and 0xFF) or
                ((plainBuf[offset + 2].toInt() and 0xFF) shl 8) or
                ((plainBuf[offset + 3].toInt() and 0xFF) shl 16)
            val len = payloadLen * 4
            if (len > 4 * 1024 * 1024) throw java.io.IOException("MTProto packet too large")
            return if (len <= 0) 0 else if (avail < len + 4) null else len + 4
        }
        val payloadLen = (first and 0x7F) * 4
        return if (payloadLen <= 0) 0 else if (avail < payloadLen + 1) null else payloadLen + 1
    }

    private fun nextIntermediateLen(offset: Int, avail: Int): Int? {
        if (avail < 4) return null
        val payloadLen = (plainBuf[offset].toInt() and 0xFF) or
            ((plainBuf[offset + 1].toInt() and 0xFF) shl 8) or
            ((plainBuf[offset + 2].toInt() and 0xFF) shl 16) or
            ((plainBuf[offset + 3].toInt() and 0x7F) shl 24)
        if (payloadLen > 4 * 1024 * 1024) throw java.io.IOException("MTProto packet too large")
        return if (payloadLen <= 0) 0 else if (avail < payloadLen + 4) null else payloadLen + 4
    }
}