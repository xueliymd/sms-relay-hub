package io.smsrelay.collector

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull

class SubscriptionSnapshotTest {
    @Test
    fun capturesAvailableSubscriptionMetadata() {
        val source = FakeSubscriptionSnapshotSource(
            canReadSubscriptionInfo = true,
            canReadPhoneNumber = true,
            recordsBySubscriptionId = mapOf(
                42 to SubscriptionRecord(
                    slotIndex = 1,
                    subscriptionId = 42,
                    carrierName = "Example Carrier",
                ),
            ),
            phoneNumber = "+15551234567",
        )

        val snapshot = SubscriptionSnapshotProvider(source).capture(
            slotIndexHint = 0,
            subscriptionIdHint = 42,
        )

        assertEquals(1, snapshot.slotIndex)
        assertEquals(42, snapshot.subscriptionId)
        assertEquals("Example Carrier", snapshot.carrierName)
        assertEquals("+15551234567", snapshot.phoneNumber)
        assertEquals(
            mapOf(
                "subscription_id" to "42",
                "carrier_name" to "Example Carrier",
                "phone_number" to "+15551234567",
            ),
            snapshot.toMetadata(),
        )
    }

    @Test
    fun fallsBackToSlotWhenSubscriptionHintIsStale() {
        val source = FakeSubscriptionSnapshotSource(
            canReadSubscriptionInfo = true,
            canReadPhoneNumber = false,
            recordsBySlotIndex = mapOf(
                2 to SubscriptionRecord(
                    slotIndex = 2,
                    subscriptionId = 77,
                    carrierName = "Slot Carrier",
                ),
            ),
        )

        val snapshot = SubscriptionSnapshotProvider(source).capture(
            slotIndexHint = 2,
            subscriptionIdHint = 999,
        )

        assertEquals(2, snapshot.slotIndex)
        assertEquals(77, snapshot.subscriptionId)
        assertEquals("Slot Carrier", snapshot.carrierName)
        assertEquals(listOf("subscription:999", "slot:2"), source.subscriptionLookups)
        assertFalse(snapshot.toMetadata().containsValue("999"))
    }

    @Test
    fun matchedSubscriptionRecordWinsOverConflictingSlotHint() {
        val source = FakeSubscriptionSnapshotSource(
            canReadSubscriptionInfo = true,
            canReadPhoneNumber = false,
            recordsBySubscriptionId = mapOf(
                42 to SubscriptionRecord(
                    slotIndex = 1,
                    subscriptionId = 42,
                    carrierName = "Matched Carrier",
                ),
            ),
            recordsBySlotIndex = mapOf(
                0 to SubscriptionRecord(
                    slotIndex = 0,
                    subscriptionId = 7,
                    carrierName = "Wrong Slot Carrier",
                ),
            ),
        )

        val snapshot = SubscriptionSnapshotProvider(source).capture(
            slotIndexHint = 0,
            subscriptionIdHint = 42,
        )

        assertEquals(1, snapshot.slotIndex)
        assertEquals(42, snapshot.subscriptionId)
        assertEquals("Matched Carrier", snapshot.carrierName)
        assertEquals(listOf("subscription:42"), source.subscriptionLookups)
    }

    @Test
    fun omitsSubscriptionHintProvenMissingByProtectedLookup() {
        val source = FakeSubscriptionSnapshotSource(
            canReadSubscriptionInfo = true,
            canReadPhoneNumber = true,
        )

        val snapshot = SubscriptionSnapshotProvider(source).capture(
            slotIndexHint = 3,
            subscriptionIdHint = 999,
        )

        assertEquals(3, snapshot.slotIndex)
        assertNull(snapshot.subscriptionId)
        assertNull(snapshot.phoneNumber)
        assertFalse(snapshot.toMetadata().containsKey("subscription_id"))
        assertEquals(listOf("subscription:999", "slot:3"), source.subscriptionLookups)
        assertFalse(source.phoneNumberRead)
    }

