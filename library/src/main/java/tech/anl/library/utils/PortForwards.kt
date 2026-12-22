package tech.anl.library.utils

import android.content.Context
import android.content.SharedPreferences
import java.io.InputStream
import java.io.OutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap

/** Transport a [PortForwardRule] listens on. TCP is the default. */
enum class PortForwardProtocol {
    TCP,
    UDP;

    fun label(): String = name.lowercase()
}

/**
 * One "listen on this device, forward to a target" rule.
 *
 * PROOT sessions share Android's network namespace, so a server started inside one is already
 * reachable on 127.0.0.1:<port>. Programs with their own network (a docker container's bridge, a
 * virtual machine, another host) are not: those need a listener on Android, which is what
 * [PortForwards] provides.
 */
data class PortForwardRule(
    val listenPort: Int,
    val targetHost: String,
    val targetPort: Int,
    val protocol: PortForwardProtocol = PortForwardProtocol.TCP
) {

    fun describe(): String = "$listenPort/${protocol.label()} -> $targetHost:$targetPort"

    fun isValid(): Boolean =
        listenPort in 1..65535 && targetPort in 1..65535 && targetHost.isNotBlank()

    companion object {
        private const val LOOPBACK = "127.0.0.1"

        /**
         * Parses one rule: "8080:127.0.0.1:8080", "8080:localhost:80", the short "8080:80" where
         * the target host defaults to the loopback address, and any of those with a "/udp" (or
         * "/tcp") suffix to pick the transport. Blank lines and lines starting with '#' are
         * ignored. Anything else returns null.
         */
        fun parse(line: String): PortForwardRule? {
            val text = line.trim()
            if (text.isEmpty() || text.startsWith("#")) return null
            // A trailing "/tcp" or "/udp" selects the transport; without one the rule is TCP.
            val slash = text.lastIndexOf('/')
            var body = text
            var protocol = PortForwardProtocol.TCP
            if (slash >= 0) {
                protocol = when (text.substring(slash + 1).trim().lowercase()) {
                    "tcp" -> PortForwardProtocol.TCP
                    "udp" -> PortForwardProtocol.UDP
                    else -> return null
                }
                body = text.substring(0, slash)
            }
            val parts = body.split(':', '>', '=').map { it.trim() }.filter { it.isNotEmpty() }
            val listenPort = parts.getOrNull(0)?.toIntOrNull() ?: return null
            val rule = when (parts.size) {
                1 -> PortForwardRule(listenPort, LOOPBACK, listenPort, protocol)
                2 -> PortForwardRule(listenPort, LOOPBACK, parts[1].toIntOrNull() ?: return null, protocol)
                3 -> PortForwardRule(listenPort, parts[1], parts[2].toIntOrNull() ?: return null, protocol)
                else -> return null
            }
            return rule.takeIf { it.isValid() }
        }
    }
}

/**
 * Process-wide owner of the listeners behind [PortForwardRule]s. [tech.anl.library.ServerService]
 * starts them while it runs, stops them when it stops, and the Settings screen reloads them after
 * the rules change.
 *
 * TCP rules listen with a [ServerSocket] and copy bytes both ways to the target. UDP rules listen
 * with one [DatagramSocket] on the rule's port and keep a per-client socket towards the target,
 * so replies come back from the rule's port to the client that sent the datagram. Bind failures (a
 * port already in use, a port below 1024) are kept in [status] so the Settings screen can show them
 * instead of failing silently.
 */
object PortForwards {

    const val RULES_KEY = "pref_port_forwards"
    const val LAN_KEY = "pref_port_forwards_lan"

    private val logger = LogcatLogger()
    private val listeners = mutableMapOf<String, Forwarder>()
    private val errors = Collections.synchronizedList(mutableListOf<String>())

    @Volatile
    var serviceActive: Boolean = false
        private set

    private fun prefs(context: Context): SharedPreferences = context.defaultSharedPreferences

    fun parseRules(raw: String?): List<PortForwardRule> =
        (raw ?: "").lineSequence().mapNotNull { PortForwardRule.parse(it) }
            .distinctBy { it.protocol to it.listenPort }.toList()

    fun rules(context: Context): List<PortForwardRule> = parseRules(prefs(context).getString(RULES_KEY, ""))

    fun listensOnLan(context: Context): Boolean = prefs(context).getBoolean(LAN_KEY, false)

