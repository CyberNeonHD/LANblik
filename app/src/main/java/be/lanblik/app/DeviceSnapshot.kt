package be.lanblik.app

import org.json.JSONObject

data class SnapshotOptions(
    val includeIp: Boolean = false,
    val includeMac: Boolean = false
)

data class SnapshotResult(
    val text: String,
    val deviceCount: Int,
    val hasScan: Boolean
) {
    val hasDevices: Boolean get() = deviceCount > 0
}

/** Pure text formatter for the redacted, user-reviewable device snapshot. */
object DeviceSnapshot {
    const val MAX_LENGTH = 6000

    fun build(
        profile: JSONObject?,
        index: Int,
        base: Int,
        options: SnapshotOptions,
        scanLabel: String
    ): SnapshotResult {
        if (profile == null) {
            return build("", scanLabel, null, emptyList(), options, hasScan = false)
        }
        val scan = profile.optJSONArray("scans")?.optJSONObject(index)
        val rows = if (scan == null) emptyList() else Inventory.compare(profile, index, base)
        return build(
            profileName = profile.optString("name", ""),
            scanLabel = scanLabel,
            devices = profile.optJSONObject("devices"),
            rows = rows,
            options = options,
            hasScan = scan != null
        )
    }

    fun build(
        profileName: String,
        scanLabel: String,
        devices: JSONObject?,
        rows: List<ResultRow>,
        options: SnapshotOptions,
        hasScan: Boolean = true
    ): SnapshotResult {
        val out = StringBuilder()
        out.append("LANblik snapshot\n")
        if (profileName.isNotBlank()) out.append("Profile: ").append(clean(profileName, 80)).append("\n")
        if (scanLabel.isNotBlank()) out.append("Scan: ").append(clean(scanLabel, 80)).append("\n")
        out.append("Identifiers: IP ")
            .append(if (options.includeIp) "included" else "hidden")
            .append(", MAC ")
            .append(if (options.includeMac) "included" else "hidden")
            .append("\n\n")

        if (!hasScan || rows.isEmpty()) {
            val message = if (!hasScan) {
                "No devices to share yet — run a scan first."
            } else {
                "No devices were found in this view."
            }
            out.append(message).append("\n")
            return SnapshotResult(out.toString().trimEnd(), 0, hasScan)
        }

        out.append("Devices: ").append(rows.size).append("\n\n")
        for ((position, result) in rows.withIndex()) {
            val row = result.data
            val id = row.optString("id", "")
            val device = devices?.optJSONObject(id) ?: JSONObject()
            val name = device.optString("label", "").ifEmpty {
                row.optString("name", "").ifEmpty { "Unnamed device" }
            }
            val kind = device.optString("icon", "").ifEmpty {
                row.optString("kind", "").ifEmpty { "Device" }
            }
            val mac = WakeOnLan.normalizeMac(device.optString("mac", "")).orEmpty()
            val vendor = device.optString("vendor", "").ifEmpty {
                Vendor.vendorOf(mac).orEmpty()
            }.ifEmpty { "Unknown" }

            out.append(position + 1).append(". ")
                .append(clean(name, 100)).append(" — ")
                .append(clean(kind, 40)).append(" — ")
                .append(clean(result.status, 40)).append("\n")
            out.append("   Vendor: ").append(clean(vendor, 100)).append("\n")
            if (options.includeIp) {
                val ip = row.optString("ip", "").ifEmpty { "Unavailable" }
                out.append("   IP: ").append(clean(ip, 64)).append("\n")
            }
            if (options.includeMac) {
                out.append("   MAC: ").append(if (mac.isEmpty()) "Not known" else mac).append("\n")
            }
            out.append("\n")
        }
        var text = out.toString().trimEnd()
        if (text.length > MAX_LENGTH) {
            val suffix = "\n… snapshot shortened."
            text = text.take(MAX_LENGTH - suffix.length).trimEnd() + suffix
        }
        return SnapshotResult(text, rows.size, true)
    }

    private fun clean(value: String, max: Int): String =
        value.map { if (it.isISOControl()) ' ' else it }
            .joinToString("")
            .replace(Regex("\\s+"), " ")
            .trim()
            .take(max)
}
