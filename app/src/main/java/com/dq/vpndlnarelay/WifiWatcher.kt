package com.dq.vpndlnarelay

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiInfo
import android.os.Handler
import android.os.Looper
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

/**
 * The Wi-Fi network the phone is connected to. [bssid] is the access point's MAC address,
 * [securityType] a `WifiInfo.SECURITY_TYPE_*` value, and [interfaceName] the phone's interface on it.
 */
data class WifiNetwork(val ssid: String, val bssid: String, val securityType: Int, val interfaceName: String?) {
    // Enhanced Open (OWE) is encrypted, but anyone can join it, so it is as open as open Wi-Fi here.
    val open get() = securityType == WifiInfo.SECURITY_TYPE_OPEN || securityType == WifiInfo.SECURITY_TYPE_OWE
}

/**
 * Tracks the current Wi-Fi network. Android only reveals its SSID and BSSID to apps holding the
 * location permission while Location is on; otherwise [current] is null and [identified] false
 * even though the phone is on Wi-Fi.
 */
object WifiWatcher {
    /** The identified Wi-Fi network, or null when not on Wi-Fi or Android hides which one it is. */
    // Snapshot state is safe to read from the relay's threads.
    var current: WifiNetwork? by mutableStateOf(null)
        private set
    /** True while on Wi-Fi whose identity Android hid (no location permission, or Location off). */
    var onHiddenWifi by mutableStateOf(false)
        private set

    private val main = Handler(Looper.getMainLooper())
    private var connectivity: ConnectivityManager? = null
    private var callback: ConnectivityManager.NetworkCallback? = null
    private val networks = LinkedHashMap<Network, NetworkCapabilities>()
    private val links = HashMap<Network, LinkProperties>()

    /**
     * Starts watching, once; later calls do nothing, so opening a screen cannot reset what is known.
     * With [reread] (after the location permission is granted, when Android starts revealing the
     * network), it registers again to receive the network's details, keeping the current ones
     * until they arrive.
     */
    @Synchronized
    fun start(context: Context, reread: Boolean = false) {
        if (callback != null && !reread) return
        appContext = context.applicationContext
        val manager = context.applicationContext.getSystemService(ConnectivityManager::class.java)
        callback?.let { runCatching { manager.unregisterNetworkCallback(it) } }
        // A new registration reports every current network again, so start from nothing.
        networks.clear()
        links.clear()
        known.clear()
        val cb = object : ConnectivityManager.NetworkCallback(ConnectivityManager.NetworkCallback.FLAG_INCLUDE_LOCATION_INFO) {
            override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                networks[network] = caps
                update()
            }

            override fun onLinkPropertiesChanged(network: Network, properties: LinkProperties) {
                links[network] = properties
                update()
            }

            override fun onLost(network: Network) {
                networks.remove(network)
                links.remove(network)
                known.remove(network)
                update()
            }
        }
        val request = NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_WIFI).build()
        // Callbacks arrive on the main thread, so the maps are only touched there.
        manager.registerNetworkCallback(request, cb, main)
        connectivity = manager
        callback = cb
    }

    /** The last fully identified details of each connected Wi-Fi network, and when they were seen. */
    private val known = HashMap<Network, Pair<WifiNetwork, Long>>()
    private var appContext: Context? = null

    private fun update() {
        // The network Android reported last.
        val network = networks.keys.lastOrNull()
        val identified = network?.let { identify(it) }
        val before = current
        current = identified
        onHiddenWifi = network != null && identified == null
        if (before != identified) {
            RelayState.log(describeChange(before, identified))
            RelayState.networkChanged()
        }
    }

    /**
     * Reads a network's identity. Android sometimes re-sends a network's details with the SSID, BSSID
     * or security type briefly hidden (on signal changes, or with the app in the background), which
     * would look like an unknown, untrusted network. For the same Android network, a hidden reading
     * keeps the last full identity for up to [HIDDEN_GRACE_MS], and only when every field it does
     * show matches that identity; fields are never mixed. Without location access, or past that
     * window, the network is unknown.
     */
    private fun identify(network: Network): WifiNetwork? {
        val info = networks[network]?.transportInfo as? WifiInfo
        val ssid = info?.ssid?.removeSurrounding("\"")?.takeIf { it != UNKNOWN_SSID && it.isNotEmpty() }
        val bssid = info?.bssid?.lowercase()?.takeIf { it != REDACTED_BSSID }
        val security = info?.currentSecurityType?.takeIf { it != WifiInfo.SECURITY_TYPE_UNKNOWN }
        val iface = links[network]?.interfaceName
        val now = System.currentTimeMillis()
        if (ssid != null && bssid != null && security != null) {
            return WifiNetwork(ssid, bssid, security, iface).also { known[network] = it to now }
        }
        if (!locationAllowed()) {
            known.clear()
            return null
        }
        val (last, seen) = known[network] ?: return null
        val consistent = (ssid == null || ssid == last.ssid) && (bssid == null || bssid == last.bssid) &&
            (security == null || security == last.securityType)
        if (!consistent || now - seen > HIDDEN_GRACE_MS) {
            known.remove(network)
            return null
        }
        // Re-check once the window ends, in case Android sends nothing more meanwhile.
        main.removeCallbacks(recheck)
        main.postDelayed(recheck, HIDDEN_GRACE_MS - (now - seen) + 100)
        return last.copy(interfaceName = iface ?: last.interfaceName)
    }

    private val recheck = Runnable { update() }

    private fun locationAllowed(): Boolean {
        val context = appContext ?: return false
        val granted = context.checkSelfPermission(android.Manifest.permission.ACCESS_FINE_LOCATION) ==
            android.content.pm.PackageManager.PERMISSION_GRANTED
        val on = context.getSystemService(android.location.LocationManager::class.java)?.isLocationEnabled == true
        return granted && on
    }

    private fun describeChange(before: WifiNetwork?, after: WifiNetwork?): String = when {
        after == null && before != null -> "Wi-Fi: lost “${before.ssid}” (${before.bssid})"
        after == null -> "Wi-Fi: no identified network"
        before == null -> "Wi-Fi: on “${after.ssid}” (${after.bssid})"
        before.bssid != after.bssid -> "Wi-Fi: moved from access point ${before.bssid} to ${after.bssid} (“${after.ssid}”)"
        before.ssid != after.ssid -> "Wi-Fi: name changed from “${before.ssid}” to “${after.ssid}”"
        before.securityType != after.securityType ->
            "Wi-Fi: security of “${after.ssid}” changed (${before.securityType} → ${after.securityType})"
        else -> "Wi-Fi: “${after.ssid}” interface ${before.interfaceName} → ${after.interfaceName}"
    }

    private const val HIDDEN_GRACE_MS = 30_000L
    private const val UNKNOWN_SSID = "<unknown ssid>"
    private const val REDACTED_BSSID = "02:00:00:00:00:00"
}
