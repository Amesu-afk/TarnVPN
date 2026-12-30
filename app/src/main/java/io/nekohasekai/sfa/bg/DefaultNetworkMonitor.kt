package io.nekohasekai.sfa.bg

import android.net.Network
import android.os.Build
import io.nekohasekai.libbox.InterfaceUpdateListener
import io.nekohasekai.sfa.Application
import java.net.NetworkInterface
import java.util.concurrent.Executors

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

    private val updateExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "DefaultNetworkMonitor").apply { isDaemon = true }
    }

    private fun checkDefaultInterfaceUpdate(newNetwork: Network?) {
        if (newNetwork == null) {
            val listener = listener ?: return
            runCatching { listener.updateDefaultInterface("", -1, false, false) }
            return
        }
        // Connectivity callbacks arrive on the main looper. The retry loop below sleeps
        // between attempts while the interface is still coming up and calls into the core
        // through JNI — keep all of that off the main thread.
        updateExecutor.execute {
            val listener = listener ?: return@execute
            for (times in 0 until 10) {
                val linkProperties = Application.connectivity.getLinkProperties(newNetwork)
                if (linkProperties == null) {
                    Thread.sleep(100)
                    continue
                }
                val interfaceIndex = try {
                    NetworkInterface.getByName(linkProperties.interfaceName).index
                } catch (e: Exception) {
                    Thread.sleep(100)
                    continue
                }
                // The native callback has no acknowledgement, so the retries above stay;
                // repeating a successful update ten times only multiplied JNI work.
                runCatching {
                    listener.updateDefaultInterface(linkProperties.interfaceName, interfaceIndex, false, false)
                }
                break
            }
        }
    }
}
