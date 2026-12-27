package io.smsrelay.collector

import java.util.Locale

/**
 * Cross-brand SIM slot / subscription ID normalizer.
 *
 * Different Android ROMs stuff completely different numbers into the same key/column:
 * - AOSP / Samsung / vivo / OPPO: `sub_id` / `subscription` holds the SubscriptionManager subscriptionId
 *   (which after SIM swaps can be 5 or 6 while slot indices are 0 and 1), `slot` holds 0-based slot.
 * - MIUI SMS table: `sim_id` stores subscriptionId (5/6), and `wrapSubId()` rewrites `sub_id` to
 *   `sim_id AS sub_id`, while `sim_id` itself is subscriptionId too.
 * - Huawei EMUI (documented by SmsForwarder PhoneUtils): `sub_id` in SMS rows often stores the
 *   physical SIM slot (0/1) rather than subscriptionId, while broadcasts carry `subscription`.
 * - Some OEM broadcasts put subscriptionId under `slot`/`sim_id` (e.g. slot=5 meaning subId=5).
 *
 * Rule: never trust the key/column name blindly — always validate candidate numbers against the
 * device's CURRENT active subscriptions (`SubscriptionManager.getActiveSubscriptionInfoList`),
 * which is the only ground truth for what SIM is currently plugged in.
 */
object SimSlotResolver {
    data class ActiveSim(
        val slotIndex: Int,
        val subscriptionId: Int,
    )

    data class Resolved(
        val slotIndex: Int?,
        val subscriptionId: Int?,
    )

    private val SLOT_KEYS = listOf(
        "android.telephony.extra.SLOT_INDEX",
        "android.telephony.extra.PHONE_INDEX",
        "com.android.phone.extra.slot",
        "slot",
        "slot_index",
        "slotIndex",
        "slot_id",
        "slotId",
        "sim_slot",
        "simSlot",
        "sim_slot_index",
        "simSlotIndex",
        "phone_id",
        "phoneId",
        "phone",
        "simnum",
        "simNum",
    )

    private val SUBSCRIPTION_KEYS = listOf(
        "android.telephony.extra.SUBSCRIPTION_INDEX",
        "subscription",
        "subscription_id",
        "subscriptionId",
        "com.android.phone.extra.sub",
        "sub_id",
        "subId",
    )

    /** Ambiguous keys used by OEMs for either slotIndex or subscriptionId. */
    private val AMBIGUOUS_KEYS = listOf(
        "sim_id",
        "simId",
        "simid",
    )

    fun relevantExtraKeys(): Set<String> = (SLOT_KEYS + SUBSCRIPTION_KEYS + AMBIGUOUS_KEYS).toSet()

    /**
     * Resolves broadcast extras into (slotIndex, subscriptionId).
     * Priority: explicit subscription keys → verified explicit slot keys → ambiguous keys → message subId.
     */
    fun fromExtras(
        extras: Map<String, Any?>,
        activeSims: List<ActiveSim>,
        messageSubscriptionIds: List<Int?> = emptyList(),
    ): Resolved {
        // Normalize lookup case-insensitively as some OEMs vary casing.
        val lowerMap = HashMap<String, Any?>()
        for ((k, v) in extras) lowerMap[k.lowercase(Locale.ROOT)] = v
        fun getAny(keys: List<String>): Int? = keys.firstNotNullOfOrNull { k ->
            parseInt(lowerMap[k.lowercase(Locale.ROOT)])
        }

        val explicitSub = getAny(SUBSCRIPTION_KEYS)
        if (explicitSub != null) {
            val bySub = resolveSubscriptionOrSlot(explicitSub, activeSims)
            if (bySub.subscriptionId != null || bySub.slotIndex != null) return bySub
        }

        val msgSub = messageSubscriptionIds.firstNotNullOfOrNull { id ->
            id?.takeIf { it >= 0 }?.let { resolveSubscriptionOrSlot(it, activeSims) }
        }

        val explicitSlot = getAny(SLOT_KEYS)
        if (explicitSlot != null) {
            // Only treat as slotIndex if it is a plausible physical slot on active subscriptions.
            // Otherwise treat it as subscriptionId (handles OEMs putting subId=5 in `slot`).
            if (activeSims.isEmpty()) {
                if (explicitSlot in 0..7) {
                    return Resolved(explicitSlot, msgSub?.subscriptionId)
                }
            } else {
                val bySlot = activeSims.firstOrNull { it.slotIndex == explicitSlot }
                if (bySlot != null) {
                    // Avoid overriding an already validated message subscriptionId that belongs to another slot.
                    if (msgSub?.subscriptionId == null || msgSub.subscriptionId == bySlot.subscriptionId) {
                        return Resolved(bySlot.slotIndex, bySlot.subscriptionId)
                    }
                }
            }
            val asSub = resolveSubscriptionOrSlot(explicitSlot, activeSims)
            if (asSub.subscriptionId != null) return asSub
        }

        val amb = getAny(AMBIGUOUS_KEYS)
        if (amb != null) {
            val r = resolveAmbiguous(amb, activeSims, preferSubscriptionId = true)
            if (r.slotIndex != null || r.subscriptionId != null) {
                // Fill missing subId from message if slot matched.
                return if (r.subscriptionId == null && msgSub?.slotIndex == r.slotIndex) (msgSub ?: r) else r
            }
        }

        if (msgSub != null) return msgSub
        return Resolved(null, null)
    }

