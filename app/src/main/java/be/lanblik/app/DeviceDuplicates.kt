package be.lanblik.app

import org.json.JSONArray
import org.json.JSONObject

/** One possible-duplicate pair saved on a scan, never merged automatically. */
data class DuplicateHint(
    val newId: String,
    val existingId: String,
    val reason: String
)

/** Result of a manual merge. [changed] is false for idempotent no-op calls. */
data class MergeResult(
    val profile: JSONObject,
    val changed: Boolean,
    val survivorId: String = "",
    val absorbedId: String = "",
    val error: String? = null
) {
    val ok: Boolean get() = error == null
}

/**
 * Pure duplicate detection, dismissal and manual-merge transforms.
 *
 * Signals are deliberately strong: a service key shared with an existing device
 * (including keys retained in older scan rows after the per-device cap evicted
 * them), a shared IP and MAC address, or a shared IP with the same distinctive
 * name. Generic names such as "Device" or "Router" never trigger a hint.
 * Nothing here merges automatically; [merge] only runs when the user confirms.
 */
object Duplicates {
    const val SCAN_HINTS = "duplicates"
    const val DISMISSALS = "duplicateDismissals"
    const val ROW_KEYS = "keys"

    const val REASON_SHARED_KEY = "shared-key"
    const val REASON_IP_MAC = "shared-ip-mac"
    const val REASON_IP_NAME = "distinctive-ip-name"

    private val GENERIC_NAMES = setOf(
        "device",
        "router",
        "media device",
        "printer",
        "storage",
        "upnp device",
        "computer",
        "phone",
        "media",
        "home",
        "unknown"
    )

    private val IDENTITY_FIELDS = listOf(
        "manufacturer",
        "model",
        "modelNumber",
        "serial",
        "firmware",
        "presentationUrl"
    )

    fun canonicalKey(firstId: String, secondId: String): String =
        if (firstId <= secondId) "$firstId|$secondId" else "$secondId|$firstId"

    fun isDistinctiveName(name: String?): Boolean {
        val clean = name.orEmpty().trim().lowercase()
        if (clean.isEmpty() || clean in GENERIC_NAMES) return false
        return clean.any { it.isLetterOrDigit() }
    }

    fun describe(reason: String): String = when (reason) {
        REASON_SHARED_KEY -> "shared service key"
        REASON_IP_MAC -> "same IP and MAC"
        REASON_IP_NAME -> "same IP and name"
        else -> "similar identity"
    }

    fun dismissalSet(profile: JSONObject): Set<String> {
        val array = profile.optJSONArray(DISMISSALS) ?: return emptySet()
        val result = linkedSetOf<String>()
        for (position in 0 until array.length()) {
            val key = array.optString(position, "")
            if (key.isNotEmpty()) result += key
        }
        return result
    }

    fun isDismissed(profile: JSONObject, firstId: String, secondId: String): Boolean =
        canonicalKey(firstId, secondId) in dismissalSet(profile)

    /** Returns a copy of [profile] with the pair recorded as different devices. */
    fun dismiss(profile: JSONObject, firstId: String, secondId: String): JSONObject {
        val copy = JSONObject(profile.toString())
        val a = firstId.trim()
        val b = secondId.trim()
        if (a.isEmpty() || b.isEmpty() || a == b) return copy
        val keys = LinkedHashSet(dismissalSet(copy))
        keys += canonicalKey(a, b)
        copy.put(DISMISSALS, JSONArray(keys.toList()))
        return copy
    }

    /** Active duplicate hints for one scan, excluding dismissed and orphaned pairs. */
    fun hints(profile: JSONObject, scanIndex: Int = 0): List<DuplicateHint> {
        val scans = profile.optJSONArray("scans") ?: return emptyList()
        val scan = scans.optJSONObject(scanIndex) ?: return emptyList()
        val array = scan.optJSONArray(SCAN_HINTS) ?: return emptyList()
        val dismissed = dismissalSet(profile)
        val devices = profile.optJSONObject("devices") ?: JSONObject()
        val result = mutableListOf<DuplicateHint>()
        for (position in 0 until array.length()) {
            val item = array.optJSONObject(position) ?: continue
            val newId = item.optString("newId", "")
            val existingId = item.optString("existingId", "")
            if (newId.isEmpty() || existingId.isEmpty() || newId == existingId) continue
            if (devices.optJSONObject(newId) == null || devices.optJSONObject(existingId) == null) continue
            if (canonicalKey(newId, existingId) in dismissed) continue
            result += DuplicateHint(newId, existingId, item.optString("reason", ""))
        }
        return result.distinctBy { it.newId to it.existingId }
    }

