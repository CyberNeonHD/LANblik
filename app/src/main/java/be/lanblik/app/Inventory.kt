package be.lanblik.app

import org.json.JSONArray
import org.json.JSONObject

/** One device observation reported by a discovery probe. */
data class Announcement(
    val name: String,
    val type: String,
    val ip: String,
    val kind: String = "",
    val source: String = "",
    val identity: String = "",
    val mac: String = "",
    val manufacturer: String = "",
    val model: String = "",
    val modelNumber: String = "",
    val serial: String = "",
    val firmware: String = "",
    val presentationUrl: String = "",
    val location: String = "",
    val server: String = "",
    val usn: String = ""
)

/** A row of one scan, plus how it relates to the comparison scan. */
data class ResultRow(val data: JSONObject, val status: String, val previousIp: String = "")

/**
 * Maps a row's recorded probe sources to an evidence confidence label.
 * Missing, empty or unknown sources stay Unknown rather than defaulting to Confirmed.
 */
object Evidence {
    const val CONFIRMED = "Confirmed"
    const val UNCONFIRMED = "Unconfirmed"
    const val UNKNOWN = "Unknown"

    private val confirmedSources = setOf("mDNS", "UPnP", "Address sweep")
    private val unconfirmedSources = setOf("Router DNS", "ARP cache")

    fun ofSources(sources: List<String>): String {
        val cleaned = sources.map { it.trim() }.filter { it.isNotEmpty() }
        if (cleaned.isEmpty()) return UNKNOWN
        if (cleaned.any { it in confirmedSources }) return CONFIRMED
        if (cleaned.any { it in unconfirmedSources }) return UNCONFIRMED
        return UNKNOWN
    }

    fun ofRow(row: JSONObject): String {
        val array = row.optJSONArray("sources") ?: return UNKNOWN
        return ofSources((0 until array.length()).map { array.optString(it) })
    }

    fun ofResult(result: ResultRow): String = ofRow(result.data)

    fun matchesFilter(result: ResultRow, filter: String): Boolean = when (filter) {
        "All" -> true
        "Visible" -> result.status != "Not seen"
        "Unconfirmed" -> ofRow(result.data) == UNCONFIRMED
        else -> filter == result.status
    }

    fun description(evidence: String): String = when (evidence) {
        CONFIRMED -> "Confirmed — a live service answered recently."
        UNCONFIRMED -> "Unconfirmed — not directly confirmed."
        else -> "Unknown — recorded by an older version."
    }
}

fun JSONArray.objects() = (0 until length()).map { getJSONObject(it) }
fun JSONObject.records() = keys().asSequence().map { getJSONObject(it) }.toList()

/**
 * Local inventory stored as JSON.
 *
 * A profile holds a device table and up to [MAX_SCANS] scans. A device is matched
 * by service key plus identity, so a host keeps its entry when its address or its
 * advertised name changes.
 */
object Inventory {
    fun create(id: String, name: String): JSONObject = JSONObject()
        .put("id", id)
        .put("name", name)
        .put("sequence", 0)
        .put("devices", JSONObject())
        .put("scans", JSONArray())

    /**
     * Saves one scan and returns the updated profile.
     *
     * Observations are grouped per address, or per service when the address is
     * still unknown, and matched against keys seen in earlier scans.
     */
    fun append(
        old: JSONObject,
        observations: List<Announcement>,
        time: Long,
        signal: Int?,
        frequency: Int?,
        diagnostics: ScanDiagnostics? = null
    ): JSONObject {
        val profile = JSONObject(old.toString())
        val devices = profile.optJSONObject("devices") ?: JSONObject().also { profile.put("devices", it) }
        val known = existingKeys(devices)
        val groups = groupObservations(observations)

        val used = mutableSetOf<String>()
        val rows = JSONArray()
        for (group in groups.values) {
            rows.put(deviceRow(profile, devices, known, used, group, time))
        }

        val scan = JSONObject()
            .put("at", time)
            .put("rows", rows)
            .put("signal", signal)
            .put("band", frequency)
        if (diagnostics != null) {
            scan.put(ScanDiagnostics.KEY, diagnostics.toJson(rows.length()))
        }
        val previousScans = scanObjects(profile)
        val scans = listOf(scan) + previousScans.take(MAX_SCANS - 1)

        // Devices no longer present in any retained scan and without user data are dropped.
        dropUnusedDevices(devices, scans)
        return profile.put("scans", JSONArray(scans))
    }

    /** Compares one saved scan with an older one and labels every device. */
    fun compare(profile: JSONObject, index: Int, baseline: Int): List<ResultRow> {
        val history = profile.optJSONArray("scans") ?: return emptyList()
        val scan = history.optJSONObject(index) ?: return emptyList()
        val before = history.optJSONObject(baseline)
        val devices = profile.optJSONObject("devices") ?: JSONObject()
        val previousRows = rowObjects(before)
            .filter { it.optString("id").isNotEmpty() }
            .associateBy { it.optString("id") }
            .toMutableMap()

        val current = rowObjects(scan).filter { it.optString("id").isNotEmpty() }.map { row ->
            val id = row.optString("id")
            val previous = previousRows.remove(id)
            val status = when {
                before == null -> "Baseline"
                previous != null -> "Seen"
                devices.optJSONObject(id)?.optLong("first", 0L)?.let { it > before.optLong("at", 0L) } == true -> "New"
                else -> "Returned"
            }
            ResultRow(row, status, changedAddress(row, previous))
        }
        return current + previousRows.values.map { ResultRow(it, "Not seen") }
    }

