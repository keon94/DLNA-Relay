package com.dq.vpndlnarelay

import android.content.Context
import android.os.Handler
import android.os.Looper
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** UI-observable relay state. All writes are funnelled onto the main thread. */
object RelayState {
    var running by mutableStateOf(false)
        private set
    var status by mutableStateOf("Stopped")
        private set
    var discoveredPort by mutableIntStateOf(0)
        private set
    /** True while the relay is connected to the media server and serving it. */
    var serverConnected by mutableStateOf(false)
        private set
    val log = mutableStateListOf<String>()

    private val main = Handler(Looper.getMainLooper())
    private val clock = SimpleDateFormat("HH:mm:ss", Locale.US)

    fun setRunning(value: Boolean) = main.post { running = value }
    fun setStatus(value: String) = main.post { status = value }
    fun setDiscoveredPort(value: Int) = main.post { discoveredPort = value }
    fun setServerConnected(value: Boolean) = main.post { serverConnected = value }

    /** Called (on the main thread) when the Wi-Fi network or the trusted list changes. */
    @Volatile var networkListener: (() -> Unit)? = null
    fun networkChanged() = main.post { networkListener?.invoke() }

    /** Set by the open activity, to close itself when the relay is exited from the notification. */
    @Volatile var exitListener: (() -> Unit)? = null
    fun requestExit() = main.post { exitListener?.invoke() }

    fun log(message: String) {
        val line = "${clock.format(Date())}  $message"
        main.post {
            log.add(0, line)
            while (log.size > MAX_LOG_LINES) log.removeAt(log.lastIndex)
        }
    }

    private const val MAX_LOG_LINES = 200
}

object RelayPrefs {
    const val DEFAULT_HOST = "192.168.4.111"
    private const val FILE = "relay"
    private const val KEY_HOST = "host"
    private const val KEY_PORT = "port"
    const val KEY_PHONE_ONLY = "phone_only"
    private const val KEY_USE_URL = "use_url"
    private const val KEY_URL = "description_url"
    const val KEY_ALLOW_SELF_SIGNED = "allow_self_signed"
    const val KEY_SERVE_TLS = "serve_tls"
    private const val KEY_PIN_PREFIX = "pin:"
    const val KEY_IDLE_MINUTES = "idle_minutes"
    const val DEFAULT_IDLE_MINUTES = 5
    val IDLE_MINUTES_RANGE = 1..1440
    const val KEY_IDLE_CLIENT_MINUTES = "idle_client_minutes"
    const val DEFAULT_IDLE_CLIENT_MINUTES = 5
    val IDLE_CLIENT_MINUTES_RANGE = 0..1440
    const val KEY_MAX_CLIENTS = "max_clients"
    private const val KEY_SERVER_NAME = "server_name"
    const val DEFAULT_MAX_CLIENTS = 1
    val MAX_CLIENTS_RANGE = 1..5

