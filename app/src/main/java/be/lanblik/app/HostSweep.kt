package be.lanblik.app

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.os.Handler
import java.io.File
import java.net.ConnectException
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.Collections
import java.util.concurrent.Callable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

internal interface SweepListener {
    fun onSweepStarted()
    fun onSweepProgress(completed: Int, total: Int)
    fun onSweepFinished(count: Int)
    fun onDnsStarted()
    fun onDnsFinished(count: Int)
    fun onProbesSkipped(reason: String, error: String)
}

/**
 * Active reachability sweep of the local /24.
 *
 * A TCP connect proves that a host exists in two cases: the port accepts, or it
 * actively refuses with a reset. A refused port still means "someone answered".
 * Hosts that silently drop every packet are found through mDNS, UPnP, router DNS
 * or the ARP cache instead.
 *
 * The sweep is limited to the local /24 so a scan stays fast and does not flood
 * a larger network.
 */
internal class HostSweep(
    context: Context,
    private val network: Network,
    private val handler: Handler,
    private val listener: SweepListener? = null
) {
    private val connectivity = context.getSystemService(ConnectivityManager::class.java)
    private val dns = DnsPtrProbe(connectivity, network)
    private val closed = AtomicBoolean(false)
    private val sockets = Collections.synchronizedSet(mutableSetOf<Socket>())
    @Volatile private var pool: ExecutorService? = null
    private var thread: Thread? = null

    fun start(done: (List<Announcement>?, String?) -> Unit) {
        thread = Thread({ sweep(done) }, "lanblik-sweep").apply { start() }
    }

    fun cancel() {
        if (!closed.compareAndSet(false, true)) return
        dns.cancel()
        closeSockets()
        pool?.shutdownNow()
        thread?.interrupt()
    }

    private fun sweep(done: (List<Announcement>?, String?) -> Unit) {
        val hosts = runCatching { hostsOnLocalSubnet() }.getOrDefault(emptyList())
        if (hosts.isEmpty()) {
            val error = "Address sweep needs a Wi-Fi IPv4 address."
            emit { listener?.onProbesSkipped(SkipReason.NO_IPV4, error) }
            deliver(done, emptyList(), error)
            return
        }

        // Router DNS runs in parallel with the TCP sweep; both are slow.
        val routerNames = ConcurrentHashMap<String, String>()
        emit { listener?.onDnsStarted() }
        val dnsThread = Thread({
            val names = dns.sweep(hosts)
            routerNames.putAll(names)
            if (!closed.get()) emit { listener?.onDnsFinished(names.size) }
        }, "lanblik-dns").apply { start() }

        emit { listener?.onSweepStarted() }
        val reachable = tcpSweep(hosts)
        if (closed.get()) return
        emit { listener?.onSweepFinished(reachable.size) }

        try {
            dnsThread.join(DNS_WAIT_MS)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
        }
        if (closed.get()) return
        if (dnsThread.isAlive) {
            emit { listener?.onDnsFinished(routerNames.size) }
        }

        deliver(done, buildAnnouncements(reachable, routerNames), null)
    }

    private fun emit(event: () -> Unit) {
        handler.post { if (!closed.get()) event() }
    }

    /** Connects to every host in parallel and keeps the ones that answered. */
    private fun tcpSweep(hosts: List<String>): Set<String> {
        val reachable = ConcurrentHashMap.newKeySet<String>()
        val service = Executors.newFixedThreadPool(minOf(SWEEP_THREADS, hosts.size))
        pool = service
        val total = hosts.size
        val completed = AtomicInteger(0)
        val lastProgress = AtomicLong(0L)
        for (host in hosts) {
            if (closed.get()) break
            service.execute {
                try {
                    if (!closed.get() && probe(host)) reachable.add(host)
                } finally {
                    val doneCount = completed.incrementAndGet()
                    val now = System.currentTimeMillis()
                    val previous = lastProgress.get()
                    val final = doneCount == total
                    if (final || (now - previous >= PROGRESS_INTERVAL_MS &&
                            lastProgress.compareAndSet(previous, now))
                    ) {
                        handler.post {
                            if (!closed.get()) listener?.onSweepProgress(doneCount, total)
                        }
                    }
                }
            }
        }
        service.shutdown()
        try {
            if (!service.awaitTermination(SWEEP_WAIT_MS, TimeUnit.MILLISECONDS)) {
                closeSockets()
                service.shutdownNow()
            }
        } catch (e: InterruptedException) {
            service.shutdownNow()
            Thread.currentThread().interrupt()
        }
        return reachable
    }

    /** Returns true when [host] accepts or refuses a connection on any probe port. */
    private fun probe(host: String): Boolean {
        for (port in PROBE_PORTS) {
            if (closed.get()) return false
            val socket = Socket()
            sockets.add(socket)
            try {
                runCatching { network.bindSocket(socket) }
                socket.connect(InetSocketAddress(host, port), CONNECT_TIMEOUT_MS)
                return true
            } catch (e: ConnectException) {
                // A refused connection (RST) still proves the host exists.
                if (e.message.orEmpty().contains("refused", ignoreCase = true)) return true
            } catch (e: SocketTimeoutException) {
                // Filtered port; try the next one.
            } catch (e: Exception) {
                // Unreachable host, no route, or a permission problem.
            } finally {
                sockets.remove(socket)
                runCatching { socket.close() }
            }
        }
        return false
    }

    /** Turns the raw results into one announcement per address. */
    private fun buildAnnouncements(
        reachable: Set<String>,
        routerNames: Map<String, String>
    ): List<Announcement> {
        val arp = arpEntries()
        // Resolve names only for hosts the router did not already name.
        val unresolved = reachable.filterNot { routerNames.containsKey(it) }.toSet()
        val names = resolveNames(unresolved).toMutableMap()
        for ((ip, name) in routerNames) {
            if (name.isNotEmpty()) names[ip] = name
        }

        val items = reachable.map { ip ->
            announcement(names[ip] ?: "Device", ip, source = "Address sweep", mac = arp[ip].orEmpty())
        }.toMutableList()
        for ((ip, name) in routerNames) {
            if (ip !in reachable) {
                items += announcement(name, ip, source = "Router DNS", mac = arp[ip].orEmpty())
            }
        }
        for ((ip, mac) in arp) {
            if (ip !in reachable && !routerNames.containsKey(ip)) {
                items += announcement("Device", ip, source = "ARP cache", mac = mac)
            }
        }
        return items
    }

    private fun announcement(name: String, ip: String, source: String, mac: String = "") =
        Announcement(name, HOST_SERVICE_TYPE, ip, source = source, identity = "ip/" + ip, mac = mac)

    /** All usable addresses of the current Wi-Fi link, excluding this phone. */
    private fun hostsOnLocalSubnet(): List<String> {
        val link = connectivity?.getLinkProperties(network) ?: return emptyList()
        val candidates = link.linkAddresses.filter { it.address is Inet4Address }
        val linkAddress = candidates.firstOrNull { !it.address.isLinkLocalAddress }
            ?: candidates.firstOrNull()
            ?: return emptyList()

        val own = ipToLong(linkAddress.address.address)
        var (start, end) = subnetRange(own, linkAddress.prefixLength)
        if (end - start > MAX_SUBNET_SPAN) {
            start = own and MASK_24
            end = start or 0xFF
        }

        val hosts = mutableListOf<String>()
        var value = start + 1
        while (value < end && hosts.size < MAX_HOSTS) {
            if (value != own) hosts += longToIp(value)
            value++
        }
        return hosts
    }

    /** Address range covered by [prefixLength], falling back to /24 when unusable. */
    private fun subnetRange(own: Long, prefixLength: Int): Pair<Long, Long> {
        if (prefixLength in 1..30) {
            val mask = (0xFFFFFFFFL shl (32 - prefixLength)) and 0xFFFFFFFFL
            val start = own and mask
            return start to (start or (mask.inv() and 0xFFFFFFFFL))
        }
        val start = own and MASK_24
        return start to (start or 0xFF)
    }

    /** Best-effort reverse lookup; returns "" when there is no usable name. */
    private fun resolveNames(hosts: Set<String>): Map<String, String> {
        if (hosts.isEmpty() || closed.get()) return emptyMap()
        val addresses = hosts.toList()
        val names = ConcurrentHashMap<String, String>()
        val service = Executors.newFixedThreadPool(minOf(NAME_THREADS, addresses.size))
        try {
            val lookups = service.invokeAll(
                addresses.map { ip -> Callable { ip to lookupName(ip) } },
                NAME_TIMEOUT_MS,
                TimeUnit.MILLISECONDS
            )
            lookups.forEachIndexed { position, lookup ->
                val name = runCatching { lookup.get().second }.getOrDefault("")
                if (name.isNotEmpty()) names[addresses[position]] = name
            }
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
        } finally {
            service.shutdownNow()
        }
        return names
    }

    private fun lookupName(ip: String): String = try {
        val name = InetAddress.getByName(ip).canonicalHostName.trim().trimEnd('.')
        when {
            name.isEmpty() -> ""
            name == ip -> ""
            name.equals("localhost", ignoreCase = true) -> ""
            else -> name.take(MAX_NAME_LENGTH)
        }
    } catch (e: Exception) {
        ""
    }

    /**
     * Reads `/proc/net/arp`. Android 10+ usually blocks this file, so the list is
     * normally empty and that is not an error.
     */
    private fun arpEntries(): Map<String, String> = try {
        val table = File(ARP_TABLE)
        if (!table.canRead()) emptyMap()
        else table.readLines().drop(1).mapNotNull { line ->
            val parts = line.trim().split(WHITESPACE)
            if (parts.size < 4 || parts[2] == "0x0" || parts[3] == MAC_NONE) null
            else parts[0].takeIf { IPV4.matches(it) }?.let { it to parts[3] }
        }.take(MAX_HOSTS).toMap()
    } catch (e: Exception) {
        emptyMap()
    }

    private fun deliver(
        done: (List<Announcement>?, String?) -> Unit,
        items: List<Announcement>?,
        error: String?
    ) {
        handler.post { if (!closed.get()) done(items, error) }
    }

    private fun closeSockets() {
        val copy: List<Socket>
        synchronized(sockets) { copy = sockets.toList() }
        copy.forEach { runCatching { it.close() } }
    }

    private fun ipToLong(bytes: ByteArray): Long =
        ((bytes[0].toLong() and 0xFF) shl 24) or
            ((bytes[1].toLong() and 0xFF) shl 16) or
            ((bytes[2].toLong() and 0xFF) shl 8) or
            (bytes[3].toLong() and 0xFF)

    private fun longToIp(value: Long): String =
        listOf(24, 16, 8, 0).joinToString(".") { shift -> ((value shr shift) and 0xFF).toString() }

    private companion object {
        /** Ports that answer on most consumer devices. */
        val PROBE_PORTS = intArrayOf(80, 443, 22, 445, 62078)

        val WHITESPACE = Regex("\\s+")
        val IPV4 = Regex("\\d+\\.\\d+\\.\\d+\\.\\d+")

        const val CONNECT_TIMEOUT_MS = 260
        const val SWEEP_WAIT_MS = 8_000L
        const val DNS_WAIT_MS = 2_200L
        const val NAME_TIMEOUT_MS = 1_800L
        const val SWEEP_THREADS = 48
        const val PROGRESS_INTERVAL_MS = 500L
        const val NAME_THREADS = 8
        const val MAX_HOSTS = 254
        const val MAX_SUBNET_SPAN = 255L
        const val MAX_NAME_LENGTH = 60
        const val MASK_24 = 0xFFFFFF00L
        const val HOST_SERVICE_TYPE = "_host._tcp."
        const val ARP_TABLE = "/proc/net/arp"
        const val MAC_NONE = "00:00:00:00:00:00"
    }
}
