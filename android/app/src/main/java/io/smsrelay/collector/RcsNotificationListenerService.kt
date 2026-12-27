package io.smsrelay.collector

import android.app.Notification
import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.os.SystemClock
import android.provider.Telephony
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import androidx.core.content.ContextCompat
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Optional RCS / 5G-message / network-SMS fallback using message-app notifications.
 *
 * Only processes packages dynamically resolved as messaging apps (never WeChat/banks even if
 * they hold RECEIVE_SMS). Waits [RcsMessageCore.NOTIFICATION_SETTLE_DELAY_MS] before acting and
 * cross-checks the SMS inbox so ordinary SMS (exact sender, sub_id, full body) wins via broadcast,
 * while true RCS messages — which never emit SMS_RECEIVED — are still forwarded from notifications.
 */
class RcsNotificationListenerService : NotificationListenerService() {
    private val settleExecutor = Executors.newSingleThreadScheduledExecutor { task ->
        Thread(task, "rcs-notif-settle").apply { isDaemon = true }
    }
    private val freshnessGuard = RcsMessageCore.NotificationFreshnessGuard()

    override fun onListenerConnected() {
        super.onListenerConnected()
        freshnessGuard.markConnected(System.currentTimeMillis())
        listenerConnected = true
    }

    override fun onListenerDisconnected() {
        listenerConnected = false
        super.onListenerDisconnected()
        if (RcsFallbackSettings.isNotifEnabled(this) || SmsIntakeMode.isNotificationMode(this)) {
            runCatching {
                requestRebind(ComponentName(this, RcsNotificationListenerService::class.java))
            }
        }
    }

    override fun onDestroy() {
        listenerConnected = false
        runCatching { settleExecutor.shutdownNow() }
        super.onDestroy()
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        try {
            handlePosted(sbn ?: return)
        } catch (_: Exception) {
            // Never let an exception escape a listener callback: Android unbinds crashing listeners.
        }
    }

    private fun handlePosted(sbn: StatusBarNotification) {
        val appContext = applicationContext
        val notifOnlyMode = SmsIntakeMode.isNotificationMode(appContext)
        if (!notifOnlyMode && !RcsFallbackSettings.isNotifEnabled(appContext)) return
        if (sbn.packageName == packageName) return
        // Skip work profile / dual-app user notifications to avoid cross-profile surprises.
        if (sbn.userId != 0) return
        val notification = sbn.notification ?: return
        val extras = notification.extras
        val isGroupSummary = (notification.flags and Notification.FLAG_GROUP_SUMMARY) != 0 ||
            extras.getBoolean("android.isGroupSummary", false)
        if (
            RcsMessageCore.shouldSkipNotification(
                category = notification.category,
                isOngoing = sbn.isOngoing || (notification.flags and Notification.FLAG_ONGOING_EVENT) != 0,
                isGroupSummary = isGroupSummary,
                isClearable = sbn.isClearable,
                hasForegroundServiceFlag = (notification.flags and Notification.FLAG_FOREGROUND_SERVICE) != 0,
            )
        ) {
            return
        }
        val allowedPackages = RcsEnvironmentProbe.messagingPackages(appContext)
        if (sbn.packageName !in allowedPackages) return

        // Baseline barrier for mode switches: even if this service was already connected hours
        // ago (so onListenerConnected won't fire again), never replay shade notifications posted
        // before the user switched into pure notification mode.
        if (notifOnlyMode) {
            val changedAt = SmsIntakeMode.modeChangedAtMs(appContext)
            if (changedAt > 0L && sbn.postTime in 1 until (changedAt - 5_000L)) {
                RcsFallbackSettings.recordHistorySkipped(appContext)
                return
            }
        }

        val nowMs = System.currentTimeMillis()
        val extracted = RcsNotificationParser.extract(notification)
        val fresh = freshnessGuard.selectFresh(
            key = sbn.key.orEmpty(),
            postTimeMs = sbn.postTime,
            nowMs = nowMs,
            candidates = extracted.candidates,
            fallbackTitle = extracted.fallbackTitle,
            fallbackBodies = extracted.fallbackBodies,
        )
        if (fresh.skippedPreexisting) RcsFallbackSettings.recordHistorySkipped(appContext)
        if (fresh.sawFreshRedacted) RcsFallbackSettings.recordRedactedSkipped(appContext)
        if (fresh.messages.isEmpty()) return

        val titleHint = extracted.fallbackTitle.orEmpty()
        val delayMs = if (notifOnlyMode) {
            // Pure notification mode: deliver immediately (like SMSHelper mode 3), no settle wait.
            0L
        } else {
            RcsMessageCore.NOTIFICATION_SETTLE_DELAY_MS
        }
        // Heavy hint work (nested Bundle scan + SubscriptionManager binder IPC) runs on our
        // background executor, never on the system notification-listener binder thread.
        val groupKey = sbn.groupKey
        try {
            settleExecutor.schedule(
                {
                    runCatching {
                        val hintSubId = readSubscriptionHint(notification, groupKey)
                        val hintSlot = readSlotHint(notification, groupKey, titleHint)
                        if (delayMs <= 0L) {
                            for ((sender, body) in fresh.messages) {
                                deliverAfterSettle(appContext, sender, body, hintSubId, hintSlot, true, sbn.key)
                            }
                        } else {
                            for ((sender, body) in fresh.messages) {
                                settleExecutor.schedule(
                                    {
                                        runCatching {
                                            deliverAfterSettle(appContext, sender, body, hintSubId, hintSlot, false, sbn.key)
                                        }
                                    },
                                    delayMs,
                                    TimeUnit.MILLISECONDS,
                                )
                            }
                        }
                    }
                },
                0L,
                TimeUnit.MILLISECONDS,
            )
        } catch (_: RuntimeException) {
            // Executor may be shutting down on service destroy; drop safely.
        }
    }