    @Test
    fun preservesSubscriptionHintWhenIdLookupFailsAndSlotLookupMisses() {
        val source = FakeSubscriptionSnapshotSource(
            canReadSubscriptionInfo = true,
            canReadPhoneNumber = true,
            subscriptionIdFailure = SecurityException("subscription lookup denied"),
            phoneNumber = "+15550000999",
        )

        val snapshot = SubscriptionSnapshotProvider(source).capture(
            slotIndexHint = 3,
            subscriptionIdHint = 999,
        )

        assertEquals(3, snapshot.slotIndex)
        assertEquals(999, snapshot.subscriptionId)
        assertNull(snapshot.carrierName)
        assertNull(snapshot.phoneNumber)
        assertEquals(mapOf("subscription_id" to "999"), snapshot.toMetadata())
        assertEquals(listOf("subscription:999", "slot:3"), source.subscriptionLookups)
        assertFalse(source.phoneNumberRead)
    }

    @Test
    fun skipsProtectedLookupsWithoutOptionalPermissions() {
        val source = FakeSubscriptionSnapshotSource(
            canReadSubscriptionInfo = false,
            canReadPhoneNumber = false,
            failIfRead = true,
        )

        val snapshot = SubscriptionSnapshotProvider(source).capture(
            slotIndexHint = 2,
            subscriptionIdHint = 7,
        )

        assertEquals(2, snapshot.slotIndex)
        assertEquals(7, snapshot.subscriptionId)
        assertNull(snapshot.carrierName)
        assertNull(snapshot.phoneNumber)
        assertEquals(mapOf("subscription_id" to "7"), snapshot.toMetadata())
        assertFalse(source.subscriptionInfoRead)
        assertFalse(source.phoneNumberRead)
    }

    @Test
    fun runtimeFailuresOmitUnavailableValues() {
        val source = FakeSubscriptionSnapshotSource(
            canReadSubscriptionInfo = true,
            canReadPhoneNumber = true,
            subscriptionIdFailure = SecurityException("denied"),
            phoneFailure = IllegalStateException("radio unavailable"),
        )

        val snapshot = SubscriptionSnapshotProvider(source).capture(
            slotIndexHint = null,
            subscriptionIdHint = 9,
        )

        assertNull(snapshot.slotIndex)
        assertEquals(9, snapshot.subscriptionId)
        assertNull(snapshot.carrierName)
        assertNull(snapshot.phoneNumber)
        assertEquals(mapOf("subscription_id" to "9"), snapshot.toMetadata())
    }

    @Test
    fun activeFallbackReturnsFullIdentityOnlyForSingleActiveSim() {
        val source = FakeSubscriptionSnapshotSource(
            canReadSubscriptionInfo = true,
            canReadPhoneNumber = false,
            activeRecords = listOf(
                SubscriptionRecord(
                    slotIndex = 1,
                    subscriptionId = 5,
                    carrierName = "中国电信",
                    infoNumber = "+" + "155" + "5555" + "4321",
                ),
            ),
        )

        val snapshot = SubscriptionSnapshotProvider(source).captureActiveSimFallback()

        assertEquals(1, snapshot?.slotIndex)
        assertEquals(5, snapshot?.subscriptionId)
        assertEquals("中国电信", snapshot?.carrierName)
        assertEquals("+" + "155" + "5555" + "4321", snapshot?.phoneNumber)
        assertFalse(source.subscriptionInfoRead) // ordinal lookup path, never touches slot/subId hint caches
    }

