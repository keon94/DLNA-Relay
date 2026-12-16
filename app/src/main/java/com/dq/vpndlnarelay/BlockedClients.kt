package com.dq.vpndlnarelay

import android.content.Context
import androidx.compose.runtime.mutableStateListOf

/**
 * Devices (by IP address) refused outright. Kept across restarts until unblocked. Android gives
 * apps no access to other devices' MAC addresses, so a device that changes its address gets past
 * a block.
 */
object BlockedClients {
    data class Entry(val ip: String, val name: String, val blockedAt: Long)

    private const val FILE = "blocked_clients"

    /** Most recently blocked first; observable by the UI. Only changed on the main thread. */
    val entries = mutableStateListOf<Entry>()
    // Read from connection threads, so kept apart from the UI list.
    private val ips: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()
    @Volatile private var context: Context? = null

    @Synchronized
    fun load(context: Context) {
        if (this.context != null) return
        this.context = context.applicationContext
        val loaded = prefs().all.mapNotNull { (ip, value) ->
            val text = value as? String ?: return@mapNotNull null
            Entry(ip, text.substringAfter('|'), text.substringBefore('|').toLongOrNull() ?: 0L)
        }
        ips += loaded.map { it.ip }
        entries.clear()
        entries.addAll(loaded.sortedByDescending { it.blockedAt })
    }

    fun isBlocked(ip: String) = ip in ips

    /** Call on the main thread. */
    fun block(ip: String, name: String) {
        val entry = Entry(ip, name, System.currentTimeMillis())
        ips += ip
        entries.removeAll { it.ip == ip }
        entries.add(0, entry)
        prefs().edit().putString(ip, "${entry.blockedAt}|$name").apply()
        RelayState.log("Blocked $name ($ip)")
    }

    /** Call on the main thread. */
    fun unblock(ip: String) {
        ips -= ip
        val entry = entries.firstOrNull { it.ip == ip }
        entries.removeAll { it.ip == ip }
        prefs().edit().remove(ip).apply()
        RelayState.log("Unblocked ${entry?.name ?: ip} ($ip)")
    }

    private fun prefs() = context!!.getSharedPreferences(FILE, Context.MODE_PRIVATE)
}
