# VPN DLNA Relay

An Android app that makes a DLNA media server on a remote network (reached through a VPN on the
phone) show up as a local DLNA server on whatever Wi-Fi the phone is connected to.

TVs and media players on the Wi-Fi discover the phone as a media server. Browsing and playback go
through the phone, which forwards everything to the real server over its VPN.

Built and tested against Kodi's built-in UPnP/DLNA server (OSMC, Kodi 21).

## How it works

DLNA discovery (SSDP) is multicast and does not cross a VPN, and the server's responses contain
absolute URLs that only work on its own network. The app bridges both:

- **Discovery** – joins the SSDP multicast group on the phone's local interfaces, answers
  `M-SEARCH` probes and sends periodic `NOTIFY` announcements that point at the phone.
- **HTTP reverse proxy** – listens on port 49200 and forwards requests to the real server over
  TCP. XML responses (device description, browse results) are rewritten so every URL points back
  at the phone; media and artwork are streamed through unchanged, including range requests.
- **Port detection** – the VPN side cannot use SSDP, so the app finds the server by scanning TCP
  ports for a MediaServer device description. Kodi's range (1024–2047) is tried first. The port is
  remembered and only rescanned when it stops answering.
- **Background** – runs as a foreground service with a persistent notification and holds wake and
  multicast locks so it keeps working with the screen off. There is no Wi-Fi lock: on Android 14+
  the high-perf lock is turned into a low-latency lock, which only applies while the app is on
  screen.

The relay advertises its own device ID and appends " (VPN)" to the server name, so it does not
clash with the real server when both are visible. To show another name, set **Server name shown to devices** on the **Main** tab; devices pick it up the next time they read the server's details (some cache
names until their server list is refreshed).

## Usage

The app has five tabs: **Main** (Wi-Fi trust, server, the name shown to devices, start/stop and
status), **Clients**, **Networks** (trusted Wi-Fi networks), **Settings** and **Logs** (what the
relay has been doing, newest first, with **Clear**).

1. Connect the phone's VPN so the media server's IP is reachable.
2. On the Wi-Fi you want to share on, tap **Trust network** (see below).
3. Enter the server's IP. Leave the port blank to auto-detect, or tap **Scan for port**.
4. Tap **Start**. The status line shows the address the relay is shared at.
5. Tap **Stop** in the app or in the notification to turn it off.

### Trusted networks

The relay is only shared on Wi-Fi networks you have trusted. On any other network it refuses every
connection and does not answer or send discovery messages, so joining a café's Wi-Fi with the relay
on does not expose your library. The log says when sharing is blocked and why.

- **Trust network** on the main screen trusts the Wi-Fi the phone is on. For an open network (no
  password, including "Enhanced Open"), it first warns that anyone nearby could use the relay.
- Once trusted, the button becomes **Untrust network**, which removes it again.
- The **Networks** tab lists every trusted network, each with a **Remove** button.
- Networks are trusted per access point (BSSID), so a network with several access points, or a
  mesh, needs each one trusted while connected to it. The network's name and security type are
  saved with it and must match too, so a rogue access point copying a trusted BSSID is refused.
- Trust covers the Wi-Fi only: devices on the phone's hotspot, USB tethering or Ethernet are never
  served on the strength of the Wi-Fi being trusted.
- **Share with: Apps on this phone only** (Settings) never leaves the phone, so it works on any
  network.
- Trusted open networks carry a yellow **!** on the Main and Networks tabs.
- When the network stops being trusted (you untrust it, or the phone moves to another network or
  access point), new requests are refused at once, and if it is still untrusted 15 seconds later
  every client is disconnected. The grace period rides out the moments when Android briefly hides
  the network's name or BSSID, which would otherwise look like an untrusted network. Changes of
  network are written to the **Logs** tab.

Android only tells apps which Wi-Fi network they are on when they have the location permission and
Location is turned on, so the app asks for it. While the relay runs, it also runs as a location
foreground service so Android keeps telling it with the screen off. The app never reads your
location.

### Description URL

If you already know the server's device description URL (the `LOCATION` it advertises over SSDP,
e.g. `http://10.0.0.5:8200/rootDesc.xml`), turn on **Use description URL** and paste it instead of
an IP and port. The relay connects to exactly that host, port and path, so no port scan is needed
and servers that don't use Kodi's `/DeviceDescription.xml` path work too.