    /**
     * Resolves SMS inbox columns.
     * MIUI's `sub_id` query column is rewritten by SmsProvider.wrapSubId into `sim_id AS sub_id`,
     * so `subIdColumn` on MIUI already carries subscriptionId (e.g. 5/6). On EMUI it may hold 0/1.
     */
    fun fromInbox(
        subIdColumn: Int?,
        slotColumn: Int?,
        activeSims: List<ActiveSim>,
        isMiui: Boolean,
    ): Resolved {
        // Explicit slot column (if a ROM really exposes a separate phone_id/slot_index column).
        if (slotColumn != null && slotColumn in 0..7) {
            val match = activeSims.firstOrNull { it.slotIndex == slotColumn }
            if (match != null) return Resolved(match.slotIndex, match.subscriptionId)
            if (activeSims.isEmpty()) return Resolved(slotColumn, null)
        }
        if (subIdColumn != null && subIdColumn >= 0) {
            return resolveAmbiguous(subIdColumn, activeSims, preferSubscriptionId = isMiui || !isPlausibleSlot(subIdColumn, activeSims))
        }
        return Resolved(null, null)
    }

    private fun resolveSubscriptionOrSlot(value: Int, activeSims: List<ActiveSim>): Resolved {
        if (value < 0) return Resolved(null, null)
        if (activeSims.isEmpty()) {
            // Without active SIM info, subscription keys are subId unless tiny and unverified.
            return Resolved(null, value)
        }
        val bySub = activeSims.firstOrNull { it.subscriptionId == value }
        if (bySub != null) return Resolved(bySub.slotIndex, bySub.subscriptionId)
        // EMUI quirk: value like 0/1 is actually slot index.
        val bySlot = activeSims.firstOrNull { it.slotIndex == value }
        if (bySlot != null && value in 0..1) return Resolved(bySlot.slotIndex, bySlot.subscriptionId)
        return Resolved(null, null)
    }

    private fun resolveAmbiguous(
        value: Int,
        activeSims: List<ActiveSim>,
        preferSubscriptionId: Boolean,
    ): Resolved {
        if (value < 0) return Resolved(null, null)
        if (activeSims.isEmpty()) {
            // Cannot disambiguate; pass value as subscriptionId hint if large, or slot hint if 0/1.
            return if (value in 0..1) Resolved(value, null) else Resolved(null, value)
        }
        val bySub = activeSims.firstOrNull { it.subscriptionId == value }
        val bySlot = activeSims.firstOrNull { it.slotIndex == value }
        if (preferSubscriptionId) {
            if (bySub != null) return Resolved(bySub.slotIndex, bySub.subscriptionId)
            if (bySlot != null && value in 0..7) return Resolved(bySlot.slotIndex, bySlot.subscriptionId)
        } else {
            if (bySlot != null && value in 0..1) return Resolved(bySlot.slotIndex, bySlot.subscriptionId)
            if (bySub != null) return Resolved(bySub.slotIndex, bySub.subscriptionId)
        }
        return Resolved(null, null)
    }

    private fun isPlausibleSlot(value: Int, activeSims: List<ActiveSim>): Boolean =
        value in 0..7 && (activeSims.isEmpty() || activeSims.any { it.slotIndex == value })

    fun parseInt(value: Any?): Int? = when (value) {
        is Number -> value.toInt().takeIf { it >= 0 }
        is String -> value.trim().toIntOrNull()?.takeIf { it >= 0 }
        is IntArray -> value.firstOrNull { it >= 0 }
        is LongArray -> value.firstOrNull { it in 0..Int.MAX_VALUE.toLong() }?.toInt()
        is Array<*> -> value.asSequence().mapNotNull(::parseInt).firstOrNull()
        is Iterable<*> -> value.asSequence().mapNotNull(::parseInt).firstOrNull()
        else -> null
    }
}
