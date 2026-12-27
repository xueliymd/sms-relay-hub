package io.smsrelay.collector

import android.content.Context

/**
 * Mutually exclusive SMS intake modes (inspired by SMSHelper's mode switch, without its
 * single-row / read=0 query loss bugs):
 *
 * - [MODE_BROADCAST] 极速模式：SMS_RECEIVED 广播直发；仅当广播缺卡槽/sub_id 时短暂延迟读库补齐；
 *   短信库 ContentObserver 作为补漏（受跨通道去重保护）；通知监听默认不参与，避免双发。
 * - [MODE_NOTIFICATION] 免短信权限模式：只走通知使用权（NotificationListenerService），
 *   广播与短信库监听完全不参与上报（从根上杜绝双发）；通知收到即处理（无固定等待），
 *   不依赖 READ_SMS，专为小米澎湃/ColorOS 锁死「短信」权限的机型设计。
 */
object SmsIntakeMode {
    const val MODE_BROADCAST = 0
    const val MODE_NOTIFICATION = 1

    private const val PREFS = "sms_intake_mode"
    private const val KEY_MODE = "mode"
    private const val KEY_MODE_CHANGED_AT = "mode_changed_at"

    fun current(context: Context): Int =
        context.applicationContext
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getInt(KEY_MODE, MODE_BROADCAST)

    fun isNotificationMode(context: Context): Boolean =
        current(context) == MODE_NOTIFICATION

    fun modeChangedAtMs(context: Context): Long =
        context.applicationContext
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getLong(KEY_MODE_CHANGED_AT, 0L)

    /**
     * Persist mode and apply the channel exclusivity immediately (stop/start inbox observer,
     * sync notification toggle). Never launches Settings activities here — UI decides when
     * and where to navigate so permission dialogs never race with Settings pages.
     */
    fun setMode(context: Context, mode: Int) {
        val appContext = context.applicationContext
        val normalized = if (mode == MODE_NOTIFICATION) MODE_NOTIFICATION else MODE_BROADCAST
        appContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putInt(KEY_MODE, normalized)
            .putLong(KEY_MODE_CHANGED_AT, System.currentTimeMillis())
            .apply()
        RcsFallbackSettings.setNotifEnabled(appContext, normalized == MODE_NOTIFICATION)
        runCatching { SmsInboxObserverController.refresh(appContext) }
        runCatching { SmsInboxObserverController.resetCursorToNow(appContext) }
        runCatching {
            if (normalized == MODE_NOTIFICATION) {
                SmsBroadcastRegistrar.stop(appContext)
            } else {
                SmsBroadcastRegistrar.start(appContext)
            }
        }
    }

    fun titleOf(mode: Int): String = when (mode) {
        MODE_NOTIFICATION -> "免短信权限模式（纯通知直收）"
        else -> "极速模式（广播直发 + 自动补卡槽）"
    }

    fun shortLabelOf(mode: Int): String = when (mode) {
        MODE_NOTIFICATION -> "免短信权限模式"
        else -> "极速模式"
    }

    data class InboxSubCandidate(
        val dateMs: Long,
        val address: String?,
        val body: String?,
        val subId: Int?,
    )

    /**
     * Pure matching rule for filling missing SIM/subscription metadata from the SMS inbox
     * when a broadcast arrived without slot/sub_id extras.
     *
     * Unlike SMSHelper's `read=0 and protocol=0 LIMIT 1` query (which drops the first of two
     * back-to-back SMS and skips already-read rows), this matches by body + time window so
     * consecutive messages never steal each other's SIM slot.
     */
    fun pickMatchingSubscriptionId(
        candidates: List<InboxSubCandidate>,
        body: String,
        receivedAtMs: Long,
        windowBeforeMs: Long = 120_000L,
        windowAfterMs: Long = 30_000L,
    ): Int? {
        if (body.isBlank()) return null
        return candidates.asSequence()
            .filter { it.subId != null && it.subId >= 0 }
            .filter { it.dateMs in (receivedAtMs - windowBeforeMs)..(receivedAtMs + windowAfterMs) }
            .filter { cand ->
                val candBody = cand.body.orEmpty()
                candBody.isNotBlank() && RcsMessageCore.bodiesRepresentSameMessage(candBody, body)
            }
            .sortedByDescending { it.dateMs }
            .mapNotNull { it.subId }
            .firstOrNull()
    }
}