    private fun deliverAfterSettle(
        appContext: Context,
        sender: String,
        body: String,
        subId: Int?,
        slotHint: Int?,
        notifOnlyMode: Boolean,
        sbnKey: String?,
    ) {
        if (!notifOnlyMode && !RcsFallbackSettings.isNotifEnabled(appContext)) return
        if (!RcsEnvironmentProbe.isNotificationAccessGranted(appContext)) return
        if (RcsMessageCore.isRedactedOrMasked(body)) {
            RcsFallbackSettings.recordRedactedSkipped(appContext)
            return
        }
        if (!ForwardingFilterSettings.shouldForward(appContext, body)) {
            SmsRelayStatusStore(appContext).record("已按可选短信过滤规则跳过（模式三）")
            return
        }
        val nowMs = System.currentTimeMillis()
        if (!notifOnlyMode && isAlreadyInSmsInbox(appContext, body, nowMs)) {
            // Ordinary SMS already written to Telephony inbox: let broadcast/observer upload it
            // with exact sub_id, phone-number sender and full untruncated body.
            SmsCrossChannelDeduplicator.checkAndMark(appContext, sender, body, nowMs)
            RcsFallbackSettings.recordDedupSkipped(appContext)
            return
        }
        if (SmsRelayRuntime.config(appContext) == null) {
            SmsRelayStatusStore(appContext).record("失败：尚未配置设备")
            return
        }
        if (SmsCrossChannelDeduplicator.checkAndMark(appContext, sender, body, nowMs)) {
            RcsFallbackSettings.recordDedupSkipped(appContext)
            return
        }

        val effectiveSubId = resolveSafeSubscriptionId(appContext, subId, slotHint)
        var snapshot = runCatching {
            SmsRelayRuntime.captureSubscription(appContext, slotHint, effectiveSubId)
        }.getOrNull()
        if (snapshot?.slotIndex == null && subId == null && slotHint == null) {
            // Mode 3 phone-permission fallback (same as SMSHelper SIM display via READ_PHONE_STATE):
            // single active SIM -> exact slot/number; dual SIM -> never guesses, only shared carrier.
            val phoneFallback = runCatching {
                SubscriptionSnapshotProvider(appContext).captureActiveSimFallback(allowSingleIdentity = true)
            }.getOrNull()
            if (phoneFallback != null) {
                snapshot = phoneFallback
            }
        }
        val payload = SmsRelayPayload.fromRcsNotification(
            sender = sender,
            body = body,
            capturedAtMillis = nowMs,
            simSlot = snapshot?.slotIndex,
            subscriptionSnapshot = snapshot,
            collectorInstanceId = CollectorIdentityStore(appContext).getOrCreate(),
            collectorMode = "android_app",
        )
        val repository = SmsRelayRuntime.repository(appContext)
        val persistFuture = dbExecutor.submit(Callable { repository.enqueue(payload) })
        RcsFallbackSettings.recordForwarded(appContext, "notif")
        if (!RelaySwitch.isEnabled(appContext)) {
            SmsRelayStatusStore(appContext).record("5G/RCS 兜底已加入本地队列（转发已暂停）")
            return
        }
        ImmediateUploadPayloadStore.offer(
            payload,
            SystemClock.elapsedRealtimeNanos(),
            persistFuture,
        )
        SmsRelayUploadRunner.triggerImmediate(appContext)
        if (RcsFallbackSettings.isClearNotifAfterForward(appContext) && !sbnKey.isNullOrBlank()) {
            runCatching { cancelNotification(sbnKey) }
        }
    }