    internal fun encodeHints(hints: List<DuplicateHint>): JSONArray {
        val array = JSONArray()
        for (hint in hints) {
            array.put(
                JSONObject()
                    .put("newId", hint.newId)
                    .put("existingId", hint.existingId)
                    .put("reason", hint.reason)
            )
        }
        return array
    }

    /** Finds strong-signal duplicate candidates for devices created by a new scan. */
    internal fun detectCandidates(
        priorDeviceIds: Set<String>,
        priorScans: List<JSONObject>,
        currentRows: List<JSONObject>,
        devices: JSONObject,
        dismissed: Set<String> = emptySet()
    ): List<DuplicateHint> {
        val priorRowById = mutableMapOf<String, JSONObject>()
        val historyKeysById = mutableMapOf<String, MutableSet<String>>()
        for (scan in priorScans) {
            for (row in rowsOf(scan)) {
                val id = row.optString("id", "")
                if (id.isEmpty()) continue
                if (!priorRowById.containsKey(id)) priorRowById[id] = row
                historyKeysById.getOrPut(id) { mutableSetOf() } += keysOfRow(row)
            }
        }
        val seenNow = currentRows.mapNotNull { row ->
            row.optString("id", "").takeIf { it.isNotEmpty() }
        }.toSet()
        val absent = priorDeviceIds.filter { id ->
            id !in seenNow &&
                devices.optJSONObject(id) != null &&
                priorRowById.containsKey(id)
        }
        val result = mutableListOf<DuplicateHint>()
        for (row in currentRows) {
            val newId = row.optString("id", "")
            if (newId.isEmpty() || newId in priorDeviceIds) continue
            val newDevice = devices.optJSONObject(newId) ?: continue
            val newKeys = (deviceKeys(newDevice) + keysOfRow(row)).filter { it.isNotEmpty() }.toSet()
            val newIp = row.optString("ip", "").trim()
            val newName = row.optString("name", "").trim()
            val newMac = macOf(newDevice)
            for (existingId in absent) {
                if (canonicalKey(newId, existingId) in dismissed) continue
                val existingDevice = devices.optJSONObject(existingId) ?: continue
                val priorRow = priorRowById[existingId] ?: continue
                val existingKeys = deviceKeys(existingDevice) + historyKeysById[existingId].orEmpty()
                val reason = when {
                    newKeys.any { it in existingKeys } -> REASON_SHARED_KEY
                    sharedIpAndMac(newIp, newMac, priorRow, existingDevice) -> REASON_IP_MAC
                    sharedIpAndName(newIp, newName, priorRow) -> REASON_IP_NAME
                    else -> null
                } ?: continue
                result += DuplicateHint(newId, existingId, reason)
            }
        }
        return result
            .distinctBy { it.newId to it.existingId }
            .sortedWith(compareBy<DuplicateHint> { it.newId }.thenBy { it.existingId })
    }

    fun deviceName(profile: JSONObject, deviceId: String, scanIndex: Int = 0): String {
        val device = profile.optJSONObject("devices")?.optJSONObject(deviceId)
        val label = device?.optString("label", "").orEmpty().trim()
        if (label.isNotEmpty()) return label
        val scans = profile.optJSONArray("scans")
        if (scans != null) {
            if (scanIndex in 0 until scans.length()) {
                rowName(scans.optJSONObject(scanIndex), deviceId)?.let { return it }
            }
            for (position in 0 until scans.length()) {
                rowName(scans.optJSONObject(position), deviceId)?.let { return it }
            }
        }
        return "Device"
    }

    fun survivorId(profile: JSONObject, firstId: String, secondId: String): String {
        val devices = profile.optJSONObject("devices") ?: return firstId
        val first = devices.optJSONObject(firstId)
        val second = devices.optJSONObject(secondId)
        return when {
            first != null && second != null -> chooseSurvivor(firstId, first, secondId, second)
            first != null -> firstId
            second != null -> secondId
            else -> firstId
        }
    }

