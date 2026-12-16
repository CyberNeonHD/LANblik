package be.lanblik.app

import org.json.JSONArray
import org.json.JSONObject
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.PortUnreachableException
import java.net.SocketTimeoutException
import java.util.Locale

/** One port probe result. Status is one of [PortStatus]. */
data class PortResult(val port: Int, val status: String)

object PortStatus {
    const val OPEN = "Open"
    const val CLOSED = "Closed"
    const val FILTERED = "Filtered"
    val ORDER = listOf(OPEN, CLOSED, FILTERED)
}

data class PortSpec(val port: Int, val service: String)

/** Persisted summary of the most recent inspection stored on one device. */
data class PortInspection(val at: Long, val open: List<Int>)

/**
 * Pure port catalog, classification, formatting and persistence helpers.
 * The network probe only checks whether a TCP connection is accepted, refused
 * or unanswered; it never reads banners or payloads.
 */
object PortInspector {
    const val DEVICE_KEY = "portInspection"
    const val MIN_PORT = 1
    const val MAX_PORT = 65535

    val PORTS: List<PortSpec> = listOf(
        PortSpec(22, "SSH"),
        PortSpec(23, "Telnet"),
        PortSpec(53, "DNS"),
        PortSpec(80, "HTTP web UI"),
        PortSpec(139, "SMB (NetBIOS)"),
        PortSpec(443, "HTTPS web UI"),
        PortSpec(445, "SMB file sharing"),
        PortSpec(548, "AFP file sharing"),
        PortSpec(554, "RTSP camera stream"),
        PortSpec(631, "IPP printing"),
        PortSpec(1883, "MQTT"),
        PortSpec(2049, "NFS"),
        PortSpec(3389, "RDP remote desktop"),
        PortSpec(5000, "OctoPrint / HTTP web UI"),
        PortSpec(5357, "WSD printing"),
        PortSpec(5900, "VNC remote desktop"),
        PortSpec(8000, "HTTP web UI (alt)"),
        PortSpec(8080, "HTTP web UI (alt)"),
        PortSpec(8123, "Home Assistant"),
        PortSpec(8443, "HTTPS web UI (alt)"),
        PortSpec(8883, "MQTT over TLS"),
        PortSpec(9100, "Raw printing (JetDirect)")
    )

    private val labels = PORTS.associate { it.port to it.service }

    fun label(port: Int): String = labels[port].orEmpty()

    fun isKnown(port: Int): Boolean = labels.containsKey(port)

    /** Accepts only dotted-quad IPv4 literals; IPv6 and hostnames are out of scope. */
    fun isValidIPv4(host: String): Boolean {
        val parts = host.split('.')
        if (parts.size != 4) return false
        return parts.all { part ->
            part.isNotEmpty() &&
                part.length <= 3 &&
                part.all { it.isDigit() } &&
                (part.length == 1 || !part.startsWith("0")) &&
                part.toIntOrNull()?.let { it in 0..255 } == true
        }
    }

    /** Maps a successful connect or a socket exception to a port status. */
    fun classify(error: Throwable?): String {
        if (error == null) return PortStatus.OPEN
        if (error is SocketTimeoutException) return PortStatus.FILTERED
        if (error is NoRouteToHostException || error is PortUnreachableException) return PortStatus.FILTERED
        if (error is ConnectException) {
            val message = error.message.orEmpty()
            return if (message.contains("refused", ignoreCase = true) ||
                message.contains("ECONNREFUSED", ignoreCase = true)
            ) {
                PortStatus.CLOSED
            } else {
                PortStatus.FILTERED
            }
        }
        return PortStatus.FILTERED
    }

    /** Unknown ports stay number-only; labels are never guessed. */
    fun rowTitle(port: Int): String {
        val service = label(port)
        return if (service.isEmpty()) port.toString() else "$port · $service"
    }

    fun formatRow(port: Int, status: String): String = "${rowTitle(port)} — $status"

    fun contentDescription(port: Int, status: String): String {
        val service = label(port)
        val name = if (service.isEmpty()) "Port $port" else "Port $port $service"
        return "$name, ${status.lowercase(Locale.US)}"
    }

    fun summary(results: List<PortResult>): String {
        val open = results.count { it.status == PortStatus.OPEN }
        val closed = results.count { it.status == PortStatus.CLOSED }
        val filtered = results.count { it.status == PortStatus.FILTERED }
        val base = "Inspection complete: $open open, $closed closed"
        return if (filtered > 0) "$base, $filtered filtered" else base
    }

    /** Groups results into Open, Closed and Filtered sections; empty sections are omitted. */
    fun grouped(results: List<PortResult>): List<Pair<String, List<PortResult>>> =
        PortStatus.ORDER.mapNotNull { status ->
            val items = results.filter { it.status == status }.sortedBy { it.port }
            if (items.isEmpty()) null else status to items
        }

    fun openSummary(open: List<Int>): String {
        val clean = open.filter { it in MIN_PORT..MAX_PORT }.distinct().sorted()
        if (clean.isEmpty()) return "No open ports found"
        return clean.joinToString(", ") { rowTitle(it) }
    }

    /** Returns a copy of [device] with the compact latest inspection stored on it. */
    fun save(device: JSONObject, at: Long, open: List<Int>): JSONObject {
        val copy = JSONObject(device.toString())
        val clean = open.filter { it in MIN_PORT..MAX_PORT }.distinct().sorted()
        copy.put(
            DEVICE_KEY,
            JSONObject()
                .put("at", at)
                .put("open", JSONArray(clean))
        )
        return copy
    }

    /** Parses the stored inspection, returning null for old or malformed records. */
    fun parse(device: JSONObject?): PortInspection? {
        val raw = device?.optJSONObject(DEVICE_KEY) ?: return null
        val at = raw.optLong("at", 0L)
        if (at <= 0L) return null
        val array = raw.optJSONArray("open") ?: return PortInspection(at, emptyList())
        val open = mutableListOf<Int>()
        for (position in 0 until array.length()) {
            val value = array.optInt(position, -1)
            if (value in MIN_PORT..MAX_PORT && value !in open) open += value
        }
        return PortInspection(at, open.sorted())
    }

    /**
     * Returns a copy of [profile] with the latest inspection merged onto one
     * device. Results outside [PortStatus.OPEN] are not persisted; the dialog
     * shows the full run while it is open. Missing devices return null.
     */
    fun merge(
        profile: JSONObject,
        deviceId: String,
        at: Long,
        results: List<PortResult>
    ): JSONObject? {
        val copy = JSONObject(profile.toString())
        val devices = copy.optJSONObject("devices") ?: return null
        val device = devices.optJSONObject(deviceId) ?: return null
        val open = results.filter { it.status == PortStatus.OPEN }.map { it.port }
        devices.put(deviceId, save(device, at, open))
        return copy
    }
}
