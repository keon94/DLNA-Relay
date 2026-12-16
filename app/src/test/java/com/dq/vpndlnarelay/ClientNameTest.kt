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
