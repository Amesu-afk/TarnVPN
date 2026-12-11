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
 *
 * Squatting window, honestly: the picked port is *reserved* by holding the probe
 * socket open from allocation until [releaseReservation] is called immediately
 * before the core binds it, so a local app cannot take the port during the
 * (potentially seconds-long) config generation and list refresh in between. The
 * residual gap is the milliseconds between releasing the reservation and the
 * core's listen call; if a squatter wins even that, the core bind fails and the
 * start aborts fail-closed rather than talking to a foreign listener.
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

    /** Held probe socket reserving the allocated port; see class doc. Guarded by `this`. */
    private var reservation: ServerSocket? = null

    /** Allocates a descriptor once. Safe to call from any thread, any number of times. */
    fun ensure() {
        if (descriptor() != null) return
        synchronized(this) {
            allocateLocked()
        }
    }

    /** Rotates port and credentials before a new core instance is generated. */
    fun rotate(): Descriptor = synchronized(this) {
        closeReservationLocked()
        Settings.tarnAppProxyPort = 0
        Settings.tarnAppProxyUser = ""
        Settings.tarnAppProxyPassword = ""
        ready = false
        allocateLocked()
        descriptorOrNull() ?: error("no free loopback port for the app proxy")
    }

    /**
     * Releases the held reservation so the core can bind the port. Call
     * immediately before `startOrReloadService`; idempotent.
     */
    fun releaseReservation() = synchronized(this) {
        closeReservationLocked()
    }

    private fun closeReservationLocked() {
        runCatching { reservation?.close() }
        reservation = null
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
        val reserved = pickFreeLoopbackPort() ?: run {
            Log.w(TAG, "no free loopback port for the app proxy")
            return
        }
        // Hold the probe socket open: the port stays reserved against local
        // squatters until releaseReservation() just before the core binds it.
        reservation = reserved.second
        Settings.tarnAppProxyUser = randomToken(12)
        Settings.tarnAppProxyPassword = randomToken(24)
        Settings.tarnAppProxyPort = reserved.first
    }

    private fun descriptorOrNull(): Descriptor? {
        val port = Settings.tarnAppProxyPort
        val username = Settings.tarnAppProxyUser
        val password = Settings.tarnAppProxyPassword
        if (port == 0 || username.isEmpty() || password.isEmpty()) return null
        return Descriptor(port, username, password)
    }

    private fun pickFreeLoopbackPort(): Pair<Int, ServerSocket>? {
        repeat(10) {
            val port = PORT_RANGE_START + random.nextInt(PORT_RANGE_END - PORT_RANGE_START)
            val socket = runCatching {
                ServerSocket().apply {
                    bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), port))
                }
            }.getOrNull()
            if (socket != null) return port to socket
        }
        return null
    }

    private fun randomToken(length: Int): String {
        val bytes = ByteArray(length / 2)
        random.nextBytes(bytes)
        return bytes.joinToString("") { "%02x".format(it) }
    }
}
