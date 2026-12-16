package com.dq.vpndlnarelay

import android.Manifest
import android.content.Context
import android.content.Intent
import android.location.LocationManager
import android.os.Bundle
import androidx.activity.compose.BackHandler
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.RadioButton
import androidx.compose.ui.semantics.Role
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.TextAutoSize
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.dq.vpndlnarelay.ui.theme.VPNDLNARelayTheme
import kotlinx.coroutines.delay
import kotlin.math.roundToInt
import kotlin.concurrent.thread

class MainActivity : ComponentActivity() {
    // A notification can ask for a page; the activity is singleTop, so it may arrive in onNewIntent.
    private var requestedScreen by mutableStateOf<String?>(null)

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        requestedScreen = intent.getStringExtra(EXTRA_SCREEN)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        requestedScreen = intent.getStringExtra(EXTRA_SCREEN)
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val exit = { finishAndRemoveTask() }
        RelayState.exitListener = exit
        lifecycle.addObserver(object : androidx.lifecycle.DefaultLifecycleObserver {
            override fun onDestroy(owner: androidx.lifecycle.LifecycleOwner) {
                if (RelayState.exitListener === exit) RelayState.exitListener = null
            }
        })
        setContent {
            VPNDLNARelayTheme {
                var screen by rememberSaveable { mutableStateOf(SCREEN_MAIN) }
                LaunchedEffect(requestedScreen) {
                    requestedScreen?.let { screen = it }
                    requestedScreen = null
                }
                BackHandler(enabled = screen != SCREEN_MAIN) { screen = SCREEN_MAIN }
                Scaffold(
                    modifier = Modifier.fillMaxSize(),
                    topBar = {
                        Column(Modifier.statusBarsPadding()) {
                            Text(
                                "VPN DLNA Relay",
                                style = MaterialTheme.typography.headlineSmall,
                                modifier = Modifier.padding(start = 16.dp, top = 12.dp, end = 16.dp, bottom = 4.dp),
                            )
                            val selected = TABS.indexOfFirst { it.first == screen }.coerceAtLeast(0)
                            TabRow(selectedTabIndex = selected) {
                                TABS.forEachIndexed { index, (id, label) ->
                                    Tab(selected = index == selected, onClick = { screen = id }, text = { TabLabel(label) })
                                }
                            }
                        }
                    },
                    bottomBar = { ConnectionBar() },
                ) { innerPadding ->
                    val content = Modifier.padding(innerPadding)
                    when (screen) {
                        SCREEN_TRUSTED -> TrustedNetworksScreen(content)
                        SCREEN_CLIENTS -> ClientsScreen(content)
                        SCREEN_SETTINGS -> SettingsScreen(content)
                        SCREEN_LOGS -> LogsScreen(content)
                        else -> RelayScreen(content)
                    }
                }
            }
        }
    }

    companion object {
        const val EXTRA_SCREEN = "screen"
        const val SCREEN_MAIN = "main"
        const val SCREEN_TRUSTED = "trusted"
        const val SCREEN_CLIENTS = "clients"
        const val SCREEN_SETTINGS = "settings"
        const val SCREEN_LOGS = "logs"
        private val TABS = listOf(
            SCREEN_MAIN to "Main",
            SCREEN_CLIENTS to "Clients",
            SCREEN_TRUSTED to "Networks",
            SCREEN_SETTINGS to "Settings",
            SCREEN_LOGS to "Logs",
        )
    }
}

