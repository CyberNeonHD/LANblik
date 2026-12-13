package be.lanblik.app

import android.net.ConnectivityManager
import android.net.Network
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.SocketTimeoutException
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Reverse-DNS sweep.
 *
 * Most routers (including UniFi) keep a PTR record for every DHCP client.
 * Asking the local resolver for every address in the /24 finds hosts that block
 * mDNS, UPnP and all probed TCP ports, such as a Windows laptop on a "Public"
 * firewall profile.
 */
internal class DnsPtrProbe(
    private val connectivity: ConnectivityManager?,
    private val network: Network
) {
    private val closed = AtomicBoolean(false)
    private val sockets = Collections.synchronizedSet(mutableSetOf<DatagramSocket>())

    /** Returns `address to hostname` for every host the local resolver knows. */
    fun sweep(hosts: List<String>): Map<String, String> {
        if (closed.get() || hosts.isEmpty()) return emptyMap()
        val servers = resolverAddresses()
        if (servers.isEmpty()) return emptyMap()

        val answers = ConcurrentHashMap<String, String>()
        val threads = servers.map { server ->
            Thread({ queryServer(server, hosts, answers) }, "lanblik-dns-$server").apply { start() }
        }
        for (thread in threads) {
            try {
                thread.join(SWEEP_TIMEOUT_MS)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                break
            }
        }
        closeSockets()
        return if (closed.get()) emptyMap() else answers
    }

    fun cancel() {
        closed.set(true)
        closeSockets()
    }

    /** Local resolvers to try, private addresses first. */
    private fun resolverAddresses(): List<String> {
        val link = connectivity?.getLinkProperties(network) ?: return emptyList()
        val dnsServers = link.dnsServers
            .mapNotNull { it.hostAddress?.substringBefore('%') }
            .filter { it.contains('.') }
        val gateway = link.routes
            .firstOrNull { it.isDefaultRoute && it.hasGateway() }
            ?.gateway?.hostAddress?.substringBefore('%')
        val candidates = (listOfNotNull(gateway) + dnsServers).distinct()
        return (candidates.filter(::isPrivateIpv4) + candidates).distinct().take(MAX_SERVERS)
    }

    private fun isPrivateIpv4(ip: String): Boolean {
        val parts = ip.split('.').mapNotNull { it.toIntOrNull() }
        if (parts.size != 4) return false
        return when {
            parts[0] == 10 -> true
            parts[0] == 192 && parts[1] == 168 -> true
            parts[0] == 172 && parts[1] in 16..31 -> true
            else -> false
        }
    }

    /**
     * Sends one query per host and collects replies until the resolver goes
     * quiet. Query ids map replies back to the address that was asked about.
     */
    private fun queryServer(server: String, hosts: List<String>, answers: MutableMap<String, String>) {
        val socket = DatagramSocket()
        sockets.add(socket)
        try {
            runCatching { network.bindSocket(socket) }
            socket.soTimeout = RECEIVE_TIMEOUT_MS

            val address = InetAddress.getByName(server)
            val ids = HashMap<Int, String>()
            hosts.forEachIndexed { position, ip ->
                if (closed.get()) return
                val id = position + 1
                ids[id] = ip
                val query = DnsPacket.query(ip, id)
                socket.send(DatagramPacket(query, query.size, address, DNS_PORT))
            }

            val collected = HashMap<String, String>()
            val deadline = System.currentTimeMillis() + RESPONSE_WAIT_MS
            var lastReply = System.currentTimeMillis()
            val buffer = ByteArray(BUFFER_SIZE)
            while (!closed.get() && System.currentTimeMillis() < deadline) {
                val packet = DatagramPacket(buffer, buffer.size)
                try {
                    socket.receive(packet)
                } catch (timeout: SocketTimeoutException) {
                    if (System.currentTimeMillis() - lastReply > QUIET_PERIOD_MS) break
                    continue
                }
                lastReply = System.currentTimeMillis()
                val answer = DnsPacket.parse(packet.data, packet.length, ids) ?: continue
                collected[answer.first] = answer.second
            }
            answers.putAll(collected)
        } catch (e: Exception) {
            // No local resolver, blocked DNS, or the scan was cancelled.
        } finally {
            sockets.remove(socket)
            runCatching { socket.close() }
        }
    }

    private fun closeSockets() {
        val copy: List<DatagramSocket>
        synchronized(sockets) { copy = sockets.toList() }
        copy.forEach { runCatching { it.close() } }
    }

    private companion object {
        const val DNS_PORT = 53
        const val MAX_SERVERS = 2
        const val BUFFER_SIZE = 1500
        const val RECEIVE_TIMEOUT_MS = 200
        const val RESPONSE_WAIT_MS = 2_800L
        const val QUIET_PERIOD_MS = 700L
        const val SWEEP_TIMEOUT_MS = 3_000L
    }
}
