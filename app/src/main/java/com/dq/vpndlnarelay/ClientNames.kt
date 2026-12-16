package com.dq.vpndlnarelay

/** Plain-Kotlin naming helpers for devices, kept apart from Android so they can be unit tested. */
object ClientNames {
    /**
     * Players open a connection per request and hold none while the user only browses, so a device
     * counts as connected while it streams or for [CONNECTED_WINDOW_MS] after its last request.
     */
    const val CONNECTED_WINDOW_MS = 2 * 60_000L

    fun connectedCount(clients: List<ClientTracker.Client>, now: Long): Int =
        clients.count { !it.blocked && (it.connections > 0 || now - it.lastSeen < CONNECTED_WINDOW_MS) }

    /** "(1 client connected)", "(3 clients connected)". */
    fun connectedLabel(count: Int) = "($count client${if (count == 1) "" else "s"} connected)"

    /** Shortens a User-Agent to its leading product, e.g. "Kodi/21.0 (Linux…)" → "Kodi/21.0". */
    fun fromUserAgent(userAgent: String): String {
        val trimmed = userAgent.trim()
        val first = trimmed.substringBefore(' ').ifEmpty { trimmed }
        // Generic UPnP stacks put the OS first ("Linux/3.10 UPnP/1.0 Product/1.2"): skip those.
        val generic = listOf("linux", "android", "upnp", "dlnadoc", "windows", "mozilla")
        val products = trimmed.split(' ').filter { '/' in it && generic.none { g -> it.lowercase().startsWith(g) } }
        return (products.firstOrNull() ?: first).take(60)
    }
}