@Composable
fun RelayScreen(modifier: Modifier = Modifier) {
    val context = LocalContext.current.applicationContext
    var host by remember { mutableStateOf(RelayPrefs.host(context)) }
    var port by remember { mutableStateOf(RelayPrefs.port(context).takeIf { it > 0 }?.toString().orEmpty()) }
    var scanning by remember { mutableStateOf(false) }
    // Set in Settings; this screen is recreated when coming back from there.
    val phoneOnly = remember { RelayPrefs.phoneOnly(context) }
    var useUrl by remember { mutableStateOf(RelayPrefs.useUrl(context)) }
    var url by remember { mutableStateOf(RelayPrefs.url(context)) }
    var serverName by remember { mutableStateOf(RelayPrefs.serverName(context)) }
    val parsedUrl = DescriptionUrl.parse(url)
    val urlValid = parsedUrl != null

    // Location is what lets Android reveal the Wi-Fi network's name and BSSID, for trusted networks.
    val permissions = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { granted ->
        // Android reveals the network only once location is allowed: read it again then.
        if (granted[Manifest.permission.ACCESS_FINE_LOCATION] == true) WifiWatcher.start(context, reread = true)
    }
    LaunchedEffect(Unit) {
        TrustedNetworks.load(context)
        WifiWatcher.start(context)
        permissions.launch(
            arrayOf(
                Manifest.permission.POST_NOTIFICATIONS,
                ACCESS_LOCAL_NETWORK,
                Manifest.permission.ACCESS_FINE_LOCATION,
                Manifest.permission.ACCESS_COARSE_LOCATION,
            )
        )
    }
    // The service finds the port on its own when the saved one stops working.
    LaunchedEffect(RelayState.discoveredPort) {
        if (RelayState.discoveredPort > 0) port = RelayState.discoveredPort.toString()
    }

    fun save() {
        RelayPrefs.save(context, host.trim(), port.trim().toIntOrNull() ?: 0)
        RelayPrefs.saveUrl(context, useUrl, url.trim())
    }

    Column(
        modifier.padding(16.dp).verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        WifiTrustRow(phoneOnly)
        Row(
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text("Use description URL", style = MaterialTheme.typography.bodyLarge)
                Text(
                    if (useUrl) "Connect to the server's description.xml URL directly"
                    else "Enter the server's IP; the port is found automatically",
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            Switch(
                checked = useUrl,
                onCheckedChange = {
                    useUrl = it
                    RelayPrefs.saveUrl(context, it, url.trim())
                },
            )
        }
        if (useUrl) {
            OutlinedTextField(
                value = url,
                onValueChange = { url = it },
                label = { Text("Description URL") },
                placeholder = { Text("http(s)://10.0.0.5:8200/rootDesc.xml") },
                isError = url.isNotBlank() && !urlValid,
                supportingText = if (url.isNotBlank() && !urlValid) {
                    { Text("Enter an http:// or https:// URL") }
                } else null,
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                modifier = Modifier.fillMaxWidth(),
            )
        } else {
            OutlinedTextField(
                value = host,
                onValueChange = { host = it },
                label = { Text("DLNA server IP") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                OutlinedTextField(
                    value = port,
                    onValueChange = { value -> port = value.filter { it.isDigit() }.take(5) },
                    label = { Text("Port") },
                    placeholder = { Text("auto") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    modifier = Modifier.weight(1f),
                )
                OutlinedButton(
                    enabled = !scanning && host.isNotBlank(),
                    onClick = {
                        scanning = true
                        val target = host.trim()
                        RelayState.log("Scanning $target…")
                        thread(name = "relay-scan") {
                            val result = PortScanner.scan(target) { RelayState.log(it) }
                            RelayState.log(
                                when {
                                    result.server != null -> "Found “${result.server.name}” on port ${result.server.port}"
                                    result.hostResponded -> "No DLNA server found on $target"
                                    else -> "$target is unreachable. Is the VPN connected?"
                                }
                            )
                            result.server?.let {
                                RelayPrefs.save(context, target, it.port)
                                RelayState.setDiscoveredPort(it.port)
                            }
                            scanning = false
                        }
                    },
                ) { Text(if (scanning) "Scanning…" else "Scan for port") }
            }
        }
        OutlinedTextField(
            value = serverName,
            onValueChange = {
                serverName = it.take(64)
                RelayPrefs.saveServerName(context, serverName)
            },
            label = { Text("Server name shown to devices") },
            placeholder = { Text("The server's name + (VPN)") },
            supportingText = {
                Text("Blank = the server's own name with \" (VPN)\". Applies at once; some TVs show a new name only after refreshing their server list.")
            },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Button(
                enabled = if (useUrl) urlValid else host.isNotBlank(),
                onClick = {
                    save()
                    RelayService.start(context)
                },
                modifier = Modifier.weight(1f),
            ) { Text(if (RelayState.running) "Restart" else "Start") }
            OutlinedButton(
                enabled = RelayState.running,
                onClick = { RelayService.stop(context) },
                modifier = Modifier.weight(1f),
            ) { Text("Stop") }
        }
        Text(RelayState.status, style = MaterialTheme.typography.titleMedium)
        Text("Details are in the Logs tab.", style = MaterialTheme.typography.bodySmall)
    }
}

/** What the relay has been doing, newest first. */
@Composable
fun LogsScreen(modifier: Modifier = Modifier) {
    Column(modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Row(
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                "Newest first · last ${RelayState.log.size} entries",
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.weight(1f),
            )
            OutlinedButton(enabled = RelayState.log.isNotEmpty(), onClick = { RelayState.log.clear() }) { Text("Clear") }
        }
        if (RelayState.log.isEmpty()) Text("Nothing logged yet.")
        LazyColumn(Modifier.fillMaxWidth().weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            items(RelayState.log) { line ->
                Text(line, style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace)
            }
        }
    }
}

/** A yellow "!" beside a trusted network that is open: anyone nearby can join it. */
@Composable
private fun OpenNetworkMark() {
    Box(
        Modifier.size(24.dp).background(Color(0xFFFFC107), CircleShape).semantics {
            contentDescription = "Open network: anyone nearby can join it"
        },
        contentAlignment = Alignment.Center,
    ) {
        Text("!", color = Color.Black, fontWeight = FontWeight.Bold, style = MaterialTheme.typography.titleMedium)
    }
}

/** The current Wi-Fi network, whether the relay may be shared on it, and a Trust / Untrust button. */
@Composable
private fun WifiTrustRow(phoneOnly: Boolean) {
    val context = LocalContext.current.applicationContext
    val network = WifiWatcher.current
    val trusted = network != null && TrustedNetworks.isTrusted(network)
    var confirmOpen by remember { mutableStateOf<WifiNetwork?>(null) }

    Row(
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (trusted && network!!.open) OpenNetworkMark()
        Column(Modifier.weight(1f)) {
            Text(
                when {
                    network != null -> "Wi-Fi: ${network.ssid}" + if (network.open) " (open)" else ""
                    WifiWatcher.onHiddenWifi -> "Wi-Fi: unknown network"
                    else -> "Not on Wi-Fi"
                },
                style = MaterialTheme.typography.bodyLarge,
            )
            Text(
                when {
                    phoneOnly -> "Sharing with apps on this phone only, so the network does not need to be trusted"
                    trusted -> "Trusted: devices on this network can use the relay"
                    network != null -> "Not trusted: the relay is blocked on this network"
                    WifiWatcher.onHiddenWifi && !locationEnabled(context) ->
                        "Turn on Location so the app can tell which Wi-Fi network this is"
                    WifiWatcher.onHiddenWifi -> "Allow location access so the app can tell which Wi-Fi network this is"
                    else -> "The relay is shared only on trusted Wi-Fi networks"
                },
                style = MaterialTheme.typography.bodySmall,
            )
        }
        if (network != null) {
            if (trusted) {
                OutlinedButton(onClick = { TrustedNetworks.remove(context, network.bssid) }) { Text("Untrust network") }
            } else {
                Button(
                    onClick = { if (network.open) confirmOpen = network else TrustedNetworks.trust(context, network) },
                ) { Text("Trust network") }
            }
        }
    }

    confirmOpen?.let { open ->
        AlertDialog(
            onDismissRequest = { confirmOpen = null },
            title = { Text("Trust an open network?") },
            text = {
                Text(
                    "“${open.ssid}” is an open Wi-Fi network: anyone nearby can join it. While the relay " +
                        "is on, they can browse and play your whole media library, and DLNA has no password."
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    TrustedNetworks.trust(context, open)
                    confirmOpen = null
                }) { Text("Continue") }
            },
            dismissButton = { TextButton(onClick = { confirmOpen = null }) { Text("Cancel") } },
        )
    }
}

/** Lists the trusted networks, each removable. */
@Composable
fun TrustedNetworksScreen(modifier: Modifier = Modifier) {
    val context = LocalContext.current.applicationContext
    LaunchedEffect(Unit) { TrustedNetworks.load(context) }
    val current = WifiWatcher.current?.bssid
    Column(modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(
            "The relay is only shared with other devices while the phone is on one of these Wi-Fi access " +
                "points. Everywhere else it refuses connections and does not answer discovery.",
            style = MaterialTheme.typography.bodySmall,
        )
        val entries = TrustedNetworks.entries.toList().sortedBy { it.second.ssid.lowercase() }
        if (entries.isEmpty()) {
            Text("No trusted networks yet. Use “Trust network” on the main screen while connected to one.")
        }
        LazyColumn(Modifier.fillMaxWidth().weight(1f), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            items(entries, key = { it.first }) { (bssid, entry) ->
                Row(
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (entry.open) OpenNetworkMark()
                    Column(Modifier.weight(1f)) {
                        Text(entry.ssid, style = MaterialTheme.typography.bodyLarge)
                        Text(
                            bssid + (if (entry.open) " · open network" else "") + if (bssid == current) " · connected" else "",
                            style = MaterialTheme.typography.bodySmall,
                            fontFamily = FontFamily.Monospace,
                        )
                    }
                    OutlinedButton(onClick = { TrustedNetworks.remove(context, bssid) }) { Text("Remove") }
                }
            }
        }
    }
}

/**
 * Always at the bottom: green while the relay is running and connected to the media server, with
 * how many clients are using it; red otherwise.
 */
@Composable
private fun ConnectionBar() {
    // Devices age out of "connected" over time, so recount now and then.
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(Unit) {
        while (true) {
            delay(5_000)
            now = System.currentTimeMillis()
        }
    }
    val connected = RelayState.running && RelayState.serverConnected
    // Read for recomposition: the list changes on every connection and every few seconds.
    ClientTracker.clients.size
    val count = ClientTracker.connectedCount(now)
    Box(
        Modifier.fillMaxWidth()
            .background(if (connected) Color(0xFF2E7D32) else Color(0xFFC62828))
            .navigationBarsPadding()
            .padding(horizontal = 16.dp, vertical = 12.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            if (connected) "Connected ($count client${if (count == 1) "" else "s"})" else "Not connected",
            color = Color.White,
            style = MaterialTheme.typography.titleMedium,
        )
    }
}

/**
 * Devices asking for approval and devices using the relay (each can be disconnected or blocked), or,
 * with Show blocked on, the blocked devices, most recently blocked first.
 */
@Composable
fun ClientsScreen(modifier: Modifier = Modifier) {
    val context = LocalContext.current.applicationContext
    LaunchedEffect(Unit) { BlockedClients.load(context) }
    var showBlocked by rememberSaveable { mutableStateOf(false) }
    // "Last active" is relative, so recompose now and then.
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(Unit) {
        while (true) {
            delay(5_000)
            now = System.currentTimeMillis()
        }
    }
    Column(modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text(
            "A new device must be approved before it can use the relay. Disconnect ends a device's " +
                "connections and it must be approved again; Block refuses it until you unblock it. Blocks are " +
                "by IP address, so a device that changes its address gets past one.",
            style = MaterialTheme.typography.bodySmall,
        )
        Row(
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                if (showBlocked) "Blocked devices (${BlockedClients.entries.size})" else "Active devices",
                style = MaterialTheme.typography.titleMedium,
                modifier = Modifier.weight(1f),
            )
            Text("Show blocked", style = MaterialTheme.typography.bodyMedium)
            Switch(checked = showBlocked, onCheckedChange = { showBlocked = it })
        }
        if (showBlocked) {
            if (BlockedClients.entries.isEmpty()) Text("No blocked devices.")
            LazyColumn(Modifier.fillMaxWidth().weight(1f), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                items(BlockedClients.entries, key = { it.ip }) { blocked ->
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text(blocked.name, style = MaterialTheme.typography.bodyLarge)
                            Text(
                                "${blocked.ip} · blocked ${ago(now - blocked.blockedAt)}",
                                style = MaterialTheme.typography.bodySmall,
                            )
                        }
                        OutlinedButton(onClick = { BlockedClients.unblock(blocked.ip) }) { Text("Unblock") }
                    }
                }
            }
        } else {
            if (!RelayState.running) Text("The relay is not running.")
            else if (ClientTracker.clients.isEmpty()) Text("No devices have connected yet.")
            LazyColumn(Modifier.fillMaxWidth().weight(1f), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                items(ClientTracker.clients, key = { it.ip }) { client ->
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(
                            client.name + if (client.thisPhone) " (this phone)" else "",
                            style = MaterialTheme.typography.bodyLarge,
                        )
                        Text(
                            listOf(
                                client.ip,
                                when {
                                    client.status == ClientTracker.Status.PENDING -> "wants to connect"
                                    client.status == ClientTracker.Status.DENIED -> "denied"
                                    client.connections > 0 ->
                                        "active · ${client.connections} connection" + if (client.connections > 1) "s" else ""
                                    else -> "last active ${ago(now - client.lastSeen)}"
                                },
                                formatBytes(client.bytes),
                            ).joinToString(" · "),
                            style = MaterialTheme.typography.bodySmall,
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            if (client.status == ClientTracker.Status.APPROVED) {
                                OutlinedButton(onClick = { ClientTracker.disconnect(client.ip) }) { Text("Disconnect") }
                            } else {
                                Button(onClick = { ClientTracker.approve(client.ip) }) { Text("Approve") }
                                if (client.status == ClientTracker.Status.PENDING) {
                                    OutlinedButton(onClick = { ClientTracker.deny(client.ip) }) { Text("Deny") }
                                }
                            }
                            if (!client.thisPhone) {
                                OutlinedButton(onClick = { ClientTracker.block(client.ip) }) { Text("Block") }
                            }
                        }
                    }
                }
            }
        }
    }
}