Both `http://` and `https://` URLs work. With `https://` the phone talks TLS to the server, and the
server's certificate must be trusted by the phone. Most home servers use a self-signed
certificate; for those, turn on **Allow self-signed server certificate** in **Settings**. The relay then trusts the
certificate the server shows the first time (its SHA-256 fingerprint is written to the log) and
refuses to connect if a different one ever appears, so nobody can later impersonate the server.
If the server's certificate changed on purpose, tap **Forget saved certificate** to trust the new
one.

### HTTPS to clients

Clients on the Wi-Fi talk plain HTTP to the relay by default, as with any DLNA server. Turn on
**Serve HTTPS to clients** in **Settings** to have the relay serve HTTPS instead; it advertises an `https://`
location over SSDP and rewrites the server's links to `https://`. This works whether the server
itself is reached over HTTP or HTTPS.

The relay uses its own self-signed certificate (`CN=VPN DLNA Relay`), made once and kept, so
clients have to accept it. It can't reuse the server's certificate, since the phone never has the
server's private key. Many TVs and DLNA players don't support HTTPS at all, so leave this off unless
your clients do.

### Share with: apps on this phone only

By default the relay is shared with devices on the trusted Wi-Fi: TVs and players find it and play
through it. In **Settings → Share with**, choose **Apps on this phone only** to serve the library
to media apps on the phone itself (VLC, Kodi, BubbleUPnP…) instead, for watching on the phone.
Changing it while the relay runs restarts the relay. In this mode the HTTPS, approval, client
limit, idle timeout and automatic turn-off options are hidden and do not apply, since nothing
outside the phone can reach the relay.

- The relay listens on `127.0.0.1` only, so no other device can connect to it, whatever network
  the phone is on.
- SSDP answers only probes that came from one of the phone's own addresses, and points them at
  `127.0.0.1`. Announcements go out with a TTL of 0, so they never leave the phone.

Playback does not depend on discovery. The relay is always reachable at the address in the status
line, `http://127.0.0.1:49200/DeviceDescription.xml`, which any app that can add a server by URL
can use. Being *found* automatically does need the phone to be on a Wi-Fi network: Android only
lets an app send the SSDP probe over a real network interface, so with no Wi-Fi the app's probe
never leaves it and nothing discovers the relay on its own.

### Clients

The bar at the bottom of the app is green, **Connected (N clients)**, while the relay is running
and connected to the media server, and red, **Not connected**, otherwise. The notification shows
the same count.

**What counts as a connected client.** Activity is what counts: the device making a request, or the
relay sending it data. A client is connected while it has had activity within the **Idle client
timeout** (Settings, default 5 minutes). An open connection on its own is not enough: if a device
holds a connection but nothing moves for the whole timeout (a player paused mid-video, say), the
relay closes that connection and the device stops counting. It is not blocked; its next request is
activity again. Players hold no connection open while you browse, so a device browsing within the
timeout counts too. With the timeout set to 0 nobody is cut off, and a device counts while it has a
connection open or for 2 minutes after a request.

**Approval.** A device must be approved before it can use the relay. When a new one makes a
request, you get a notification, "*device* wants to connect to the DLNA relay", with **Approve**,
**Deny** and **Block**; the **Clients** tab shows the same buttons. Its request waits up to 30
seconds for your answer and is refused otherwise. Approval lasts until the device is disconnected
or the relay stops. A denied device is not asked about again for a minute. If every client place
is taken, a new device is refused without asking. Apps on the phone itself need no approval.

The **Clients** tab lists the devices that used the relay since it started: their name (from the
player's User-Agent, or the network's hostname), IP address, whether they are streaming now or when
they were last active, and how much they downloaded. **Disconnect** ends a device's connections and
takes back its approval, so it must be approved again. **Block** refuses it outright. Turn on
**Show blocked** to switch the list to the blocked devices, most recently blocked first; they stay
blocked, across restarts, until you tap **Unblock**. Android does not give apps other devices' MAC addresses, so blocks are by
IP address and a device that changes its address gets past one; to keep everyone out, untrust the
network.

Only one device can use the relay at a time by default; raise it to up to 5 with **Max concurrent
clients** in **Settings**. Every connected client (as defined above) takes a place; other devices
are refused until one frees up, and blocked devices do not count. Lowering the limit while the
relay runs disconnects the most recently approved devices beyond it.

**Settings apply at once.** A running relay reacts to changes straight away: a lower client limit
or a shorter idle client timeout disconnects the clients now beyond it, and changing who the relay
is shared with, HTTPS to clients or the server certificate option restarts the relay. Untrusting
the current network disconnects every client (after 15 seconds; see Trusted networks).

### Automatic turn-off

