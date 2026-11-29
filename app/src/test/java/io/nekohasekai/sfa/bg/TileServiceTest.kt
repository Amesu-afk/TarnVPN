package io.nekohasekai.sfa.bg

import io.nekohasekai.sfa.constant.Status
import kotlinx.coroutines.Job
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class TileServiceTest {
    @Test
    fun stoppedStatusReleasesBindingWhenTileIsUnavailable() {
        val controller = Robolectric.buildService(TileService::class.java).create()
        val tile = controller.get()
        val connectionField = TileService::class.java.getDeclaredField("connection").apply {
            isAccessible = true
        }
        val connection = connectionField.get(tile) as ServiceConnection
        val boundField = ServiceConnection::class.java.getDeclaredField("bound").apply {
            isAccessible = true
        }
        boundField.setBoolean(connection, true)

        tile.onServiceStatusChanged(Status.Stopped)

        assertFalse(connection.isBound)
    }

    @Test
    fun stoppingListeningCancelsPendingStart() {
        val controller = Robolectric.buildService(TileService::class.java).create()
        val tile = controller.get()
        val job = Job()
        val jobField = TileService::class.java.getDeclaredField("serviceStartJob").apply {
            isAccessible = true
        }
        jobField.set(tile, job)

        tile.onStopListening()

        assertTrue(job.isCancelled)
    }
}
