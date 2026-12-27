package io.smsrelay.collector

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.telephony.SubscriptionManager
import android.telephony.TelephonyManager
import androidx.core.content.ContextCompat

data class SubscriptionSnapshot(
    val slotIndex: Int? = null,
    val subscriptionId: Int? = null,
    val carrierName: String? = null,
    val phoneNumber: String? = null,
) {
    fun toMetadata(): Map<String, String> = buildMap {
        subscriptionId?.takeIf { it >= 0 }?.let { put("subscription_id", it.toString()) }
        carrierName.cleanValue()?.let { put("carrier_name", it) }
        phoneNumber.cleanValue()?.let { put("phone_number", it) }
    }
}

internal data class SubscriptionRecord(
    val slotIndex: Int?,
    val subscriptionId: Int?,
    val carrierName: String?,
    val infoNumber: String? = null,
)

internal interface SubscriptionSnapshotSource {
    fun canReadSubscriptionInfo(): Boolean

    fun canReadPhoneNumber(): Boolean

    /** 是否能通过任一官方许可路径读取本机号码（READ_PHONE_NUMBERS 或 READ_SMS）。 */
    fun canReadLine1Number(): Boolean = canReadPhoneNumber()

    fun activeSubscriptionCount(): Int? = null

    fun findSubscriptionAtActiveOrdinal(ordinal: Int): SubscriptionRecord? = null

    /**
     * SubscriptionManager.getSlotIndex(subscriptionId)：只查系统「槽位 -> subId」映射缓存，
     * 不做 READ_PHONE_STATE AppOps（10032）权限拦截；subId 不在当前在用槽位时返回 -1。
     */
    fun slotIndexForSubscription(subscriptionId: Int): Int? = null

    /** SubscriptionManager.getSubscriptionIds(slotIndex)：只查当前在用槽位对应的 subId 数组。 */
    fun subscriptionIdsForSlot(slotIndex: Int): IntArray? = null

    /** 不依赖 SubscriptionInfo 列表缓存的运营商名称读取（TelephonyManager.getSimOperatorName(subId)）。 */
    fun carrierNameForSubscription(subscriptionId: Int): String? = null

    fun findSubscriptionById(subscriptionId: Int): SubscriptionRecord?

    fun findSubscriptionBySlot(slotIndex: Int): SubscriptionRecord?

    fun findSingleSubscription(): SubscriptionRecord?

    fun line1Number(subscriptionId: Int): String?
}

internal sealed interface SubscriptionLookupResult {
    data class Found(val record: SubscriptionRecord) : SubscriptionLookupResult

    object Missing : SubscriptionLookupResult

    object Failed : SubscriptionLookupResult
}