    private fun prefs(context: Context) = context.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    /**
     * Calls [onChange] (on the main thread) with the key of each setting that changes. Keep the
     * returned listener to unregister it: SharedPreferences holds listeners weakly.
     */
    fun register(context: Context, onChange: (String) -> Unit) =
        android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, key -> key?.let(onChange) }
            .also { prefs(context).registerOnSharedPreferenceChangeListener(it) }

    fun unregister(context: Context, listener: android.content.SharedPreferences.OnSharedPreferenceChangeListener) =
        prefs(context).unregisterOnSharedPreferenceChangeListener(listener)

    fun host(context: Context): String = prefs(context).getString(KEY_HOST, DEFAULT_HOST) ?: DEFAULT_HOST
    fun port(context: Context): Int = prefs(context).getInt(KEY_PORT, 0)
    fun phoneOnly(context: Context): Boolean = prefs(context).getBoolean(KEY_PHONE_ONLY, false)
    fun useUrl(context: Context): Boolean = prefs(context).getBoolean(KEY_USE_URL, false)
    fun url(context: Context): String = prefs(context).getString(KEY_URL, "") ?: ""

    fun allowSelfSigned(context: Context): Boolean = prefs(context).getBoolean(KEY_ALLOW_SELF_SIGNED, false)

    /** The certificate fingerprint pinned for a self-signed HTTPS server at [authority] (host:port). */
    fun pin(context: Context, authority: String): String? = prefs(context).getString("$KEY_PIN_PREFIX$authority", null)

    fun savePin(context: Context, authority: String, fingerprint: String) {
        prefs(context).edit().putString("$KEY_PIN_PREFIX$authority", fingerprint).apply()
    }

    fun forgetPin(context: Context, authority: String) {
        prefs(context).edit().remove("$KEY_PIN_PREFIX$authority").apply()
    }

    /** Minutes without clients before the relay turns itself off. There is no "never", by design. */
    fun idleMinutes(context: Context): Int =
        prefs(context).getInt(KEY_IDLE_MINUTES, DEFAULT_IDLE_MINUTES).coerceIn(IDLE_MINUTES_RANGE)

    /** Minutes without activity before a client counts as gone and its connection is closed; 0 = never. */
    fun idleClientMinutes(context: Context): Int =
        prefs(context).getInt(KEY_IDLE_CLIENT_MINUTES, DEFAULT_IDLE_CLIENT_MINUTES).coerceIn(IDLE_CLIENT_MINUTES_RANGE)

    fun saveIdleClientMinutes(context: Context, minutes: Int) {
        prefs(context).edit().putInt(KEY_IDLE_CLIENT_MINUTES, minutes.coerceIn(IDLE_CLIENT_MINUTES_RANGE)).apply()
    }

    /** The media server name shown to devices; blank = the server's own name with " (VPN)". */
    fun serverName(context: Context): String = prefs(context).getString(KEY_SERVER_NAME, "") ?: ""

    fun saveServerName(context: Context, name: String) {
        prefs(context).edit().putString(KEY_SERVER_NAME, name.take(64)).apply()
    }

    /** Devices that may use the relay at the same time. */
    fun maxClients(context: Context): Int =
        prefs(context).getInt(KEY_MAX_CLIENTS, DEFAULT_MAX_CLIENTS).coerceIn(MAX_CLIENTS_RANGE)

    fun saveMaxClients(context: Context, value: Int) {
        prefs(context).edit().putInt(KEY_MAX_CLIENTS, value.coerceIn(MAX_CLIENTS_RANGE)).apply()
    }

    fun saveIdleMinutes(context: Context, minutes: Int) {
        prefs(context).edit().putInt(KEY_IDLE_MINUTES, minutes.coerceIn(IDLE_MINUTES_RANGE)).apply()
    }

    fun serveTls(context: Context): Boolean = prefs(context).getBoolean(KEY_SERVE_TLS, false)

    fun saveServeTls(context: Context, serveTls: Boolean) {
        prefs(context).edit().putBoolean(KEY_SERVE_TLS, serveTls).apply()
    }

    fun saveAllowSelfSigned(context: Context, allow: Boolean) {
        prefs(context).edit().putBoolean(KEY_ALLOW_SELF_SIGNED, allow).apply()
    }

    fun saveUrl(context: Context, useUrl: Boolean, url: String) {
        prefs(context).edit().putBoolean(KEY_USE_URL, useUrl).putString(KEY_URL, url).apply()
    }

    fun save(context: Context, host: String, port: Int) {
        prefs(context).edit().putString(KEY_HOST, host).putInt(KEY_PORT, port).apply()
    }

    fun savePhoneOnly(context: Context, phoneOnly: Boolean) {
        prefs(context).edit().putBoolean(KEY_PHONE_ONLY, phoneOnly).apply()
    }

    fun savePort(context: Context, port: Int) {
        prefs(context).edit().putInt(KEY_PORT, port).apply()
    }
}
