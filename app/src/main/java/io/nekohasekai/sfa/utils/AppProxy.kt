package io.nekohasekai.sfa.utils

import android.util.Log
import io.nekohasekai.sfa.bg.BoxService
import io.nekohasekai.sfa.constant.Status
import io.nekohasekai.sfa.database.Settings
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.security.SecureRandom

/**
 * The app's own requests (update checks, profile fetches while connected) used to leave the
 * device with the app excluded from its own tunnel — by design, so the transport cannot loop —
 * which meant they bypassed the VPN entirely and were resolved by the system DNS.
 *
 * This object owns the loopback SOCKS listener that the generated config exposes back into
 * the tunnel. Port and credentials rotate on every start/reload, and the descriptor is not
 * handed to [HTTPClient] until the native listener is actually ready. This closes both the
 * direct-fallback window and the local port-squatting window between old and new listeners.
 */
object AppProxy {
    data class Descriptor(val port: Int, val username: String, val password: String)

    private const val TAG = "AppProxy"
    private const val PORT_RANGE_START = 20_000
    private const val PORT_RANGE_END = 60_000

    private val random = SecureRandom()

    @Volatile
    private var ready = false

    @Volatile
    private var reloading = false

    /** Allocates a descriptor once. Safe to call from any thread, any number of times. */
    fun ensure() {
        if (descriptor() != null) return
        synchronized(this) {
            allocateLocked()
        }
    }

    /** Rotates port and credentials before a new core instance is generated. */
    fun rotate(): Descriptor = synchronized(this) {
        Settings.tarnAppProxyPort = 0
        Settings.tarnAppProxyUser = ""
        Settings.tarnAppProxyPassword = ""
        ready = false
        allocateLocked()
        descriptorOrNull() ?: error("no free loopback port for the app proxy")
    }

    /** The endpoint to inject into generated configs, or null before [ensure]/[rotate]. */
    fun descriptor(): Descriptor? = synchronized(this) { descriptorOrNull() }

    fun markReady() = synchronized(this) {
        ready = descriptorOrNull() != null
    }

    fun markNotReady() = synchronized(this) {
        ready = false
    }

    fun beginReload() = synchronized(this) {
        reloading = true
        ready = false
    }

    fun endReload() = synchronized(this) {
        reloading = false
    }

    /**
     * Returns a descriptor only while the native listener is known to be serving. A non-Stopped
     * UI state without a ready descriptor is an error for callers, never a reason to go direct.
     */
    fun descriptorIfTunnelStarted(): Descriptor? = synchronized(this) {
        if (!ready || reloading || BoxService.tunnelStatus != Status.Started) null else descriptorOrNull()
    }

    private fun allocateLocked() {
        if (descriptorOrNull() != null) return
        val port = pickFreeLoopbackPort()
        if (port == 0) {
            Log.w(TAG, "no free loopback port for the app proxy")
            return
        }
        Settings.tarnAppProxyUser = randomToken(12)
        Settings.tarnAppProxyPassword = randomToken(24)
        Settings.tarnAppProxyPort = port
    }

    private fun descriptorOrNull(): Descriptor? {
        val port = Settings.tarnAppProxyPort
        val username = Settings.tarnAppProxyUser
        val password = Settings.tarnAppProxyPassword
        if (port == 0 || username.isEmpty() || password.isEmpty()) return null
        return Descriptor(port, username, password)
    }

    private fun pickFreeLoopbackPort(): Int {
        repeat(10) {
            val port = PORT_RANGE_START + random.nextInt(PORT_RANGE_END - PORT_RANGE_START)
            val free = runCatching {
                ServerSocket().use { socket ->
                    socket.bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), port))
                }
                true
            }.getOrDefault(false)
            if (free) return port
        }
        return 0
    }

    private fun randomToken(length: Int): String {
        val bytes = ByteArray(length / 2)
        random.nextBytes(bytes)
        return bytes.joinToString("") { "%02x".format(it) }
    }
}
