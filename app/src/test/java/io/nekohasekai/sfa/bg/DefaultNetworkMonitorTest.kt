package io.nekohasekai.sfa.bg

import io.nekohasekai.libbox.InterfaceUpdateListener
import org.junit.After
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class DefaultNetworkMonitorTest {
    private val listenerField = DefaultNetworkMonitor::class.java.getDeclaredField("listener").apply {
        isAccessible = true
    }
    private val listenerOwnerField = DefaultNetworkMonitor::class.java.getDeclaredField("listenerOwner").apply {
        isAccessible = true
    }

    @After
    fun tearDown() {
        listenerField.set(null, null)
        listenerOwnerField.set(null, null)
        DefaultNetworkMonitor.defaultNetwork = null
    }

    @Test
    fun staleOwnerCannotClearReplacementListener() {
        val oldOwner = Any()
        val replacementOwner = Any()
        val replacementListener = RecordingListener()

        DefaultNetworkMonitor.setListener(oldOwner, RecordingListener())
        DefaultNetworkMonitor.setListener(replacementOwner, replacementListener)
        DefaultNetworkMonitor.setListener(oldOwner, null)

        assertSame(replacementListener, listenerField.get(null))
        assertSame(replacementOwner, listenerOwnerField.get(null))
    }

    @Test
    fun currentOwnerCanClearListener() {
        val owner = Any()
        DefaultNetworkMonitor.setListener(owner, RecordingListener())

        DefaultNetworkMonitor.setListener(owner, null)

        assertNull(listenerField.get(null))
        assertNull(listenerOwnerField.get(null))
    }

    private class RecordingListener : InterfaceUpdateListener {
        override fun updateDefaultInterface(interfaceName: String?, interfaceIndex: Int, clear: Boolean, reset: Boolean) = Unit

        // Added to the libbox InterfaceUpdateListener in the 1.14.9-line core;
        // the monitor only ever calls updateDefaultInterface, this is a stub.
        override fun updateNetworkPath(networkPath: String?) = Unit
    }
}
