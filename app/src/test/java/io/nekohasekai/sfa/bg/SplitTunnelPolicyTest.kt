package io.nekohasekai.sfa.bg

import android.os.Process
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test

class SplitTunnelPolicyTest {
    @After
    fun resetPolicy() {
        SplitTunnelPolicy.updateInclude(emptySet())
    }

    @Test
    fun `include mode excludes every package outside the exact allow list`() {
        SplitTunnelPolicy.updateInclude(setOf("com.chrome"))

        assertEquals("", SplitTunnelPolicy.markerFor(10_000, listOf("com.chrome")))
        assertEquals(EXCLUDED_OWNER_USER, SplitTunnelPolicy.markerFor(10_001, listOf("com.rkn.probe")))
        assertEquals(EXCLUDED_OWNER_USER, SplitTunnelPolicy.markerFor(10_002, listOf("app.tarnvpn")))
        assertEquals(
            "a shared UID is admitted when any of its packages is allowed",
            "",
            SplitTunnelPolicy.markerFor(10_003, listOf("com.shared", "com.chrome")),
        )
    }

    @Test
    fun `exclude mode rejects only the configured packages`() {
        SplitTunnelPolicy.updateExclude(setOf("com.rkn.probe", "app.tarnvpn"))

        assertEquals(EXCLUDED_OWNER_USER, SplitTunnelPolicy.markerFor(10_000, listOf("com.rkn.probe")))
        assertEquals("", SplitTunnelPolicy.markerFor(10_001, listOf("com.chrome")))
        assertEquals(
            "a shared UID is excluded when any of its packages is excluded",
            EXCLUDED_OWNER_USER,
            SplitTunnelPolicy.markerFor(10_002, listOf("com.shared", "com.rkn.probe")),
        )
    }

    @Test
    fun `transitional include policy is the intersection during reload`() {
        SplitTunnelPolicy.updateInclude(setOf("com.chrome"))
        val next = SplitTunnelPolicy.State(setOf("com.chrome", "com.firefox"), emptySet())

        SplitTunnelPolicy.updateTransitional(next)

        assertEquals("", SplitTunnelPolicy.markerFor(10_000, listOf("com.chrome")))
        assertEquals(
            "a newly allowed app must stay excluded until the new tun0 is active",
            EXCLUDED_OWNER_USER,
            SplitTunnelPolicy.markerFor(10_001, listOf("com.firefox")),
        )
        SplitTunnelPolicy.update(next)
        assertEquals("", SplitTunnelPolicy.markerFor(10_001, listOf("com.firefox")))
    }

    @Test
    fun `transitional exclude policy is the union during reload`() {
        SplitTunnelPolicy.updateExclude(setOf("com.rkn.probe"))
        val next = SplitTunnelPolicy.State(null, setOf("com.rkn.probe", "com.new.excluded"))

        SplitTunnelPolicy.updateTransitional(next)

        assertEquals(EXCLUDED_OWNER_USER, SplitTunnelPolicy.markerFor(10_000, listOf("com.rkn.probe")))
        assertEquals(EXCLUDED_OWNER_USER, SplitTunnelPolicy.markerFor(10_001, listOf("com.new.excluded")))
    }

    @Test
    fun `transitional policy excludes a shared uid from either selection`() {
        SplitTunnelPolicy.updateInclude(setOf("com.shared.allowed"))
        val next = SplitTunnelPolicy.State(null, setOf("com.shared.excluded"))

        SplitTunnelPolicy.updateTransitional(next)

        assertEquals(
            "a package excluded by the new selection must exclude the whole shared UID",
            EXCLUDED_OWNER_USER,
            SplitTunnelPolicy.markerFor(10_000, listOf("com.shared.allowed", "com.shared.excluded")),
        )
    }

    @Test
    fun `invalid uid and missing package names use the unknown marker`() {
        SplitTunnelPolicy.updateInclude(setOf("com.chrome"))

        assertEquals(UNKNOWN_OWNER_USER, SplitTunnelPolicy.markerFor(Process.INVALID_UID, listOf("com.chrome")))
        assertEquals(UNKNOWN_OWNER_USER, SplitTunnelPolicy.markerFor(10_000, null))
        assertEquals(UNKNOWN_OWNER_USER, SplitTunnelPolicy.markerFor(10_000, emptyList()))
        assertEquals(UNKNOWN_OWNER_USER, SplitTunnelPolicy.markerFor(10_000, listOf("")))
    }

    @Test
    fun `policy fails closed until a connection publishes its selection`() {
        SplitTunnelPolicy.updateInclude(emptySet())

        assertEquals(EXCLUDED_OWNER_USER, SplitTunnelPolicy.markerFor(10_000, listOf("com.chrome")))
    }
}
