package io.nekohasekai.sfa.bg

import android.net.NetworkCapabilities
import android.os.Build
import android.os.SystemClock
import android.util.Log
import io.nekohasekai.sfa.Application
import kotlinx.coroutines.delay

/**
 * Prevents a replacement VpnService from establishing a new TUN while Android still owns the
 * previous VPN NetworkAgent. Reusing the service during rapid stop/start can otherwise leave the
 * old interface allocated until the app process dies, even though the UI already says Stopped.
 */
internal object VpnNetworkBarrier {
    private const val TAG = "VpnNetworkBarrier"
    private const val POLL_INTERVAL_MS = 100L
    private const val TIMEOUT_MS = 15_000L

    suspend fun awaitNoVpn(): Boolean {
        val deadline = SystemClock.elapsedRealtime() + TIMEOUT_MS
        while (hasVpnNetwork()) {
            if (SystemClock.elapsedRealtime() >= deadline) {
                Log.w(TAG, "timed out waiting for the previous VPN NetworkAgent")
                return false
            }
            delay(POLL_INTERVAL_MS)
        }
        return true
    }

    private fun hasVpnNetwork(): Boolean {
        val connectivity = Application.connectivity
        val ownUid = Application.application.applicationInfo.uid
        return connectivity.allNetworks.any { network ->
            val capabilities = connectivity.getNetworkCapabilities(network) ?: return@any false
            if (!capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) return@any false
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                capabilities.ownerUid == ownUid
            } else {
                true
            }
        }
    }
}
