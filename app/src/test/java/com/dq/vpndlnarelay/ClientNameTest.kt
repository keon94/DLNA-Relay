package com.dq.vpndlnarelay

import org.junit.Assert.assertEquals
import org.junit.Test

class ClientNameTest {
    @Test
    fun usesTheProductRatherThanTheOs() {
        assertEquals("Kodi/21.0", ClientNames.fromUserAgent("Kodi/21.0 (Linux; Android 12) Android/12.0.0 Sys_CPU/aarch64"))
        assertEquals("BubbleUPnP/3.5", ClientNames.fromUserAgent("Linux/4.19 UPnP/1.0 BubbleUPnP/3.5"))
        assertEquals("VLC/3.0.20", ClientNames.fromUserAgent("VLC/3.0.20 LibVLC/3.0.20"))
    }

    @Test
    fun fallsBackToTheFirstWord() {
        assertEquals("SomeTV", ClientNames.fromUserAgent("SomeTV"))
    }
}

class ConnectedCountTest {
    private fun client(ip: String, connections: Int, lastSeen: Long, blocked: Boolean = false) =
        ClientTracker.Client(ip, ip, 0, lastSeen, connections, 0, blocked, false)

    @Test
    fun withATimeoutOnlyRecentActivityCountsNotAnOpenConnection() {
        val now = 60 * 60_000L
        val timeout = 5 * 60_000L
        val clients = listOf(
            client("streaming", connections = 1, lastSeen = now - 1_000),
            client("browsing", connections = 0, lastSeen = now - 3 * 60_000),
            client("paused", connections = 1, lastSeen = now - 6 * 60_000), // open but idle: not connected
            client("gone", connections = 0, lastSeen = now - 6 * 60_000),
            client("blocked", connections = 1, lastSeen = now, blocked = true),
        )
        assertEquals(2, ClientNames.connectedCount(clients, now, timeout))
        assertEquals(now - 3 * 60_000 + timeout, ClientNames.connectedUntil(now - 3 * 60_000, timeout))
    }

    @Test
    fun withNoTimeoutAnOpenConnectionOrARecentRequestCounts() {
        val now = 60 * 60_000L
        val clients = listOf(
            client("paused", connections = 1, lastSeen = now - 30 * 60_000),
            client("browsing", connections = 0, lastSeen = now - 30_000),
            client("gone", connections = 0, lastSeen = now - 3 * 60_000),
        )
        assertEquals(2, ClientNames.connectedCount(clients, now, idleTimeoutMs = 0))
    }

    @Test
    fun labelPluralises() {
        assertEquals("(1 client connected)", ClientNames.connectedLabel(1))
        assertEquals("(0 clients connected)", ClientNames.connectedLabel(0))
    }
}
