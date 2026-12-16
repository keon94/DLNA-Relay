package com.dq.vpndlnarelay

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class DescriptionUrlTest {
    @Test
    fun parsesHostPortAndPath() {
        assertEquals(
            DescriptionUrl("10.0.0.5", 8200, "/rootDesc.xml"),
            DescriptionUrl.parse(" http://10.0.0.5:8200/rootDesc.xml "),
        )
    }

    @Test
    fun defaultsToHttpAndPort80() {
        assertEquals(DescriptionUrl("nas.lan", 80, "/description.xml"), DescriptionUrl.parse("nas.lan/description.xml"))
    }

    @Test
    fun keepsQueryAndDefaultsPathToRoot() {
        assertEquals(DescriptionUrl("10.0.0.5", 1234, "/dev/desc.xml?id=1"), DescriptionUrl.parse("http://10.0.0.5:1234/dev/desc.xml?id=1"))
        assertEquals(DescriptionUrl("10.0.0.5", 1234, "/"), DescriptionUrl.parse("http://10.0.0.5:1234"))
    }

    @Test
    fun parsesHttpsWithDefaultPort443() {
        assertEquals(DescriptionUrl("nas.lan", 443, "/desc.xml", https = true), DescriptionUrl.parse("HTTPS://nas.lan/desc.xml"))
        assertEquals(DescriptionUrl("10.0.0.5", 8443, "/desc.xml", https = true), DescriptionUrl.parse("https://10.0.0.5:8443/desc.xml"))
    }

    @Test
    fun selfSignedTrustOnlyAppliesToHttps() {
        assertEquals(Endpoint("nas.lan", 443, tls = true, trustAnyCert = true), DescriptionUrl.parse("https://nas.lan/d.xml")!!.endpoint(true))
        assertEquals(Endpoint("nas.lan", 80), DescriptionUrl.parse("http://nas.lan/d.xml")!!.endpoint(true))
    }

    @Test
    fun rejectsNonHttpAndGarbage() {
        assertNull(DescriptionUrl.parse(""))
        assertNull(DescriptionUrl.parse("ftp://10.0.0.5/desc.xml"))
        assertNull(DescriptionUrl.parse("http://"))
        assertNull(DescriptionUrl.parse("http://bad host/x"))
    }
}
