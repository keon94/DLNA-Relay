package com.dq.vpndlnarelay

import android.os.Handler
import android.os.Looper
import androidx.compose.runtime.mutableStateListOf
import java.io.IOException
import java.io.OutputStream
import java.net.InetAddress
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * The devices using the relay. DLNA clients open a new connection per request, so a client is a
 * device (an IP address) rather than one connection. Whether it counts as connected depends on its
 * activity; see [ClientNames.isConnected]. A device whose connection sits idle past the idle client
 * timeout has it closed by [disconnectIdle].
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
        /** Last activity: a request, or data sent to the device. */
        @Volatile var lastSeen = firstSeen
        val bytes = AtomicLong()
        val sockets: MutableSet<Socket> = ConcurrentHashMap.newKeySet()
        @Volatile var blocked = false

        fun name() = userAgent?.let(ClientNames::fromUserAgent) ?: hostname ?: ip
        fun snapshot() = Client(ip, name(), firstSeen, lastSeen, sockets.size, bytes.get(), blocked, thisPhone)
    }

    /** Observable by the UI; replaced on the main thread whenever a device changes. */
    val clients = mutableStateListOf<Client>()

    /** Called for a device that connects for the first time, or again after a long idle spell. */
    @Volatile var onNewClient: ((Client) -> Unit)? = null

    private val devices = ConcurrentHashMap<String, Device>()
    private val main = Handler(Looper.getMainLooper())
    private const val IDLE_BEFORE_RENOTIFY_MS = 10 * 60_000L
    /** Idle client timeout from Settings, in ms; 0 = none. */
    @Volatile var idleClientTimeoutMs = RelayPrefs.DEFAULT_IDLE_CLIENT_MINUTES * 60_000L
    /** Devices that may use the relay at the same time; set from Settings. */
    @Volatile var maxDevices = RelayPrefs.DEFAULT_MAX_CLIENTS
    /** Devices remembered for the Clients list, blocked ones aside. */
    private const val MAX_TRACKED = 5
    private const val MAX_NOTIFICATIONS_PER_MINUTE = 5
    private val recentNotifications = ArrayDeque<Long>()
    private val lookups = ThreadPoolExecutor(
        1, 1, 30, TimeUnit.SECONDS, LinkedBlockingQueue(64),
        { runnable -> Thread(runnable, "relay-client-name").apply { isDaemon = true } },
    ).apply { allowCoreThreadTimeOut(true) }

    fun isBlocked(ip: String) = devices[ip]?.blocked == true

    /**
     * When the relay last had a connected client, i.e. when the idle countdown may start: now while
     * any (unblocked) device is connected, else when the last one stopped counting as connected
     * (its last request plus the connected window). 0 if no device ever used the relay.
     */
    fun lastConnected(now: Long = System.currentTimeMillis()): Long = synchronized(this) {
        val active = devices.values.filter { !it.blocked }
        if (active.any { inUse(it, now) }) return now
        active.maxOfOrNull { ClientNames.connectedUntil(it.lastSeen, idleClientTimeoutMs) } ?: 0L
    }

    /** How many (unblocked) devices count as connected clients right now. */
    fun connectedCount(now: Long = System.currentTimeMillis()): Int =
        devices.values.count { !it.blocked && inUse(it, now) }

    /**
     * Closes the connections of devices with no activity for the idle client timeout, e.g. a player
     * paused mid-video. They are not blocked: a new request is activity again.
     */
    fun disconnectIdle(now: Long = System.currentTimeMillis()) {
        val timeout = idleClientTimeoutMs
        if (timeout <= 0) return
        val idle = synchronized(this) {
            devices.values.filter { it.sockets.isNotEmpty() && now - it.lastSeen >= timeout }
                .map { it to it.sockets.toList() }
        }
        for ((device, sockets) in idle) {
            sockets.forEach { runCatching { it.close() } }
            RelayState.log("Closed the idle connection of ${device.name()} (${device.ip}): no activity for ${timeout / 60_000} min")
        }
    }

    /** Republishes the device list, so "last active" times stay current during long streams. */
    fun refresh() = publish()

    /**
     * Records a connection from [socket]; returns the stream to answer it on (which counts the bytes
     * sent), or null when the device is blocked and must be dropped.
     */
    fun connected(socket: Socket, userAgent: String?): OutputStream? {
        val address = socket.inetAddress
        val ip = address.hostAddress ?: return null
        var isNew = false
        var returning = false
        // One lock for all bookkeeping: lookup, cap, block check and socket registration happen
        // together, so eviction or disconnect() can never miss a socket or orphan a device.
        val device = synchronized(this) {
            val now = System.currentTimeMillis()
            // Idle open connections are closed now, not just on the next tick: they no longer count
            // toward the limit, so they must not linger and keep streaming in someone's place.
            closeIdleLocked(now)
            val existing = devices[ip]
            if (existing?.blocked == true) return null
            // At most [maxDevices] in use at once (streaming, or active within the connected window).
            // A device already in use keeps its place; anyone else waits for a free one.
            if (existing == null || !inUse(existing, now)) {
                val busy = devices.values.count { it !== existing && !it.blocked && inUse(it, now) }
                if (busy >= maxDevices) {
                    logRefusal(ip)
                    return null
                }
            }
            val device = existing ?: run {
                evictStale(now)
                isNew = true
                Device(ip, LanInterfaces.isOwnAddress(address)).also { devices[ip] = it }
            }
            val idleFor = System.currentTimeMillis() - device.lastSeen
            returning = !isNew && device.sockets.isEmpty() && idleFor >= IDLE_BEFORE_RENOTIFY_MS
            device.lastSeen = System.currentTimeMillis()
            device.sockets += socket
            device
        }
        if (!userAgent.isNullOrBlank()) device.userAgent = userAgent.take(200)
        if (isNew) lookUpHostname(device, address)
        if ((isNew || returning) && !device.thisPhone && notificationAllowed()) {
            val snapshot = device.snapshot()
            main.post { onNewClient?.invoke(snapshot) }
        }
        publish()
        val out = socket.getOutputStream()
        return object : OutputStream() {
            // Data sent is activity: a streaming device stays connected, a paused one goes idle.
            override fun write(b: Int) {
                out.write(b)
                device.bytes.incrementAndGet()
                device.lastSeen = System.currentTimeMillis()
            }

            override fun write(b: ByteArray, off: Int, len: Int) {
                out.write(b, off, len)
                device.bytes.addAndGet(len.toLong())
                device.lastSeen = System.currentTimeMillis()
            }

            override fun flush() = out.flush()
        }
    }

    fun disconnected(socket: Socket) {
        synchronized(this) {
            val device = devices[socket.inetAddress.hostAddress ?: return] ?: return
            // Closing is not activity, or a connection closed for idling would count as active again.
            device.sockets -= socket
        }
        publish()
    }

    /** Closes the device's connections and refuses new ones until [unblock] or the relay restarts. */
    fun disconnect(ip: String) {
        val (device, sockets) = synchronized(this) {
            val device = devices[ip] ?: return
            device.blocked = true
            device to device.sockets.toList()
        }
        for (socket in sockets) {
            try {
                socket.close()
            } catch (_: IOException) {
            }
        }
        RelayState.log("Disconnected and blocked ${device.name()} ($ip)")
        publish()
    }

    fun unblock(ip: String) {
        val device = synchronized(this) {
            val device = devices[ip] ?: return
            device.blocked = false
            device
        }
        RelayState.log("Unblocked ${device.name()} ($ip)")
        publish()
    }

    /** Forgets every device and block; called when the relay stops. */
    fun reset() {
        val sockets = synchronized(this) {
            devices.values.flatMap { it.sockets }.also { devices.clear() }
        }
        sockets.forEach { runCatching { it.close() } }
        publish()
    }

    private fun publish() {
        val snapshot = devices.values.map { it.snapshot() }
            .sortedWith(compareByDescending<Client> { it.connections > 0 }.thenByDescending { it.lastSeen })
        main.post {
            clients.clear()
            clients.addAll(snapshot)
            onChanged?.invoke()
        }
    }

    /** Called on the main thread after the device list changes. */
    @Volatile var onChanged: (() -> Unit)? = null

    // Reverse DNS can take seconds, so it runs once per device, one lookup at a time, off the
    // connection's thread.
    private fun lookUpHostname(device: Device, address: InetAddress) {
        try {
            lookups.execute {
                val host = runCatching { address.canonicalHostName }.getOrNull()
                if (host != null && host != device.ip) {
                    device.hostname = host
                    publish()
                }
            }
        } catch (_: RejectedExecutionException) {
            // Too many pending lookups; the device is shown by IP.
        }
    }

    /** Closes open connections of devices that no longer count as connected. Call under the lock. */
    private fun closeIdleLocked(now: Long) {
        for (device in devices.values) {
            if (device.sockets.isNotEmpty() && !inUse(device, now)) {
                device.sockets.forEach { runCatching { it.close() } }
            }
        }
    }

    private fun inUse(device: Device, now: Long) =
        ClientNames.isConnected(device.sockets.size, device.lastSeen, now, idleClientTimeoutMs)

    /** Keeps the list short: forgets the longest-idle devices not in use (and not blocked). Call under the lock. */
    private fun evictStale(now: Long) {
        val unblocked = devices.values.filter { !it.blocked }
        val excess = unblocked.size - (MAX_TRACKED - 1)
        if (excess <= 0) return
        // Never forget a device with a connection open: it would escape Disconnect and the limit.
        unblocked.filter { it.sockets.isEmpty() && !inUse(it, now) }
            .sortedBy { it.lastSeen }
            .take(excess)
            .forEach { devices.remove(it.ip, it) }
    }

    @Volatile private var lastRefusalLog = 0L

    private fun logRefusal(ip: String) {
        val now = System.currentTimeMillis()
        if (now - lastRefusalLog < 30_000) return
        lastRefusalLog = now
        val limit = maxDevices
        RelayState.log(
            "Refused $ip: already serving $limit device${if (limit == 1) "" else "s"} " +
                "(Max concurrent clients in Settings). Disconnect one to make room"
        )
    }

    /** At most [MAX_NOTIFICATIONS_PER_MINUTE] connect notifications a minute; the rest are only listed. */
    @Synchronized
    private fun notificationAllowed(): Boolean {
        val now = System.currentTimeMillis()
        while (recentNotifications.isNotEmpty() && now - recentNotifications.first() > 60_000) recentNotifications.removeFirst()
        if (recentNotifications.size >= MAX_NOTIFICATIONS_PER_MINUTE) return false
        recentNotifications.addLast(now)
        return true
    }
}
