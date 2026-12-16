package be.lanblik.app

import android.content.Context
import android.net.Network
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import android.os.Handler
import android.os.ext.SdkExtensions
import java.net.Inet4Address
import java.util.concurrent.Executor

/**
 * Passive DNS-SD / mDNS discovery.
 *
 * One discovery listener is created per service type. A type that cannot start
 * is counted as a failure but never aborts the scan.
 */
@Suppress("DEPRECATION")
internal class MdnsProbe(
    context: Context,
    private val network: Network,
    private val handler: Handler
) {
    private val nsd = context.getSystemService(NsdManager::class.java)
    private val executor = Executor { handler.post(it) }

    private val listeners = mutableListOf<NsdManager.DiscoveryListener>()
    private val announcements = LinkedHashMap<String, Announcement>()
    private val pendingResolutions = ArrayDeque<NsdServiceInfo>()

    private var resolver: NsdManager.ResolveListener? = null
    private var resolving = false
    private var closed = false
    private var startedListeners = 0
    private var failedListeners = 0
    private var delivered = false
    private var complete: ((List<Announcement>?, String?) -> Unit)? = null
    private val deadline = Runnable { finish() }

    fun start(callback: (List<Announcement>?, String?) -> Unit) {
        complete = callback
        val manager = nsd
        if (manager == null) {
            return deliver(emptyList(), "mDNS is unavailable on this device.")
        }
        if (Build.VERSION.SDK_INT == 33 && SdkExtensions.getExtensionVersion(Build.VERSION_CODES.TIRAMISU) < 3) {
            return deliver(emptyList(), "Update Android system components for mDNS.")
        }

        handler.postDelayed(deadline, SCAN_DURATION_MS)

        for (type in SERVICE_TYPES) {
            val listener = discoveryListener(manager)
            try {
                manager.discoverServices(type, NsdManager.PROTOCOL_DNS_SD, network, executor, listener)
                listeners += listener
            } catch (e: RuntimeException) {
                failedListeners++
            }
        }
        if (listeners.isEmpty()) {
            deliver(emptyList(), "Android mDNS discovery could not start.")
        }
    }

    fun cancel() {
        if (closed) return
        closed = true
        stopDiscovery()
    }

    private fun discoveryListener(manager: NsdManager) = object : NsdManager.DiscoveryListener {
        override fun onDiscoveryStarted(serviceType: String) {
            startedListeners++
        }

        override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
            failedListeners++
            runCatching { manager.stopServiceDiscovery(this) }
        }

        override fun onDiscoveryStopped(serviceType: String) {}

        override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {}

        override fun onServiceLost(serviceInfo: NsdServiceInfo) {}

        override fun onServiceFound(serviceInfo: NsdServiceInfo) {
            if (closed) return
            if (!belongsToScannedNetwork(serviceInfo)) return

            val type = serviceInfo.serviceType ?: return
            val name = serviceInfo.serviceName ?: return
            val id = serviceKey(type, name)
            if (announcements.containsKey(id) || announcements.size >= MAX_SERVICES) return

            // The address is only known after resolving the service.
            announcements[id] = Announcement(name, type, "", source = "mDNS", identity = name)
            pendingResolutions.addLast(serviceInfo)
            resolveNext()
        }
    }

    /** Resolves one service at a time; Android allows a single active resolution. */
    private fun resolveNext() {
        if (closed || resolving) return
        val manager = nsd ?: return
        val target = pendingResolutions.removeFirstOrNull() ?: return

        resolving = true
        val listener = object : NsdManager.ResolveListener {
            override fun onResolveFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                resolveDone()
            }

            override fun onServiceResolved(serviceInfo: NsdServiceInfo) {
                if (!closed && belongsToScannedNetwork(serviceInfo)) {
                    val type = target.serviceType
                    val name = target.serviceName
                    val ip = ipOf(serviceInfo)
                    if (ip.isNotEmpty()) {
                        val identity = runCatching {
                            TxtMetadata.parse(serviceInfo.attributes)
                        }.getOrDefault(DeviceIdentity())
                        announcements[serviceKey(type, name)] = Announcement(
                            name = name,
                            type = type,
                            ip = ip,
                            source = "mDNS",
                            identity = name,
                            manufacturer = identity.manufacturer,
                            model = identity.model,
                            modelNumber = identity.modelNumber,
                            serial = identity.serial,
                            firmware = identity.firmware,
                            presentationUrl = identity.presentationUrl
                        )
                    }
                }
                resolveDone()
            }
        }
        resolver = listener

        try {
            manager.resolveService(target, executor, listener)
        } catch (e: RuntimeException) {
            resolveDone()
        }
    }

    private fun resolveDone() {
        resolving = false
        resolver = null
        resolveNext()
    }

    private fun ipOf(info: NsdServiceInfo): String {
        val addresses = if (Build.VERSION.SDK_INT >= 34) info.hostAddresses else listOfNotNull(info.host)
        val address = addresses.firstOrNull { it is Inet4Address } ?: addresses.firstOrNull()
        return address?.hostAddress?.substringBefore('%').orEmpty()
    }

    /** Android 14+ reports the network a service belongs to. */
    private fun belongsToScannedNetwork(info: NsdServiceInfo): Boolean =
        Build.VERSION.SDK_INT < 34 || info.network == null || info.network == network

    private fun serviceKey(type: String, name: String) = type + "\u0000" + name

    private fun finish() {
        if (closed) return
        closed = true
        stopDiscovery()

        val error = if (startedListeners == 0 && failedListeners >= SERVICE_TYPES.size) {
            "Android mDNS discovery is unavailable."
        } else {
            null
        }
        deliver(announcements.values.toList(), error)
    }

    private fun stopDiscovery() {
        handler.removeCallbacks(deadline)
        for (listener in listeners) {
            runCatching { nsd?.stopServiceDiscovery(listener) }
        }
        if (Build.VERSION.SDK_INT >= 34) {
            resolver?.let { runCatching { nsd?.stopServiceResolution(it) } }
        }
        resolver = null
    }

    private fun deliver(items: List<Announcement>?, error: String?) {
        if (delivered) return
        delivered = true
        complete?.invoke(items, error)
    }

    private companion object {
        const val SCAN_DURATION_MS = 9_500L
        const val MAX_SERVICES = 150

        /** Service types that cover printers, media devices, NAS boxes and computers. */
        val SERVICE_TYPES = listOf(
            "_http._tcp.",
            "_https._tcp.",
            "_ipp._tcp.",
            "_ipps._tcp.",
            "_printer._tcp.",
            "_googlecast._tcp.",
            "_airplay._tcp.",
            "_raop._tcp.",
            "_smb._tcp.",
            "_afpovertcp._tcp.",
            "_home-assistant._tcp.",
            "_hap._tcp.",
            "_ssh._tcp.",
            "_workstation._tcp.",
            "_device-info._tcp."
        )
    }
}
