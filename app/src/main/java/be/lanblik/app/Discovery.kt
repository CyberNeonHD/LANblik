package be.lanblik.app

import android.content.Context
import android.net.Network
import android.os.Handler
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/** Live scan progress callbacks, delivered on the main looper. */
interface ScanListener {
    fun onProbeStarted(id: String)
    fun onProbeFinished(result: ProbeResult)
    fun onSweepProgress(completed: Int, total: Int)
}

/**
 * Runs one network scan. Four probes work in parallel and their results are
 * merged by address:
 *
 *  - mDNS / DNS-SD for services such as printers, media players and NAS boxes
 *  - UPnP / SSDP for routers, TVs, consoles and storage devices
 *  - a bounded TCP sweep of the local /24 for any powered-on host
 *  - a reverse-DNS sweep (started by the TCP sweep) for hosts hidden by a firewall
 *
 * A failing probe never cancels the others. The scan stops when the user cancels
 * it, when Wi-Fi changes, or when [SCAN_TIMEOUT_MS] has passed.
 */
class Discovery(
    context: Context,
    private val network: Network,
    private val handler: Handler,
    private val listener: ScanListener? = null,
    private val conditions: ScanConditions = ScanConditions(),
    private val complete: (List<Announcement>?, String?, ScanDiagnostics) -> Unit
) {
    private val app = context.applicationContext
    private val closed = AtomicBoolean(false)
    private val scanStartedAt = System.currentTimeMillis()

    /** The number of probes still expected to report a result. */
    private val remainingProbes = AtomicInteger(PROBE_COUNT)
    private val found = LinkedHashMap<String, Announcement>()
    private val probeStartedAt = HashMap<String, Long>()
    private val probeResults = LinkedHashMap<String, ProbeResult>()
    private var failureCount = 0
    private var lastFailure: String? = null

    private val mdns = MdnsProbe(app, network, handler)
    private val ssdp = SsdpProbe(app, network, handler)
    private val deadline = Runnable { finish(null) }

    private val sweepListener = object : SweepListener {
        override fun onSweepStarted() = markStarted(Probe.SWEEP)

        override fun onSweepProgress(completed: Int, total: Int) {
            if (!closed.get()) listener?.onSweepProgress(completed, total)
        }

        override fun onSweepFinished(count: Int) =
            markFinished(ProbeResult(Probe.SWEEP, ProbePhase.DONE, count = count))

        override fun onDnsStarted() = markStarted(Probe.DNS)

        override fun onDnsFinished(count: Int) =
            markFinished(ProbeResult(Probe.DNS, ProbePhase.DONE, count = count))

        override fun onProbesSkipped(reason: String, error: String) {
            markFinished(
                ProbeResult(Probe.SWEEP, ProbePhase.SKIPPED, error = error, reason = reason)
            )
            markFinished(
                ProbeResult(Probe.DNS, ProbePhase.SKIPPED, error = error, reason = reason)
            )
        }
    }

    private val sweep = HostSweep(app, network, handler, sweepListener)

    fun start() {
        handler.postDelayed(deadline, SCAN_TIMEOUT_MS)
        markStarted(Probe.MDNS)
        mdns.start { items, error -> onProbeDone(Probe.MDNS, items, error) }
        markStarted(Probe.SSDP)
        ssdp.start { items, error -> onProbeDone(Probe.SSDP, items, error) }
        sweep.start { items, error -> onProbeDone(Probe.SWEEP, items, error) }
    }

    fun cancel() = finish("Scan cancelled. Your history is unchanged.")

    fun cancelForWifiChange() = finish("Wi-Fi changed. No scan saved.", wifiChanged = true)

    private fun markStarted(id: String) {
        synchronized(found) {
            if (closed.get()) return
            if (probeStartedAt.containsKey(id) || probeResults.containsKey(id)) return
            probeStartedAt[id] = System.currentTimeMillis()
        }
        if (!closed.get()) listener?.onProbeStarted(id)
    }

    private fun markFinished(result: ProbeResult) {
        var finished: ProbeResult? = null
        synchronized(found) {
            if (closed.get()) return
            if (probeResults.containsKey(result.id)) return
            val startedAt = probeStartedAt[result.id]
            val elapsed = if (startedAt != null) {
                (System.currentTimeMillis() - startedAt).coerceAtLeast(0L)
            } else {
                0L
            }
            val completeResult = result.copy(
                durationMs = if (result.durationMs > 0L) result.durationMs else elapsed
            )
            probeResults[result.id] = completeResult
            finished = completeResult
        }
        finished?.let { listener?.onProbeFinished(it) }
    }

    private fun onProbeDone(id: String, items: List<Announcement>?, error: String?) {
        val validItems = items?.filter { it.ip.isNotEmpty() }.orEmpty()
        synchronized(found) {
            if (closed.get()) return

            validItems.forEach { item -> found[mergeKey(item)] = item }
            if (error != null) {
                failureCount++
                lastFailure = error
            }
        }
        val result = if (error == null) {
            ProbeResult(id, ProbePhase.DONE, count = validItems.size)
        } else {
            ProbeResult(
                id,
                ProbePhase.SKIPPED,
                count = validItems.size,
                error = error,
                reason = skipReason(id, error)
            )
        }
        markFinished(result)
        if (remainingProbes.decrementAndGet() <= 0) finish(null)
    }

    private fun skipReason(id: String, error: String?): String = when (id) {
        Probe.MDNS -> SkipReason.MDNS_UNAVAILABLE
        Probe.SWEEP, Probe.DNS ->
            if (error.orEmpty().contains("IPv4", ignoreCase = true)) {
                SkipReason.NO_IPV4
            } else {
                SkipReason.PROBE_ERROR
            }
        else -> SkipReason.PROBE_ERROR
    }

    /** Two announcements are the same host when type, identity and address match. */
    private fun mergeKey(item: Announcement): String =
        listOf(item.type, item.identity.ifEmpty { item.name }, item.ip).joinToString("\u0000")

    private fun finish(error: String?, wifiChanged: Boolean = false) {
        if (!closed.compareAndSet(false, true)) return
        handler.removeCallbacks(deadline)
        mdns.cancel()
        ssdp.cancel()
        sweep.cancel()

        val snapshot = synchronized(found) {
            val items = found.values.toList()
            // Only surface a probe failure when every probe failed and nothing was found.
            val probeFailure = lastFailure.takeIf { items.isEmpty() && failureCount >= PROBE_COUNT }
            val endedAt = System.currentTimeMillis()
            val reason = when {
                wifiChanged -> SkipReason.WIFI_CHANGED
                error != null -> SkipReason.CANCELLED
                else -> SkipReason.PROBE_ERROR
            }
            val pendingError = if (error != null) "" else "Scan ended before this probe finished."
            for (id in Probe.ALL) {
                if (probeResults.containsKey(id)) continue
                val startedAt = probeStartedAt[id]
                val elapsed = if (startedAt != null) {
                    (endedAt - startedAt).coerceAtLeast(0L)
                } else {
                    0L
                }
                probeResults[id] = ProbeResult(
                    id = id,
                    state = ProbePhase.SKIPPED,
                    durationMs = elapsed,
                    error = pendingError,
                    reason = reason
                )
            }
            val diagnostics = ScanDiagnostics(
                probes = Probe.ALL.mapNotNull { probeResults[it] },
                cancelled = error != null && !wifiChanged,
                wifiChanged = wifiChanged,
                captivePortal = conditions.captivePortal,
                hasIpv4 = conditions.hasIpv4,
                durationMs = (endedAt - scanStartedAt).coerceAtLeast(0L)
            )
            Triple(items, probeFailure, diagnostics)
        }
        val items = snapshot.first
        val probeFailure = snapshot.second
        val diagnostics = snapshot.third
        complete(if (error == null) items else null, error ?: probeFailure, diagnostics)
    }

    private companion object {
        /** How long a scan may run before partial results are returned. */
        const val SCAN_TIMEOUT_MS = 13_000L

        /** mDNS, UPnP and the address sweep each report exactly once. */
        const val PROBE_COUNT = 3
    }
}
