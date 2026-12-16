package com.dq.vpndlnarelay

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiInfo
import android.os.Handler
import android.os.Looper
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

/** The Wi-Fi network the phone is connected to. [bssid] is the access point's MAC address. */
data class WifiNetwork(val ssid: String, val bssid: String, val open: Boolean)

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

    /** Starts watching; call again after the location permission is granted to re-read the network. */
    @Synchronized
    fun start(context: Context) {
        val manager = context.applicationContext.getSystemService(ConnectivityManager::class.java)
        callback?.let { runCatching { manager.unregisterNetworkCallback(it) } }
        networks.clear()
        val cb = object : ConnectivityManager.NetworkCallback(ConnectivityManager.NetworkCallback.FLAG_INCLUDE_LOCATION_INFO) {
            override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                networks[network] = caps
                update()
            }

            override fun onLost(network: Network) {
                networks.remove(network)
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
        val info = networks.values.lastOrNull()?.transportInfo as? WifiInfo
        val ssid = info?.ssid?.removeSurrounding("\"")
        val bssid = info?.bssid?.lowercase()
        val known = ssid != null && ssid != UNKNOWN_SSID && bssid != null && bssid != REDACTED_BSSID
        current = if (known) WifiNetwork(ssid!!, bssid!!, info!!.isOpen()) else null
        onHiddenWifi = info != null && !known
    }

    // Enhanced Open (OWE) is encrypted, but anyone can join it, so it is as open as open Wi-Fi here.
    private fun WifiInfo.isOpen() =
        currentSecurityType == WifiInfo.SECURITY_TYPE_OPEN || currentSecurityType == WifiInfo.SECURITY_TYPE_OWE

    private const val UNKNOWN_SSID = "<unknown ssid>"
    private const val REDACTED_BSSID = "02:00:00:00:00:00"
}