class SubscriptionSnapshotProvider internal constructor(
    private val source: SubscriptionSnapshotSource,
) {
    constructor(context: Context) : this(AndroidSubscriptionSnapshotSource(context))

    fun capture(
        slotIndexHint: Int?,
        subscriptionIdHint: Int?,
    ): SubscriptionSnapshot {
        var slotIndex = slotIndexHint?.takeIf { it >= 0 }
        var subscriptionId = subscriptionIdHint?.takeIf { it >= 0 }
        var carrierName: String? = null
        var infoNumber: String? = null
        val subscriptionInfoAccess = safeCall { source.canReadSubscriptionInfo() }
        var phoneLookupAllowed = subscriptionInfoAccess == false

        if (subscriptionInfoAccess == true) {
            when (val result = resolveSubscription(subscriptionId, slotIndex)) {
                is SubscriptionLookupResult.Found -> {
                    slotIndex = result.record.slotIndex?.takeIf { it >= 0 } ?: slotIndex
                    subscriptionId = result.record.subscriptionId?.takeIf { it >= 0 }
                    if (subscriptionId != null && slotIndex == null) {
                        val sid = subscriptionId
                        if (sid != null) {
                            slotIndex = safeCall { source.slotIndexForSubscription(sid) }?.takeIf { it >= 0 }
                        }
                    }
                    carrierName = result.record.carrierName.cleanValue()
                        ?: subscriptionId?.let { safeCall { source.carrierNameForSubscription(it) }.cleanValue() }
                    infoNumber = result.record.infoNumber.cleanValue()
                    phoneLookupAllowed = true
                }
                SubscriptionLookupResult.Missing -> {
                    // MIUI「隐私保护/返回空数据」（AppOps 10032）会让 SubscriptionInfo 列表返回空，
                    // 但 getSlotIndex(subId) 仍能查到当前在用映射。只有确认该 subId 确实对应在用槽位时才保留；
                    // 真正过期的 subId（getSlotIndex 返回 -1）照旧丢弃，不影响单测与防串卡逻辑。
                    val liveSlot = subscriptionId?.let {
                        safeCall { source.slotIndexForSubscription(it) }?.takeIf { s -> s >= 0 }
                    }
                    if (liveSlot != null) {
                        slotIndex = slotIndex ?: liveSlot
                        carrierName = subscriptionId?.let {
                            safeCall { source.carrierNameForSubscription(it) }.cleanValue()
                        }
                        phoneLookupAllowed = true
                    } else {
                        subscriptionId = null
                        carrierName = null
                        phoneLookupAllowed = false
                    }
                }
                SubscriptionLookupResult.Failed -> {
                    val sid = subscriptionId
                    if (slotIndex == null && sid != null) {
                        slotIndex = safeCall { source.slotIndexForSubscription(sid) }?.takeIf { it >= 0 }
                    }
                    phoneLookupAllowed = false
                }
            }
        }

        // 即便未授予 READ_PHONE_STATE（或列表接口被 ROM 隐藏），只要广播/数据库给了 subId 或 slot，
        // 也用免权限的槽位映射把 slotIndex 补齐，保证平台能按卡槽建档并匹配手机号。
        val subForSlot = subscriptionId
        if (slotIndex == null && subForSlot != null) {
            slotIndex = safeCall { source.slotIndexForSubscription(subForSlot) }?.takeIf { it >= 0 }
        }
        val slotForSub = slotIndex
        if (subscriptionId == null && slotForSub != null && subscriptionInfoAccess != true) {
            val firstId = (safeCall { source.subscriptionIdsForSlot(slotForSub) } ?: IntArray(0))
                .firstOrNull { id -> id >= 0 && id != Int.MAX_VALUE }
            if (firstId != null) subscriptionId = firstId
        }

        val phoneSubscriptionId = subscriptionId
        // Prefer TelephonyManager.line1Number when READ_PHONE_NUMBERS is granted; otherwise
        // fall back to SubscriptionInfo.number which only needs READ_PHONE_STATE (same source
        // used by SMSHelper to display SIM1/SIM2 phone numbers).
        val line1Number = if (
            phoneSubscriptionId != null &&
            (phoneLookupAllowed || subscriptionInfoAccess == false) &&
            safeCall { source.canReadLine1Number() } == true
        ) {
            safeCall { source.line1Number(phoneSubscriptionId) }.cleanValue()
        } else {
            null
        }
        if (carrierName == null && phoneSubscriptionId != null) {
            carrierName = safeCall { source.carrierNameForSubscription(phoneSubscriptionId) }.cleanValue()
        }
        val phoneNumber = line1Number ?: infoNumber

        return SubscriptionSnapshot(
            slotIndex = slotIndex,
            subscriptionId = subscriptionId,
            carrierName = carrierName,
            phoneNumber = phoneNumber,
        )
    }

    /**
     * Phone-permission (READ_PHONE_STATE) fallback used when notification/broadcast hints carry
     * no SIM slot (e.g. Mode 3 notification intake, or OEM broadcasts without slot extras).
     * Reads ONLY currently active subscriptions from SubscriptionManager — never historical SIMs.
     *
     * - Exactly 1 active SIM (and [allowSingleIdentity]): returns its full slot / subscriptionId /
     *   carrier / phone number so the platform can resolve receiving_phone precisely.
     * - 2+ active SIMs: NEVER guesses which SIM received the message. Only attaches carrier_name
     *   when every active SIM shares the SAME carrier name; leaves slotIndex/subscriptionId/phoneNumber
     *   empty so the platform falls back to its device-bound phone matching.
     */
    fun captureActiveSimFallback(allowSingleIdentity: Boolean = true): SubscriptionSnapshot? {
        if (safeCall { source.canReadSubscriptionInfo() } != true) return null
        val activeRecords = runCatching {
            val count = source.activeSubscriptionCount() ?: return null
            if (count <= 0) return null
            (0 until count).mapNotNull { source.findSubscriptionAtActiveOrdinal(it) }
        }.getOrNull().orEmpty()
        if (activeRecords.isEmpty()) return null

        if (activeRecords.size == 1 && allowSingleIdentity) {
            val record = activeRecords[0]
            val subId = record.subscriptionId?.takeIf { it >= 0 }
            val line1 = if (subId != null && safeCall { source.canReadPhoneNumber() } == true) {
                safeCall { source.line1Number(subId) }.cleanValue()
            } else {
                null
            }
            return SubscriptionSnapshot(
                slotIndex = record.slotIndex?.takeIf { it >= 0 },
                subscriptionId = subId,
                carrierName = record.carrierName.cleanValue(),
                phoneNumber = line1 ?: record.infoNumber.cleanValue(),
            )
        }

        val carriers = activeRecords.mapNotNull { it.carrierName.cleanValue() }.distinct()
        val sharedCarrier = if (carriers.size == 1) carriers[0] else null
        return if (sharedCarrier != null) {
            SubscriptionSnapshot(carrierName = sharedCarrier)
        } else {
            null
        }
    }

    /**
     * 主动上报用的「当前在用 SIM 列表」（绝不读取 sim_id=-1 的历史拔卡记录）：
     * 1. 先走标准 activeSubscriptionInfoList（未受隐私策略拦截时一次拿全运营商+号码）；
     * 2. 列表为空但手机插着卡（例如 MIUI 10032 隐私拦截返回空列表）时，用免权限的
     *    SubscriptionManager.getSubscriptionIds(slot) 遍历物理槽位 0..7 兜底，拿到真实在用 subId 与卡槽号。
     */
    fun captureActiveSimList(): List<SubscriptionSnapshot> {
        val result = LinkedHashMap<Int, SubscriptionSnapshot>()
        if (safeCall { source.canReadSubscriptionInfo() } == true) {
            val count = safeCall { source.activeSubscriptionCount() } ?: 0
            for (ordinal in 0 until minOf(count, 16)) {
                val record = safeCall { source.findSubscriptionAtActiveOrdinal(ordinal) } ?: continue
                val slot = record.slotIndex?.takeIf { it in 0..15 } ?: continue
                val subId = record.subscriptionId?.takeIf { it >= 0 }
                val line1 = if (subId != null && safeCall { source.canReadLine1Number() } == true) {
                    safeCall { source.line1Number(subId) }.cleanValue()
                } else {
                    null
                }
                result[slot] = SubscriptionSnapshot(
                    slotIndex = slot,
                    subscriptionId = subId,
                    carrierName = record.carrierName.cleanValue()
                        ?: subId?.let { safeCall { source.carrierNameForSubscription(it) }.cleanValue() },
                    phoneNumber = line1 ?: record.infoNumber.cleanValue(),
                )
            }
        }
        if (result.isNotEmpty()) return result.values.sortedBy { it.slotIndex ?: 0 }

        for (slot in 0 until 8) {
            val ids = (safeCall { source.subscriptionIdsForSlot(slot) } ?: IntArray(0))
                .filter { it >= 0 && it != Int.MAX_VALUE }
                .filter { id ->
                    val mapped = safeCall { source.slotIndexForSubscription(id) }
                    mapped == null || mapped == slot
                }
            for (subId in ids) {
                val infoRecord = if (safeCall { source.canReadSubscriptionInfo() } == true) {
                    safeCall { source.findSubscriptionById(subId) }
                } else {
                    null
                }
                val line1 = if (safeCall { source.canReadLine1Number() } == true) {
                    safeCall { source.line1Number(subId) }.cleanValue()
                } else {
                    null
                }
                result[slot] = SubscriptionSnapshot(
                    slotIndex = slot,
                    subscriptionId = subId,
                    carrierName = infoRecord?.carrierName.cleanValue()
                        ?: safeCall { source.carrierNameForSubscription(subId) }.cleanValue(),
                    phoneNumber = line1 ?: infoRecord?.infoNumber.cleanValue(),
                )
            }
        }
        return result.values.sortedBy { it.slotIndex ?: 0 }
    }

    private fun resolveSubscription(
        subscriptionIdHint: Int?,
        slotIndexHint: Int?,
    ): SubscriptionLookupResult {
        var subscriptionHintMissing = false
        var subscriptionHintFailed = false
        if (subscriptionIdHint != null) {
            when (val result = lookup { source.findSubscriptionById(subscriptionIdHint) }) {
                is SubscriptionLookupResult.Found -> return result
                SubscriptionLookupResult.Missing -> subscriptionHintMissing = true
                SubscriptionLookupResult.Failed -> subscriptionHintFailed = true
            }
        }

        if (slotIndexHint != null) {
            return when (val result = lookup { source.findSubscriptionBySlot(slotIndexHint) }) {
                is SubscriptionLookupResult.Found -> result
                SubscriptionLookupResult.Missing -> if (subscriptionHintFailed) {
                    SubscriptionLookupResult.Failed
                } else {
                    SubscriptionLookupResult.Missing
                }
                SubscriptionLookupResult.Failed -> SubscriptionLookupResult.Failed
            }
        }

        if (subscriptionIdHint != null) {
            return if (subscriptionHintMissing) {
                SubscriptionLookupResult.Missing
            } else {
                SubscriptionLookupResult.Failed
            }
        }

        return lookup { source.findSingleSubscription() }
    }

    private fun lookup(action: () -> SubscriptionRecord?): SubscriptionLookupResult = try {
        action()?.let(SubscriptionLookupResult::Found) ?: SubscriptionLookupResult.Missing
    } catch (_: SecurityException) {
        SubscriptionLookupResult.Failed
    } catch (_: RuntimeException) {
        SubscriptionLookupResult.Failed
    }

    private fun <T> safeCall(action: () -> T): T? = try {
        action()
    } catch (_: SecurityException) {
        null
    } catch (_: RuntimeException) {
        null
    }
}