/** A tab title kept on one line: the font shrinks if the label would not fit. */
@Composable
private fun TabLabel(label: String) {
    BasicText(
        label,
        maxLines = 1,
        style = MaterialTheme.typography.labelLarge.copy(color = LocalContentColor.current),
        autoSize = TextAutoSize.StepBased(minFontSize = 9.sp, maxFontSize = 14.sp),
    )
}

/** App settings. Changes are saved, and a running relay reacts to them at once. */
@Composable
fun SettingsScreen(modifier: Modifier = Modifier) {
    val context = LocalContext.current.applicationContext
    var idleMinutes by remember { mutableStateOf(RelayPrefs.idleMinutes(context).toString()) }
    var maxClients by remember { mutableIntStateOf(RelayPrefs.maxClients(context)) }
    var idleClientMinutes by remember { mutableStateOf(RelayPrefs.idleClientMinutes(context).toString()) }
    var phoneOnly by remember { mutableStateOf(RelayPrefs.phoneOnly(context)) }
    var serveTls by remember { mutableStateOf(RelayPrefs.serveTls(context)) }
    var allowSelfSigned by remember { mutableStateOf(RelayPrefs.allowSelfSigned(context)) }
    Column(modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Column(
            Modifier.weight(1f).verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            // The server connection: applies whoever the relay is shared with.
            Text("Media server", style = MaterialTheme.typography.titleMedium)
            SwitchRow(
                title = "Allow self-signed server certificate",
                detail = (if (allowSelfSigned) "The first certificate an https:// server shows is trusted; a different one later is refused."
                else "An https:// server's certificate must be trusted by this phone.") +
                    " Applies to https:// description URLs.",
                checked = allowSelfSigned,
            ) {
                allowSelfSigned = it
                RelayPrefs.saveAllowSelfSigned(context, it)
            }
            val savedUrl = DescriptionUrl.parse(RelayPrefs.url(context))?.takeIf { it.https }
            if (allowSelfSigned && savedUrl != null) {
                OutlinedButton(
                    onClick = {
                        val authority = "${savedUrl.host}:${savedUrl.port}"
                        RelayPrefs.forgetPin(context, authority)
                        RelayState.log("Forgot the saved certificate of $authority; the next one it shows will be trusted")
                        if (RelayState.running) RelayService.start(context)
                    },
                ) { Text("Forget saved certificate of ${savedUrl.host}") }
            }

            Text("Share with", style = MaterialTheme.typography.titleMedium)
            ChoiceRow(
                selected = !phoneOnly,
                title = "Devices on trusted Wi-Fi",
                detail = "TVs and players on the same Wi-Fi find the relay and play through it, once you approve them.",
            ) {
                phoneOnly = false
                RelayPrefs.savePhoneOnly(context, false)
            }
            ChoiceRow(
                selected = phoneOnly,
                title = "Apps on this phone only",
                detail = "For watching on the phone itself, in apps like VLC, Kodi or BubbleUPnP. The relay is " +
                    "reachable only from inside the phone (127.0.0.1), on any network, and no other device can " +
                    "see or reach it, so the options below do not apply.",
            ) {
                phoneOnly = true
                RelayPrefs.savePhoneOnly(context, true)
            }

            if (!phoneOnly) {
                Text("HTTPS", style = MaterialTheme.typography.titleMedium)
                SwitchRow(
                    title = "Serve HTTPS to clients",
                    detail = if (serveTls) "Clients must accept the relay's self-signed certificate. Many TVs do not support HTTPS."
                    else "Clients connect over plain HTTP, like any DLNA server.",
                    checked = serveTls,
                ) {
                    serveTls = it
                    RelayPrefs.saveServeTls(context, it)
                }

                Text("Limits", style = MaterialTheme.typography.titleMedium)
                val idleValid = idleMinutes.toIntOrNull()?.let { it in RelayPrefs.IDLE_MINUTES_RANGE } == true
                OutlinedTextField(
                    value = idleMinutes,
                    onValueChange = { value ->
                        idleMinutes = value.filter { it.isDigit() }.take(4)
                        idleMinutes.toIntOrNull()?.takeIf { it in RelayPrefs.IDLE_MINUTES_RANGE }
                            ?.let { RelayPrefs.saveIdleMinutes(context, it) }
                    },
                    label = { Text("Turn off after (minutes without clients)") },
                    placeholder = { Text("${RelayPrefs.DEFAULT_IDLE_MINUTES}") },
                    isError = !idleValid,
                    supportingText = {
                        Text(
                            if (!idleValid) "Enter ${RelayPrefs.IDLE_MINUTES_RANGE.first} to ${RelayPrefs.IDLE_MINUTES_RANGE.last} minutes"
                            else "So the relay is never left on by accident: once no client is connected, after " +
                                "this long it stops completely, and you get a notification. It stays off until " +
                                "you tap Start. Default ${RelayPrefs.DEFAULT_IDLE_MINUTES}."
                        )
                    },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    modifier = Modifier.fillMaxWidth(),
                )
                val clientIdleValid = idleClientMinutes.toIntOrNull()?.let { it in RelayPrefs.IDLE_CLIENT_MINUTES_RANGE } == true
                OutlinedTextField(
                    value = idleClientMinutes,
                    onValueChange = { value ->
                        idleClientMinutes = value.filter { it.isDigit() }.take(4)
                        idleClientMinutes.toIntOrNull()?.takeIf { it in RelayPrefs.IDLE_CLIENT_MINUTES_RANGE }
                            ?.let { RelayPrefs.saveIdleClientMinutes(context, it) }
                    },
                    label = { Text("Idle client timeout (minutes)") },
                    placeholder = { Text("${RelayPrefs.DEFAULT_IDLE_CLIENT_MINUTES}") },
                    isError = !clientIdleValid,
                    supportingText = {
                        Text(
                            if (!clientIdleValid) "Enter 0 to ${RelayPrefs.IDLE_CLIENT_MINUTES_RANGE.last} minutes"
                            else "A client with no activity (requests or data) for this long stops counting as " +
                                "connected, and an open connection it holds is closed. 0 = no timeout. " +
                                "Default ${RelayPrefs.DEFAULT_IDLE_CLIENT_MINUTES}."
                        )
                    },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    modifier = Modifier.fillMaxWidth(),
                )
                Text("Max concurrent clients: $maxClients", style = MaterialTheme.typography.bodyLarge)
                Slider(
                    value = maxClients.toFloat(),
                    onValueChange = { value ->
                        val clamped = value.roundToInt().coerceIn(RelayPrefs.MAX_CLIENTS_RANGE)
                        if (clamped != maxClients) {
                            maxClients = clamped
                            RelayPrefs.saveMaxClients(context, clamped)
                        }
                    },
                    valueRange = RelayPrefs.MAX_CLIENTS_RANGE.first.toFloat()..RelayPrefs.MAX_CLIENTS_RANGE.last.toFloat(),
                    steps = RelayPrefs.MAX_CLIENTS_RANGE.last - RelayPrefs.MAX_CLIENTS_RANGE.first - 1,
                )
                Text(
                    "How many devices may use the relay at the same time. A device counts while it is a connected " +
                        "client (see Idle client timeout); others are refused until one frees up. Lowering it " +
                        "disconnects the most recently approved ones. Default ${RelayPrefs.DEFAULT_MAX_CLIENTS}.",
                    style = MaterialTheme.typography.bodySmall,
                )
            }

            Text("About", style = MaterialTheme.typography.titleMedium)
            Text(appInfo(context), style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace)
        }
    }
}

