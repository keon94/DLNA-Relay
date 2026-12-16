package com.dq.vpndlnarelay

import java.io.IOException
import java.net.DatagramPacket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.MulticastSocket
import java.net.SocketAddress
import java.net.SocketTimeoutException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import kotlin.concurrent.thread

/**
 * Advertises the relay as a UPnP MediaServer on every local (non-VPN, non-cellular) interface and
 * answers M-SEARCH probes, pointing clients at the HTTP relay.
 *
 * In phone-only mode it answers only probes sent by apps on this device, points them at loopback,
 * and sends announcements with a TTL of 0 so they never leave the device.
 */
class SsdpResponder(
    private val uuid: String,
    private val httpPort: Int,
    private val descriptionPath: String,
    private val scheme: String,
    private val phoneOnly: Boolean,
    private val log: (String) -> Unit,
    private val onAddressesChanged: (List<String>) -> Unit,
) {
    private val group = InetAddress.getByName(GROUP)
    private val groupSocketAddress = InetSocketAddress(group, PORT)
    private val socket = MulticastSocket(null as SocketAddress?)
    private var lans: List<LanInterfaces.Lan> = emptyList()
    @Volatile private var running = false
    private var worker: Thread? = null

    private val targets = listOf(
        "upnp:rootdevice",
        "uuid:$uuid",
        "urn:schemas-upnp-org:device:MediaServer:1",
        "urn:schemas-upnp-org:service:ContentDirectory:1",
        "urn:schemas-upnp-org:service:ConnectionManager:1",
        "urn:microsoft.com:service:X_MS_MediaReceiverRegistrar:1",
    )

    fun start() {
        socket.reuseAddress = true
        socket.bind(InetSocketAddress(PORT))
        socket.soTimeout = 1000
        running = true
        worker = thread(name = "relay-ssdp") { loop() }
    }

    fun stop() {
        running = false
        try {
            worker?.join(3000)
            notifyAll("ssdp:byebye")
        } catch (_: IOException) {
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
        socket.close()
    }

    private fun loop() {
        val packet = DatagramPacket(ByteArray(2048), 2048)
        var lastRefresh = 0L
        var lastAlive = 0L
        var wasAllowed = false
        while (running) {
            val now = System.nanoTime() / 1_000_000
            try {
                if (now - lastRefresh >= REFRESH_MS) {
                    lastRefresh = now
                    if (refreshInterfaces()) lastAlive = 0
                }
                // Announce straight away when the network becomes trusted, and never while it isn't.
                val allowed = lans.any { sharingAllowed(it) }
                if (allowed && !wasAllowed) lastAlive = 0
                wasAllowed = allowed
                if (allowed && now - lastAlive >= ALIVE_MS) {
                    lastAlive = now
                    notifyAll("ssdp:alive")
                }
                packet.length = packet.data.size
                socket.receive(packet)
                answer(packet)
            } catch (e: SocketTimeoutException) {
                // Poll tick.
            } catch (e: IOException) {
                if (running) log("SSDP error: ${e.message}")
            }
        }
    }

    /** Re-reads the interface list; returns true when it changed. */
    private fun refreshInterfaces(): Boolean {
        val current = LanInterfaces.current()
        val before = lans.map { "${it.nif.name}/${it.address.hostAddress}" }
        val after = current.map { "${it.nif.name}/${it.address.hostAddress}" }
        if (before == after) return false
        for (lan in lans) {
            try {
                socket.leaveGroup(groupSocketAddress, lan.nif)
            } catch (_: IOException) {
            }
        }
        lans = current.filter { lan ->
            try {
                socket.joinGroup(groupSocketAddress, lan.nif)
                true
            } catch (e: IOException) {
                log("Cannot join SSDP group on ${lan.nif.name}: ${e.message}")
                false
            }
        }
        log(if (lans.isEmpty()) "No Wi-Fi network to share on" else "Sharing on ${after.joinToString()}")
        onAddressesChanged(lans.map { "${it.address.hostAddress}" })
        return true
    }

    private fun answer(packet: DatagramPacket) {
        val lines = String(packet.data, 0, packet.length, Charsets.ISO_8859_1).split("\r\n")
        if (!lines[0].startsWith("M-SEARCH")) return
        val st = lines.firstOrNull { it.startsWith("ST:", ignoreCase = true) }?.substringAfter(':')?.trim() ?: return
        val location = locationFor(packet.address) ?: return
        val matches = if (st == "ssdp:all") targets else targets.filter { it == st }
        for (target in matches) {
            val reply = "HTTP/1.1 200 OK\r\n" +
                "CACHE-CONTROL: max-age=$MAX_AGE\r\n" +
                "DATE: ${httpDate()}\r\n" +
                "EXT:\r\n" +
                "LOCATION: $location\r\n" +
                "SERVER: $SERVER\r\n" +
                "ST: $target\r\n" +
                "USN: ${usn(target)}\r\n\r\n"
            val bytes = reply.toByteArray(Charsets.ISO_8859_1)
            socket.send(DatagramPacket(bytes, bytes.size, packet.socketAddress))
        }
    }

    private fun notifyAll(nts: String) {
        for (lan in lans) {
            // Announce only on interfaces that may be served (byebye goes out everywhere).
            if (nts == "ssdp:alive" && !sharingAllowed(lan)) continue
            val location = location(advertisedHost(lan))
            MulticastSocket().use { out ->
                out.networkInterface = lan.nif
                out.timeToLive = if (phoneOnly) 0 else 2
                for (target in targets) {
                    val message = "NOTIFY * HTTP/1.1\r\n" +
                        "HOST: $GROUP:$PORT\r\n" +
                        "CACHE-CONTROL: max-age=$MAX_AGE\r\n" +
                        "LOCATION: $location\r\n" +
                        "NT: $target\r\n" +
                        "NTS: $nts\r\n" +
                        "SERVER: $SERVER\r\n" +
                        "USN: ${usn(target)}\r\n\r\n"
                    val bytes = message.toByteArray(Charsets.ISO_8859_1)
                    out.send(DatagramPacket(bytes, bytes.size, groupSocketAddress))
                }
            }
        }
    }

    /** Phone-only mode never leaves the phone; otherwise [lan] must be the trusted Wi-Fi network. */
    private fun sharingAllowed(lan: LanInterfaces.Lan) = phoneOnly || TrustedNetworks.allowsLan(lan.nif.name)

    /** Where to tell [peer] the relay is, or null when [peer] must not be answered at all. */
    private fun locationFor(peer: InetAddress): String? =
        if (phoneOnly) {
            // Apps on the phone probe from one of its own addresses, never from another device.
            if (LanInterfaces.isOwnAddress(peer)) location(LanInterfaces.LOOPBACK) else null
        } else {
            lans.firstOrNull { it.contains(peer) }?.takeIf { sharingAllowed(it) }?.let { location(advertisedHost(it)) }
        }

    private fun advertisedHost(lan: LanInterfaces.Lan) =
        if (phoneOnly) LanInterfaces.LOOPBACK else "${lan.address.hostAddress}"

    private fun location(host: String) = "$scheme://$host:$httpPort$descriptionPath"

    private fun usn(target: String) = if (target.startsWith("uuid:")) target else "uuid:$uuid::$target"

    private fun httpDate(): String =
        SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss 'GMT'", Locale.US)
            .apply { timeZone = TimeZone.getTimeZone("GMT") }
            .format(Date())

    companion object {
        private const val GROUP = "239.255.255.250"
        private const val PORT = 1900
        private const val MAX_AGE = 1800
        private const val REFRESH_MS = 5_000L
        private const val ALIVE_MS = 60_000L
        private const val SERVER = "Android/1.0 UPnP/1.0 DLNADOC/1.50 VPNDLNARelay/1.0"
    }
}