    /** Called by [tech.anl.library.ServerService] once it is up: binds every configured rule. */
    @Synchronized
    fun onServiceStarted(context: Context) {
        serviceActive = true
        reload(context)
    }

    /** Called by [tech.anl.library.ServerService] when it goes away: releases every port. */
    @Synchronized
    fun onServiceStopped() {
        serviceActive = false
        stopAll()
    }

    /** Called by the settings screen after the rules change; no-op while no session is running. */
    @Synchronized
    fun reloadFromSettings(context: Context) {
        if (serviceActive) reload(context)
    }

    /** Stops every listener and starts the configured rules again. Safe to call repeatedly. */
    @Synchronized
    private fun reload(context: Context) {
        stopAll()
        val bindAddress: InetAddress? =
            if (listensOnLan(context)) null else InetAddress.getByName("127.0.0.1")
        rules(context).forEach { rule ->
            val key = "${rule.protocol.label()}/${rule.listenPort}"
            try {
                val forwarder = when (rule.protocol) {
                    PortForwardProtocol.TCP -> TcpForwarder(rule, bindAddress)
                    PortForwardProtocol.UDP -> UdpForwarder(rule, bindAddress)
                }
                listeners[key] = forwarder.also { it.start() }
            } catch (err: Exception) {
                logger.addExceptionBreadcrumb(err)
                errors += "$key: ${err.message ?: err.javaClass.simpleName}"
            }
        }
        if (listeners.isNotEmpty()) {
            logger.addBreadcrumb(
                AnlBreadcrumb("PortForwards", BreadcrumbType.RuntimeError, "forwarding ${listeners.keys}")
            )
        }
    }

    @Synchronized
    fun stopAll() {
        listeners.values.forEach { it.stop() }
        listeners.clear()
        errors.clear()
    }

    /** One line per configured rule, for the Settings screen summary. */
    @Synchronized
    fun status(context: Context): String {
        val configured = rules(context)
        if (configured.isEmpty()) return ""
        val lan = if (listensOnLan(context)) "0.0.0.0" else "127.0.0.1"
        val active = serviceActive
        return configured.map { rule ->
            val key = "${rule.protocol.label()}/${rule.listenPort}"
            val failed = errors.any { it.startsWith("$key:") }
            val mark = when {
                !active -> "start a session to forward"
                failed -> "failed"
                else -> "listening"
            }
            if (mark == "listening") "$mark: ${rule.describe()} on $lan"
            else "$mark: ${rule.describe()}"
        }.joinToString("\n")
    }

    /** A bound rule: either a TCP listener or a UDP one. */
    private interface Forwarder {
        fun start()
        fun stop()
    }

    /**
     * TCP: one [ServerSocket] per rule, one socket pair per accepted connection, bytes copied both
     * ways until either side closes. The port below 1024 limit does not apply to the app's own
     * listener on Android, but a port already used by another app still fails to bind.
     */
    private class TcpForwarder(private val rule: PortForwardRule, private val bindAddress: InetAddress?) :
        Forwarder {

        private val server = ServerSocket()
        @Volatile private var running = true

        override fun start() {
            server.reuseAddress = true
            val bind = bindAddress
            server.bind(
                if (bind == null) InetSocketAddress(rule.listenPort)
                else InetSocketAddress(bind, rule.listenPort)
            )
            startThread("port-forward-tcp-${rule.listenPort}") { acceptLoop() }
        }

        override fun stop() {
            running = false
            closeQuietly(server)
        }

        private fun acceptLoop() {
            while (running) {
                val client = try {
                    server.accept()
                } catch (err: Exception) {
                    break
                }
                startThread("port-forward-tcp-${rule.listenPort}-conn") { handle(client) }
            }
        }

        private fun handle(client: Socket) {
            val target = try {
                Socket().apply {
                    tcpNoDelay = true
                    connect(InetSocketAddress(rule.targetHost, rule.targetPort), CONNECT_TIMEOUT_MS)
                }
            } catch (err: Exception) {
                closeQuietly(client)
                return
            }
            try {
                client.tcpNoDelay = true
                startThread("port-forward-tcp-${rule.listenPort}-back") {
                    pump(client.getInputStream(), target.getOutputStream(), target)
                }
                pump(target.getInputStream(), client.getOutputStream(), client)
            } catch (err: Exception) {
                closeQuietly(client)
                closeQuietly(target)
            }
        }

        private fun pump(from: InputStream, to: OutputStream, peer: Socket) {
            val buffer = ByteArray(16 * 1024)
            try {
                while (true) {
                    val read = from.read(buffer)
                    if (read < 0) break
                    to.write(buffer, 0, read)
                    to.flush()
                }
            } catch (err: Exception) {
                // Either side closed; fall through and shut both down.
            } finally {
                closeQuietly(peer)
            }
        }

        private companion object {
            const val CONNECT_TIMEOUT_MS = 5_000
        }
    }

