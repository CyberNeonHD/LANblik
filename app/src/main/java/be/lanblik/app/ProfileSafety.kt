package be.lanblik.app

import org.json.JSONArray
import org.json.JSONObject

/** Result of validating and normalizing one stored profile. */
data class ProfileValidation(
    val profile: JSONObject?,
    val issues: List<String>,
    val error: String? = null
) {
    val valid: Boolean get() = profile != null
}

/**
 * Pure profile validation and normalization helpers shared by startup recovery,
 * saving, restore and backup import. Inputs are never mutated.
 */
object ProfileSafety {
    const val MAX_SCANS = 50

    private val NUMERIC_ID = Regex("^d(\\d+)$")

    fun parse(raw: String?): ProfileValidation {
        if (raw.isNullOrBlank()) return ProfileValidation(null, emptyList(), "Empty profile")
        val root = try {
            JSONObject(raw)
        } catch (e: Exception) {
            return ProfileValidation(null, emptyList(), "Unreadable profile")
        }
        return normalize(root)
    }

    fun normalize(input: JSONObject): ProfileValidation {
        val issues = mutableListOf<String>()
        val id = input.optString("id", "").trim()
        if (id.isEmpty()) {
            issues += "missing_id"
            return ProfileValidation(null, issues, "Profile has no id")
        }
        val name = input.optString("name", "").trim()
        if (name.isEmpty()) {
            issues += "missing_name"
            return ProfileValidation(null, issues, "Profile has no name")
        }

        val out = JSONObject(input.toString())
        out.put("id", id)
        out.put("name", name)

        val scans = mutableListOf<JSONObject>()
        val rawScans = input.opt("scans")
        if (rawScans !is JSONArray) {
            if (input.has("scans")) issues += "invalid_scans"
            out.put("scans", JSONArray())
        } else {
            for (position in 0 until rawScans.length()) {
                val scan = rawScans.optJSONObject(position)
                if (scan == null) {
                    issues += "invalid_scan"
                    continue
                }
                scans += normalizeScan(scan, issues)
            }
        }

        val sorted = scans.sortedByDescending { it.optLong("at", 0L) }
        if (sorted.indices.any { sorted[it].optLong("at", 0L) != scans[it].optLong("at", 0L) }) {
            issues += "scan_order"
        }
        if (sorted.size > MAX_SCANS) issues += "too_many_scans"
        val keptScans = Baseline.retainScans(sorted, MAX_SCANS)
        out.put("scans", JSONArray(keptScans))

        val rawDevices = input.opt("devices")
        val devices = JSONObject()
        if (rawDevices !is JSONObject) {
            if (input.has("devices")) issues += "invalid_devices"
        } else {
            val keys = rawDevices.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                val device = rawDevices.optJSONObject(key)
                if (device == null) {
                    issues += "invalid_device"
                    continue
                }
                var deviceId = device.optString("id", "").trim()
                if (deviceId.isEmpty()) {
                    deviceId = key.trim()
                    issues += "device_missing_id"
                }
                if (deviceId.isEmpty()) {
                    issues += "invalid_device"
                    continue
                }
                devices.put(deviceId, normalizeDevice(device, deviceId, keptScans, issues))
            }
        }

        var maxSequence = 0
        val deviceIds = devices.keys()
        while (deviceIds.hasNext()) {
            maxSequence = maxOf(maxSequence, numericId(deviceIds.next()))
        }

        for (scan in keptScans) {
            val rows = scan.optJSONArray("rows") ?: JSONArray()
            for (position in 0 until rows.length()) {
                val row = rows.optJSONObject(position) ?: continue
                val rowId = row.optString("id", "").trim()
                if (rowId.isEmpty()) {
                    issues += "row_missing_id"
                    continue
                }
                if (devices.optJSONObject(rowId) != null) continue
                issues += "orphan_row"
                val at = scan.optLong("at", 0L)
                devices.put(
                    rowId,
                    JSONObject()
                        .put("id", rowId)
                        .put("first", at)
                        .put("last", at)
                        .put("keys", JSONArray())
                        .put("label", "")
                        .put("icon", "")
                        .put("note", "")
                )
                maxSequence = maxOf(maxSequence, numericId(rowId))
            }
        }
        out.put("devices", devices)

        val sequence = when (val value = input.opt("sequence")) {
            is Number -> value.toInt()
            else -> {
                issues += "missing_sequence"
                0
            }
        }
        val normalizedSequence = maxOf(sequence, maxSequence, 0)
        if (sequence < maxSequence) issues += "sequence_too_low"
        out.put("sequence", normalizedSequence)

        return ProfileValidation(out, issues.distinct())
    }

    private fun normalizeScan(scan: JSONObject, issues: MutableList<String>): JSONObject {
        val copy = JSONObject(scan.toString())
        val at = scan.opt("at")
        if (at !is Number) {
            issues += "missing_scan_at"
            copy.put("at", 0L)
        } else {
            copy.put("at", at.toLong())
        }
        val rawRows = scan.opt("rows")
        if (rawRows !is JSONArray) {
            if (scan.has("rows")) issues += "invalid_rows"
            copy.put("rows", JSONArray())
        } else {
            val rows = JSONArray()
            for (position in 0 until rawRows.length()) {
                val row = rawRows.optJSONObject(position)
                if (row == null) {
                    issues += "invalid_row"
                    continue
                }
                rows.put(JSONObject(row.toString()))
            }
            copy.put("rows", rows)
        }
        return copy
    }

    private fun normalizeDevice(
        device: JSONObject,
        id: String,
        scans: List<JSONObject>,
        issues: MutableList<String>
    ): JSONObject {
        val copy = JSONObject(device.toString())
        copy.put("id", id)

        val rawKeys = device.opt("keys")
        if (rawKeys !is JSONArray) {
            if (device.has("keys")) issues += "invalid_device_keys"
            copy.put("keys", JSONArray())
        } else {
            val keys = JSONArray()
            for (position in 0 until rawKeys.length()) {
                val key = rawKeys.optString(position, "")
                if (key.isNotEmpty()) keys.put(key)
            }
            copy.put("keys", keys)
        }

        var seenFirst = Long.MAX_VALUE
        var seenLast = Long.MIN_VALUE
        for (scan in scans) {
            val rows = scan.optJSONArray("rows") ?: continue
            for (position in 0 until rows.length()) {
                val row = rows.optJSONObject(position) ?: continue
                if (row.optString("id", "") != id) continue
                val at = scan.optLong("at", 0L)
                if (at < seenFirst) seenFirst = at
                if (at > seenLast) seenLast = at
            }
        }
        val hasSeen = seenFirst != Long.MAX_VALUE

        val firstAt = device.opt("first")
        var first = if (firstAt is Number) firstAt.toLong() else {
            issues += "missing_device_first"
            if (hasSeen) seenFirst else 0L
        }
        val lastAt = device.opt("last")
        var last = if (lastAt is Number) lastAt.toLong() else {
            issues += "missing_device_last"
            if (hasSeen) seenLast else first
        }
        if (last < first) {
            issues += "device_time_order"
            last = first
        }
        copy.put("first", first)
        copy.put("last", last)

        for (field in listOf("label", "icon", "note")) {
            if (!device.has(field)) {
                issues += "missing_device_$field"
                copy.put(field, "")
            }
        }
        return copy
    }

    private fun numericId(id: String): Int =
        NUMERIC_ID.matchEntire(id)?.groupValues?.get(1)?.toIntOrNull() ?: 0
}