private class AndroidSubscriptionSnapshotSource(context: Context) : SubscriptionSnapshotSource {
    private val appContext = context.applicationContext

    override fun canReadSubscriptionInfo(): Boolean =
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP_MR1 &&
            hasPermission(Manifest.permission.READ_PHONE_STATE)

    override fun canReadPhoneNumber(): Boolean =
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            hasPermission(Manifest.permission.READ_PHONE_NUMBERS)

    override fun canReadLine1Number(): Boolean =
        hasPermission(Manifest.permission.READ_PHONE_NUMBERS) ||
            hasPermission(Manifest.permission.READ_SMS)

    @SuppressLint("MissingPermission")
    override fun slotIndexForSubscription(subscriptionId: Int): Int? {
        if (subscriptionId < 0 || Build.VERSION.SDK_INT < Build.VERSION_CODES.LOLLIPOP_MR1) return null
        // SubscriptionManager.getSlotIndex(int) was added in Android 10 (API 29).
        if (Build.VERSION.SDK_INT >= 29) {
            return runCatching { SubscriptionManager.getSlotIndex(subscriptionId) }.getOrNull()
                ?.takeIf { it >= 0 && it < 100 }
        }
        // API 22..28 fallback: activeSubscriptionInfoList + SubscriptionInfo.simSlotIndex (API 22).
        return runCatching {
            val sm = appContext.getSystemService(SubscriptionManager::class.java) ?: return null
            sm.activeSubscriptionInfoList?.firstOrNull { it.subscriptionId == subscriptionId }?.simSlotIndex
        }.getOrNull()?.takeIf { it >= 0 && it < 100 }
    }

