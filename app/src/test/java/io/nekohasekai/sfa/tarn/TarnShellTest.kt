package io.nekohasekai.sfa.tarn

import io.nekohasekai.sfa.constant.ServiceMode
import io.nekohasekai.sfa.constant.Status
import io.nekohasekai.sfa.tarn.data.GeoIpCountry
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TarnShellTest {

    @Test
    fun `ip literals are recognised so their country lookup never needs the network`() {
        assertTrue(GeoIpCountry.isIpLiteral("185.28.175.193"))
        assertTrue(GeoIpCountry.isIpLiteral("2001:db8::1"))
        assertFalse(GeoIpCountry.isIpLiteral("vpn.example.com"))
        assertFalse(GeoIpCountry.isIpLiteral("999.1.1.1"))
        assertFalse(GeoIpCountry.isIpLiteral(""))
    }

    @Test
    fun `lockdown offer appears on the first connection of a VPN service`() {
        assertTrue(
            shouldOfferLockdownPrompt(
                serviceStatus = Status.Started,
                promptShown = false,
                serviceMode = ServiceMode.VPN,
            ),
        )
    }

    @Test
    fun `lockdown offer never appears in proxy mode`() {
        assertFalse(
            shouldOfferLockdownPrompt(
                serviceStatus = Status.Started,
                promptShown = false,
                serviceMode = ServiceMode.NORMAL,
            ),
        )
    }

    @Test
    fun `lockdown offer stays hidden when already shown or not connected`() {
        assertFalse(shouldOfferLockdownPrompt(Status.Started, promptShown = true, serviceMode = ServiceMode.VPN))
        assertFalse(shouldOfferLockdownPrompt(Status.Starting, promptShown = false, serviceMode = ServiceMode.VPN))
        assertFalse(shouldOfferLockdownPrompt(Status.Stopped, promptShown = false, serviceMode = ServiceMode.VPN))
    }
}
