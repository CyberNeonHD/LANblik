package be.lanblik.app

import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

/** Stable probe identifiers, also used as keys in saved scan diagnostics. */
object Probe {
    const val MDNS = "mdns"
    const val SSDP = "ssdp"
    const val SWEEP = "sweep"
    const val DNS = "dns"

    val ALL = listOf(MDNS, SSDP, SWEEP, DNS)

    fun title(id: String): String = when (id) {
        MDNS -> "mDNS service discovery"
        SSDP -> "UPnP / SSDP discovery"
        SWEEP -> "Address sweep (TCP)"
        DNS -> "Router DNS names"
        else -> id
    }

    fun shortTitle(id: String): String = when (id) {
        MDNS -> "mDNS"
        SSDP -> "UPnP"
        SWEEP -> "Address sweep"
        DNS -> "Router DNS"
        else -> id
    }
}

/** User-facing reasons a probe did not run or stopped early. */
object SkipReason {
    const val WIFI_CHANGED = "Wi-Fi changed"
    const val CANCELLED = "cancelled"
    const val MDNS_UNAVAILABLE = "mDNS unavailable on this device"
    const val NO_IPV4 = "no IPv4 on this Wi-Fi"
    const val PROBE_ERROR = "probe error"
}

object ProbePhase {
    const val PENDING = "pending"
    const val PROBING = "probing"
    const val DONE = "done"
    const val SKIPPED = "skipped"
}

/** Result of one discovery probe during one scan. */
data class ProbeResult(
    val id: String,
    val state: String,
    val count: Int = 0,
    val durationMs: Long = 0L,
    val error: String = "",
    val reason: String = ""
) {
    fun toJson(): JSONObject = JSONObject()
        .put("status", state)
        .put("count", count)
        .put("durationMs", durationMs)
        .put("error", error)
        .put("reason", reason)

    /** Compact text used in the scan detail diagnostics card. */
    fun summary(): String {
        if (state == ProbePhase.DONE) {
            val unit = if (id == Probe.SWEEP) "reachable" else "found"
            return "Done · $count $unit · ${seconds(durationMs)}"
        }
        val showError = error.isNotEmpty() &&
            reason != SkipReason.NO_IPV4 &&
            reason != SkipReason.CANCELLED &&
            reason != SkipReason.WIFI_CHANGED
        val detail = if (showError) " · " + error.take(80) else ""
        return if (reason.isEmpty()) "Skipped" else "Skipped — $reason$detail"
    }

    companion object {
        const val STATE_DONE = ProbePhase.DONE
        const val STATE_SKIPPED = ProbePhase.SKIPPED

        fun fromJson(id: String, json: JSONObject): ProbeResult = ProbeResult(
            id = id,
            state = json.optString("status", ProbePhase.SKIPPED),
            count = json.optInt("count", 0),
            durationMs = json.optLong("durationMs", 0L),
            error = json.optString("error", ""),
            reason = json.optString("reason", "")
        )

        private fun seconds(ms: Long): String =
            String.format(Locale.US, "%.1f", ms.coerceAtLeast(0L) / 1000.0) + "s"
    }
}

/** Conditions observed when a scan started, kept with the probe outcomes. */
data class ScanConditions(
    val hasIpv4: Boolean = true,
    val captivePortal: Boolean = false
)