    private fun rowObjects(scan: JSONObject?): List<JSONObject> {
        val rows = scan?.optJSONArray("rows") ?: return emptyList()
        return (0 until rows.length()).mapNotNull { rows.optJSONObject(it) }
    }

    private fun scanObjects(profile: JSONObject): List<JSONObject> {
        val scans = profile.optJSONArray("scans") ?: return emptyList()
        return (0 until scans.length()).mapNotNull { scans.optJSONObject(it) }
    }

    private fun deviceRow(
        profile: JSONObject,
        devices: JSONObject,
        known: Map<String, Set<String>>,
        used: MutableSet<String>,
        group: List<Announcement>,
        time: Long
    ): JSONObject {
        val primary = group.sortedWith(PRIMARY_ORDER).first()
        val keys = group.map(::key)

        // Reuse an existing device only when exactly one known device owns the key.
        val matches = keys.mapNotNull { known[it]?.singleOrNull() }.distinct()
        val id = matches.singleOrNull()?.takeUnless(used::contains) ?: newDeviceId(profile)
        used += id

        val device = devices.optJSONObject(id) ?: JSONObject()
            .put("id", id)
            .put("first", time)
            .put("label", "")
            .put("icon", "")
            .put("note", "")
        val previousKeys = device.optJSONArray("keys") ?: JSONArray()
        val allKeys = keys + (0 until previousKeys.length()).mapNotNull { previousKeys.optString(it, "").takeIf(String::isNotEmpty) }
        val sources = group.map { it.source }.filter { it.isNotEmpty() }.distinct()
        device
            .put("keys", JSONArray(allKeys.distinct().take(MAX_KEYS_PER_DEVICE)))
            .put("last", time)
        if (Evidence.ofSources(sources) == Evidence.CONFIRMED) {
            device.put("lastConfirmedAt", time)
        }

        // Remember the MAC address so the vendor (OUI) can be shown later.
        // The first known MAC wins.
        if (device.optString("mac").isEmpty()) {
            val mac = group.mapNotNull { it.mac.takeIf { value -> value.isNotEmpty() } }.firstOrNull() ?: ""
            if (mac.isNotEmpty()) {
                device.put("mac", mac)
                Vendor.vendorOf(mac)?.let { device.put("vendor", it) }
            }
        }

        val identity = group.sortedWith(PRIMARY_ORDER)
            .map { DeviceIdentity.fromAnnouncement(it) }
            .fold(DeviceIdentity(), DeviceIdentity::fillMissing)
        identity.writeTo(device, onlyMissing = true)
        devices.put(id, device)

        val row = JSONObject()
            .put("id", id)
            .put("name", primary.name)
            .put("ip", primary.ip)
            .put("types", JSONArray(group.map { it.type }.distinct()))
            .put("kind", primary.kind.ifEmpty { kind(primary.type) })
            .put("sources", JSONArray(sources))
        identity.writeTo(row, onlyMissing = false)
        return row
    }

    /** key -> ids of devices that already used that key. */
    private fun existingKeys(devices: JSONObject): Map<String, Set<String>> {
        val known = mutableMapOf<String, MutableSet<String>>()
        for (device in devices.records()) {
            val keys = device.optJSONArray("keys") ?: continue
            val id = device.optString("id", "")
            if (id.isEmpty()) continue
            for (position in 0 until keys.length()) {
                val key = keys.optString(position, "")
                if (key.isNotEmpty()) known.getOrPut(key) { mutableSetOf() } += id
            }
        }
        return known
    }

    private fun groupObservations(observations: List<Announcement>): Map<String, List<Announcement>> =
        observations
            .map { it.copy(type = it.type.trim('.').lowercase(), name = it.name.trim()) }
            .groupBy { if (it.ip.isEmpty()) "service/" + key(it) else "ip/" + it.ip }

    private fun dropUnusedDevices(devices: JSONObject, scans: List<JSONObject>) {
        val retained = scans
            .flatMap { rowObjects(it) }
            .map { it.optString("id", "") }
            .toSet()
        devices.records()
            .filter { device ->
                val id = device.optString("id", "")
                id.isNotEmpty() && id !in retained &&
                    listOf("label", "icon", "note").all { device.optString(it).isEmpty() }
            }
            .forEach { devices.remove(it.optString("id")) }
    }

    private fun changedAddress(row: JSONObject, previous: JSONObject?): String {
        val old = previous?.optString("ip").orEmpty()
        return if (old == row.optString("ip")) "" else old
    }

