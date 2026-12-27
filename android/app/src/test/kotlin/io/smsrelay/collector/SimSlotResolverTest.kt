package io.smsrelay.collector

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class SimSlotResolverTest {
    // Real-world Xiaomi 11 layout observed via dumpsys isub:
    // subId=6 -> slotIndex=0 (SIM1), subId=5 -> slotIndex=1 (SIM2).
    private val miuiActive = listOf(
        SimSlotResolver.ActiveSim(slotIndex = 0, subscriptionId = 6),
        SimSlotResolver.ActiveSim(slotIndex = 1, subscriptionId = 5),
    )

    // EMUI layout where sub_id in sms table is slot (0/1) while real subId is 10/11:
    private val emuiActive = listOf(
        SimSlotResolver.ActiveSim(slotIndex = 0, subscriptionId = 10),
        SimSlotResolver.ActiveSim(slotIndex = 1, subscriptionId = 11),
    )

    @Test
    fun miuiInboxSubIdColumnMapsToCorrectPhysicalSlot() {
        // MIUI rewrites sub_id -> sim_id, which holds subId=5 (physical SIM2 = slotIndex 1)
        val r = SimSlotResolver.fromInbox(subIdColumn = 5, slotColumn = null, activeSims = miuiActive, isMiui = true)
        assertEquals(1, r.slotIndex)
        assertEquals(5, r.subscriptionId)

        val r2 = SimSlotResolver.fromInbox(subIdColumn = 6, slotColumn = null, activeSims = miuiActive, isMiui = true)
        assertEquals(0, r2.slotIndex)
        assertEquals(6, r2.subscriptionId)
    }

    @Test
    fun emuiInboxSubIdColumnStoresSlotIndex() {
        val r = SimSlotResolver.fromInbox(subIdColumn = 1, slotColumn = null, activeSims = emuiActive, isMiui = false)
        assertEquals(1, r.slotIndex)
        assertEquals(11, r.subscriptionId)

        val r0 = SimSlotResolver.fromInbox(subIdColumn = 0, slotColumn = null, activeSims = emuiActive, isMiui = false)
        assertEquals(0, r0.slotIndex)
        assertEquals(10, r0.subscriptionId)
    }

    @Test
    fun broadcastOemSlotKeyWithSubscriptionValueIsDisambiguated() {
        // OEM puts subId=5 into extra "slot" (SmsForwarder SmsReceiver quirk)
        val r = SimSlotResolver.fromExtras(mapOf("slot" to 5), miuiActive)
        assertEquals(1, r.slotIndex)
        assertEquals(5, r.subscriptionId)

        // Standard slot=1 with active list matching subId=5
        val r2 = SimSlotResolver.fromExtras(mapOf("slot" to 1), miuiActive)
        assertEquals(1, r2.slotIndex)
        assertEquals(5, r2.subscriptionId)
    }

    @Test
    fun messageSubIdFallbackWorksWhenExtrasAreMissing() {
        val r = SimSlotResolver.fromExtras(emptyMap(), miuiActive, listOf(null, 5))
        assertEquals(1, r.slotIndex)
        assertEquals(5, r.subscriptionId)
    }

    @Test
    fun noActivePermissionStillReturnsSensibleValues() {
        val r = SimSlotResolver.fromInbox(subIdColumn = 6, slotColumn = null, activeSims = emptyList(), isMiui = true)
        assertEquals(null, r.slotIndex)
        assertEquals(6, r.subscriptionId)

        val slotOnly = SimSlotResolver.fromExtras(mapOf("android.telephony.extra.SLOT_INDEX" to 0), emptyList())
        assertEquals(0, slotOnly.slotIndex)
        assertNull(slotOnly.subscriptionId)
    }

    @Test
    fun legacyResolverWithoutActiveSimsRemainsBackwardCompatible() {
        val hints = SmsSubscriptionHintResolver.resolve(
            extras = mapOf("slotId" to "1", "subscription_id" to intArrayOf(42)),
            messageSubscriptionIds = emptyList(),
        )
        assertEquals(1, hints.slotIndex)
        assertEquals(42, hints.subscriptionId)
    }

    @Test
    fun enhancedResolverWithActiveSimsCorrectsOemSimIdExtra() {
        // MIUI/OEM puts subId=5 into "sim_id"
        val hints = SmsSubscriptionHintResolver.resolve(
            extras = mapOf("sim_id" to 5),
            messageSubscriptionIds = emptyList(),
            activeSims = miuiActive,
        )
        assertEquals(1, hints.slotIndex)
        assertEquals(5, hints.subscriptionId)
    }
}