    private fun resolveSafeSubscriptionId(appContext: Context, subId: Int?, slotHint: Int?): Int? {
        if (subId != null && subId >= 0) return subId
        val hasPhoneState = ContextCompat.checkSelfPermission(appContext, Manifest.permission.READ_PHONE_STATE) ==
            PackageManager.PERMISSION_GRANTED
        if (!hasPhoneState) return null
        return runCatching {
            val sm = appContext.getSystemService(android.telephony.SubscriptionManager::class.java)
            val active = sm?.activeSubscriptionInfoList
            if (slotHint != null && slotHint >= 0) {
                active?.firstOrNull { it.simSlotIndex == slotHint }?.subscriptionId
            } else if (active != null && active.size == 1) {
                // Only single-SIM fallback; on dual-SIM phones guessing a default SIM could attach
                // SIM2's code to SIM1's phone number and mislead phone-scoped OTP scripts.
                active[0].subscriptionId
            } else {
                null
            }
        }.getOrNull()
    }

    private fun isAlreadyInSmsInbox(appContext: Context, body: String, nowMs: Long): Boolean {
        val hasRead = ContextCompat.checkSelfPermission(appContext, Manifest.permission.READ_SMS) ==
            PackageManager.PERMISSION_GRANTED
        if (!hasRead) return false
        if (RcsMessageCore.normalizeBody(body).isEmpty()) return false
        return runCatching {
            val cursor = appContext.contentResolver.query(
                Telephony.Sms.Inbox.CONTENT_URI,
                arrayOf("body", "date"),
                "date >= ?",
                arrayOf((nowMs - 60_000L).toString()),
                "date DESC LIMIT 25",
            ) ?: return false
            cursor.use { c ->
                val bodyIdx = c.getColumnIndex("body")
                if (bodyIdx < 0) return false
                while (c.moveToNext()) {
                    if (c.isNull(bodyIdx)) continue
                    if (RcsMessageCore.bodiesRepresentSameMessage(c.getString(bodyIdx), body)) return true
                }
            }
            false
        }.getOrDefault(false)
    }

    private fun readSubscriptionHint(notification: Notification, groupKey: String?): Int? {
        val extras = notification.extras ?: return null
        val directKeys = listOf(
            "sub_id", "subscription_id", "android.subscriptionId",
            "android.telephony.extra.SUBSCRIPTION_ID", "android.telephony.extra.SUBSCRIPTION_INDEX",
            "subscription", "subscriptionId", "subId",
        )
        for (key in directKeys) {
            val value = NotificationSlotHintParser.parseNonNegativeInt(extras.get(key))
            if (value != null) return value
        }
        for (key in extras.keySet()) {
            val lower = key.lowercase()
            if (("sub_id" in lower || "subscription" in lower || "sim_id" in lower) && "slot" !in lower) {
                val value = NotificationSlotHintParser.parseNonNegativeInt(extras.get(key))
                if (value != null) return value
            }
        }
        // Nested bundles / PendingIntent intent extras / deep-link URI strings
        scanNestedForHint(extras, depth = 0)?.let { (sub, _) -> if (sub != null) return sub }
        val piData = readPendingIntentData(notification)
        NotificationSlotHintParser.subIdFromKeyValueText(piData)?.let { return it }
        NotificationSlotHintParser.subIdFromKeyValueText(groupKey)?.let { return it }
        return null
    }

