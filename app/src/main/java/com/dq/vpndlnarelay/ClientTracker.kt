package com.dq.vpndlnarelay

import android.os.Handler
import android.os.Looper
import androidx.compose.runtime.mutableStateListOf
import java.io.OutputStream
import java.net.InetAddress
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * The devices using the relay. DLNA clients open a new connection per request, so a client is a
 * device (an IP address) rather than one connection.
 *
 * While [restricted] (sharing with devices on the Wi-Fi), a new device must be approved by the user
 * first, at most [maxDevices] may be connected at once (see [ClientNames.isConnected]), and idle
 * connections are closed after [idleClientTimeoutMs]. Approval lasts until the device is
 * disconnected or the relay stops. Blocked devices live in [BlockedClients].
 */
object ClientTracker {
    enum class Status { PENDING, APPROVED, DENIED }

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
        val status: Status = Status.APPROVED,
    )

    private class Device(val ip: String, val thisPhone: Boolean) {
        @Volatile var userAgent: String? = null
        @Volatile var hostname: String? = null
        val firstSeen = System.currentTimeMillis()
        /** Last activity: a request, or data sent to the device. */
        @Volatile var lastSeen = firstSeen
        val bytes = AtomicLong()
        val sockets: MutableSet<Socket> = ConcurrentHashMap.newKeySet()
        @Volatile var status = Status.PENDING
        @Volatile var approvedAt = 0L
        @Volatile var deniedUntil = 0L
        /** When the user was last asked about this device; 0 = not yet. */
        @Volatile var lastPrompt = 0L
        /** Released when the user decides on a pending device. */
        @Volatile var decision = CountDownLatch(1)
        val waiting = AtomicInteger()

        fun name() = userAgent?.let(ClientNames::fromUserAgent) ?: hostname ?: ip
        fun snapshot() = Client(ip, name(), firstSeen, lastSeen, sockets.size, bytes.get(), false, thisPhone, status)
    }

    /** Observable by the UI; replaced on the main thread whenever a device changes. */
    val clients = mutableStateListOf<Client>()

    /** Called on the main thread when a device asks to connect and needs the user's approval. */
    @Volatile var onApprovalNeeded: ((Client) -> Unit)? = null
    /** Called on the main thread when a pending device was decided on (or forgotten), by IP. */
    @Volatile var onApprovalDone: ((String) -> Unit)? = null
    /** Called on the main thread after the device list changes. */
    @Volatile var onChanged: (() -> Unit)? = null

    /** False while sharing with apps on this phone only: no approval, limits or idle timeouts. */
    @Volatile var restricted = true
    /** Idle client timeout from Settings, in ms; 0 = none. */
    @Volatile var idleClientTimeoutMs = RelayPrefs.DEFAULT_IDLE_CLIENT_MINUTES * 60_000L
    /** Devices that may use the relay at the same time; set from Settings. */
    @Volatile var maxDevices = RelayPrefs.DEFAULT_MAX_CLIENTS

    private val devices = ConcurrentHashMap<String, Device>()
    private val main = Handler(Looper.getMainLooper())
    /** Devices remembered for the Clients list. */
    private const val MAX_TRACKED = 5
    private const val MAX_PENDING = 3
    /** Requests from one pending device that may wait for the decision; the rest are refused. */
    private const val MAX_WAITING_PER_DEVICE = 2
    private const val APPROVAL_WAIT_MS = 30_000L
    private const val DENIED_FOR_MS = 60_000L
    private const val PENDING_LIFETIME_MS = 2 * 60_000L
    private const val MAX_PROMPTS_PER_MINUTE = 5
    private val recentPrompts = ArrayDeque<Long>()
    private val lookups = ThreadPoolExecutor(
        1, 1, 30, TimeUnit.SECONDS, LinkedBlockingQueue(64),
        { runnable -> Thread(runnable, "relay-client-name").apply { isDaemon = true } },
    ).apply { allowCoreThreadTimeOut(true) }

    fun isBlocked(ip: String) = BlockedClients.isBlocked(ip)

    /**
     * When the relay last had a connected client, i.e. when the idle countdown may start: now while
     * any device is connected, else when the last one stopped counting as connected. 0 if none ever was.
     */
    fun lastConnected(now: Long = System.currentTimeMillis()): Long = synchronized(this) {
        val approved = devices.values.filter { it.status == Status.APPROVED }
        if (approved.any { inUse(it, now) }) return now
        approved.maxOfOrNull { ClientNames.connectedUntil(it.lastSeen, idleClientTimeoutMs) } ?: 0L
    }

    /** How many devices count as connected clients right now. */
    fun connectedCount(now: Long = System.currentTimeMillis()): Int = devices.values.count { inUse(it, now) }

    /**
     * Admits a request from [socket], waiting for the user's approval if the device is new. Returns
     * the stream to answer on (which counts the bytes sent as activity), or null to drop it.
     */
    fun admit(socket: Socket, userAgent: String?): OutputStream? {
        val address = socket.inetAddress
        val ip = address.hostAddress ?: return null
        if (isBlocked(ip)) return null
        // Approval and limits are skipped only for apps on the phone itself in phone-only mode:
        // the connection must really come from the phone, whatever the mode flag says.
        val exempt = !restricted && address.isLoopbackAddress
        var isNew = false
        var prompt = false
        // Whether the device already held a place before this request; if not, it needs a free one.
        var hadPlace = false
        val expired = mutableListOf<String>()
        val device = synchronized(this) {
            val now = System.currentTimeMillis()
            closeIdleLocked(now)
            expired += expirePendingLocked(now)
            val existing = devices[ip]
            hadPlace = existing != null && inUse(existing, now)
            if (existing != null && existing.status == Status.DENIED && now < existing.deniedUntil) return null
            if (!exempt && (existing == null || !inUse(existing, now)) && busyLocked(existing, now) >= maxDevices) {
                logRefusal(ip)
                return null
            }
            val device = existing ?: run {
                if (!exempt && devices.values.count { it.status == Status.PENDING } >= MAX_PENDING) return null
                evictStale(now)
                isNew = true
                Device(ip, LanInterfaces.isOwnAddress(address)).also { devices[ip] = it }
            }
            if (!userAgent.isNullOrBlank()) device.userAgent = userAgent.take(200)
            if (exempt && device.status != Status.APPROVED) approveLocked(device, now)
            if (device.status == Status.DENIED) {
                // The denial ran out: ask again.
                device.status = Status.PENDING
                device.decision = CountDownLatch(1)
            }
            // Ask once; a device left unanswered is asked again at most once a minute.
            if (device.status == Status.PENDING && now - device.lastPrompt >= 60_000) {
                device.lastPrompt = now
                prompt = true
            }
            device
        }
        expired.forEach(::decided)
        if (isNew) lookUpHostname(device, address)
        if (device.status == Status.PENDING) {
            if (prompt) {
                if (!promptAllowed()) return null
                val snapshot = device.snapshot()
                main.post { onApprovalNeeded?.invoke(snapshot) }
                publish()
            }
            if (device.waiting.incrementAndGet() > MAX_WAITING_PER_DEVICE) {
                device.waiting.decrementAndGet()
                return null
            }
            try {
                device.decision.await(APPROVAL_WAIT_MS, TimeUnit.MILLISECONDS)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                return null
            } finally {
                device.waiting.decrementAndGet()
            }
        }
        synchronized(this) {
            // Decided (or still undecided) while waiting; only an approved device gets through.
            if (devices[ip] !== device || device.status != Status.APPROVED || isBlocked(ip)) return null
            val now = System.currentTimeMillis()
            // Places may have filled while it waited for approval: check the limit again.
            if (!exempt && !hadPlace && busyLocked(device, now) >= maxDevices) {
                logRefusal(ip)
                return null
            }
            device.lastSeen = now
            device.sockets += socket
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

    fun approve(ip: String) {
        val device = synchronized(this) {
            val device = devices[ip] ?: return
            if (device.status == Status.APPROVED) return
            approveLocked(device, System.currentTimeMillis())
            device
        }
        RelayState.log("Approved ${device.name()} ($ip)")
        decided(ip)
    }

    fun deny(ip: String) {
        val device = synchronized(this) {
            val device = devices[ip] ?: return
            device.status = Status.DENIED
            device.deniedUntil = System.currentTimeMillis() + DENIED_FOR_MS
            device.decision.countDown()
            device
        }
        RelayState.log("Denied ${device.name()} ($ip)")
        decided(ip)
    }

    /**
     * Ends the device's connections and takes back its approval, so its next request asks again.
     */
    fun disconnect(ip: String, reason: String = "Disconnected") {
        val (device, sockets) = synchronized(this) {
            val device = devices[ip] ?: return
            device.status = Status.PENDING
            device.decision = CountDownLatch(1)
            device.lastPrompt = 0L
            device to device.sockets.toList()
        }
        sockets.forEach { runCatching { it.close() } }
        RelayState.log("$reason ${device.name()} ($ip); it must be approved again")
        publish()
    }

    /** Blocks the device until unblocked: ends its connections and forgets it. Main thread. */
    fun block(ip: String) {
        val device = synchronized(this) {
            devices.remove(ip)?.also { it.decision.countDown() }
        }
        BlockedClients.block(ip, device?.name() ?: ip)
        device?.sockets?.forEach { runCatching { it.close() } }
        decided(ip)
    }

    /** Disconnects every device, e.g. when the network stops being trusted. */
    fun disconnectAll(reason: String) {
        devices.keys.toList().forEach { disconnect(it, reason) }
    }

    /**
     * Closes the connections of devices with no activity for the idle client timeout, e.g. a player
     * paused mid-video. They keep their approval: a new request is activity again.
     */
    fun disconnectIdle(now: Long = System.currentTimeMillis()) {
        if (!restricted || idleClientTimeoutMs <= 0) return
        val idle = synchronized(this) {
            devices.values.filter { it.sockets.isNotEmpty() && !inUse(it, now) }.map { it to it.sockets.toList() }
        }
        for ((device, sockets) in idle) {
            sockets.forEach { runCatching { it.close() } }
            RelayState.log("Closed the idle connection of ${device.name()} (${device.ip})")
        }
    }

    /** After the limit was lowered: disconnects the most recently approved connected devices beyond it. */
    fun enforceLimit(now: Long = System.currentTimeMillis()) {
        if (!restricted) return
        val excess = synchronized(this) {
            devices.values.filter { inUse(it, now) }.sortedBy { it.approvedAt }.drop(maxDevices).map { it.ip }
        }
        excess.forEach { disconnect(it, "Over the client limit, disconnected") }
    }

    /** Republishes the device list, so "last active" times stay current during long streams. */
    fun refresh() = publish()

    /** Forgets every device; called when the relay stops. Blocks are kept. */
    fun reset() {
        val (sockets, pending) = synchronized(this) {
            val sockets = devices.values.flatMap { it.sockets }
            val pending = devices.values.filter { it.status == Status.PENDING }.map { it.ip }
            devices.values.forEach { it.decision.countDown() }
            devices.clear()
            sockets to pending
        }
        sockets.forEach { runCatching { it.close() } }
        pending.forEach { decided(it) }
        publish()
    }

    private fun approveLocked(device: Device, now: Long) {
        device.status = Status.APPROVED
        device.approvedAt = now
        device.lastSeen = now
        device.decision.countDown()
    }

    private fun decided(ip: String) {
        main.post { onApprovalDone?.invoke(ip) }
        publish()
    }

    /**
     * Forgets devices left pending with no request waiting for [PENDING_LIFETIME_MS], so unanswered
     * requests cannot fill the pending slots for good. Returns their IPs. Call under the lock.
     */
    private fun expirePendingLocked(now: Long): List<String> {
        val stale = devices.values.filter {
            it.status == Status.PENDING && it.waiting.get() == 0 && now - it.lastPrompt >= PENDING_LIFETIME_MS
        }
        stale.forEach { devices.remove(it.ip, it) }
        return stale.map { it.ip }
    }

    private fun busyLocked(except: Device?, now: Long) = devices.values.count { it !== except && inUse(it, now) }

    private fun publish() {
        val snapshot = devices.values.map { it.snapshot() }
            .sortedWith(
                compareBy<Client> { it.status != Status.PENDING }
                    .thenByDescending { it.connections > 0 }
                    .thenByDescending { it.lastSeen }
            )
        main.post {
            clients.clear()
            clients.addAll(snapshot)
            onChanged?.invoke()
        }
    }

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
        if (!restricted) return
        for (device in devices.values) {
            if (device.sockets.isNotEmpty() && !inUse(device, now)) {
                device.sockets.forEach { runCatching { it.close() } }
            }
        }
    }

    private fun inUse(device: Device, now: Long) =
        device.status == Status.APPROVED &&
            ClientNames.isConnected(device.sockets.size, device.lastSeen, now, if (restricted) idleClientTimeoutMs else 0)

    /** Keeps the list short: forgets the longest-idle devices not in use and not pending. Call under the lock. */
    private fun evictStale(now: Long) {
        val excess = devices.size - (MAX_TRACKED - 1)
        if (excess <= 0) return
        // Never forget a device with a connection open: it would escape Disconnect and the limit.
        devices.values.filter { it.sockets.isEmpty() && it.status != Status.PENDING && !inUse(it, now) }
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

    /** At most [MAX_PROMPTS_PER_MINUTE] approval notifications a minute; beyond that, devices are refused. */
    @Synchronized
    private fun promptAllowed(): Boolean {
        val now = System.currentTimeMillis()
        while (recentPrompts.isNotEmpty() && now - recentPrompts.first() > 60_000) recentPrompts.removeFirst()
        if (recentPrompts.size >= MAX_PROMPTS_PER_MINUTE) return false
        recentPrompts.addLast(now)
        return true
    }
}