    /**
     * Manually merges two devices into one survivor, preserving user fields,
     * identity keys, timestamps, history rows and watch/inspection data.
     * The input profile is not mutated. Repeating the same merge is a no-op.
     */
    fun merge(profile: JSONObject, firstId: String, secondId: String): MergeResult {
        val first = firstId.trim()
        val second = secondId.trim()
        if (first.isEmpty() || second.isEmpty()) {
            return MergeResult(JSONObject(profile.toString()), false)
        }
        if (first == second) {
            return MergeResult(
                JSONObject(profile.toString()),
                false,
                survivorId = first,
                error = "Already the same device."
            )
        }
        val devices = profile.optJSONObject("devices")
            ?: return MergeResult(JSONObject(profile.toString()), false, error = "Device not found.")
        val firstDevice = devices.optJSONObject(first)
        val secondDevice = devices.optJSONObject(second)
        if (firstDevice == null && secondDevice == null) {
            return MergeResult(JSONObject(profile.toString()), false, error = "Device not found.")
        }
        if (firstDevice == null || secondDevice == null) {
            return MergeResult(
                JSONObject(profile.toString()),
                false,
                survivorId = if (firstDevice != null) first else second
            )
        }

        val survivorId = chooseSurvivor(first, firstDevice, second, secondDevice)
        val absorbedId = if (survivorId == first) second else first
        val copy = JSONObject(profile.toString())
        val targetDevices = copy.getJSONObject("devices")
        val survivor = JSONObject(targetDevices.getJSONObject(survivorId).toString())
        val absorbed = targetDevices.getJSONObject(absorbedId)

        val firstValues = listOfNotNull(longOrNull(survivor, "first"), longOrNull(absorbed, "first"))
        if (firstValues.isNotEmpty()) survivor.put("first", firstValues.minOf { it })
        val lastValues = listOfNotNull(longOrNull(survivor, "last"), longOrNull(absorbed, "last"))
        if (lastValues.isNotEmpty()) survivor.put("last", lastValues.maxOf { it })

        mergeText(survivor, absorbed, "label", combine = false)
        mergeText(survivor, absorbed, "icon", combine = false)
        mergeText(survivor, absorbed, "note", combine = true)
        mergeText(survivor, absorbed, "mac", combine = false)
        mergeText(survivor, absorbed, "vendor", combine = false)
        for (field in IDENTITY_FIELDS) mergeText(survivor, absorbed, field, combine = false)

        if (survivor.optBoolean("watch", false) || absorbed.optBoolean("watch", false)) {
            survivor.put("watch", true)
        }
        val confirmed = listOfNotNull(
            longOrNull(survivor, "lastConfirmedAt"),
            longOrNull(absorbed, "lastConfirmedAt")
        )
        if (confirmed.isNotEmpty()) survivor.put("lastConfirmedAt", confirmed.maxOf { it })
        if (!survivor.has("portInspection") && absorbed.has("portInspection")) {
            val value = absorbed.opt("portInspection")
            survivor.put(
                "portInspection",
                if (value is JSONObject) JSONObject(value.toString()) else value
            )
        }

        val keys = LinkedHashSet<String>()
        keys += deviceKeys(survivor)
        keys += deviceKeys(absorbed)
        keys.remove("")
        survivor.put("keys", JSONArray(keys.toList()))
        survivor.put("id", survivorId)
        targetDevices.put(survivorId, survivor)
        targetDevices.remove(absorbedId)

        val scans = copy.optJSONArray("scans")
        if (scans != null) {
            for (position in 0 until scans.length()) {
                val scan = scans.optJSONObject(position) ?: continue
                val rows = scan.optJSONArray("rows")
                if (rows != null) {
                    var survivorInScan = false
                    for (index in 0 until rows.length()) {
                        if (rows.optJSONObject(index)?.optString("id") == survivorId) {
                            survivorInScan = true
                            break
                        }
                    }
                    val updatedRows = JSONArray()
                    for (index in 0 until rows.length()) {
                        val row = rows.optJSONObject(index)
                        if (row == null) {
                            updatedRows.put(rows.opt(index))
                            continue
                        }
                        when (row.optString("id")) {
                            absorbedId -> {
                                if (!survivorInScan) {
                                    updatedRows.put(JSONObject(row.toString()).put("id", survivorId))
                                }
                            }
                            else -> updatedRows.put(row)
                        }
                    }
                    scan.put("rows", updatedRows)
                }
                removeHintsFor(scan, absorbedId)
            }
        }
        return MergeResult(copy, true, survivorId, absorbedId)
    }

    private fun removeHintsFor(scan: JSONObject, absorbedId: String) {
        val hints = scan.optJSONArray(SCAN_HINTS) ?: return
        val kept = JSONArray()
        for (position in 0 until hints.length()) {
            val item = hints.optJSONObject(position) ?: continue
            val newId = item.optString("newId", "")
            val existingId = item.optString("existingId", "")
            if (newId == absorbedId || existingId == absorbedId) continue
            kept.put(item)
        }
        if (kept.length() == 0) scan.remove(SCAN_HINTS) else scan.put(SCAN_HINTS, kept)
    }

