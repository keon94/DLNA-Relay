package com.dq.vpndlnarelay

/** Plain-Kotlin naming helpers for devices, kept apart from Android so they can be unit tested. */
object ClientNames {
    /** With no idle client timeout, how long a device counts after a request while it browses. */
    const val BROWSE_WINDOW_MS = 2 * 60_000L

    /**
     * Whether a device counts as a connected client. Activity (a request, or data sent to it) is what
     * counts: with an idle client timeout, a device is connected only if it had activity within it,
     * so an open but idle connection does not count (and is closed). Players hold no connection
     * while the user browses, so a recent request counts without one. With no timeout (0), an open
     * connection counts, or a request in the last [BROWSE_WINDOW_MS].
     */
    fun isConnected(connections: Int, lastActivity: Long, now: Long, idleTimeoutMs: Long): Boolean =
        if (idleTimeoutMs > 0) now - lastActivity < idleTimeoutMs
        else connections > 0 || now - lastActivity < BROWSE_WINDOW_MS

    /** When a device with no open connection stops counting as connected. */
    fun connectedUntil(lastActivity: Long, idleTimeoutMs: Long): Long =
        lastActivity + if (idleTimeoutMs > 0) idleTimeoutMs else BROWSE_WINDOW_MS

    fun connectedCount(clients: List<ClientTracker.Client>, now: Long, idleTimeoutMs: Long): Int =
        clients.count { !it.blocked && isConnected(it.connections, it.lastSeen, now, idleTimeoutMs) }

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
