package com.dq.vpndlnarelay

/** Plain-Kotlin naming helpers for devices, kept apart from Android so they can be unit tested. */
object ClientNames {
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
