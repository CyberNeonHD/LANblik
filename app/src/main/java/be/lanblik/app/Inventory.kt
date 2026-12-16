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
        val priorDeviceIds = devices.keys().asSequence().toSet()
        val priorScans = scanObjects(profile)
        val dismissed = Duplicates.dismissalSet(profile)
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
        val scans = Baseline.retainScans(listOf(scan) + previousScans, MAX_SCANS)

        // Devices no longer present in any retained scan and without user data are dropped.
        dropUnusedDevices(devices, scans)

        val retainedIds = devices.keys().asSequence().toSet()
        val hints = Duplicates.detectCandidates(
            priorDeviceIds = priorDeviceIds,
            priorScans = priorScans,
            currentRows = rowObjects(scan),
            devices = devices,
            dismissed = dismissed
        ).filter { it.newId in retainedIds && it.existingId in retainedIds }
        if (hints.isNotEmpty()) scan.put(Duplicates.SCAN_HINTS, Duplicates.encodeHints(hints))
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
            .put("keys", JSONArray(keys.distinct()))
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
                    listOf("label", "icon", "note").all { device.optString(it).isEmpty() } &&
                    !Watchlist.isWatched(device) &&
                    !device.has("portInspection")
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

/** One device on the profile watchlist, with its state in the selected scan. */
data class WatchEntry(
    val deviceId: String,
    val name: String,
    val ip: String,
    val kind: String,
    val status: String,
    val present: Boolean,
    val lastSeenAt: Long
)

enum class WatchChangeKind(val label: String) {
    MISSING("missing"),
    RETURNED("returned"),
    NEWLY_SEEN("newly seen")
}

/** One watched device whose presence changed between the latest and previous scan. */
data class WatchChange(
    val deviceId: String,
    val name: String,
    val ip: String,
    val kind: WatchChangeKind
)

data class WatchChanges(
    val baseline: Boolean,
    val changes: List<WatchChange>
) {
    val hasChanges: Boolean get() = changes.isNotEmpty()

    fun summary(): String {
        if (changes.isEmpty()) return ""
        val prefix = if (changes.size == 1) "1 watched change" else "${changes.size} watched changes"
        return prefix + ": " + changes.joinToString(", ") { "${it.name} ${it.kind.label}" }
    }
}

/**
 * Watchlist helpers stored as an optional boolean on device records.
 * Missing fields default to not watched, so older profiles load unchanged.
 */
object Watchlist {
    const val KEY = "watch"

    fun isWatched(device: JSONObject?): Boolean = device != null && device.optBoolean(KEY, false)

    /** Returns a copy of [profile] with the watch flag changed; input is not mutated. */
    fun setWatched(profile: JSONObject, deviceId: String, watched: Boolean): JSONObject {
        val copy = JSONObject(profile.toString())
        val device = copy.optJSONObject("devices")?.optJSONObject(deviceId) ?: return copy
        device.put(KEY, watched)
        return copy
    }

    fun watchedCount(profile: JSONObject): Int {
        val devices = profile.optJSONObject("devices") ?: return 0
        var count = 0
        val keys = devices.keys()
        while (keys.hasNext()) {
            if (isWatched(devices.optJSONObject(keys.next()))) count++
        }
        return count
    }

    /** Current watchlist state in the scan at [index], sorted by display name. */
    fun entries(profile: JSONObject, index: Int = 0, base: Int = 1): List<WatchEntry> {
        val devices = profile.optJSONObject("devices") ?: return emptyList()
        val scans = scanList(profile)
        val latest = scans.getOrNull(index)
        val compared = Inventory.compare(profile, index, base).associateBy { it.data.optString("id") }
        val entries = mutableListOf<WatchEntry>()
        val keys = devices.keys()
        while (keys.hasNext()) {
            val device = devices.optJSONObject(keys.next()) ?: continue
            if (!isWatched(device)) continue
            val id = device.optString("id")
            if (id.isEmpty()) continue
            val latestRow = latest?.let { findRow(it, id) }
            val recent = mostRecentRow(scans, id)
            val knownRow = latestRow ?: recent?.first
            val present = latestRow != null
            val status = if (present) {
                when (val comparedStatus = compared[id]?.status) {
                    null, "Baseline", "Seen" -> "Seen"
                    else -> comparedStatus
                }
            } else {
                PresenceStatus.NOT_SEEN
            }
            val name = displayName(device, latestRow, knownRow)
            val kind = device.optString("icon").ifEmpty {
                latestRow?.optString("kind").orEmpty().ifEmpty {
                    knownRow?.optString("kind").orEmpty().ifEmpty { "Device" }
                }
            }
            val ip = latestRow?.optString("ip").orEmpty().ifEmpty {
                knownRow?.optString("ip").orEmpty()
            }
            val lastSeen = device.optLong("last", 0L).takeIf { it > 0L }
                ?: recent?.second
                ?: 0L
            entries += WatchEntry(
                deviceId = id,
                name = name,
                ip = ip,
                kind = kind,
                status = status,
                present = present,
                lastSeenAt = lastSeen
            )
        }
        return entries.sortedWith(compareBy<WatchEntry> { it.name.lowercase() }.thenBy { it.deviceId })
    }

