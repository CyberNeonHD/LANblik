package be.lanblik.app

import java.io.ByteArrayOutputStream

/**
 * Minimal DNS packet writer and reader for reverse (PTR) lookups.
 *
 * DNS is a binary wire format (RFC 1035): the header is six 16-bit big-endian
 * fields, names are length-prefixed labels, and a name may be compressed into
 * a 2-byte pointer. Android ships no encoder for this, so the packet is built
 * byte by byte. The helpers below keep the protocol details in one place:
 * callers deal in names and integers, not offsets, shifts and masks.
 */
internal object DnsPacket {
    private const val TYPE_PTR = 12
    private const val CLASS_IN = 1
    private const val FLAG_RESPONSE = 0x8000
    private const val QUERY_FLAGS = 0x0100 // standard query, recursion desired
    private const val LABEL_MAX = 63
    private const val POINTER_MASK = 0xC0
    private const val POINTER_VALUE_BITS = 0x3F
    private const val MAX_POINTER_JUMPS = 10

    /**
     * Builds a PTR question, for example 10.0.0.5 becomes 5.0.0.10.in-addr.arpa.
     */
    fun query(ip: String, id: Int): ByteArray =
        PacketWriter()
            .writeShort(id)        // transaction id, echoed back by the server
            .writeShort(QUERY_FLAGS)
            .writeShort(1)         // question count
            .writeShort(0)         // answer count
            .writeShort(0)         // authority count
            .writeShort(0)         // additional count
            .writeName(ip.split('.').reversed().joinToString(".") + ".in-addr.arpa")
            .writeShort(TYPE_PTR)
            .writeShort(CLASS_IN)
            .toByteArray()

    /**
     * Reads the first PTR answer from a response and returns it as
     * `address to hostname`, using only the short host label.
     */
    fun parse(data: ByteArray, length: Int, ids: Map<Int, String>): Pair<String, String>? {
        val reader = PacketReader(data, length.coerceAtMost(data.size))
        val id = reader.readShort() ?: return null
        val ip = ids[id] ?: return null
        val flags = reader.readShort() ?: return null
        if (flags and FLAG_RESPONSE == 0) return null
        val questions = reader.readShort() ?: return null
        val answers = reader.readShort() ?: return null
        if (!reader.skip(4)) return null // authority count + additional count

        repeat(questions) {
            if (!reader.skipName()) return null
            if (!reader.skip(4)) return null // type + class
        }
        repeat(answers) {
            if (!reader.skipName()) return null
            val type = reader.readShort() ?: return null
            if (!reader.skip(6)) return null // class + time to live
            val size = reader.readShort() ?: return null
            val valueStart = reader.offset
            if (type == TYPE_PTR) {
                val name = reader.readName() ?: return null
                val host = name.trimEnd('.').substringBefore('.')
                if (host.isNotEmpty()) return ip to host
            }
            if (!reader.seek(valueStart + size)) return null
        }
        return null
    }

    /** Appends DNS fields in network byte order. */
    private class PacketWriter {
        private val out = ByteArrayOutputStream(64)

        fun writeShort(value: Int) = apply {
            out.write((value shr 8) and 0xFF)
            out.write(value and 0xFF)
        }

        fun writeName(name: String) = apply {
            for (label in name.split('.')) {
                if (label.isEmpty()) continue
                val bytes = label.toByteArray(Charsets.US_ASCII)
                require(bytes.size <= LABEL_MAX) { "DNS label too long: $label" }
                out.write(bytes.size)
                out.write(bytes)
            }
            out.write(0) // end of name
        }

        fun toByteArray(): ByteArray = out.toByteArray()
    }

    /** Walks a response without exposing raw offsets to the caller. */
    private class PacketReader(private val data: ByteArray, private val limit: Int) {
        var offset = 0
            private set

        fun readByte(): Int? {
            if (offset >= limit) return null
            return data[offset++].toInt() and 0xFF
        }

        fun readShort(): Int? {
            if (offset + 2 > limit) return null
            val value = ((data[offset].toInt() and 0xFF) shl 8) or (data[offset + 1].toInt() and 0xFF)
            offset += 2
            return value
        }

        fun skip(count: Int): Boolean {
            if (offset + count > limit) return false
            offset += count
            return true
        }

        fun seek(position: Int): Boolean {
            if (position < 0 || position > limit) return false
            offset = position
            return true
        }

        /** Skips a name, following compression pointers. */
        fun skipName(): Boolean {
            while (true) {
                val labelLength = readByte() ?: return false
                when {
                    labelLength == 0 -> return true
                    labelLength and POINTER_MASK == POINTER_MASK -> return readByte() != null
                    labelLength > LABEL_MAX -> return false
                    else -> if (!skip(labelLength)) return false
                }
            }
        }

        /** Reads a name, following compression pointers back into the packet. */
        fun readName(): String? {
            val labels = mutableListOf<String>()
            var position = offset
            var resumeAt = -1
            var jumps = 0
            while (true) {
                if (position >= limit) return null
                val labelLength = data[position].toInt() and 0xFF
                when {
                    labelLength == 0 -> {
                        offset = if (resumeAt >= 0) resumeAt else position + 1
                        return labels.joinToString(".")
                    }
                    labelLength and POINTER_MASK == POINTER_MASK -> {
                        if (position + 1 >= limit || ++jumps > MAX_POINTER_JUMPS) return null
                        if (resumeAt < 0) resumeAt = position + 2
                        val pointer = ((labelLength and POINTER_VALUE_BITS) shl 8) or
                            (data[position + 1].toInt() and 0xFF)
                        if (pointer >= limit) return null
                        position = pointer
                    }
                    labelLength > LABEL_MAX || position + 1 + labelLength > limit -> return null
                    else -> {
                        labels.add(String(data, position + 1, labelLength, Charsets.US_ASCII))
                        position += 1 + labelLength
                    }
                }
            }
        }
    }
}
