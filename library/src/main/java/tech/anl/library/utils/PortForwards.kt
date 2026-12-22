package tech.anl.library.utils

import android.content.Context
import android.content.SharedPreferences
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.Collections

/**
 * One "listen on this device, forward to a target" rule.
 *
 * PROOT sessions share Android's network namespace, so a server started inside one is already
 * reachable on 127.0.0.1:<port>. Programs with their own network (a docker container's bridge, a
 * virtual machine, another host) are not: those need a listener on Android, which is what
 * [PortForwards] provides.
 */
data class PortForwardRule(val listenPort: Int, val targetHost: String, val targetPort: Int) {

    fun describe(): String = "$listenPort -> $targetHost:$targetPort"

    fun isValid(): Boolean =
        listenPort in 1..65535 && targetPort in 1..65535 && targetHost.isNotBlank()

    companion object {
        private const val LOOPBACK = "127.0.0.1"

        /**
         * Parses one rule: "8080:127.0.0.1:8080", "8080:localhost:80", or the short "8080:80"
         * where the target host defaults to the loopback address. Blank lines and lines starting
         * with '#' are ignored. Anything else returns null.
         */
        fun parse(line: String): PortForwardRule? {
            val text = line.trim()
            if (text.isEmpty() || text.startsWith("#")) return null
            val parts = text.split(':', '>', '=').map { it.trim() }.filter { it.isNotEmpty() }
            val listenPort = parts.getOrNull(0)?.toIntOrNull() ?: return null
            val rule = when (parts.size) {
                1 -> PortForwardRule(listenPort, LOOPBACK, listenPort)
                2 -> PortForwardRule(listenPort, LOOPBACK, parts[1].toIntOrNull() ?: return null)
                3 -> PortForwardRule(listenPort, parts[1], parts[2].toIntOrNull() ?: return null)
                else -> return null
            }
            return rule.takeIf { it.isValid() }
        }
    }
}

/**
 * Process-wide owner of the TCP listeners behind [PortForwardRule]s. [tech.anl.library.ServerService]
 * starts them while it runs, stops them when it stops, and the Settings screen reloads them after
 * the rules change.
 *
 * Only TCP is forwarded: a rule listens with a [ServerSocket] and copies bytes both ways to the
 * target. Bind failures (a port already in use, a port below 1024) are kept in [status] so the
 * Settings screen can show them instead of failing silently.
 */
object PortForwards {

    const val RULES_KEY = "pref_port_forwards"
    const val LAN_KEY = "pref_port_forwards_lan"

    private val logger = LogcatLogger()
    private val listeners = mutableMapOf<Int, Listener>()
    private val errors = Collections.synchronizedList(mutableListOf<String>())

    @Volatile
    var serviceActive: Boolean = false
        private set

    private fun prefs(context: Context): SharedPreferences = context.defaultSharedPreferences

    fun parseRules(raw: String?): List<PortForwardRule> =
        (raw ?: "").lineSequence().mapNotNull { PortForwardRule.parse(it) }.distinctBy { it.listenPort }.toList()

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
            try {
                listeners[rule.listenPort] = Listener(rule, bindAddress).also { it.start() }
            } catch (err: Exception) {
                logger.addExceptionBreadcrumb(err)
                errors += "${rule.listenPort}: ${err.message ?: err.javaClass.simpleName}"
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
            val failed = errors.any { it.startsWith("${rule.listenPort}:") }
            val mark = when {
                !active -> "start a session to forward"
                failed -> "failed"
                else -> "listening"
            }
            if (mark == "listening") "$mark: ${rule.describe()} on $lan"
            else "$mark: ${rule.describe()}"
        }.joinToString("\n")
    }

    /**
     * The port below 1024 limit does not apply to the app's own listener on Android, but a port
     * already used by another app still fails to bind; [status] reports that.
     */
    private class Listener(private val rule: PortForwardRule, private val bindAddress: InetAddress?) {

        private val server = ServerSocket()
        @Volatile private var running = true

        fun start() {
            server.reuseAddress = true
            val bind = bindAddress
            val address = if (bind == null) {
                InetSocketAddress(rule.listenPort)
            } else {
                InetSocketAddress(bind, rule.listenPort)
            }
            server.bind(address)
            startThread("port-forward-${rule.listenPort}") { acceptLoop() }
        }

        fun stop() {
            running = false
            try {
                server.close()
            } catch (err: Exception) {
                // Already closed.
            }
        }

        private fun acceptLoop() {
            while (running) {
                val client = try {
                    server.accept()
                } catch (err: Exception) {
                    break
                }
                startThread("port-forward-${rule.listenPort}-conn") { handle(client) }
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
                startThread("port-forward-${rule.listenPort}-back") {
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

        private fun closeQuietly(socket: Socket) {
            try {
                socket.close()
            } catch (err: Exception) {
                // Already closed.
            }
        }

        private fun startThread(name: String, body: () -> Unit) {
            Thread(body, name).apply {
                isDaemon = true
                start()
            }
        }

        private companion object {
            const val CONNECT_TIMEOUT_MS = 5_000
        }
    }
}
