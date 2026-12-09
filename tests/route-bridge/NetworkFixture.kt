package io.github.cobylinweiqi.fakeloc.xposed

import java.net.InetAddress
import java.net.ServerSocket
import java.security.Permission
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/** Only the explicit TCP tests may open 21819; other tests simulate an absent mirror. */
internal object NetworkProbe : SecurityManager() {
    data class Connect(val threadId: Long, val daemon: Boolean, val host: String, val port: Int)
    val connects = CopyOnWriteArrayList<Connect>()
    @Volatile var allowMirror = false
    override fun checkPermission(permission: Permission?) = Unit
    override fun checkConnect(host: String?, port: Int) {
        if (port < 0) return
        connects += Connect(Thread.currentThread().id, Thread.currentThread().isDaemon, host ?: "", port)
        if (!allowMirror || port != 21819 || host !in setOf("127.0.0.1", "localhost")) {
            throw SecurityException("test simulates absent loopback mirror")
        }
    }
}

internal class Mirror(private val payload: () -> String) : AutoCloseable {
    private val server = ServerSocket().apply {
        reuseAddress = true
        bind(java.net.InetSocketAddress(InetAddress.getByName("127.0.0.1"), 21819), 8)
    }
    val accepts = AtomicInteger()
    @Volatile private var running = true
    private val worker = Thread({
        while (running) {
            try {
                server.accept().use { socket ->
                    accepts.incrementAndGet()
                    socket.getOutputStream().write((payload() + "\n").toByteArray(Charsets.UTF_8))
                    socket.getOutputStream().flush()
                }
            } catch (e: Exception) { if (running) throw e }
        }
    }, "test-loopback-mirror").apply { isDaemon = true; start() }
    init { NetworkProbe.allowMirror = true }
    override fun close() { running = false; server.close(); worker.join(1000); NetworkProbe.allowMirror = false }
}
