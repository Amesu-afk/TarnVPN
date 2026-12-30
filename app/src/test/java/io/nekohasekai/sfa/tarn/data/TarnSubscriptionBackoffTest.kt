package io.nekohasekai.sfa.tarn.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class TarnSubscriptionBackoffTest {

    private fun subscription(lastUpdated: Long, lastAttempt: Long) = Subscription(
        id = "sub",
        name = "Sub",
        url = "https://example.com/sub.txt",
        lastUpdated = lastUpdated,
        autoUpdate = true,
        lastAttempt = lastAttempt,
    )

    @Test
    fun `a failed attempt blocks automatic retry for fifteen minutes`() {
        val now = 1_000_000_000L
        val justAttempted = subscription(
            lastUpdated = now - 24 * 60 * 60_000L,
            lastAttempt = now - 60_000L,
        )
        assertTrue(justAttempted.isRetryBackoffActive(now))

        val aboutToExpire = subscription(
            lastUpdated = 0L,
            lastAttempt = now - SUBSCRIPTION_RETRY_BACKOFF_MS + 1,
        )
        assertTrue(aboutToExpire.isRetryBackoffActive(now))

        val expired = subscription(
            lastUpdated = 0L,
            lastAttempt = now - SUBSCRIPTION_RETRY_BACKOFF_MS,
        )
        assertFalse(expired.isRetryBackoffActive(now))
    }

    @Test
    fun `a successful refresh is governed by the update interval, not by backoff`() {
        val now = 1_000_000_000L
        val succeeded = subscription(
            lastUpdated = now - 60_000L,
            lastAttempt = now - 60_000L,
        )
        assertFalse(succeeded.isRetryBackoffActive(now))
    }

    @Test
    fun `a subscription without a recorded attempt is not blocked`() {
        val now = 1_000_000_000L
        val legacy = subscription(lastUpdated = now - 24 * 60 * 60_000L, lastAttempt = 0L)
        assertFalse(legacy.isRetryBackoffActive(now))
    }

    @Test
    fun `store round-trip keeps last attempt`() {
        val attempt = 123_456_789L
        val restored = Subscription.fromJson(subscription(lastUpdated = 10L, lastAttempt = attempt).toJson())
        assertEquals(attempt, restored?.lastAttempt)
        assertEquals(10L, restored?.lastUpdated)
    }
}
