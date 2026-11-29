package io.nekohasekai.sfa.bg

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class VpnNetworkBarrierTest {
    @Test
    fun returnsImmediatelyWhenNoVpnNetworkExists() = runBlocking {
        assertTrue(VpnNetworkBarrier.awaitNoVpn())
    }
}
