package be.lanblik.app

import android.content.Context
import android.net.Network
import android.os.Handler
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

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
    private val complete: (List<Announcement>?, String?) -> Unit
) {
    private val app = context.applicationContext
    private val closed = AtomicBoolean(false)

    /** The number of probes still expected to report a result. */
    private val remainingProbes = AtomicInteger(PROBE_COUNT)
    private val found = LinkedHashMap<String, Announcement>()
    private var failureCount = 0
    private var lastFailure: String? = null

    private val mdns = MdnsProbe(app, network, handler)
    private val ssdp = SsdpProbe(network, handler)
    private val sweep = HostSweep(app, network, handler)
    private val deadline = Runnable { finish(null) }

    fun start() {
        handler.postDelayed(deadline, SCAN_TIMEOUT_MS)
        mdns.start(::onProbeDone)
        ssdp.start(::onProbeDone)
        sweep.start(::onProbeDone)
    }

    fun cancel() = finish("Scan cancelled. Your history is unchanged.")

    private fun onProbeDone(items: List<Announcement>?, error: String?) {
        synchronized(found) {
            if (closed.get()) return

            items?.forEach { item ->
                // A service announcement without an address cannot be tracked yet.
                if (item.ip.isEmpty()) return@forEach
                found[mergeKey(item)] = item
            }
            if (error != null) {
                failureCount++
                lastFailure = error
            }
            if (remainingProbes.decrementAndGet() <= 0) finish(null)
        }
    }

    /** Two announcements are the same host when type, identity and address match. */
    private fun mergeKey(item: Announcement): String =
        listOf(item.type, item.identity.ifEmpty { item.name }, item.ip).joinToString("\u0000")

    private fun finish(error: String?) {
        if (!closed.compareAndSet(false, true)) return
        handler.removeCallbacks(deadline)
        mdns.cancel()
        ssdp.cancel()
        sweep.cancel()

        val items = synchronized(found) { found.values.toList() }
        // Only surface a probe failure when every probe failed and nothing was found.
        val probeFailure = lastFailure.takeIf { items.isEmpty() && failureCount >= PROBE_COUNT }
        complete(if (error == null) items else null, error ?: probeFailure)
    }

    private companion object {
        /** How long a scan may run before partial results are returned. */
        const val SCAN_TIMEOUT_MS = 13_000L

        /** mDNS, UPnP and the address sweep each report exactly once. */
        const val PROBE_COUNT = 3
    }
}
