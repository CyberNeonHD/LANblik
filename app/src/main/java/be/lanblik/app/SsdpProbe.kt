package be.lanblik.app

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.os.Handler
import java.io.ByteArrayOutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.URL
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Sends UPnP M-SEARCH requests. Devices reply directly to the phone, so no
 * multicast lock is needed. The search finds routers, TVs, consoles and NAS
 * boxes that never appear in mDNS results.
 */
internal class SsdpProbe(
    context: Context,
    private val network: Network,
    private val handler: Handler
) {
    private val connectivity = context.getSystemService(ConnectivityManager::class.java)
    private val closed = AtomicBoolean(false)
    private var thread: Thread? = null
    @Volatile private var socket: DatagramSocket? = null
    private val fetchSockets = Collections.synchronizedSet(mutableSetOf<Socket>())
    @Volatile private var fetchPool: ExecutorService? = null

    fun start(done: (List<Announcement>?, String?) -> Unit) {
        thread = Thread({ search(done) }, "lanblik-ssdp").apply { start() }
    }

    fun cancel() {
        closed.set(true)
        runCatching { socket?.close() }
        closeFetchSockets()
        fetchPool?.shutdownNow()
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
            if (!closed.get() && found.isNotEmpty()) {
                runCatching { enrichDescriptions(found) }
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
            identity = identity,
            location = headers["location"].orEmpty(),
            server = headers["server"].orEmpty(),
            usn = usn
        )
    }

    private fun enrichDescriptions(found: LinkedHashMap<String, Announcement>) {
        val link = connectivity?.getLinkProperties(network) ?: return
        val linkAddress = link.linkAddresses.firstOrNull {
            it.address is Inet4Address && !it.address.isLinkLocalAddress
        } ?: link.linkAddresses.firstOrNull { it.address is Inet4Address } ?: return
        val subnet = LocalSubnet(linkAddress.address.hostAddress.orEmpty(), linkAddress.prefixLength)
        if (!subnet.isUsable) return

        val locations = found.values
            .map { it.location }
            .filter { it.isNotEmpty() }
            .distinct()
            .mapNotNull { location -> UpnpLocations.allowed(location, subnet)?.let { location to it } }
            .take(MAX_DESCRIPTIONS)
        if (locations.isEmpty()) return

        val identities = ConcurrentHashMap<String, DeviceIdentity>()
        val service = Executors.newFixedThreadPool(minOf(MAX_FETCH_THREADS, locations.size))
        fetchPool = service
        for ((location, url) in locations) {
            if (closed.get()) break
            service.execute {
                if (closed.get()) return@execute
                val identity = fetchDescription(url)
                if (!identity.isEmpty) identities[location] = identity
            }
        }
        service.shutdown()
        try {
            if (!service.awaitTermination(FETCH_BUDGET_MS, TimeUnit.MILLISECONDS)) {
                closeFetchSockets()
                service.shutdownNow()
            }
        } catch (e: InterruptedException) {
            service.shutdownNow()
            Thread.currentThread().interrupt()
        } finally {
            fetchPool = null
        }
        if (closed.get()) return

        val byIp = HashMap<String, DeviceIdentity>()
        for (item in found.values) {
            val identity = identities[item.location] ?: continue
            byIp[item.ip] = byIp[item.ip]?.fillMissing(identity) ?: identity
        }
        for ((key, item) in found.toList()) {
            val identity = identities[item.location] ?: byIp[item.ip] ?: continue
            found[key] = item.copy(
                manufacturer = identity.manufacturer,
                model = identity.model,
                modelNumber = identity.modelNumber,
                serial = identity.serial,
                firmware = identity.firmware,
                presentationUrl = identity.presentationUrl
            )
        }
    }

    private fun fetchDescription(url: URL): DeviceIdentity {
        val socket = Socket()
        fetchSockets += socket
        try {
            socket.tcpNoDelay = true
            socket.soTimeout = READ_TIMEOUT_MS
            network.bindSocket(socket)
            val port = if (url.port == -1) 80 else url.port
            socket.connect(InetSocketAddress(url.host, port), CONNECT_TIMEOUT_MS)
            val path = url.file.ifEmpty { "/" }
            val hostHeader = if (url.port == -1) url.host else "${url.host}:${url.port}"
            val request = "GET $path HTTP/1.1\r\n" +
                "Host: $hostHeader\r\n" +
                "Connection: close\r\n" +
                "Accept: application/xml, text/xml\r\n" +
                "User-Agent: Android/LANblik\r\n\r\n"
            val output = socket.getOutputStream()
            output.write(request.toByteArray(Charsets.US_ASCII))
            output.flush()
            val raw = readCapped(socket) ?: return DeviceIdentity()
            val body = HttpBody.extract(raw) ?: return DeviceIdentity()
            return UpnpDescription.parse(body, url.toExternalForm())
        } catch (e: Exception) {
            return DeviceIdentity()
        } finally {
            fetchSockets -= socket
            runCatching { socket.close() }
        }
    }

    private fun readCapped(socket: Socket): ByteArray? {
        val input = socket.getInputStream()
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(4096)
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            if (out.size() + read > MAX_DESCRIPTION_BYTES) return null
            out.write(buffer, 0, read)
        }
        return out.toByteArray()
    }

    private fun closeFetchSockets() {
        val copy = synchronized(fetchSockets) { fetchSockets.toList() }
        copy.forEach { runCatching { it.close() } }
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
        const val MAX_DESCRIPTIONS = 12
        const val MAX_FETCH_THREADS = 6
        const val CONNECT_TIMEOUT_MS = 600
        const val READ_TIMEOUT_MS = 700
        const val FETCH_BUDGET_MS = 1_600L
        const val MAX_DESCRIPTION_BYTES = 64 * 1024

        val UUID_PATTERN = Regex("uuid:([0-9a-fA-F-]{8,})")
    }
}
