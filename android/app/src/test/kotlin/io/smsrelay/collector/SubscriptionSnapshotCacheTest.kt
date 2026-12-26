package io.smsrelay.collector

import kotlin.test.Test
import kotlin.test.assertEquals

class SubscriptionSnapshotCacheTest {
    @Test
    fun repeatedSmsForTheSameSubscriptionUsesOneSystemLookup() {
        var lookups = 0
        val expected = SubscriptionSnapshot(
            slotIndex = 0,
            subscriptionId = 7,
            carrierName = "Carrier",
            phoneNumber = "+8613800138000",
        )
        val cache = SubscriptionSnapshotCache { _, _ ->
            lookups += 1
            expected
        }

        assertEquals(expected, cache.capture(slotIndexHint = 0, subscriptionIdHint = 7))
        assertEquals(expected, cache.capture(slotIndexHint = 0, subscriptionIdHint = 7))
        assertEquals(1, lookups)
    }

    @Test
    fun aDifferentSubscriptionGetsItsOwnSnapshot() {
        var lookups = 0
        val cache = SubscriptionSnapshotCache { slot, subscription ->
            lookups += 1
            SubscriptionSnapshot(slotIndex = slot, subscriptionId = subscription)
        }

        cache.capture(slotIndexHint = 0, subscriptionIdHint = 7)
        cache.capture(slotIndexHint = 1, subscriptionIdHint = 8)

        assertEquals(2, lookups)
    }

    @Test
    fun invalidationForcesOneFreshSystemLookup() {
        var lookups = 0
        val cache = SubscriptionSnapshotCache { slot, subscription ->
            lookups += 1
            SubscriptionSnapshot(slotIndex = slot, subscriptionId = subscription)
        }

        cache.capture(slotIndexHint = 0, subscriptionIdHint = 7)
        cache.clear()
        cache.capture(slotIndexHint = 0, subscriptionIdHint = 7)

        assertEquals(2, lookups)
    }

    @Test
    fun slotOnlyHintsAreCachedWithinTtl() {
        var lookups = 0
        var now = 1_000L
        val cache = SubscriptionSnapshotCache(ttlMillis = 60_000L, clock = { now }) { _, _ ->
            lookups += 1
            SubscriptionSnapshot(slotIndex = 1, subscriptionId = lookups)
        }

        val first = cache.capture(slotIndexHint = 1, subscriptionIdHint = null)
        val second = cache.capture(slotIndexHint = 1, subscriptionIdHint = null)

        assertEquals(first, second)
        assertEquals(1, lookups)
        now += 60_000L
        cache.capture(slotIndexHint = 1, subscriptionIdHint = null)
        assertEquals(2, lookups)
    }

    @Test
    fun missingBroadcastHintsAreCachedWithinTtlAndClearedOnSimChange() {
        var lookups = 0
        val cache = SubscriptionSnapshotCache(ttlMillis = 60_000L) { _, _ ->
            lookups += 1
            SubscriptionSnapshot(slotIndex = null, subscriptionId = null)
        }

        cache.capture(slotIndexHint = null, subscriptionIdHint = null)
        cache.capture(slotIndexHint = null, subscriptionIdHint = null)
        assertEquals(1, lookups)
        cache.clear()
        cache.capture(slotIndexHint = null, subscriptionIdHint = null)
        assertEquals(2, lookups)
    }

    @Test
    fun distinctSlotsDoNotShareCachedSnapshots() {
        var lookups = 0
        val cache = SubscriptionSnapshotCache { slot, _ ->
            lookups += 1
            SubscriptionSnapshot(slotIndex = slot, subscriptionId = lookups)
        }
        val slot0 = cache.capture(slotIndexHint = 0, subscriptionIdHint = null)
        val slot1 = cache.capture(slotIndexHint = 1, subscriptionIdHint = null)
        assertEquals(0, slot0.slotIndex)
        assertEquals(1, slot1.slotIndex)
        assertEquals(2, lookups)
    }
}
