package be.lanblik.app

import android.net.LinkProperties
import android.net.Network
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress

/** Sends a Wake-on-LAN magic packet through the active Wi-Fi network. */
internal object WakeSender {
    private const val PORT = 9
    private const val LEGACY_PORT = 7

    fun send(
        packet: ByteArray,
        network: Network,
        link: LinkProperties?,
        onOpen: (DatagramSocket) -> Unit = {},
        onClose: (DatagramSocket) -> Unit = {}
    ): Boolean {
        val socket = try {
            DatagramSocket()
        } catch (e: Exception) {
            return false
        }
        onOpen(socket)
        return try {
            network.bindSocket(socket)
            socket.broadcast = true
            val broadcast = broadcastFor(link) ?: InetAddress.getByName("255.255.255.255")
            var sent = false
            for (port in intArrayOf(PORT, LEGACY_PORT)) {
                try {
                    socket.send(DatagramPacket(packet, packet.size, broadcast, port))
                    sent = true
                } catch (e: Exception) {
                    // The other port may still work.
                }
            }
            sent
        } catch (e: Exception) {
            false
        } finally {
            onClose(socket)
            runCatching { socket.close() }
        }
    }

    private fun broadcastFor(link: LinkProperties?): InetAddress? {
        val address = link?.linkAddresses?.firstOrNull {
            it.address is Inet4Address &&
                !it.address.isLoopbackAddress &&
                !it.address.isLinkLocalAddress
        } ?: return null
        val broadcast = WakeOnLan.broadcastAddress(address.address.hostAddress, address.prefixLength)
            ?: return null
        return runCatching { InetAddress.getByName(broadcast) }.getOrNull()
    }
}