    private fun mergeText(
        survivor: JSONObject,
        absorbed: JSONObject,
        field: String,
        combine: Boolean
    ) {
        val own = survivor.optString(field, "")
        val other = absorbed.optString(field, "")
        when {
            own.isEmpty() && other.isNotEmpty() -> survivor.put(field, other)
            combine && own.isNotEmpty() && other.isNotEmpty() && own.trim() != other.trim() ->
                survivor.put(field, own.trimEnd() + "\n" + other.trimStart())
        }
    }

    private fun chooseSurvivor(
        firstId: String,
        first: JSONObject,
        secondId: String,
        second: JSONObject
    ): String {
        val firstLabelled = first.optString("label", "").trim().isNotEmpty()
        val secondLabelled = second.optString("label", "").trim().isNotEmpty()
        if (firstLabelled != secondLabelled) return if (firstLabelled) firstId else secondId
        val firstAt = longOrNull(first, "first") ?: Long.MAX_VALUE
        val secondAt = longOrNull(second, "first") ?: Long.MAX_VALUE
        if (firstAt != secondAt) return if (firstAt < secondAt) firstId else secondId
        return if (firstId <= secondId) firstId else secondId
    }

    private fun sharedIpAndMac(
        newIp: String,
        newMac: String,
        priorRow: JSONObject,
        existingDevice: JSONObject
    ): Boolean {
        if (newIp.isEmpty() || newMac.isEmpty()) return false
        if (priorRow.optString("ip", "").trim() != newIp) return false
        val oldMac = macOf(existingDevice)
        return oldMac.isNotEmpty() && oldMac == newMac
    }

    private fun sharedIpAndName(newIp: String, newName: String, priorRow: JSONObject): Boolean {
        if (newIp.isEmpty() || !isDistinctiveName(newName)) return false
        if (priorRow.optString("ip", "").trim() != newIp) return false
        val oldName = priorRow.optString("name", "").trim()
        return oldName.equals(newName, ignoreCase = true)
    }

    private fun rowsOf(scan: JSONObject): List<JSONObject> {
        val rows = scan.optJSONArray("rows") ?: return emptyList()
        return (0 until rows.length()).mapNotNull { rows.optJSONObject(it) }
    }

    private fun rowName(scan: JSONObject?, deviceId: String): String? {
        if (scan == null) return null
        val rows = scan.optJSONArray("rows") ?: return null
        for (position in 0 until rows.length()) {
            val row = rows.optJSONObject(position) ?: continue
            if (row.optString("id") != deviceId) continue
            val name = row.optString("name", "").trim()
            if (name.isNotEmpty()) return name
        }
        return null
    }

    private fun deviceKeys(device: JSONObject): List<String> {
        val keys = device.optJSONArray("keys") ?: return emptyList()
        val result = mutableListOf<String>()
        for (position in 0 until keys.length()) {
            val key = keys.optString(position, "")
            if (key.isNotEmpty()) result += key
        }
        return result
    }

    /**
     * Keys recorded on a scan row. New rows store them directly; older rows fall
     * back to the service type plus the name/IP identity they were grouped by.
     */
    internal fun keysOfRow(row: JSONObject): Set<String> {
        val stored = row.optJSONArray(ROW_KEYS)
        if (stored != null && stored.length() > 0) {
            val result = linkedSetOf<String>()
            for (position in 0 until stored.length()) {
                val key = stored.optString(position, "")
                if (key.isNotEmpty()) result += key
            }
            return result
        }
        val result = linkedSetOf<String>()
        val name = row.optString("name", "").trim()
        val ip = row.optString("ip", "").trim()
        val types = row.optJSONArray("types") ?: return result
        for (position in 0 until types.length()) {
            val type = types.optString(position, "").trim().trim('.').lowercase()
            if (type.isEmpty()) continue
            when {
                type == "_host._tcp" && ip.isNotEmpty() -> result += serviceKey(type, "ip/$ip")
                name.isNotEmpty() -> result += serviceKey(type, name)
            }
        }
        return result
    }

    private fun serviceKey(type: String, identityOrName: String): String = JSONArray()
        .put(type)
        .put(identityOrName)
        .toString()
        .replace("\\/", "/")

    private fun macOf(device: JSONObject): String =
        WakeOnLan.normalizeMac(device.optString("mac", "")).orEmpty()

    private fun longOrNull(json: JSONObject, key: String): Long? {
        if (!json.has(key) || json.isNull(key)) return null
        return json.optLong(key, 0L)
    }
}