    @Test
    fun activeFallbackNeverGuessesPhoneOnDualSimAndOmitsMixedCarriers() {
        val dualDifferent = FakeSubscriptionSnapshotSource(
            canReadSubscriptionInfo = true,
            canReadPhoneNumber = true,
            activeRecords = listOf(
                SubscriptionRecord(slotIndex = 0, subscriptionId = 2, carrierName = "中国联通", infoNumber = "111"),
                SubscriptionRecord(slotIndex = 1, subscriptionId = 3, carrierName = "中国电信", infoNumber = "222"),
            ),
        )
        val snap1 = SubscriptionSnapshotProvider(dualDifferent).captureActiveSimFallback()
        assertNull(snap1)

        val dualSameCarrier = FakeSubscriptionSnapshotSource(
            canReadSubscriptionInfo = true,
            canReadPhoneNumber = true,
            activeRecords = listOf(
                SubscriptionRecord(slotIndex = 0, subscriptionId = 6, carrierName = "中国电信", infoNumber = "111"),
                SubscriptionRecord(slotIndex = 1, subscriptionId = 5, carrierName = "中国电信", infoNumber = "222"),
            ),
        )
        val snap2 = SubscriptionSnapshotProvider(dualSameCarrier).captureActiveSimFallback()
        assertEquals("中国电信", snap2?.carrierName)
        assertNull(snap2?.slotIndex)
        assertNull(snap2?.subscriptionId)
        assertNull(snap2?.phoneNumber)
    }

    @Test
    fun activeFallbackRequiresPhoneStatePermission() {
        val source = FakeSubscriptionSnapshotSource(
            canReadSubscriptionInfo = false,
            canReadPhoneNumber = false,
            activeRecords = listOf(SubscriptionRecord(0, 1, "移动", "138")),
        )
        assertNull(SubscriptionSnapshotProvider(source).captureActiveSimFallback())
    }

    @Test
    fun miuiPrivacyEmptyListStillResolvesLiveSlotViaSlotIndexMapping() {
        // MIUI 10032=ignore：activeSubscriptionInfoList 与 getActiveSubscriptionInfo 全部返回 null，
        // 但系统槽位映射里 subId=5 仍在卡槽 1（卡2）。
        val source = FakeSubscriptionSnapshotSource(
            canReadSubscriptionInfo = true,
            canReadPhoneNumber = true,
            liveSlotsBySubId = mapOf(5 to 1, 6 to 0),
            slotSubIds = mapOf(0 to intArrayOf(6), 1 to intArrayOf(5)),
            carrierBySubIdInt = mapOf(5 to "中国电信", 6 to "中国电信"),
            phoneNumber = "{{PHONE_85dkc8w9}}",
        )
        val provider = SubscriptionSnapshotProvider(source)

        val snap = provider.capture(slotIndexHint = null, subscriptionIdHint = 5)
        assertEquals(1, snap.slotIndex)
        assertEquals(5, snap.subscriptionId)
        assertEquals("中国电信", snap.carrierName)
        assertEquals("{{PHONE_85dkc8w9}}", snap.phoneNumber)

        val active = provider.captureActiveSimList()
        assertEquals(2, active.size)
        assertEquals(0, active[0].slotIndex)
        assertEquals(6, active[0].subscriptionId)
        assertEquals(1, active[1].slotIndex)
        assertEquals(5, active[1].subscriptionId)
    }

    @Test
    fun trulyStaleSubscriptionIdIsDroppedWhenSlotMappingDoesNotContainIt() {
        val source = FakeSubscriptionSnapshotSource(
            canReadSubscriptionInfo = true,
            canReadPhoneNumber = true,
            liveSlotsBySubId = mapOf(5 to 1),
            slotSubIds = mapOf(1 to intArrayOf(5)),
        )
        val snap = SubscriptionSnapshotProvider(source).capture(
            slotIndexHint = null,
            subscriptionIdHint = 999,
        )
        assertNull(snap.subscriptionId)
        assertNull(snap.slotIndex)
    }