    /**
     * Presence changes for watched devices between [latestIndex] and [previousIndex].
     * A profile with no previous retained scan is the first-scan baseline and never alerts.
     */
    fun changes(profile: JSONObject, latestIndex: Int = 0, previousIndex: Int = 1): WatchChanges {
        val scans = scanList(profile)
        val latest = scans.getOrNull(latestIndex) ?: return WatchChanges(false, emptyList())
        val previous = scans.getOrNull(previousIndex)
        if (previous == null) return WatchChanges(true, emptyList())
        val devices = profile.optJSONObject("devices") ?: return WatchChanges(false, emptyList())
        val previousAt = previous.optLong("at", 0L)
        val changes = mutableListOf<WatchChange>()
        val keys = devices.keys()
        while (keys.hasNext()) {
            val device = devices.optJSONObject(keys.next()) ?: continue
            if (!isWatched(device)) continue
            val id = device.optString("id")
            if (id.isEmpty()) continue
            val latestRow = findRow(latest, id)
            val previousRow = findRow(previous, id)
            val kind = when {
                latestRow != null && previousRow == null ->
                    if (device.optLong("first", 0L) > previousAt) {
                        WatchChangeKind.NEWLY_SEEN
                    } else {
                        WatchChangeKind.RETURNED
                    }
                latestRow == null && previousRow != null -> WatchChangeKind.MISSING
                else -> null
            } ?: continue
            val name = displayName(device, latestRow, previousRow)
            val ip = latestRow?.optString("ip").orEmpty().ifEmpty {
                previousRow?.optString("ip").orEmpty()
            }
            changes += WatchChange(id, name, ip, kind)
        }
        return WatchChanges(
            baseline = false,
            changes = changes.sortedWith(
                compareBy<WatchChange> { it.name.lowercase() }.thenBy { it.deviceId }
            )
        )
    }

    private fun scanList(profile: JSONObject): List<JSONObject> {
        val scans = profile.optJSONArray("scans") ?: return emptyList()
        return (0 until scans.length()).mapNotNull { scans.optJSONObject(it) }
    }

    private fun findRow(scan: JSONObject, deviceId: String): JSONObject? {
        val rows = scan.optJSONArray("rows") ?: return null
        for (position in 0 until rows.length()) {
            val row = rows.optJSONObject(position) ?: continue
            if (row.optString("id") == deviceId) return row
        }
        return null
    }

    /** Most recent retained row for [deviceId] and the timestamp of its scan. */
    private fun mostRecentRow(scans: List<JSONObject>, deviceId: String): Pair<JSONObject, Long>? {
        for (scan in scans) {
            val row = findRow(scan, deviceId) ?: continue
            return row to scan.optLong("at", 0L)
        }
        return null
    }

    private fun displayName(device: JSONObject, vararg rows: JSONObject?): String {
        val label = device.optString("label").trim()
        if (label.isNotEmpty()) return label
        for (row in rows) {
            val name = row?.optString("name").orEmpty().trim()
            if (name.isNotEmpty()) return name
        }
        return "Device"
    }
}

/** Result of pinning or unpinning one scan as a baseline. */
data class PinResult(
    val profile: JSONObject,
    val changed: Boolean,
    val error: String? = null
) {
    val ok: Boolean get() = error == null
}

/** One device in the latest scan that is absent from the pinned baseline. */
data class UnexpectedDevice(
    val id: String,
    val name: String,
    val ip: String,
    val kind: String
)

data class UnexpectedDevices(
    val baselineIndex: Int,
    val baselineAt: Long,
    val devices: List<UnexpectedDevice>
) {
    val hasBaseline: Boolean get() = baselineIndex >= 0
    val count: Int get() = devices.size
}

/**
 * Pinned baseline helpers. A pinned scan carries an optional `pinned: true`
 * field, survives the normal scan cap while room remains, and older scans without
 * the field behave exactly as unpinned.
 */
object Baseline {
    const val KEY = "pinned"
    const val MAX_PINNED = 5
    const val NO_BASELINE = -1

    fun isPinned(scan: JSONObject?): Boolean = scan != null && scan.optBoolean(KEY, false)

    fun pinnedCount(profile: JSONObject): Int = scanList(profile).count { isPinned(it) }

