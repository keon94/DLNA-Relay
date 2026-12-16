package com.dq.vpndlnarelay

import android.content.Context
import androidx.compose.runtime.mutableStateMapOf
import java.util.concurrent.atomic.AtomicReference

/**
 * Wi-Fi access points the relay may be shared on. On any other network the relay refuses
 * connections and stays silent to discovery. Phone-only mode never leaves the phone, so it does not
 * depend on this list.
 *
 * A network is trusted by BSSID, SSID and security type together: a BSSID is easy to copy, so a
 * rogue access point reusing a trusted BSSID under another name or security type is not trusted.
 */
object TrustedNetworks {
    private const val FILE = "trusted_networks"

    data class Entry(val ssid: String, val securityType: Int) {
        /** Anyone nearby can join an open network (OWE encrypts, but still lets anyone in). */
        val open get() = securityType == android.net.wifi.WifiInfo.SECURITY_TYPE_OPEN ||
            securityType == android.net.wifi.WifiInfo.SECURITY_TYPE_OWE
    }

    /** BSSID → what it was trusted as, observable by the UI. Only changed on the main thread. */
    val entries = mutableStateMapOf<String, Entry>()
    @Volatile private var loaded = false
    private val lastVerdict = AtomicReference<String?>(null)

    @Synchronized
    fun load(context: Context) {
        if (loaded) return
        // Stored as "<security type>|<ssid>"; the SSID may itself contain '|'.
        prefs(context).all.forEach { (bssid, value) ->
            val type = (value as? String)?.substringBefore('|')?.toIntOrNull() ?: return@forEach
            entries[bssid] = Entry(value.substringAfter('|'), type)
        }
        loaded = true
    }

    fun isTrusted(network: WifiNetwork): Boolean =
        entries[network.bssid]?.let { it.ssid == network.ssid && it.securityType == network.securityType } == true

    fun trust(context: Context, network: WifiNetwork) {
        entries[network.bssid] = Entry(network.ssid, network.securityType)
        prefs(context).edit().putString(network.bssid, "${network.securityType}|${network.ssid}").apply()
        RelayState.networkChanged()
        RelayState.log("Trusted network “${network.ssid}” (${network.bssid})")
    }

    fun remove(context: Context, bssid: String) {
        val entry = entries.remove(bssid)
        prefs(context).edit().remove(bssid).apply()
        RelayState.networkChanged()
        RelayState.log("No longer trusting “${entry?.ssid ?: bssid}” ($bssid)")
    }

    /**
     * Whether the relay may serve peers reached through the local interface [interfaceName]: only
     * when the phone is on a trusted Wi-Fi network and [interfaceName] is its Wi-Fi interface, so a
     * hotspot, tethering or Ethernet peer is never let in on the strength of the Wi-Fi's trust.
     * Logs when the answer for the Wi-Fi changes, so the log says why clients stopped (or started)
     * seeing the relay.
     */
    fun allowsLan(interfaceName: String?): Boolean {
        val network = WifiWatcher.current
        val trusted = network != null && isTrusted(network)
        val verdict = when {
            trusted -> "Sharing allowed on trusted network “${network!!.ssid}”"
            network != null && entries.containsKey(network.bssid) ->
                "Blocked: “${network.ssid}” (${network.bssid}) does not match the network trusted with that " +
                    "BSSID (different name or security)"
            network != null -> "Blocked: “${network.ssid}” (${network.bssid}) is not a trusted network"
            WifiWatcher.onHiddenWifi -> "Blocked: cannot tell which Wi-Fi this is. Allow location access and turn on Location"
            else -> "Blocked: not on a trusted Wi-Fi network"
        }
        if (lastVerdict.getAndSet(verdict) != verdict) RelayState.log(verdict)
        return trusted && interfaceName != null && interfaceName == network!!.interfaceName
    }

    private fun prefs(context: Context) = context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)
}