    private fun newDeviceId(profile: JSONObject): String {
        val sequence = profile.optInt("sequence", 0) + 1
        profile.put("sequence", sequence)
        return "d$sequence"
    }

    private fun kind(type: String) = when (type.substringBefore('.')) {
        "_ipp", "_ipps" -> "Printer"
        "_googlecast", "_airplay" -> "Media"
        "_smb" -> "Storage"
        "_home-assistant", "_hap" -> "Home"
        else -> "Device"
    }

    private fun kindOf(item: Announcement) = item.kind.ifEmpty { kind(item.type) }

    private val genericNames = setOf("Device", "Router", "Media device", "Printer", "Storage", "UPnP device")

    /** Prefer the most specific announcement: a real name before a generic label. */
    private val PRIMARY_ORDER = compareBy<Announcement> { kindOf(it) == "Device" }
        .thenBy { it.name in genericNames }
        .thenBy { key(it) }

    // Match the exact DNS-SD key used by 0.1.0, including JSON.stringify escaping.
    // identity keeps a device stable when its address or advertised name changes.
    private fun key(item: Announcement): String = JSONArray()
        .put(item.type)
        .put(item.identity.ifEmpty { item.name })
        .toString()
        .replace("\\/", "/")

    const val MAX_SCANS = 50
    private const val MAX_KEYS_PER_DEVICE = 20
}


/** One retained scan entry in a device's presence timeline. */
data class TimelineEntry(
    val at: Long,
    val status: String,
    val ip: String,
    val previousIp: String
) {
    val present: Boolean get() = status != PresenceStatus.NOT_SEEN
}

object PresenceStatus {
    const val SEEN = "Seen"
    const val NEW = "New"
    const val RETURNED = "Returned"
    const val NOT_SEEN = "Not seen"
}

/** Presence summary derived on demand from the retained scans. */
data class DeviceTimeline(
    val entries: List<TimelineEntry>,
    val totalScans: Int,
    val seenScans: Int,
    val availability: Int,
    val firstSeenAt: Long?,
    val lastSeenAt: Long?
) {
    val singleScan: Boolean get() = totalScans == 1
    val hasMissedScans: Boolean get() = entries.any { !it.present }

    fun availabilityText(): String = when (totalScans) {
        0 -> "No history yet"
        1 -> "$seenScans/$totalScans"
        else -> "$seenScans/$totalScans scans · $availability%"
    }

    fun availabilityStatus(): String = when {
        totalScans == 0 -> PresenceStatus.NOT_SEEN
        availability >= 80 -> PresenceStatus.SEEN
        availability >= 40 -> PresenceStatus.RETURNED
        else -> PresenceStatus.NOT_SEEN
    }
}

/** Walks retained scans from oldest to newest and labels one device in each. */
fun deviceTimeline(profile: JSONObject, deviceId: String): DeviceTimeline {
    val scansArray = profile.optJSONArray("scans") ?: JSONArray()
    val scans = (0 until scansArray.length()).mapNotNull { scansArray.optJSONObject(it) }
    val device = profile.optJSONObject("devices")?.optJSONObject(deviceId)
    val firstAt = device?.optLong("first", 0L) ?: 0L

    val chronological = mutableListOf<TimelineEntry>()
    var olderScanAt: Long? = null
    var previousRow: JSONObject? = null
    for (position in scans.indices.reversed()) {
        val scan = scans[position]
        val at = scan.optLong("at", 0L)
        val row = findDeviceRow(scan, deviceId)
        val status: String
        val previousIp: String
        if (row == null) {
            status = PresenceStatus.NOT_SEEN
            previousIp = ""
        } else {
            status = when {
                olderScanAt == null -> PresenceStatus.SEEN
                previousRow != null -> PresenceStatus.SEEN
                firstAt > olderScanAt -> PresenceStatus.NEW
                else -> PresenceStatus.RETURNED
            }
            val currentIp = row.optString("ip")
            val oldIp = previousRow?.optString("ip").orEmpty()
            previousIp = if (oldIp.isNotEmpty() && oldIp != currentIp) oldIp else ""
        }
        chronological += TimelineEntry(at, status, row?.optString("ip").orEmpty(), previousIp)
        olderScanAt = at
        previousRow = row
    }

    val entries = chronological.asReversed()
    val totalScans = entries.size
    val seenScans = entries.count { it.present }
    val availability = if (totalScans == 0) 0 else {
        kotlin.math.round(seenScans * 100.0 / totalScans).toInt()
    }
    val presentEntries = entries.filter { it.present }
    return DeviceTimeline(
        entries = entries,
        totalScans = totalScans,
        seenScans = seenScans,
        availability = availability,
        firstSeenAt = presentEntries.minOfOrNull { it.at },
        lastSeenAt = presentEntries.maxOfOrNull { it.at }
    )
}

private fun findDeviceRow(scan: JSONObject, deviceId: String): JSONObject? {
    val rows = scan.optJSONArray("rows") ?: return null
    for (position in 0 until rows.length()) {
        val row = rows.optJSONObject(position) ?: continue
        if (row.optString("id") == deviceId) return row
    }
    return null
}
