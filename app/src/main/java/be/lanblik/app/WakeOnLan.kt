package be.lanblik.app

/** Pure MAC normalization and Wake-on-LAN magic packet helpers. */
object WakeOnLan {
    private val SEPARATED = Regex("^[0-9A-Fa-f]{2}([:-][0-9A-Fa-f]{2}){5}$")
    private val PLAIN = Regex("^[0-9A-Fa-f]{12}$")

    fun normalizeMac(input: String?): String? {
        val text = input.orEmpty().trim()
        if (!SEPARATED.matches(text) && !PLAIN.matches(text)) return null
        val hex = text.filter { it.isLetterOrDigit() }.uppercase()
        if (hex.length != 12) return null
        return hex.chunked(2).joinToString(":")
    }

    fun magicPacket(input: String?): ByteArray? {
        val mac = normalizeMac(input) ?: return null
        val octets = mac.split(':').map { it.toInt(16).toByte() }
        val packet = ByteArray(102)
        for (position in 0 until 6) packet[position] = 0xFF.toByte()
        for (copy in 0 until 16) {
            val offset = 6 + copy * 6
            for (position in 0 until 6) packet[offset + position] = octets[position]
        }
        return packet
    }

    fun broadcastAddress(ip: String?, prefixLength: Int): String? {
        val address = LocalSubnet.ipv4ToLong(ip.orEmpty()) ?: return null
        if (prefixLength !in 1..30) return null
        val mask = (0xFFFFFFFFL shl (32 - prefixLength)) and 0xFFFFFFFFL
        val broadcast = (address and mask) or (mask.inv() and 0xFFFFFFFFL)
        return listOf(24, 16, 8, 0).joinToString(".") { shift ->
            ((broadcast shr shift) and 0xFF).toString()
        }
    }
}
