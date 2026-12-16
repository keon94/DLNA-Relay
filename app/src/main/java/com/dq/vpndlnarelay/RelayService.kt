package com.dq.vpndlnarelay

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import java.io.IOException
import java.util.UUID
import javax.net.ssl.SSLException
import kotlin.concurrent.thread

/** Foreground service that keeps the relay alive with the screen off. */
class RelayService : Service() {
    private var worker: Thread? = null
    @Volatile private var http: HttpRelay? = null
    @Volatile private var ssdp: SsdpResponder? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var multicastLock: WifiManager.MulticastLock? = null
    @Volatile private var lastStatus = "Starting…"
    @Volatile private var phoneOnly = false
    /** When the relay was (re)started; the idle timeout counts from here or the last client. */
    @Volatile private var startedAt = 0L
    private var prefsListener: android.content.SharedPreferences.OnSharedPreferenceChangeListener? = null
    private var lanWasAllowed: Boolean? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Answers to a connection request, from its notification.
        val ip = intent?.getStringExtra(EXTRA_IP)
        when (intent?.action) {
            ACTION_APPROVE -> { ip?.let(ClientTracker::approve); return START_STICKY }
            ACTION_DENY -> { ip?.let(ClientTracker::deny); return START_STICKY }
            ACTION_BLOCK -> { ip?.let(ClientTracker::block); return START_STICKY }
        }
        if (intent?.action == ACTION_STOP || intent?.action == ACTION_EXIT) {
            shutdown()
            stopSelf()
            // Exit from the notification also closes the app if it is open.
            if (intent.action == ACTION_EXIT) RelayState.requestExit()
            return START_NOT_STICKY
        }
        val phoneOnly = RelayPrefs.phoneOnly(this)
        this.phoneOnly = phoneOnly
        lastStatus = "Starting…"
        startedAt = System.currentTimeMillis()
        // Stop the old relay (and its listening sockets) before the rules change, so no connection
        // accepted under the old mode is judged by the new one.
        stopWorker()
        ClientTracker.reset()
        // Sharing with apps on this phone only: nothing outside can reach it, so no approval,
        // limits, idle timeouts or automatic turn-off.
        ClientTracker.restricted = !phoneOnly
        ClientTracker.maxDevices = RelayPrefs.maxClients(this)
        ClientTracker.idleClientTimeoutMs = RelayPrefs.idleClientMinutes(this) * 60_000L
        BlockedClients.load(this)
        prefsListener?.let { RelayPrefs.unregister(this, it) }
        prefsListener = RelayPrefs.register(this, ::settingChanged)
        getSystemService(NotificationManager::class.java).cancel(IDLE_NOTIFICATION_ID)
        createChannel()
        startInForeground()
        TrustedNetworks.load(this)
        // Keep the notification's Wi-Fi line current as the network or its trust changes.
        lanWasAllowed = null
        RelayState.networkListener = { if (RelayState.running) networkChanged() }
        ClientTracker.onApprovalNeeded = ::notifyApprovalNeeded
        ClientTracker.onApprovalDone = { getSystemService(NotificationManager::class.java).cancel(clientNotificationId(it)) }
        // The count changes on connections, and also as devices age out of the "connected" window.
        ClientTracker.onChanged = ::refreshClientCount
        main.removeCallbacks(clientCountTick)
        main.postDelayed(clientCountTick, CLIENT_COUNT_TICK_MS)
        WifiWatcher.start(this)
        acquireLocks()
        val serveTls = RelayPrefs.serveTls(this)
        val url = if (RelayPrefs.useUrl(this)) DescriptionUrl.parse(RelayPrefs.url(this)) else null
        val selfSigned = RelayPrefs.allowSelfSigned(this)
        RelayState.setRunning(true)
        RelayState.log(
            "VPN DLNA Relay ${appVersion()} started" + (if (phoneOnly) " (apps on this phone only)" else "") +
                (if (serveTls) " (HTTPS to clients)" else "")
        )
        if (RelayPrefs.useUrl(this) && url == null) {
            shutdown()
            stopSelf()
            val error = "Invalid description URL: enter an http:// or https:// URL"
            RelayState.setStatus(error)
            RelayState.log(error)
            return START_NOT_STICKY
        }
        worker = thread(name = "relay-main") {
            if (url != null) urlLoop(url, url.endpoint(selfSigned), phoneOnly, serveTls)
            else relayLoop(RelayPrefs.host(this), RelayPrefs.port(this), phoneOnly, serveTls)
        }
        return START_STICKY
    }

    /**
     * Runs as a location service too when allowed, so Android keeps revealing which Wi-Fi network
     * this is (needed for trusted networks) while the screen is off. Android refuses that type
     * without the location permission, or when the service is restarted from the background.
     */
    private fun startInForeground() {
        val notification = notification()
        val withLocation = ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE or ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION
        val canLocate = checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        if (canLocate) {
            try {
                startForeground(NOTIFICATION_ID, notification, withLocation)
                return
            } catch (e: RuntimeException) {
                RelayState.log("Cannot track the Wi-Fi network in the background: ${e.message}")
            }
        }
        startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
    }

    override fun onDestroy() {
        shutdown()
        super.onDestroy()
    }

    private fun relayLoop(host: String, savedPort: Int, phoneOnly: Boolean, serveTls: Boolean) {
        var port = savedPort
        try {
            while (true) {
                report("Connecting to $host…")
                var server = if (port > 0) Upstream.probe(Endpoint(host, port)) else null
                if (server == null) {
                    report("Scanning $host for its DLNA port…")
                    val result = PortScanner.scan(host) { RelayState.log(it) }
                    server = result.server
                    if (server == null) {
                        report(
                            if (result.hostResponded) "No DLNA server found on $host. Retrying…"
                            else "$host is unreachable. Is the VPN connected? Retrying…"
                        )
                        Thread.sleep(RETRY_MS)
                        continue
                    }
                    port = server.port
                    RelayPrefs.savePort(this, port)
                    RelayState.setDiscoveredPort(port)
                    RelayState.log("Found DLNA server on port $port")
                }
                serve(Endpoint(host, port), server, phoneOnly, serveTls)
            }
        } catch (e: InterruptedException) {
            // Stopped.
        } finally {
            stopServers()
        }
    }

    /** Relays the server at a fixed description URL; there is nothing to scan for. */
    private fun urlLoop(url: DescriptionUrl, unpinned: Endpoint, phoneOnly: Boolean, serveTls: Boolean) {
        val target = "${unpinned.scheme}://${unpinned.authority}${url.path}"
        try {
            while (true) {
                report("Connecting to $target…")
                val endpoint = if (unpinned.selfSigned) pinned(unpinned) ?: run {
                    Thread.sleep(RETRY_MS)
                    null
                } else unpinned
                if (endpoint == null) continue
                var error: IOException? = null
                val server = Upstream.probe(endpoint, url.path) { error = it }
                if (server == null) {
                    val failure = error
                    report(
                        when {
                            failure is CertificateChangedException ->
                                "${failure.message}. Not connecting: if you expected this (e.g. the server " +
                                    "renewed its certificate), tap “Forget saved certificate”. Retrying…"
                            failure is SSLException && !endpoint.selfSigned ->
                                "TLS failed for $target: ${failure.message}. If the server uses a " +
                                    "self-signed certificate, turn on “Allow self-signed certificate”. Retrying…"
                            failure is SSLException -> "TLS failed for $target: ${failure.message}. Retrying…"
                            failure != null -> "Cannot reach $target. Is the VPN connected? Retrying…"
                            else -> "No DLNA MediaServer description at $target. Retrying…"
                        }
                    )
                    Thread.sleep(RETRY_MS)
                    continue
                }
                serve(endpoint, server, phoneOnly, serveTls)
            }
        } catch (e: InterruptedException) {
            // Stopped.
        } finally {
            stopServers()
        }
    }

    /**
     * Returns [endpoint] with its saved certificate pin. With no pin yet, trusts the certificate
     * the server shows now and saves it (trust on first use). Null if the server can't be reached.
     */
    private fun pinned(endpoint: Endpoint): Endpoint? {
        RelayPrefs.pin(this, endpoint.authority)?.let { return endpoint.copy(pin = it) }
        val fingerprint = try {
            endpoint.fetchFingerprint()
        } catch (e: IOException) {
            report("Cannot reach ${endpoint.scheme}://${endpoint.authority}: ${e.message}. Is the VPN connected? Retrying…")
            return null
        }
        RelayPrefs.savePin(this, endpoint.authority, fingerprint)
        RelayState.log("Trusting the certificate of ${endpoint.authority} from now on: SHA-256 $fingerprint")
        return endpoint.copy(pin = fingerprint)
    }

    /** Runs the relay until the upstream server stops answering. */
    private fun serve(upstream: Endpoint, server: ServerInfo, phoneOnly: Boolean, serveTls: Boolean) {
        val relayUuid = UUID.nameUUIDFromBytes("vpn-dlna-relay:${server.uuid}".toByteArray()).toString()
        val sharing = "Sharing “${server.name}” (${upstream.scheme}://${upstream.authority})"
        val tls = if (!serveTls) null else try {
            RelayTls.serverContext(filesDir)
        } catch (e: Exception) {
            report("Could not set up HTTPS for clients: ${e.message}")
            Thread.sleep(RETRY_MS)
            return
        }
        try {
            val relay = HttpRelay(upstream, server.uuid, relayUuid, phoneOnly, tls, ::shownName, RelayState::log).also { it.start() }
            http = relay
            if (phoneOnly) {
                report(
                    "$sharing on this phone only at " +
                        "${relay.scheme}://${LanInterfaces.LOOPBACK}:${relay.port}${server.descriptionPath}"
                )
            }
            ssdp = SsdpResponder(
                relayUuid, relay.port, server.descriptionPath, relay.scheme, phoneOnly,
                RelayState::log,
            ) { addresses ->
                // Phone-only mode serves on loopback, so its address does not follow the Wi-Fi.
                if (!phoneOnly) report(
                    if (addresses.isEmpty()) "$sharing — waiting for Wi-Fi"
                    else "$sharing at ${addresses.joinToString { "${relay.scheme}://$it:${relay.port}" }}"
                )
            }.also { it.start() }
            RelayState.setServerConnected(true)
        } catch (e: IOException) {
            report("Could not start relay: ${e.message}")
            stopServers()
            Thread.sleep(RETRY_MS)
            return
        }
        var misses = 0
        while (misses < MAX_MISSES) {
            Thread.sleep(HEALTH_CHECK_MS)
            if (Upstream.probe(upstream, server.descriptionPath) == null) misses++ else misses = 0
        }
        RelayState.log("Lost the DLNA server at ${upstream.authority}")
        stopServers()
    }

    private fun shownName(serverName: String): String =
        RelayPrefs.serverName(this).trim().ifEmpty { serverName + HttpRelay.NAME_SUFFIX }

    private fun appVersion(): String =
        packageManager.getPackageInfo(packageName, PackageManager.PackageInfoFlags.of(0)).versionName ?: "?"

    private fun report(status: String) {
        lastStatus = status
        RelayState.setStatus(status)
        RelayState.log(status)
        refreshNotification()
    }

    private val main = Handler(Looper.getMainLooper())
    @Volatile private var clientCount = 0
    private val clientCountTick = object : Runnable {
        override fun run() {
            ClientTracker.disconnectIdle()
            ClientTracker.refresh()
            refreshClientCount()
            if (stopIfIdle()) return
            main.postDelayed(this, CLIENT_COUNT_TICK_MS)
        }
    }

    /**
     * Security auto-off: after the idle timeout with no client, the relay shuts down completely so
     * it is never left on by accident. Only the user can start it again. Main thread.
     */
    private fun stopIfIdle(): Boolean {
        if (phoneOnly) return false
        val minutes = RelayPrefs.idleMinutes(this)
        // Never idle while a client is connected; the countdown starts once none is.
        val idleSince = maxOf(startedAt, ClientTracker.lastConnected())
        if (System.currentTimeMillis() - idleSince < minutes * 60_000L) return false
        val message = "Stopped after $minutes min without clients"
        RelayState.log("$message. Open the app and tap Start to turn it back on")
        shutdown()
        stopSelf()
        RelayState.setStatus(message)
        notifyIdleStop(minutes)
        return true
    }

    private fun notifyIdleStop(minutes: Int) {
        val open = PendingIntent.getActivity(
            this, 3, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val text = "No device used the relay for $minutes min, so it turned itself off. " +
            "It stays off until you open the app and tap Start."
        val notification = Notification.Builder(this, ALERTS_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_relay)
            .setContentTitle("DLNA relay stopped")
            .setContentText(text)
            .setStyle(Notification.BigTextStyle().bigText(text))
            .setContentIntent(open)
            .setAutoCancel(true)
            .build()
        getSystemService(NotificationManager::class.java).notify(IDLE_NOTIFICATION_ID, notification)
    }

    /** Updates the notification when the number of connected devices changes. Main thread. */
    private fun refreshClientCount() {
        val count = ClientTracker.connectedCount()
        if (count == clientCount) return
        clientCount = count
        if (RelayState.running) refreshNotification()
    }

    private fun refreshNotification() {
        getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, notification())
    }

    /** One line on whether the relay may be shared on the current network, for the notification. */
    private fun networkLine(): String {
        if (phoneOnly) return "Sharing with apps on this phone only: works on any network"
        val network = WifiWatcher.current
        return when {
            network != null && TrustedNetworks.isTrusted(network) -> "Wi-Fi: ${network.ssid} — trusted"
            network != null -> "Wi-Fi: ${network.ssid} — not trusted, sharing blocked"
            WifiWatcher.onHiddenWifi -> "Wi-Fi: unknown (allow location access) — sharing blocked"
            else -> "No Wi-Fi — sharing blocked"
        }
    }

    private fun stopServers() {
        RelayState.setServerConnected(false)
        ssdp?.stop()
        ssdp = null
        http?.stop()
        http = null
    }

    private fun stopWorker() {
        worker?.let {
            it.interrupt()
            it.join(5000)
        }
        worker = null
    }

    private fun shutdown() {
        RelayState.networkListener = null
        prefsListener?.let { RelayPrefs.unregister(this, it) }
        prefsListener = null
        ClientTracker.onApprovalNeeded = null
        ClientTracker.onChanged = null
        main.removeCallbacks(clientCountTick)
        main.removeCallbacks(untrustedCheck)
        ClientTracker.reset()
        clientCount = 0
        stopWorker()
        releaseLocks()
        stopForeground(STOP_FOREGROUND_REMOVE)
        RelayState.setRunning(false)
        RelayState.setStatus("Stopped")
    }

    private fun acquireLocks() {
        if (wakeLock != null) return
        wakeLock = getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "$packageName:relay").apply { acquire() }
        val wifi = applicationContext.getSystemService(WifiManager::class.java)
        multicastLock = wifi.createMulticastLock("$packageName:relay").apply { acquire() }
    }

    private fun releaseLocks() {
        wakeLock?.release()
        wakeLock = null
        // Guard against releasing a lock that is not held, which throws.
        multicastLock?.takeIf { it.isHeld }?.release()
        multicastLock = null
    }

    private fun createChannel() {
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel(CHANNEL_ID, "Relay status", NotificationManager.IMPORTANCE_LOW))
        manager.createNotificationChannel(
            NotificationChannel(ALERTS_CHANNEL_ID, "Relay stopped", NotificationManager.IMPORTANCE_DEFAULT)
                .apply { description = "The relay turned itself off after a time without clients" }
        )
        // High importance: the device is kept waiting until the user answers.
        manager.createNotificationChannel(
            NotificationChannel(APPROVALS_CHANNEL_ID, "Connection requests", NotificationManager.IMPORTANCE_HIGH)
                .apply { description = "A device asks to use the relay" }
        )
    }

    /** Asks the user whether a device may use the relay: Approve, Deny or Block. */
    private fun notifyApprovalNeeded(client: ClientTracker.Client) {
        RelayState.log("${client.name} (${client.ip}) wants to connect")
        val id = clientNotificationId(client.ip)
        val open = PendingIntent.getActivity(
            this, id, Intent(this, MainActivity::class.java).putExtra(MainActivity.EXTRA_SCREEN, MainActivity.SCREEN_CLIENTS),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        fun answer(action: String, code: Int) = PendingIntent.getService(
            this, id * 4 + code,
            Intent(this, RelayService::class.java).setAction(action).putExtra(EXTRA_IP, client.ip),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val notification = Notification.Builder(this, APPROVALS_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_relay)
            .setContentTitle("${client.name} wants to connect")
            .setContentText("${client.ip} wants to connect to the DLNA relay")
            .setContentIntent(open)
            .setCategory(Notification.CATEGORY_CALL)
            .addAction(Notification.Action.Builder(null, "Approve", answer(ACTION_APPROVE, 1)).build())
            .addAction(Notification.Action.Builder(null, "Deny", answer(ACTION_DENY, 2)).build())
            .addAction(Notification.Action.Builder(null, "Block", answer(ACTION_BLOCK, 3)).build())
            .build()
        getSystemService(NotificationManager::class.java).notify(id, notification)
    }

    /** Reacts to a setting changed while the relay runs. Main thread. */
    private fun settingChanged(key: String) {
        when (key) {
            RelayPrefs.KEY_MAX_CLIENTS -> {
                ClientTracker.maxDevices = RelayPrefs.maxClients(this)
                ClientTracker.enforceLimit()
            }
            RelayPrefs.KEY_IDLE_CLIENT_MINUTES -> {
                ClientTracker.idleClientTimeoutMs = RelayPrefs.idleClientMinutes(this) * 60_000L
                ClientTracker.disconnectIdle()
            }
            RelayPrefs.KEY_IDLE_MINUTES -> if (stopIfIdle()) main.removeCallbacks(clientCountTick)
            // Sockets, TLS and the server connection are set up per mode, so these restart the relay.
            RelayPrefs.KEY_PHONE_ONLY, RelayPrefs.KEY_SERVE_TLS, RelayPrefs.KEY_ALLOW_SELF_SIGNED -> start(this)
        }
    }

    private val untrustedCheck = Runnable {
        val network = WifiWatcher.current
        if (RelayState.running && !phoneOnly && (network == null || !TrustedNetworks.isTrusted(network))) {
            ClientTracker.disconnectAll("Network not trusted for ${UNTRUSTED_GRACE_MS / 1000} s, disconnected")
        }
    }

    /** On a network change: update the notification, and cut everyone off if it is no longer trusted. */
    private fun networkChanged() {
        refreshNotification()
        if (phoneOnly) return
        val network = WifiWatcher.current
        val allowed = network != null && TrustedNetworks.isTrusted(network)
        if (lanWasAllowed == true && !allowed) {
            // Cut clients off only if it stays untrusted: a moment's doubt about the network must
            // not break playback. New requests are refused meanwhile all the same.
            main.removeCallbacks(untrustedCheck)
            main.postDelayed(untrustedCheck, UNTRUSTED_GRACE_MS)
        }
        if (allowed) main.removeCallbacks(untrustedCheck)
        lanWasAllowed = allowed
    }

    private fun clientNotificationId(ip: String) = CLIENT_NOTIFICATION_BASE + (ip.hashCode() and 0xFFFF)

    private fun notification(): Notification {
        val network = networkLine()
        val text = "$lastStatus\n$network"
        val blocked = !phoneOnly && network.endsWith("blocked")
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE
        )
        val exit = PendingIntent.getService(
            this, 1, Intent(this, RelayService::class.java).setAction(ACTION_EXIT), PendingIntent.FLAG_IMMUTABLE
        )
        return Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_relay)
            .setContentTitle(
                (if (blocked) "DLNA relay is on, blocked on this network" else "DLNA relay is on") +
                    " " + ClientNames.connectedLabel(clientCount)
            )
            .setContentText(network)
            .setStyle(Notification.BigTextStyle().bigText(text))
            .setContentIntent(open)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
            .addAction(Notification.Action.Builder(null, "Exit", exit).build())
            .build()
    }

    companion object {
        private const val ACTION_STOP = "com.dq.vpndlnarelay.STOP"
        private const val ACTION_EXIT = "com.dq.vpndlnarelay.EXIT"
        private const val ACTION_APPROVE = "com.dq.vpndlnarelay.APPROVE"
        private const val ACTION_DENY = "com.dq.vpndlnarelay.DENY"
        private const val ACTION_BLOCK = "com.dq.vpndlnarelay.BLOCK"
        private const val EXTRA_IP = "ip"
        private const val APPROVALS_CHANNEL_ID = "approvals"
        private const val CLIENT_NOTIFICATION_BASE = 1000
        private const val CLIENT_COUNT_TICK_MS = 15_000L
        private const val UNTRUSTED_GRACE_MS = 15_000L
        private const val ALERTS_CHANNEL_ID = "alerts"
        private const val IDLE_NOTIFICATION_ID = 2
        private const val CHANNEL_ID = "relay"
        private const val NOTIFICATION_ID = 1
        private const val RETRY_MS = 15_000L
        private const val HEALTH_CHECK_MS = 30_000L
        private const val MAX_MISSES = 3

        fun start(context: Context) {
            context.startForegroundService(Intent(context, RelayService::class.java))
        }

        fun stop(context: Context) {
            if (RelayState.running) {
                context.startService(Intent(context, RelayService::class.java).setAction(ACTION_STOP))
            }
        }
    }
}
