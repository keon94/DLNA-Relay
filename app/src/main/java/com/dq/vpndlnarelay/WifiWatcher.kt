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

    /** Starts watching; call again after the location permission is granted to re-read the network. */
    @Synchronized
    fun start(context: Context) {
        val manager = context.applicationContext.getSystemService(ConnectivityManager::class.java)
        callback?.let { runCatching { manager.unregisterNetworkCallback(it) } }
        networks.clear()
        links.clear()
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
                update()
            }
        }
        val request = NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_WIFI).build()
        // Callbacks arrive on the main thread, so [networks] is only touched there.
        manager.registerNetworkCallback(request, cb, main)
        connectivity = manager
        callback = cb
        update()
    }

    private fun update() {
        val network = networks.keys.lastOrNull()
        val info = network?.let { networks[it] }?.transportInfo as? WifiInfo
        val ssid = info?.ssid?.removeSurrounding("\"")
        val bssid = info?.bssid?.lowercase()
        val known = ssid != null && ssid != UNKNOWN_SSID && bssid != null && bssid != REDACTED_BSSID
        current = if (known) WifiNetwork(ssid!!, bssid!!, info!!.currentSecurityType, links[network]?.interfaceName) else null
        onHiddenWifi = info != null && !known
        RelayState.networkChanged()
    }

    private const val UNKNOWN_SSID = "<unknown ssid>"
    private const val REDACTED_BSSID = "02:00:00:00:00:00"
}