/** Version and signing key, to check which build is installed and that updates will apply. */
private fun appInfo(context: Context): String {
    val info = context.packageManager.getPackageInfo(
        context.packageName,
        android.content.pm.PackageManager.PackageInfoFlags.of(android.content.pm.PackageManager.GET_SIGNING_CERTIFICATES.toLong()),
    )
    val signer = info.signingInfo?.apkContentsSigners?.firstOrNull()?.toByteArray()
    val fingerprint = signer?.let {
        java.security.MessageDigest.getInstance("SHA-256").digest(it).joinToString(":") { b -> "%02X".format(b) }
    } ?: "unknown"
    return "Version ${info.versionName} (build ${info.longVersionCode})\nSigning key SHA-256:\n$fingerprint"
}

@Composable
private fun SwitchRow(title: String, detail: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyLarge)
            Text(detail, style = MaterialTheme.typography.bodySmall)
        }
        Switch(checked = checked, onCheckedChange = onChange)
    }
}

@Composable
private fun ChoiceRow(selected: Boolean, title: String, detail: String, onSelect: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().selectable(selected = selected, role = Role.RadioButton, onClick = onSelect),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RadioButton(selected = selected, onClick = null)
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyLarge)
            Text(detail, style = MaterialTheme.typography.bodySmall)
        }
    }
}

private fun ago(ms: Long): String {
    val s = (ms / 1000).coerceAtLeast(0)
    return when {
        s < 60 -> "just now"
        s < 3600 -> "${s / 60} min ago"
        else -> "${s / 3600} h ago"
    }
}

private fun formatBytes(bytes: Long): String = when {
    bytes >= 1L shl 30 -> "%.1f GB".format(bytes / (1L shl 30).toDouble())
    bytes >= 1L shl 20 -> "%.1f MB".format(bytes / (1L shl 20).toDouble())
    bytes >= 1L shl 10 -> "%.0f KB".format(bytes / (1L shl 10).toDouble())
    else -> "$bytes B"
}

private fun locationEnabled(context: Context) =
    context.getSystemService(LocationManager::class.java)?.isLocationEnabled == true

private const val ACCESS_LOCAL_NETWORK = "android.permission.ACCESS_LOCAL_NETWORK"
