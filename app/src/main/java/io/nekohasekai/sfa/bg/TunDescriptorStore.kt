package io.nekohasekai.sfa.bg

import android.os.ParcelFileDescriptor

/**
 * Keeps the Android VPN descriptor alive until native code has duplicated it.
 *
 * [anchor] owns the descriptor returned by [android.net.VpnService.Builder.establish].
 * [handoff] is the duplicate returned to libbox. Closing the anchor alone must not
 * invalidate the handoff while native startup is still in progress.
 */
internal class TunDescriptorStore {
    internal var anchor: ParcelFileDescriptor? = null
        private set

    internal var handoff: ParcelFileDescriptor? = null
        private set

    @Synchronized
    fun install(anchor: ParcelFileDescriptor): Int {
        val handoff =
            try {
                anchor.dup()
            } catch (error: Throwable) {
                runCatching { anchor.close() }
                throw error
            }
        close()
        this.anchor = anchor
        this.handoff = handoff
        return handoff.fd
    }

    @Synchronized
    fun closeAnchor() {
        val current = anchor
        anchor = null
        if (current != null) runCatching { current.close() }
    }

    @Synchronized
    fun close() {
        val currentHandoff = handoff
        val currentAnchor = anchor
        handoff = null
        anchor = null
        if (currentHandoff != null) runCatching { currentHandoff.close() }
        if (currentAnchor != null) runCatching { currentAnchor.close() }
    }
}
