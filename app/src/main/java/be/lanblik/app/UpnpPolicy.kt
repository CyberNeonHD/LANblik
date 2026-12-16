package be.lanblik.app

import java.io.ByteArrayOutputStream
import java.net.URL

/** The phone's IPv4 subnet on the scanned Wi-Fi link. */
data class LocalSubnet(val address: String, val prefixLength: Int) {
    private val network = ipv4ToLong(address)
    private val mask = if (prefixLength in 1..30) {
        (0xFFFFFFFFL shl (32 - prefixLength)) and 0xFFFFFFFFL
    } else {
        null
    }

    val isUsable: Boolean
        get() = network != null && mask != null && isPrivateIpv4(address)

    fun contains(ip: String): Boolean {
        if (!isUsable) return false
        val value = ipv4ToLong(ip) ?: return false
        if (!isPrivateIpv4(ip)) return false
        return (value and mask!!) == (network!! and mask)
    }

    companion object {
        fun ipv4ToLong(ip: String): Long? {
            val parts = ip.trim().split('.')
            if (parts.size != 4) return null
            var value = 0L
            for (part in parts) {
                if (part.isEmpty() || part.length > 3 || part.any { !it.isDigit() }) return null
                val octet = part.toIntOrNull() ?: return null
                if (octet !in 0..255) return null
                value = (value shl 8) or octet.toLong()
            }
            return value
        }

        fun isPrivateIpv4(ip: String): Boolean {
            val value = ipv4ToLong(ip) ?: return false
            return when {
                value in 0x0A000000L..0x0AFFFFFFL -> true
                value in 0xAC100000L..0xAC1FFFFFL -> true
                value in 0xC0A80000L..0xC0A8FFFFL -> true
                value in 0xA9FE0000L..0xA9FEFFFFL -> true
                else -> false
            }
        }
    }
}

/** Restricts UPnP description requests to local HTTP URLs on the scanned subnet. */
object UpnpLocations {
    private const val MAX_URL_LENGTH = 512

    fun allowed(location: String, subnet: LocalSubnet?): URL? {
        if (subnet == null || !subnet.isUsable) return null
        val text = location.trim()
        if (text.isEmpty() || text.length > MAX_URL_LENGTH) return null
        if (text.any { it.isWhitespace() || it.isISOControl() }) return null
        val url = runCatching { URL(text) }.getOrNull() ?: return null
        if (url.protocol.lowercase() != "http") return null
        if (url.userInfo != null) return null
        if (!subnet.contains(url.host.orEmpty())) return null
        if (url.port == 0 || url.port > 65535) return null
        return url
    }
}

/** Extracts a bounded HTTP 200 response body without following redirects. */
object HttpBody {
    fun extract(raw: ByteArray): String? {
        if (raw.isEmpty()) return null
        val bounds = headerBounds(raw) ?: return null
        val headerText = String(raw, 0, bounds.first, Charsets.ISO_8859_1)
        val lines = headerText.split("\r\n", "\n")
        val statusLine = lines.firstOrNull() ?: return null
        if (!statusLine.startsWith("HTTP/")) return null
        val code = statusLine.split(' ').getOrNull(1)?.toIntOrNull() ?: return null
        if (code != 200) return null

        val headers = HashMap<String, String>()
        for (line in lines.drop(1)) {
            val colon = line.indexOf(':')
            if (colon > 0) {
                headers[line.substring(0, colon).trim().lowercase()] =
                    line.substring(colon + 1).trim()
            }
        }

        var body = raw.copyOfRange(bounds.second, raw.size)
        val declared = headers["content-length"]?.toIntOrNull()
        if (headers["content-length"] != null) {
            if (declared == null || declared < 0 || declared > body.size) return null
            body = body.copyOfRange(0, declared)
        }
        if (headers["transfer-encoding"]?.contains("chunked", ignoreCase = true) == true) {
            body = decodeChunked(body) ?: return null
        }
        return String(body, Charsets.UTF_8)
    }

    private fun headerBounds(raw: ByteArray): Pair<Int, Int>? {
        var index = 0
        while (index + 1 < raw.size) {
            if (raw[index] == '\r'.code.toByte() && raw[index + 1] == '\n'.code.toByte() &&
                index + 3 < raw.size &&
                raw[index + 2] == '\r'.code.toByte() && raw[index + 3] == '\n'.code.toByte()
            ) {
                return index to (index + 4)
            }
            if (raw[index] == '\n'.code.toByte() && raw[index + 1] == '\n'.code.toByte()) {
                return index to (index + 2)
            }
            index++
        }
        return null
    }

    private fun decodeChunked(data: ByteArray): ByteArray? {
        val out = ByteArrayOutputStream()
        var position = 0
        while (true) {
            val lineEnd = findCrlf(data, position) ?: return null
            val line = String(data, position, lineEnd - position, Charsets.ISO_8859_1)
                .substringBefore(';')
                .trim()
            val size = line.toIntOrNull(16) ?: return null
            if (size < 0) return null
            position = lineEnd + 2
            if (size == 0) return out.toByteArray()
            if (size > data.size - position) return null
            out.write(data, position, size)
            position += size
            if (position + 1 < data.size &&
                data[position] == '\r'.code.toByte() &&
                data[position + 1] == '\n'.code.toByte()
            ) {
                position += 2
            } else if (position < data.size && data[position] == '\n'.code.toByte()) {
                position += 1
            } else {
                return null
            }
        }
    }

    private fun findCrlf(data: ByteArray, start: Int): Int? {
        var index = start
        while (index + 1 < data.size) {
            if (data[index] == '\r'.code.toByte() && data[index + 1] == '\n'.code.toByte()) {
                return index
            }
            index++
        }
        return null
    }
}