This is a safety feature, so the relay is never left on by accident. Once no client is connected,
after 5 minutes (1 to 1440 in **Settings → Turn off after**; there is no "never") the relay shuts down
completely: it stops serving, refuses every connection and stops all discovery. You get a
notification saying so. It stays off until you open the app and tap **Start**; nothing turns it
back on by itself, not even a device trying to connect.

The relay is never idle while at least one client is connected; the countdown only starts once
none is. With both timeouts at their defaults, the last client stops counting 5 minutes after its
last activity and the relay turns off 5 minutes after that, about 10 minutes in all. The countdown also starts when the relay starts, so it
turns off if nobody connects at all. Blocked devices never count.

### Notification

While the relay runs it stays in the notification area. The notification shows the relay's status,
how many clients are connected, and whether the current Wi-Fi is trusted, and its **Exit** button stops the relay and closes the app.

If the system stops the app in the background, set its battery usage to "Unrestricted".

## Diagnosing buffering

The relay passes media straight through without buffering; smooth playback relies on the client's
own buffer, which sits after every link in the chain. When a stream of 16 MB or more ends, the log
shows one line of timings, for example:

```
Stream 647.2 MB in 1m 14s · avg 69.1 Mbps · waiting on server 21% · waiting on client 78% · no server stalls · first byte 38 ms
```

- **avg** – the rate the client pulled data. Once its buffer is full this is close to the video's
  bitrate.
- **waiting on server** – share of the stream spent waiting for data from the server over the VPN.
  If this is high while the client buffers, the VPN or server is too slow.
- **waiting on client** – share spent handing data to the client. High is normal once the client's
  buffer is full. If it is high while the client buffers, the Wi-Fi between the phone and the client
  is the problem.
- **server stalls** – reads from the server that blocked for a second or more.
- **first byte** – time to connect to the server and receive the response head. It applies to
  every seek, because each request opens a new connection.

The counters are updated a few times per 64 KB chunk and nothing runs on a timer, so measuring
adds no wakeups. A Wi-Fi drop on the phone shows up as "No Wi-Fi network to share on" in the log.

## Security

- The relay turns itself off after a few minutes without clients (see **Automatic turn-off**), and
  only one device can use it at a time unless you allow more.
- **There is no authentication.** DLNA has none, so anyone on the same Wi-Fi can browse and play
  the library while the relay is on. That is why it is only shared on trusted networks; on any
  other network, share with **Apps on this phone only**.
- The relay only serves peers on the same subnet as one of the phone's local interfaces.
  Connections arriving over cellular or the VPN are dropped, and SSDP probes from outside the
  local subnet are ignored.
- The proxy only ever connects to the configured server IP and port.
- Event subscriptions (`SUBSCRIBE`) are acknowledged locally and never forwarded.
- Traffic between Wi-Fi clients and the phone is plain HTTP, as with any DLNA server, unless
  **Serve HTTPS to clients** is on.

## Limitations

- With a full-tunnel VPN (one that routes all traffic), Android may send the discovery replies
  into the tunnel instead of to the Wi-Fi client. Split-tunnel VPNs work.
- If the Wi-Fi network uses the same subnet as the remote server's network, routing is ambiguous.
- Port detection expects the device description at `/DeviceDescription.xml` (Kodi / Platinum
  UPnP). For other servers, use **Use description URL** instead.
- No server-side change-event notifications; clients see new content when they browse again.

## Building

GitHub Actions builds a debug APK and runs the unit tests on every push to `main` and on pull
requests. Each successful build of `main` is published as a release on the **Releases** page, with
the version bumped automatically from the newest `vX.Y` or `vX.Y.Z` tag (v1.1, v1.2, …). To pick
the version yourself, run the **Build APK** workflow by hand on `main` and enter it (e.g. `1.4.1`).
To start a new major version, tag the commit `v2.0` by hand; later builds continue from v2.1.

CI signs every build with one permanent key, kept in the repository's Actions secrets
(`SIGNING_KEYSTORE_BASE64`, `SIGNING_STORE_PASSWORD`, `SIGNING_KEY_ALIAS`), so a new release installs
as an update over the previous one. Keep a backup of that keystore: if it is lost, the next build
cannot update installed copies and everyone has to uninstall and reinstall. Releases before v1.5.2
were signed with throwaway keys, so moving from one of those needs one last reinstall. CI refuses to publish a
release that is not signed with the permanent key (SHA-256 `2A:07:81:E8:…:FC:BA:68:17`). The app
shows its version, build number and signing key under **Settings → About**.

To build locally:

```
./gradlew assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

Requires Android 13 or newer (minSdk 33, targetSdk 37). On Android 17 the app asks for the
local-network and notification permissions on first launch.
