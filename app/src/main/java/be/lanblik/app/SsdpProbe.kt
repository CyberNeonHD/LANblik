package be.lanblik.app

import android.net.Network
import android.os.Handler
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.SocketTimeoutException
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Sends UPnP M-SEARCH requests. Devices reply directly to the phone, so no
 * multicast lock is needed. The search finds routers, TVs, consoles and NAS
 * boxes that never appear in mDNS results.
 */
internal class SsdpProbe(
    private val network: Network,
    private val handler: Handler
) {
    private val closed = AtomicBoolean(false)
    private var thread: Thread? = null
    @Volatile private var socket: DatagramSocket? = null

    fun start(done: (List<Announcement>?, String?) -> Unit) {
        thread = Thread({ search(done) }, "lanblik-ssdp").apply { start() }
    }

    fun cancel() {
        closed.set(true)
        runCatching { socket?.close() }
        thread?.interrupt()
    }

    private fun search(done: (List<Announcement>?, String?) -> Unit) {
        val found = LinkedHashMap<String, Announcement>()
        var error: String? = null
        try {
            val connection = DatagramSocket()
            socket = connection
            runCatching { network.bindSocket(connection) }
            connection.soTimeout = RECEIVE_TIMEOUT_MS

            val request = searchRequest()
            val group = InetAddress.getByName(MULTICAST_ADDRESS)
            val startedAt = System.currentTimeMillis()
            val deadline = startedAt + SEARCH_DURATION_MS
            var nextSend = startedAt
            val buffer = ByteArray(BUFFER_SIZE)

            while (!closed.get() && System.currentTimeMillis() < deadline) {
                val now = System.currentTimeMillis()
                if (now >= nextSend) {
                    runCatching {
                        connection.send(DatagramPacket(request, request.size, group, SSDP_PORT))
                    }
                    nextSend = now + SEND_INTERVAL_MS
                }

                val packet = DatagramPacket(buffer, buffer.size)
                try {
                    connection.receive(packet)
                } catch (timeout: SocketTimeoutException) {
                    continue
                }

                val ip = packet.address?.hostAddress?.substringBefore('%').orEmpty()
                if (ip.isEmpty()) continue
                val text = String(packet.data, 0, packet.length, Charsets.UTF_8)
                val item = parse(text, ip) ?: continue
                found[item.identity + "|" + item.ip] = item
            }
        } catch (e: Exception) {
            if (!closed.get()) error = "UPnP search is unavailable."
        } finally {
            runCatching { socket?.close() }
            if (!closed.get()) {
                handler.post { if (!closed.get()) done(found.values.toList(), error) }
            }
        }
    }

    private fun searchRequest(): ByteArray = (
        "M-SEARCH * HTTP/1.1\r\n" +
            "HOST: $MULTICAST_ADDRESS:$SSDP_PORT\r\n" +
            "MAN: \"ssdp:discover\"\r\n" +
            "MX: 2\r\n" +
            "ST: ssdp:all\r\n" +
            "USER-AGENT: Android/LANblik\r\n\r\n"
        ).toByteArray(Charsets.US_ASCII)

    /** Turns one SSDP response into an announcement. */
    private fun parse(text: String, ip: String): Announcement? {
        val headers = parseHeaders(text)
        val clues = listOf("st", "nt", "usn", "server")
            .joinToString(" ") { headers[it].orEmpty() }
            .lowercase()
        val kind = kindOf(clues)
        val usn = headers["usn"].orEmpty()
        val uuid = UUID_PATTERN.find(usn)?.groupValues?.get(1)
        val identity = uuid?.let { "uuid:" + it.lowercase() } ?: "ssdp:$ip"
        return Announcement(
            name = displayName(kind),
            type = SSDP_SERVICE_TYPE,
            ip = ip,
            kind = kind,
            source = "UPnP",
            identity = identity
        )
    }

    private fun parseHeaders(text: String): Map<String, String> {
        val headers = HashMap<String, String>()
        text.lineSequence().drop(1).forEach { line ->
            val colon = line.indexOf(':')
            if (colon > 0) {
                val name = line.substring(0, colon).trim().lowercase()
                headers[name] = line.substring(colon + 1).trim()
            }
        }
        return headers
    }

    private fun kindOf(clues: String): String = when {
        "internetgatewaydevice" in clues ||
            "wanconnectiondevice" in clues ||
            "router" in clues -> "Router"

        "mediarenderer" in clues || "mediaserver" in clues -> "Media"
        "printer" in clues -> "Printer"
        "storageserver" in clues || "nas" in clues -> "Storage"
        else -> "Device"
    }

    private fun displayName(kind: String): String = when (kind) {
        "Router" -> "Router"
        "Media" -> "Media device"
        "Printer" -> "Printer"
        "Storage" -> "Storage"
        else -> "UPnP device"
    }

    private companion object {
        const val MULTICAST_ADDRESS = "239.255.255.250"
        const val SSDP_PORT = 1900
        const val SEND_INTERVAL_MS = 1_400L
        const val SEARCH_DURATION_MS = 5_200L
        const val RECEIVE_TIMEOUT_MS = 600
        const val BUFFER_SIZE = 8192
        const val SSDP_SERVICE_TYPE = "_ssdp._tcp."

        val UUID_PATTERN = Regex("uuid:([0-9a-fA-F-]{8,})")
    }
}