    /**
     * UDP: datagrams have no connections, so each client address gets its own socket towards the
     * target. Replies are sent back through the rule's listening socket, which keeps the source
     * port the client expects. Idle clients are dropped after [SESSION_IDLE_MS].
     */
    private class UdpForwarder(private val rule: PortForwardRule, private val bindAddress: InetAddress?) :
        Forwarder {

        private val server = DatagramSocket(null)
        private val sessions = ConcurrentHashMap<InetSocketAddress, Session>()
        @Volatile private var running = true

        override fun start() {
            server.reuseAddress = true
            val bind = bindAddress
            server.bind(
                if (bind == null) InetSocketAddress(rule.listenPort)
                else InetSocketAddress(bind, rule.listenPort)
            )
            startThread("port-forward-udp-${rule.listenPort}") { receiveLoop() }
            startThread("port-forward-udp-${rule.listenPort}-sweep") { sweepLoop() }
        }

        override fun stop() {
            running = false
            closeQuietly(server)
            sessions.values.forEach { it.close() }
            sessions.clear()
        }

        private fun receiveLoop() {
            val buffer = ByteArray(MAX_DATAGRAM)
            while (running) {
                val packet = DatagramPacket(buffer, buffer.size)
                try {
                    server.receive(packet)
                } catch (err: Exception) {
                    break
                }
                val client = packet.socketAddress as? InetSocketAddress ?: continue
                val session = sessions[client] ?: createSession(client) ?: continue
                session.send(packet.data, packet.length)
            }
        }

        private fun createSession(client: InetSocketAddress): Session? {
            val created = try {
                Session(client)
            } catch (err: Exception) {
                logger.addExceptionBreadcrumb(err)
                return null
            }
            val existing = sessions.putIfAbsent(client, created)
            if (existing != null) {
                created.close()
                return existing
            }
            created.start()
            return created
        }

        private fun sweepLoop() {
            while (running) {
                try {
                    Thread.sleep(SESSION_IDLE_MS / 2)
                } catch (err: Exception) {
                    break
                }
                val cutoff = System.currentTimeMillis() - SESSION_IDLE_MS
                val stale = sessions.entries.filter { it.value.lastUsed < cutoff }
                stale.forEach { entry ->
                    if (sessions.remove(entry.key, entry.value)) {
                        entry.value.close()
                    }
                }
            }
        }

        /** One client address and the socket that talks to the target on its behalf. */
        private inner class Session(private val client: InetSocketAddress) {

            private val target = DatagramSocket().apply {
                connect(InetSocketAddress(rule.targetHost, rule.targetPort))
            }

            @Volatile
            var lastUsed: Long = System.currentTimeMillis()
                private set

            fun start() {
                startThread("port-forward-udp-${rule.listenPort}-back") { replyLoop() }
            }

            fun send(data: ByteArray, length: Int) {
                lastUsed = System.currentTimeMillis()
                try {
                    target.send(DatagramPacket(data, length))
                } catch (err: Exception) {
                    // Target went away; the sweeper reaps this session.
                }
            }

            private fun replyLoop() {
                val buffer = ByteArray(MAX_DATAGRAM)
                while (running) {
                    val packet = DatagramPacket(buffer, buffer.size)
                    try {
                        target.receive(packet)
                    } catch (err: Exception) {
                        break
                    }
                    lastUsed = System.currentTimeMillis()
                    try {
                        server.send(DatagramPacket(packet.data, packet.length, client))
                    } catch (err: Exception) {
                        break
                    }
                }
                close()
            }

            fun close() {
                closeQuietly(target)
            }
        }

        private companion object {
            const val MAX_DATAGRAM = 64 * 1024
            const val SESSION_IDLE_MS = 60_000L
        }
    }

    private fun closeQuietly(socket: java.io.Closeable) {
        try {
            socket.close()
        } catch (err: Exception) {
            // Already closed.
        }
    }
}

private fun startThread(name: String, body: () -> Unit) {
    Thread(body, name).apply {
        isDaemon = true
        start()
    }
}
