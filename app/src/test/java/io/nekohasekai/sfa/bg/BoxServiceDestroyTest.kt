package io.nekohasekai.sfa.bg

import android.app.Service
import android.content.Intent
import android.os.ParcelFileDescriptor
import androidx.lifecycle.MutableLiveData
import io.nekohasekai.sfa.constant.Status
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.android.controller.ServiceController
import org.robolectric.annotation.Config
import java.util.concurrent.atomic.AtomicLong

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class BoxServiceDestroyTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private val controllers = mutableListOf<ServiceController<ProxyService>>()
    private val destroyedControllers = mutableSetOf<ServiceController<ProxyService>>()
    private val heldMutexes = mutableListOf<HeldMutex>()

    @After
    fun tearDown() = runBlocking {
        controllers.forEach(::destroy)
        heldMutexes.forEach { awaitCleanup(it) }
        assertNull(BoxService.tunnelStatus)
    }

    @Test
    fun destroyClearsTunnelStatusBeforeBlockedCleanup() {
        val controller = createService()
        val box = boxService(controller)
        status(box).value = Status.Starting
        assertEquals(Status.Starting, BoxService.tunnelStatus)

        val held = holdReloadMutex(box)
        destroy(controller)

        assertNull(BoxService.tunnelStatus)
        status(box).value = Status.Started
        assertNull(BoxService.tunnelStatus)
    }

    @Test
    fun oldCleanupCannotClearReplacementStatus() {
        val oldController = createService()
        val oldBox = boxService(oldController)
        status(oldBox).value = Status.Starting
        val held = holdReloadMutex(oldBox)

        destroy(oldController)
        assertNull(BoxService.tunnelStatus)

        val replacementController = createService()
        val replacementBox = boxService(replacementController)
        status(replacementBox).value = Status.Started
        assertEquals(Status.Started, BoxService.tunnelStatus)

        awaitCleanup(held)
        assertEquals(Status.Started, BoxService.tunnelStatus)
    }

    @Test
    fun destroyingNonOwnerDoesNotClearCurrentOwner() {
        val oldController = createService()
        val oldBox = boxService(oldController)
        status(oldBox).value = Status.Starting
        val held = holdReloadMutex(oldBox)

        val replacementController = createService()
        val replacementBox = boxService(replacementController)
        status(replacementBox).value = Status.Started

        destroy(oldController)
        assertEquals(Status.Started, BoxService.tunnelStatus)

        awaitCleanup(held)
        assertEquals(Status.Started, BoxService.tunnelStatus)
    }

    @Test
    fun explicitStartWaitsForCleanupBarrier() {
        val controller = createService()
        val box = boxService(controller)
        val generationField = BoxService::class.java.getDeclaredField("lifecycleGeneration")
        generationField.isAccessible = true
        val generation = generationField.get(box) as AtomicLong
        val before = generation.get()
        val cleanup = Job()
        val cleanupField = BoxService::class.java.getDeclaredField("cleanupJob")
        cleanupField.isAccessible = true
        cleanupField.set(box, cleanup)
        val intent = Intent("test.start")

        try {
            assertEquals(Service.START_STICKY, box.onStartCommand(intent))
            assertEquals(before, generation.get())
            assertEquals(Status.Stopped, status(box).value)
            val pendingField = BoxService::class.java.getDeclaredField("pendingStartIntent")
            pendingField.isAccessible = true
            assertSame(intent, pendingField.get(box))
        } finally {
            cleanup.complete()
            cleanupField.set(box, null)
            val pendingField = BoxService::class.java.getDeclaredField("pendingStartIntent")
            pendingField.isAccessible = true
            pendingField.set(box, null)
        }
    }

    @Test
    fun startDuringStoppingIsQueued() {
        val controller = createService()
        val box = boxService(controller)
        status(box).value = Status.Stopping
        val intent = Intent("test.start")

        assertEquals(Service.START_STICKY, box.onStartCommand(intent))
        val pendingField = BoxService::class.java.getDeclaredField("pendingStartIntent")
        pendingField.isAccessible = true
        assertSame(intent, pendingField.get(box))
    }

    @Test
    fun gracefulTerminatePreservesStartQueuedDuringStopping() {
        val controller = createService()
        val box = boxService(controller)
        status(box).value = Status.Stopping
        val held = holdReloadMutex(box)
        val intent = Intent("test.start")
        assertEquals(Service.START_STICKY, box.onStartCommand(intent))

        val terminate = BoxService::class.java.getDeclaredMethod("terminate")
        terminate.isAccessible = true
        terminate.invoke(box)

        assertEquals(Status.Stopped, status(box).value)
        val pendingField = BoxService::class.java.getDeclaredField("pendingStartIntent")
        pendingField.isAccessible = true
        assertSame(intent, pendingField.get(box))
        val destroyedField = BoxService::class.java.getDeclaredField("destroyed")
        destroyedField.isAccessible = true
        destroyedField.setBoolean(box, true)
        held.release.complete(Unit)
        runBlocking { held.job.join() }
    }

    @Test
    fun stopCancelsQueuedStartWhileCleanupPending() {
        val controller = createService()
        val box = boxService(controller)
        val cleanup = Job()
        val cleanupField = BoxService::class.java.getDeclaredField("cleanupJob")
        cleanupField.isAccessible = true
        cleanupField.set(box, cleanup)
        val intent = Intent("test.start")

        try {
            assertEquals(Service.START_STICKY, box.onStartCommand(intent))
            box.onRevoke()
            val pendingField = BoxService::class.java.getDeclaredField("pendingStartIntent")
            pendingField.isAccessible = true
            assertNull(pendingField.get(box))
        } finally {
            cleanup.complete()
            cleanupField.set(box, null)
        }
    }

    @Test
    fun oldCleanupCannotTearDownReplacementRuntimeResources() = runBlocking {
        val oldController = createService()
        val oldBox = boxService(oldController)
        val replacementController = createService()
        val replacementOwner = replacementController.get()
        val ownerField = BoxService::class.java.getDeclaredField("runtimeResourcesOwner")
        ownerField.isAccessible = true
        ownerField.set(null, replacementOwner)

        try {
            oldBox.closeRuntimeResources(null, "test olcRTC stop")
            assertSame(replacementOwner, ownerField.get(null))
        } finally {
            ownerField.set(null, null)
        }
    }

    @Test
    fun shuttingDownRejectsAndClosesLateTunDescriptor() {
        val controller = createService()
        val box = boxService(controller)
        val shuttingDown = BoxService::class.java.getDeclaredField("shuttingDown")
        shuttingDown.isAccessible = true
        shuttingDown.setBoolean(box, true)
        val pfd = ParcelFileDescriptor.open(temporaryFolder.newFile(), ParcelFileDescriptor.MODE_READ_WRITE)

        assertThrows(IllegalStateException::class.java) { box.setFileDescriptor(pfd) }
        assertThrows(IllegalStateException::class.java) { pfd.fd }
    }

    private fun createService(): ServiceController<ProxyService> = Robolectric.buildService(ProxyService::class.java)
        .create()
        .also { controllers += it }

    private fun destroy(controller: ServiceController<ProxyService>) {
        if (destroyedControllers.add(controller)) controller.get().onDestroy()
    }

    private fun boxService(controller: ServiceController<ProxyService>): BoxService {
        val field = ProxyService::class.java.getDeclaredField("service")
        field.isAccessible = true
        return field.get(controller.get()) as BoxService
    }

    private fun status(box: BoxService): MutableLiveData<Status> {
        val field = BoxService::class.java.getDeclaredField("status")
        field.isAccessible = true
        return field.get(box) as MutableLiveData<Status>
    }

    private fun holdReloadMutex(box: BoxService): HeldMutex {
        val field = BoxService::class.java.getDeclaredField("serviceReloadMutex")
        field.isAccessible = true
        val mutex = field.get(box) as Mutex
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val job =
            CoroutineScope(Dispatchers.IO).launch {
                mutex.withLock {
                    entered.complete(Unit)
                    release.await()
                }
            }
        runBlocking { withTimeout(1_000) { entered.await() } }
        val recoveryField = BoxService::class.java.getDeclaredField("recoveryScope")
        recoveryField.isAccessible = true
        return HeldMutex(job, release, recoveryField.get(box) as CoroutineScope).also { heldMutexes += it }
    }

    private fun awaitCleanup(held: HeldMutex) = runBlocking {
        held.release.complete(Unit)
        withTimeout(5_000) {
            held.job.join()
            while (held.recoveryScope.isActive) {
                delay(10)
            }
        }
    }

    private data class HeldMutex(
        val job: Job,
        val release: CompletableDeferred<Unit>,
        val recoveryScope: CoroutineScope,
    )
}
