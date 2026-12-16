package be.lanblik.app

import android.net.Network
import android.os.Handler
import java.net.InetSocketAddress
import java.net.Socket
import java.util.Collections
import java.util.concurrent.Executors
import java.util.concurrent.ExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/** Shared TCP connect check used by the sweep and the single-host port inspector. */
internal object TcpConnect {
    fun probeStatus(
        network: Network,
        host: String,
        port: Int,
        timeoutMs: Int,
        register: (Socket) -> Unit = {},
        unregister: (Socket) -> Unit = {}
    ): String {
        val socket = Socket()
        register(socket)
        return try {
            runCatching { network.bindSocket(socket) }
            socket.connect(InetSocketAddress(host, port), timeoutMs)
            PortStatus.OPEN
        } catch (e: Exception) {
            PortInspector.classify(e)
        } finally {
            unregister(socket)
            runCatching { socket.close() }
        }
    }
}

internal interface PortProbeListener {
    fun onPortProgress(completed: Int, total: Int, result: PortResult)
    fun onPortsFinished(results: List<PortResult>)
}

/**
 * Bounded TCP connect inspection of one IPv4 host on the active Wi-Fi network.
 *
 * Only the fixed [PortInspector.PORTS] catalog is checked, at most
 * [MAX_CONCURRENCY] sockets are open at once, every connect has a strict
 * timeout, and cancellation closes open sockets and stops the worker pool.
 */
internal class PortProbe(
    private val network: Network,
    private val host: String,
    private val handler: Handler,
    private val listener: PortProbeListener? = null
) {
    private val closed = AtomicBoolean(false)
    private val sockets = Collections.synchronizedSet(mutableSetOf<Socket>())
    @Volatile private var pool: ExecutorService? = null
    private var thread: Thread? = null

    fun start() {
        if (!PortInspector.isValidIPv4(host)) {
            handler.post { if (!closed.get()) listener?.onPortsFinished(emptyList()) }
            return
        }
        thread = Thread({ inspect() }, "lanblik-port-inspect").apply {
            isDaemon = true
            start()
        }
    }

    fun cancel() {
        if (!closed.compareAndSet(false, true)) return
        closeSockets()
        pool?.shutdownNow()
        thread?.interrupt()
    }

    private fun inspect() {
        val specs = PortInspector.PORTS
        val total = specs.size
        val results = Collections.synchronizedList(mutableListOf<PortResult>())
        val completed = AtomicInteger(0)
        val service = Executors.newFixedThreadPool(minOf(MAX_CONCURRENCY, total)) { runnable ->
            Thread(runnable, "lanblik-port").apply { isDaemon = true }
        }
        pool = service
        for (spec in specs) {
            if (closed.get()) break
            try {
                service.execute {
                    if (closed.get()) return@execute
                    val status = TcpConnect.probeStatus(
                        network,
                        host,
                        spec.port,
                        CONNECT_TIMEOUT_MS,
                        { socket -> sockets.add(socket) },
                        { socket -> sockets.remove(socket) }
                    )
                    if (closed.get()) return@execute
                    val result = PortResult(spec.port, status)
                    results.add(result)
                    val done = completed.incrementAndGet()
                    handler.post {
                        if (!closed.get()) listener?.onPortProgress(done, total, result)
                    }
                }
            } catch (e: Exception) {
                break
            }
        }
        service.shutdown()
        try {
            if (!service.awaitTermination(WAIT_MS, TimeUnit.MILLISECONDS)) {
                closeSockets()
                service.shutdownNow()
            }
        } catch (e: InterruptedException) {
            service.shutdownNow()
            Thread.currentThread().interrupt()
        }
        if (closed.get()) return
        val ordered = PortInspector.PORTS.mapNotNull { spec ->
            synchronized(results) { results.firstOrNull { it.port == spec.port } }
        }
        handler.post { if (!closed.get()) listener?.onPortsFinished(ordered) }
    }

    private fun closeSockets() {
        val copy = synchronized(sockets) { sockets.toList() }
        copy.forEach { runCatching { it.close() } }
    }

    private companion object {
        const val MAX_CONCURRENCY = 6
        const val CONNECT_TIMEOUT_MS = 350
        const val WAIT_MS = 6_000L
    }
}
