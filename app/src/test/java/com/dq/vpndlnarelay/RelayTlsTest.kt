package com.dq.vpndlnarelay

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.net.InetAddress
import java.net.InetSocketAddress
import java.security.cert.X509Certificate
import javax.net.ssl.SSLSocket
import kotlin.concurrent.thread

class RelayTlsTest {
    @get:Rule val dir = TemporaryFolder()

    @Test
    fun servesTlsWithAStableSelfSignedCertificate() {
        val first = handshake(RelayTls.serverContext(dir.root))
        assertEquals("CN=VPN DLNA Relay", first.subjectX500Principal.name)
        first.checkValidity()
        first.verify(first.publicKey) // self-signed
        // The identity is kept, so clients that accepted it once keep accepting it.
        assertArrayEquals(first.encoded, handshake(RelayTls.serverContext(dir.root)).encoded)
    }

    /** Connects to a TLS server built from [context], trusting any certificate, and returns the server's. */
    private fun handshake(context: javax.net.ssl.SSLContext): X509Certificate {
        val server = context.serverSocketFactory.createServerSocket()
        server.bind(InetSocketAddress(InetAddress.getLoopbackAddress(), 0))
        val accept = thread {
            server.accept().use { it.getInputStream().read() }
        }
        try {
            val endpoint = Endpoint("127.0.0.1", server.localPort, tls = true, trustAnyCert = true)
            endpoint.connect(4000).use { socket ->
                socket.getOutputStream().write(1)
                return (socket as SSLSocket).session.peerCertificates[0] as X509Certificate
            }
        } finally {
            accept.join(4000)
            server.close()
        }
    }
}