    /**
     * Keeps up to [MAX_PINNED] newest pinned scans plus the newest remaining scans
     * up to [max] total. Pinned scans beyond the soft cap lose their pin in the
     * returned copies and compete with unpinned scans for the remaining slots.
     */
    fun retainScans(scans: List<JSONObject>, max: Int = Inventory.MAX_SCANS): List<JSONObject> {
        if (max <= 0) return emptyList()
        val sorted = scans.sortedByDescending { it.optLong("at", 0L) }
        val pinned = mutableListOf<JSONObject>()
        val candidates = mutableListOf<JSONObject>()
        var pinSlots = minOf(MAX_PINNED, max)
        for (scan in sorted) {
            if (isPinned(scan)) {
                if (pinSlots > 0) {
                    pinned += scan
                    pinSlots--
                } else {
                    candidates += JSONObject(scan.toString()).apply { remove(KEY) }
                }
            } else {
                candidates += scan
            }
        }
        val room = (max - pinned.size).coerceAtLeast(0)
        return (pinned + candidates.take(room)).sortedByDescending { it.optLong("at", 0L) }
    }

    /** Returns a copy of [profile] with one scan pinned or unpinned; input is not mutated. */
    fun setPinned(profile: JSONObject, scanIndex: Int, pinned: Boolean): PinResult {
        val scans = scanList(profile)
        if (scanIndex !in scans.indices) {
            return PinResult(profile, false, "Scan not found.")
        }
        val current = scans[scanIndex]
        if (pinned && !isPinned(current) && scans.count { isPinned(it) } >= MAX_PINNED) {
            return PinResult(profile, false, "Unpin a baseline first (max $MAX_PINNED).")
        }
        val copy = JSONObject(profile.toString())
        val target = copy.optJSONArray("scans")?.optJSONObject(scanIndex)
            ?: return PinResult(profile, false, "Scan not found.")
        if (pinned) target.put(KEY, true) else target.remove(KEY)
        return PinResult(copy, true)
    }

    /**
     * Default comparison index for the scan at [selectedIndex]: the newest pinned
     * scan other than the selected one, or the next older retained scan.
     */
    fun defaultBaselineIndex(scans: List<JSONObject>, selectedIndex: Int = 0): Int {
        if (selectedIndex !in scans.indices) return NO_BASELINE
        val pinned = scans.indices.firstOrNull { it != selectedIndex && isPinned(scans[it]) }
        if (pinned != null) return pinned
        return if (selectedIndex + 1 in scans.indices) selectedIndex + 1 else NO_BASELINE
    }

    /** True when the default baseline for [selectedIndex] is a pinned scan. */
    fun defaultBaselineIsPinned(scans: List<JSONObject>, selectedIndex: Int = 0): Boolean {
        val index = defaultBaselineIndex(scans, selectedIndex)
        return index in scans.indices && isPinned(scans[index])
    }

    /** Latest-scan devices absent from the newest pinned baseline. */
    fun unexpectedDevices(profile: JSONObject, latestIndex: Int = 0): UnexpectedDevices {
        val scans = scanList(profile)
        val latest = scans.getOrNull(latestIndex)
            ?: return UnexpectedDevices(NO_BASELINE, 0L, emptyList())
        val pinnedIndex = scans.indexOfFirst { isPinned(it) }
        if (pinnedIndex < 0) return UnexpectedDevices(NO_BASELINE, 0L, emptyList())
        val pinned = scans[pinnedIndex]
        val baselineIds = rowIds(pinned)
        val devices = profile.optJSONObject("devices") ?: JSONObject()
        val unexpected = rowObjects(latest)
            .filter { row ->
                val id = row.optString("id")
                id.isNotEmpty() && id !in baselineIds
            }
            .map { row ->
                val id = row.optString("id")
                val device = devices.optJSONObject(id)
                val label = device?.optString("label").orEmpty().trim()
                UnexpectedDevice(
                    id = id,
                    name = label.ifEmpty { row.optString("name").trim().ifEmpty { "Device" } },
                    ip = row.optString("ip"),
                    kind = device?.optString("icon").orEmpty().ifEmpty {
                        row.optString("kind").ifEmpty { "Device" }
                    }
                )
            }
        return UnexpectedDevices(pinnedIndex, pinned.optLong("at", 0L), unexpected)
    }

    private fun scanList(profile: JSONObject): List<JSONObject> {
        val scans = profile.optJSONArray("scans") ?: return emptyList()
        return (0 until scans.length()).mapNotNull { scans.optJSONObject(it) }
    }

    private fun rowObjects(scan: JSONObject): List<JSONObject> {
        val rows = scan.optJSONArray("rows") ?: return emptyList()
        return (0 until rows.length()).mapNotNull { rows.optJSONObject(it) }
    }

    private fun rowIds(scan: JSONObject): Set<String> =
        rowObjects(scan).map { it.optString("id", "") }.filter { it.isNotEmpty() }.toSet()
}
