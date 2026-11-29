package io.nekohasekai.sfa.bg

import android.net.Network
import android.os.Build
import io.nekohasekai.libbox.InterfaceUpdateListener
import io.nekohasekai.sfa.Application
import java.net.NetworkInterface

object DefaultNetworkMonitor {

    @Volatile
    var defaultNetwork: Network? = null

    private val listenerLock = Any()
    private var listenerOwner: Any? = null

    @Volatile
    private var listener: InterfaceUpdateListener? = null

    suspend fun start(owner: Any) {
        DefaultNetworkListener.start(owner) {
            defaultNetwork = it
            checkDefaultInterfaceUpdate(it)
        }
        defaultNetwork = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            Application.connectivity.activeNetwork
        } else {
            DefaultNetworkListener.get()
        }
    }

    suspend fun stop(owner: Any) {
        DefaultNetworkListener.stop(owner)
    }

    suspend fun require(): Network {
        val network = defaultNetwork
        if (network != null) {
            return network
        }
        return DefaultNetworkListener.get()
    }

    fun setListener(owner: Any, listener: InterfaceUpdateListener?) = synchronized(listenerLock) {
        // A destroyed CommandServer may finish closing after its replacement has already
        // published a new listener. Only the owner that installed the current listener may
        // clear it; otherwise old teardown silently disables network updates for the new VPN.
        if (listener == null && listenerOwner !== owner) return@synchronized
        listenerOwner = if (listener == null) null else owner
        this.listener = listener
        checkDefaultInterfaceUpdate(defaultNetwork)
    }

    private fun checkDefaultInterfaceUpdate(newNetwork: Network?) {
        val listener = listener ?: return
        if (newNetwork != null) {
            for (times in 0 until 10) {
                val linkProperties = Application.connectivity.getLinkProperties(newNetwork)
                if (linkProperties == null) {
                    Thread.sleep(100)
                    continue
                }
                var interfaceIndex: Int
                try {
                    interfaceIndex = NetworkInterface.getByName(linkProperties.interfaceName).index
                } catch (e: Exception) {
                    Thread.sleep(100)
                    continue
                }
                // The native callback has no acknowledgement and can log an
                // unresolved interface without throwing. Preserve its retries.
                listener.updateDefaultInterface(linkProperties.interfaceName, interfaceIndex, false, false)
            }
        } else {
            listener.updateDefaultInterface("", -1, false, false)
        }
    }
}
