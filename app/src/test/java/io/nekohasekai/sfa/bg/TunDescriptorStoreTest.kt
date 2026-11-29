package io.nekohasekai.sfa.bg

import android.os.ParcelFileDescriptor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class TunDescriptorStoreTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    @Test
    fun closingAnchorKeepsHandoffUsable() {
        val store = TunDescriptorStore()
        val anchor = open()
        val fd = store.install(anchor)
        val handoff = store.handoff!!

        assertNotSame(anchor, handoff)
        assertEquals(fd, handoff.fd)
        store.closeAnchor()

        assertNull(store.anchor)
        assertEquals(fd, handoff.fd)
        store.close()
        assertNull(store.handoff)
    }

    @Test
    fun closeClosesBothDescriptors() {
        val store = TunDescriptorStore()
        val anchor = open()
        val handoff = store.install(anchor).let { store.handoff!! }

        store.close()

        assertNull(store.anchor)
        assertNull(store.handoff)
        assertThrows(IllegalStateException::class.java) { anchor.fd }
        assertThrows(IllegalStateException::class.java) { handoff.fd }
    }

    @Test
    fun replacementClosesPreviousPair() {
        val store = TunDescriptorStore()
        val firstAnchor = open()
        store.install(firstAnchor)
        val firstHandoff = store.handoff!!

        store.install(open())

        assertThrows(IllegalStateException::class.java) { firstAnchor.fd }
        assertThrows(IllegalStateException::class.java) { firstHandoff.fd }
        store.close()
    }

    private fun open(): ParcelFileDescriptor = ParcelFileDescriptor.open(temporaryFolder.newFile(), ParcelFileDescriptor.MODE_READ_WRITE)
}