    @Test
    fun activeSimListUsesStandardRecordsWhenAvailableAndDoesNotIncludeInactiveHistory() {
        val source = FakeSubscriptionSnapshotSource(
            canReadSubscriptionInfo = true,
            canReadPhoneNumber = false,
            activeRecords = listOf(
                SubscriptionRecord(1, 22, "中国联通", infoNumber = "18600001111"),
                SubscriptionRecord(0, 21, "中国移动", infoNumber = "13800002222"),
            ),
            liveSlotsBySubId = mapOf(21 to 0, 22 to 1),
        )
        val list = SubscriptionSnapshotProvider(source).captureActiveSimList()
        assertEquals(2, list.size)
        assertEquals(0, list[0].slotIndex)
        assertEquals(21, list[0].subscriptionId)
        assertEquals("13800002222", list[0].phoneNumber)
        assertEquals(1, list[1].slotIndex)
        assertEquals(22, list[1].subscriptionId)
    }
}

private class FakeSubscriptionSnapshotSource(
    private val canReadSubscriptionInfo: Boolean,
    private val canReadPhoneNumber: Boolean,
    private val recordsBySubscriptionId: Map<Int, SubscriptionRecord> = emptyMap(),
    private val recordsBySlotIndex: Map<Int, SubscriptionRecord> = emptyMap(),
    private val singleRecord: SubscriptionRecord? = null,
    private val phoneNumber: String? = null,
    private val failIfRead: Boolean = false,
    private val subscriptionIdFailure: RuntimeException? = null,
    private val slotFailure: RuntimeException? = null,
    private val singleSubscriptionFailure: RuntimeException? = null,
    private val phoneFailure: RuntimeException? = null,
    private val activeRecords: List<SubscriptionRecord>? = null,
    private val liveSlotsBySubId: Map<Int, Int> = emptyMap(),
    private val slotSubIds: Map<Int, IntArray> = emptyMap(),
    private val carrierBySubIdInt: Map<Int, String> = emptyMap(),
) : SubscriptionSnapshotSource {
    var subscriptionInfoRead = false
    var phoneNumberRead = false
    val subscriptionLookups = mutableListOf<String>()

    override fun canReadSubscriptionInfo(): Boolean = canReadSubscriptionInfo

    override fun canReadPhoneNumber(): Boolean = canReadPhoneNumber

    override fun slotIndexForSubscription(subscriptionId: Int): Int? = liveSlotsBySubId[subscriptionId]

    override fun subscriptionIdsForSlot(slotIndex: Int): IntArray? = slotSubIds[slotIndex]

    override fun carrierNameForSubscription(subscriptionId: Int): String? = carrierBySubIdInt[subscriptionId]

    override fun activeSubscriptionCount(): Int? = activeRecords?.size

    override fun findSubscriptionAtActiveOrdinal(ordinal: Int): SubscriptionRecord? =
        activeRecords?.getOrNull(ordinal)

    override fun findSubscriptionById(subscriptionId: Int): SubscriptionRecord? {
        subscriptionInfoRead = true
        check(!failIfRead) { "subscription info must not be read" }
        subscriptionLookups += "subscription:$subscriptionId"
        subscriptionIdFailure?.let { throw it }
        return recordsBySubscriptionId[subscriptionId]
    }

    override fun findSubscriptionBySlot(slotIndex: Int): SubscriptionRecord? {
        subscriptionInfoRead = true
        check(!failIfRead) { "subscription info must not be read" }
        subscriptionLookups += "slot:$slotIndex"
        slotFailure?.let { throw it }
        return recordsBySlotIndex[slotIndex]
    }

    override fun findSingleSubscription(): SubscriptionRecord? {
        subscriptionInfoRead = true
        check(!failIfRead) { "subscription info must not be read" }
        subscriptionLookups += "single"
        singleSubscriptionFailure?.let { throw it }
        return singleRecord
    }

    override fun line1Number(subscriptionId: Int): String? {
        phoneNumberRead = true
        check(!failIfRead) { "phone number must not be read" }
        phoneFailure?.let { throw it }
        return phoneNumber
    }
}