    private fun readSlotHint(notification: Notification, groupKey: String?, title: String): Int? {
        val extras = notification.extras ?: return null
        val directKeys = listOf(
            "slot", "slot_index", "slot_id", "slotId", "sim_slot",
            "android.telephony.extra.SLOT_INDEX", "phone_id", "phoneId",
            "com.android.phone.extra.slot", "simnum", "simNum", "slotIndex",
        )
        for (key in directKeys) {
            val value = NotificationSlotHintParser.parseNonNegativeInt(extras.get(key))
            if (value != null) return value
        }
        for (key in extras.keySet()) {
            if ("slot" in key.lowercase() || "phone_id" in key.lowercase()) {
                val value = NotificationSlotHintParser.parseNonNegativeInt(extras.get(key))
                if (value != null) return value
            }
        }
        scanNestedForHint(extras, depth = 0)?.let { (_, slot) -> if (slot != null) return slot }
        val piData = readPendingIntentData(notification)
        NotificationSlotHintParser.slotFromKeyValueText(piData)?.let { return it }
        NotificationSlotHintParser.slotFromKeyValueText(groupKey)?.let { return it }
        // Human title hints like "卡1" / "SIM2" / "主卡"
        NotificationSlotHintParser.slotFromTitle(title)?.let { return it }
        // User-custom SIM display names (e.g. user named SIM1 "移动主号") matched uniquely
        return matchActiveSubscriptionByTitle(appContext = applicationContext, title = title)
            ?.let { (_, slot) -> slot }
    }

    private fun readPendingIntentData(notification: Notification): String? {
        // Only public extras (never reflect on hidden framework fields blocked by Android P+).
        val extras = notification.extras ?: return null
        for (key in listOf("android.intent.extra.INTENT", "intent", "android.intent.extra.DATA")) {
            val raw = extras.get(key)
            when (raw) {
                is String -> if (raw.isNotBlank()) return raw
                is android.net.Uri -> return raw.toString()
            }
        }
        return null
    }

    private fun scanNestedForHint(bundle: android.os.Bundle?, depth: Int): Pair<Int?, Int?>? {
        if (bundle == null || depth > 3) return null
        var foundSub: Int? = null
        var foundSlot: Int? = null
        for (key in bundle.keySet()) {
            val lower = key.lowercase()
            val value = bundle.get(key)
            if (value is android.os.Bundle) {
                val nested = scanNestedForHint(value, depth + 1)
                if (nested != null) {
                    if (foundSub == null && nested.first != null) foundSub = nested.first
                    if (foundSlot == null && nested.second != null) foundSlot = nested.second
                }
            } else {
                if (foundSlot == null && ("slot" in lower || "phone_id" in lower)) {
                    foundSlot = NotificationSlotHintParser.parseNonNegativeInt(value)
                }
                if (foundSub == null && ("sub_id" in lower || "subscription" in lower) && "slot" !in lower) {
                    foundSub = NotificationSlotHintParser.parseNonNegativeInt(value)
                }
            }
        }
        return if (foundSub != null || foundSlot != null) foundSub to foundSlot else null
    }

    private fun matchActiveSubscriptionByTitle(appContext: Context, title: String): Pair<Int, Int>? {
        if (title.isBlank()) return null
        if (ContextCompat.checkSelfPermission(appContext, Manifest.permission.READ_PHONE_STATE) !=
            PackageManager.PERMISSION_GRANTED
        ) return null
        val nowMs = System.currentTimeMillis()
        val cached = cachedActiveSimLabels
        val labels: List<Triple<Int, Int, String>> = if (
            cached != null && nowMs - cached.first in 0 until SIM_LABEL_CACHE_TTL_MS
        ) {
            cached.second
        } else {
            val sm = appContext.getSystemService(android.telephony.SubscriptionManager::class.java)
                ?: return null
            val loaded = runCatching {
                sm.activeSubscriptionInfoList.orEmpty().mapNotNull { info ->
                    val display = info.displayName?.toString()?.trim().orEmpty()
                    if (display.length >= 2 && info.simSlotIndex >= 0) {
                        Triple(info.subscriptionId, info.simSlotIndex, display)
                    } else null
                }
            }.getOrNull() ?: return null
            cachedActiveSimLabels = nowMs to loaded
            loaded
        }
        if (labels.size < 2) return null
        val matches = labels.filter { (_, _, display) ->
            title != display && title.contains(display)
        }
        return if (matches.size == 1) {
            val (subId, slot, _) = matches[0]
            subId to slot
        } else {
            null
        }
    }

    companion object {
        @Volatile
        var listenerConnected: Boolean = false
            private set

        private val dbExecutor = Executors.newSingleThreadExecutor { task ->
            Thread(task, "rcs-notif-db").apply { isDaemon = true }
        }

        private const val SIM_LABEL_CACHE_TTL_MS = 15_000L
        @Volatile
        private var cachedActiveSimLabels: Pair<Long, List<Triple<Int, Int, String>>>? = null
    }
}
