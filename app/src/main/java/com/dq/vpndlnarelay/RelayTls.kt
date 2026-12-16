package com.dq.vpndlnarelay

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.math.BigInteger
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.SecureRandom
import java.security.Signature
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.spec.ECGenParameterSpec
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext

/**
 * The relay's own TLS identity, for serving HTTPS to clients on the Wi-Fi. A self-signed EC
 * certificate is made on first use and kept in [dir], so clients that remember it keep trusting it.
 */
object RelayTls {
    private const val FILE = "relay-tls.p12"
    private const val ALIAS = "relay"
    private val PASSWORD = "vpn-dlna-relay".toCharArray()
    private const val VALID_YEARS = 20

    @Synchronized
    fun serverContext(dir: File): SSLContext {
        val file = File(dir, FILE)
        val store = KeyStore.getInstance("PKCS12")
        val loaded = file.exists() && runCatching { file.inputStream().use { store.load(it, PASSWORD) } }.isSuccess &&
            store.containsAlias(ALIAS)
        if (!loaded) {
            store.load(null, null)
            val pair = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()
            val cert = selfSigned(pair.public.encoded) { tbs ->
                Signature.getInstance("SHA256withECDSA").run { initSign(pair.private); update(tbs); sign() }
            }
            store.setKeyEntry(ALIAS, pair.private, PASSWORD, arrayOf(cert))
            file.outputStream().use { store.store(it, PASSWORD) }
        }
        val keys = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply { init(store, PASSWORD) }
        return SSLContext.getInstance("TLS").apply { init(keys.keyManagers, null, null) }
    }

    /** Builds a minimal X.509 v3 certificate for [publicKeyInfo], signed with ECDSA/SHA-256 by [sign]. */
    private fun selfSigned(publicKeyInfo: ByteArray, sign: (ByteArray) -> ByteArray): X509Certificate {
        val algorithm = seq(byteArrayOf(0x06, 0x08, 0x2A, 0x86.toByte(), 0x48, 0xCE.toByte(), 0x3D, 0x04, 0x03, 0x02))
        val name = seq(set(seq(byteArrayOf(0x06, 0x03, 0x55, 0x04, 0x03), tlv(0x0C, "VPN DLNA Relay".toByteArray()))))
        val now = System.currentTimeMillis()
        val notBefore = Date(now - 24L * 3600 * 1000)
        val notAfter = Date(now + VALID_YEARS * 365L * 24 * 3600 * 1000)
        val serial = BigInteger(63, SecureRandom()).add(BigInteger.ONE)
        val tbs = seq(
            tlv(0xA0, tlv(0x02, byteArrayOf(2))), // v3
            tlv(0x02, serial.toByteArray()),
            algorithm,
            name,
            seq(time(notBefore), time(notAfter)),
            name,
            publicKeyInfo,
        )
        val cert = seq(tbs, algorithm, tlv(0x03, byteArrayOf(0) + sign(tbs)))
        return CertificateFactory.getInstance("X.509").generateCertificate(ByteArrayInputStream(cert)) as X509Certificate
    }

    private fun time(date: Date): ByteArray {
        val utc = TimeZone.getTimeZone("UTC")
        val year = SimpleDateFormat("yyyy", Locale.US).apply { timeZone = utc }.format(date).toInt()
        // X.509 uses UTCTime until 2049 and GeneralizedTime after.
        return if (year < 2050) tlv(0x17, SimpleDateFormat("yyMMddHHmmss'Z'", Locale.US).apply { timeZone = utc }.format(date).toByteArray())
        else tlv(0x18, SimpleDateFormat("yyyyMMddHHmmss'Z'", Locale.US).apply { timeZone = utc }.format(date).toByteArray())
    }

    private fun seq(vararg parts: ByteArray) = tlv(0x30, concat(parts))
    private fun set(vararg parts: ByteArray) = tlv(0x31, concat(parts))
    private fun concat(parts: Array<out ByteArray>) = ByteArrayOutputStream().apply { parts.forEach { write(it) } }.toByteArray()

    private fun tlv(tag: Int, content: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(tag)
        val n = content.size
        when {
            n < 0x80 -> out.write(n)
            n < 0x100 -> { out.write(0x81); out.write(n) }
            else -> { out.write(0x82); out.write(n shr 8); out.write(n and 0xFF) }
        }
        out.write(content)
        return out.toByteArray()
    }
}
