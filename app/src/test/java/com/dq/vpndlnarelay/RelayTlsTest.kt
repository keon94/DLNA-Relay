package com.dq.vpndlnarelay

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.security.cert.X509Certificate
import javax.net.ssl.SSLPeerUnverifiedException
import javax.net.ssl.SSLSocket
import kotlin.concurrent.thread

class RelayTlsTest {
    @get:Rule val dir = TemporaryFolder()
    private lateinit var server: ServerSocket

    /** A TLS server using the relay's generated certificate, accepting connections until closed. */
    @Before
    fun startServer() {
        server = tlsServer()
    }

    private fun tlsServer(): ServerSocket {
        val socket = RelayTls.serverContext(dir.root).serverSocketFactory.createServerSocket()
        socket.bind(InetSocketAddress(InetAddress.getLoopbackAddress(), 0))
        thread(isDaemon = true) {
            while (true) {
                val client = try { socket.accept() } catch (e: IOException) { break }
                thread(isDaemon = true) { client.use { runCatching { it.getInputStream().read() } } }
            }
        }
        return socket
    }

    @After
    fun stopServer() = server.close()

    private fun endpoint(pin: String? = null) = Endpoint("127.0.0.1", server.localPort, tls = true, selfSigned = true, pin = pin)

    @Test
    fun relayServesAStableSelfSignedCertificate() {
        val fingerprint = endpoint().fetchFingerprint()
        val cert = endpoint(fingerprint).connect(4000).use {
            (it as SSLSocket).session.peerCertificates[0] as X509Certificate
        }
        assertEquals("CN=VPN DLNA Relay", cert.subjectX500Principal.name)
        cert.checkValidity()
        cert.verify(cert.publicKey) // self-signed
        assertEquals(Endpoint.fingerprint(cert.encoded), fingerprint)
        // The identity is kept, so clients that accepted it once keep accepting it.
        tlsServer().use { second ->
            assertEquals(fingerprint, Endpoint("127.0.0.1", second.localPort, tls = true, selfSigned = true).fetchFingerprint())
        }
    }

    @Test
    fun pinnedConnectionRefusesADifferentCertificate() {
        val wrong = "00:" + endpoint().fetchFingerprint().substring(3)
        assertThrows(CertificateChangedException::class.java) { endpoint(wrong).connect(4000).close() }
    }

    @Test
    fun selfSignedConnectionWithoutPinIsRefused() {
        assertThrows(SSLPeerUnverifiedException::class.java) { endpoint().connect(4000).close() }
    }

    @Test
    fun strictModeRejectsSelfSignedCertificate() {
        assertThrows(IOException::class.java) {
            Endpoint("127.0.0.1", server.localPort, tls = true).connect(4000).close()
        }
    }
}
