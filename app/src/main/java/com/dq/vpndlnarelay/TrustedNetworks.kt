package com.dq.vpndlnarelay

import android.content.Context
import androidx.compose.runtime.mutableStateMapOf
import java.util.concurrent.atomic.AtomicReference

/**
 * Wi-Fi access points, by BSSID, that the relay may be shared on. On any other network the relay
 * refuses connections and stays silent to discovery. Phone-only mode never leaves the phone, so it
 * does not depend on this list.
 */
object TrustedNetworks {
    private const val FILE = "trusted_networks"

    /** BSSID → SSID, observable by the UI. Only changed on the main thread. */
    val entries = mutableStateMapOf<String, String>()
    @Volatile private var loaded = false
    private val lastVerdict = AtomicReference<String?>(null)

    @Synchronized
    fun load(context: Context) {
        if (loaded) return
        prefs(context).all.forEach { (bssid, ssid) -> if (ssid is String) entries[bssid] = ssid }
        loaded = true
    }

    fun isTrusted(bssid: String) = entries.containsKey(bssid.lowercase())

    fun trust(context: Context, network: WifiNetwork) {
        entries[network.bssid] = network.ssid
        prefs(context).edit().putString(network.bssid, network.ssid).apply()
        RelayState.log("Trusted network “${network.ssid}” (${network.bssid})")
    }

    fun remove(context: Context, bssid: String) {
        val ssid = entries.remove(bssid)
        prefs(context).edit().remove(bssid).apply()
        RelayState.log("No longer trusting “${ssid ?: bssid}” ($bssid)")
    }

    /**
     * Whether the relay may serve the local network right now: only on a trusted Wi-Fi network.
     * Logs when the answer changes, so the log says why clients stopped (or started) seeing it.
     */
    fun allowsLan(): Boolean {
        val network = WifiWatcher.current
        val allowed = network != null && isTrusted(network.bssid)
        val verdict = when {
            allowed -> "Sharing allowed on trusted network “${network!!.ssid}”"
            network != null -> "Blocked: “${network.ssid}” (${network.bssid}) is not a trusted network"
            WifiWatcher.onHiddenWifi -> "Blocked: cannot tell which Wi-Fi this is. Allow location access and turn on Location"
            else -> "Blocked: not on a trusted Wi-Fi network"
        }
        if (lastVerdict.getAndSet(verdict) != verdict) RelayState.log(verdict)
        return allowed
    }

    private fun prefs(context: Context) = context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)
}