    @SuppressLint("MissingPermission")
    override fun subscriptionIdsForSlot(slotIndex: Int): IntArray? {
        if (slotIndex !in 0..15 || Build.VERSION.SDK_INT < 29) return null
        return runCatching {
            val sm = appContext.getSystemService(SubscriptionManager::class.java) ?: return null
            sm.getSubscriptionIds(slotIndex)
        }.getOrNull()
    }

    @SuppressLint("MissingPermission")
    override fun carrierNameForSubscription(subscriptionId: Int): String? {
        if (subscriptionId < 0) return null
        val manager = appContext.getSystemService(TelephonyManager::class.java) ?: return null
        val bySub = runCatching { manager.createForSubscriptionId(subscriptionId).simOperatorName }.getOrNull()
            ?.trim()?.takeIf { it.isNotEmpty() && it != "无服务" && it != "无SIM卡" }
        if (bySub != null) return bySub
        // createForSubscriptionId 内部在 subId 有效时与 getSimOperatorName(subId) 等价（读 icc_operator_alpha）。
        return runCatching { manager.getSimOperatorName() }.getOrNull()
            ?.trim()?.takeIf { it.isNotEmpty() && it != "无服务" }
    }

    @SuppressLint("MissingPermission")
    override fun activeSubscriptionCount(): Int? {
        if (!hasPermission(Manifest.permission.READ_PHONE_STATE)) return null
        val manager = appContext.getSystemService(SubscriptionManager::class.java) ?: return null
        return manager.activeSubscriptionInfoList?.size ?: 0
    }