/** Diagnostics for one scan, plus pure derivation of user-facing warnings. */
data class ScanDiagnostics(
    val probes: List<ProbeResult> = emptyList(),
    val cancelled: Boolean = false,
    val wifiChanged: Boolean = false,
    val captivePortal: Boolean = false,
    val hasIpv4: Boolean = true,
    val durationMs: Long = 0L
) {
    fun probe(id: String): ProbeResult? = probes.firstOrNull { it.id == id }

    fun warnings(deviceCount: Int): List<String> = deriveWarnings(this, deviceCount)

    fun toJson(deviceCount: Int): JSONObject {
        val probeJson = JSONObject()
        probes.forEach { probeJson.put(it.id, it.toJson()) }
        val warningJson = JSONArray()
        warnings(deviceCount).forEach { warningJson.put(it) }
        return JSONObject()
            .put("cancelled", cancelled)
            .put("wifiChanged", wifiChanged)
            .put("captivePortal", captivePortal)
            .put("hasIpv4", hasIpv4)
            .put("durationMs", durationMs)
            .put("probes", probeJson)
            .put("warnings", warningJson)
    }

    companion object {
        const val KEY = "diagnostics"

        const val WARNING_STOPPED = "Scan stopped early — results were not saved."
        const val WARNING_CAPTIVE =
            "This Wi-Fi asks you to sign in before devices can be discovered. Sign in, then scan again."
        const val WARNING_NO_IPV4 =
            "This Wi-Fi gave this phone no IPv4 address, so the address sweep and router names could not run."
        const val WARNING_ALL_FAILED =
            "All probes reported an error. Results may be incomplete. Check Wi-Fi and try again."
        const val WARNING_MDNS =
            "mDNS is unavailable on this device (Android 33+ may need a system update). Other probes still ran."
        const val WARNING_PARTIAL =
            "One probe gave no answers while others succeeded. Results may be incomplete — missing devices are not necessarily gone."
        const val WARNING_ZERO =
            "No devices answered. If this is a guest network, device-to-device discovery may be blocked. Try your main home Wi-Fi."

        fun fromJson(json: JSONObject?): ScanDiagnostics? {
            if (json == null) return null
            val probesJson = json.optJSONObject("probes") ?: return null
            val probes = Probe.ALL.mapNotNull { id ->
                probesJson.optJSONObject(id)?.let { ProbeResult.fromJson(id, it) }
            }
            return ScanDiagnostics(
                probes = probes,
                cancelled = json.optBoolean("cancelled", false),
                wifiChanged = json.optBoolean("wifiChanged", false),
                captivePortal = json.optBoolean("captivePortal", false),
                hasIpv4 = json.optBoolean("hasIpv4", true),
                durationMs = json.optLong("durationMs", 0L)
            )
        }

        /** Returns null for scans saved before diagnostics were recorded. */
        fun fromScan(scan: JSONObject): ScanDiagnostics? = fromJson(scan.optJSONObject(KEY))

        fun scanWarnings(scan: JSONObject): List<String> {
            val json = scan.optJSONObject(KEY) ?: return emptyList()
            val stored = json.optJSONArray("warnings")
            if (stored != null) {
                return (0 until stored.length())
                    .map { stored.optString(it) }
                    .filter { it.isNotEmpty() }
            }
            val diagnostics = fromJson(json) ?: return emptyList()
            val rows = scan.optJSONArray("rows")?.length() ?: 0
            return deriveWarnings(diagnostics, rows)
        }

        /** Pure warning derivation; wording stays honest about what was observed. */
        fun deriveWarnings(diagnostics: ScanDiagnostics, deviceCount: Int): List<String> {
            if (diagnostics.cancelled || diagnostics.wifiChanged) {
                return listOf(WARNING_STOPPED)
            }

            val warnings = mutableListOf<String>()
            if (diagnostics.captivePortal) warnings += WARNING_CAPTIVE
            if (!diagnostics.hasIpv4) warnings += WARNING_NO_IPV4

            val probes = diagnostics.probes
            val failed = probes.filter { it.state == ProbePhase.SKIPPED }
            val done = probes.filter { it.state == ProbePhase.DONE }
            val allFailed = probes.isNotEmpty() && failed.size == probes.size

            if (allFailed) warnings += WARNING_ALL_FAILED
            if (!allFailed && failed.any { it.id == Probe.MDNS }) warnings += WARNING_MDNS

            val unexplainedFailures = failed.filter {
                it.reason != SkipReason.NO_IPV4 && it.id != Probe.MDNS
            }
            if (!allFailed && done.isNotEmpty() && unexplainedFailures.isNotEmpty()) {
                warnings += WARNING_PARTIAL
            }
            if (deviceCount == 0) warnings += WARNING_ZERO
            return warnings
        }
    }
}
