package com.dq.vpndlnarelay

import android.os.Handler
import android.os.Looper
import androidx.compose.runtime.mutableStateListOf
import java.io.IOException
import java.io.OutputStream
import java.net.InetAddress
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread

/**
 * The devices using the relay. DLNA clients open a new connection per request, so a client is a
 * device (an IP address) rather than one connection: it is streaming while it has a connection open.
 *
 * Disconnecting a device closes its connections and blocks it until the relay restarts or it is
 * unblocked, since players otherwise reconnect within seconds.
 */
object ClientTracker {
    /** What the UI shows for one device. */
    data class Client(
        val ip: String,
        val name: String,
        val firstSeen: Long,
        val lastSeen: Long,
        val connections: Int,
        val bytes: Long,
        val blocked: Boolean,
        val thisPhone: Boolean,
    )

    private class Device(val ip: String, val thisPhone: Boolean) {
        @Volatile var userAgent: String? = null
        @Volatile var hostname: String? = null
        val firstSeen = System.currentTimeMillis()
        @Volatile var lastSeen = firstSeen
        val bytes = AtomicLong()
        val sockets: MutableSet<Socket> = ConcurrentHashMap.newKeySet()
        @Volatile var blocked = false

        fun name() = userAgent?.let(::friendlyName) ?: hostname ?: ip
        fun snapshot() = Client(ip, name(), firstSeen, lastSeen, sockets.size, bytes.get(), blocked, thisPhone)
    }

    /** Observable by the UI; replaced on the main thread whenever a device changes. */
    val clients = mutableStateListOf<Client>()

    /** Called for a device that connects for the first time, or again after a long idle spell. */
    @Volatile var onNewClient: ((Client) -> Unit)? = null

    private val devices = ConcurrentHashMap<String, Device>()
    private val main = Handler(Looper.getMainLooper())
    private const val IDLE_BEFORE_RENOTIFY_MS = 10 * 60_000L

    fun isBlocked(ip: String) = devices[ip]?.blocked == true

    /**
     * Records a connection from [socket]; returns the stream to answer it on (which counts the bytes
     * sent), or null when the device is blocked and must be dropped.
     */
    fun connected(socket: Socket, userAgent: String?): OutputStream? {
        val address = socket.inetAddress
        val ip = address.hostAddress ?: return null
        var isNew = false
        val device = devices.computeIfAbsent(ip) {
            isNew = true
            Device(ip, LanInterfaces.isOwnAddress(address))
        }
        if (device.blocked) return null
        val idleFor = System.currentTimeMillis() - device.lastSeen
        val returning = !isNew && device.sockets.isEmpty() && idleFor >= IDLE_BEFORE_RENOTIFY_MS
        device.lastSeen = System.currentTimeMillis()
        if (!userAgent.isNullOrBlank()) device.userAgent = userAgent
        device.sockets += socket
        if (isNew) lookUpHostname(device, address)
        if ((isNew || returning) && !device.thisPhone) {
            val snapshot = device.snapshot()
            main.post { onNewClient?.invoke(snapshot) }
        }
        publish()
        val out = socket.getOutputStream()
        return object : OutputStream() {
            override fun write(b: Int) {
                out.write(b)
                device.bytes.incrementAndGet()
            }

            override fun write(b: ByteArray, off: Int, len: Int) {
                out.write(b, off, len)
                device.bytes.addAndGet(len.toLong())
            }

            override fun flush() = out.flush()
        }
    }

    fun disconnected(socket: Socket) {
        val device = devices[socket.inetAddress.hostAddress ?: return] ?: return
        device.sockets -= socket
        device.lastSeen = System.currentTimeMillis()
        publish()
    }

    /** Closes the device's connections and refuses new ones until [unblock] or the relay restarts. */
    fun disconnect(ip: String) {
        val device = devices[ip] ?: return
        device.blocked = true
        for (socket in device.sockets) {
            try {
                socket.close()
            } catch (_: IOException) {
            }
        }
        RelayState.log("Disconnected and blocked ${device.name()} ($ip)")
        publish()
    }

    fun unblock(ip: String) {
        val device = devices[ip] ?: return
        device.blocked = false
        RelayState.log("Unblocked ${device.name()} ($ip)")
        publish()
    }

    /** Forgets every device and block; called when the relay stops. */
    fun reset() {
        devices.values.forEach { device -> device.sockets.forEach { runCatching { it.close() } } }
        devices.clear()
        publish()
    }

    private fun publish() {
        val snapshot = devices.values.map { it.snapshot() }
            .sortedWith(compareByDescending<Client> { it.connections > 0 }.thenByDescending { it.lastSeen })
        main.post {
            clients.clear()
            clients.addAll(snapshot)
        }
    }

    // Reverse DNS can take seconds, so it runs once per device off the connection's thread.
    private fun lookUpHostname(device: Device, address: InetAddress) {
        thread(name = "relay-client-name", isDaemon = true) {
            val host = runCatching { address.canonicalHostName }.getOrNull()
            if (host != null && host != device.ip) {
                device.hostname = host
                publish()
            }
        }
    }

    /** Shortens a User-Agent to its leading product, e.g. "Kodi/21.0 (Linux…)" → "Kodi/21.0". */
    internal fun friendlyName(userAgent: String): String {
        val trimmed = userAgent.trim()
        val first = trimmed.substringBefore(' ').ifEmpty { trimmed }
        // Generic UPnP stacks put the OS first ("Linux/3.10 UPnP/1.0 Product/1.2"): skip those.
        val generic = listOf("linux", "android", "upnp", "dlnadoc", "windows", "mozilla")
        val products = trimmed.split(' ').filter { '/' in it && generic.none { g -> it.lowercase().startsWith(g) } }
        return (products.firstOrNull() ?: first).take(60)
    }
}