    @SuppressLint("MissingPermission")
    override fun findSubscriptionAtActiveOrdinal(ordinal: Int): SubscriptionRecord? {
        if (!hasPermission(Manifest.permission.READ_PHONE_STATE)) return null
        val manager = appContext.getSystemService(SubscriptionManager::class.java) ?: return null
        val list = manager.activeSubscriptionInfoList ?: return null
        return list.getOrNull(ordinal)?.toRecord()
    }

    @SuppressLint("MissingPermission")
    override fun findSubscriptionById(subscriptionId: Int): SubscriptionRecord? {
        if (!hasPermission(Manifest.permission.READ_PHONE_STATE)) return null
        val manager = appContext.getSystemService(SubscriptionManager::class.java) ?: return null
        return manager.getActiveSubscriptionInfo(subscriptionId)?.toRecord()
    }

    @SuppressLint("MissingPermission")
    override fun findSubscriptionBySlot(slotIndex: Int): SubscriptionRecord? {
        if (!hasPermission(Manifest.permission.READ_PHONE_STATE)) return null
        val manager = appContext.getSystemService(SubscriptionManager::class.java) ?: return null
        return manager.activeSubscriptionInfoList
            .orEmpty()
            .firstOrNull { it.simSlotIndex == slotIndex }
            ?.toRecord()
    }

    @SuppressLint("MissingPermission")
    override fun findSingleSubscription(): SubscriptionRecord? {
        if (!hasPermission(Manifest.permission.READ_PHONE_STATE)) return null
        val manager = appContext.getSystemService(SubscriptionManager::class.java) ?: return null
        return manager.activeSubscriptionInfoList.orEmpty().singleOrNull()?.toRecord()
    }

    @SuppressLint("MissingPermission", "HardwareIds")
    @Suppress("DEPRECATION")
    override fun line1Number(subscriptionId: Int): String? {
        if (!canReadLine1Number()) return null
        val manager = appContext.getSystemService(TelephonyManager::class.java) ?: return null
        return manager.createForSubscriptionId(subscriptionId).line1Number
    }

    private fun hasPermission(permission: String): Boolean =
        ContextCompat.checkSelfPermission(appContext, permission) == PackageManager.PERMISSION_GRANTED
}

@SuppressLint("MissingPermission")
private fun android.telephony.SubscriptionInfo.toRecord(): SubscriptionRecord = SubscriptionRecord(
    slotIndex = simSlotIndex,
    subscriptionId = subscriptionId,
    carrierName = carrierName?.toString(),
    infoNumber = runCatching { number?.toString() }.getOrNull(),
)

private fun String?.cleanValue(): String? = this?.trim()?.takeIf { it.isNotEmpty() }
