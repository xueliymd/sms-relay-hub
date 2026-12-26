package io.smsrelay.collector

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import android.provider.Telephony
import android.telephony.SmsMessage
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class SmsReceivedReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Telephony.Sms.Intents.SMS_RECEIVED_ACTION) return
        val appContext = context.applicationContext
        val broadcastReceivedAtMillis = System.currentTimeMillis()
        val broadcastReceivedElapsedNanos = SystemClock.elapsedRealtimeNanos()
        val messages = Telephony.Sms.Intents.getMessagesFromIntent(intent)
        if (messages.isEmpty()) return
        val sender = messages.firstNotNullOfOrNull { it.displayOriginatingAddress ?: it.originatingAddress } ?: "Unknown sender"
        val body = messages.joinToString(separator = "") { it.messageBody.orEmpty() }
        if (body.isBlank()) return
        val messageDate = messages.minOf { it.timestampMillis }
        val subscriptionHints = SmsSubscriptionHintResolver.resolve(
            extras = readSubscriptionExtras(intent),
            messageSubscriptionIds = messages.map(::readMessageSubscriptionId),
        )
        val pendingResult = goAsync()

        // Pooled warm threads keep JCA Cipher/Mac thread-locals hot; no raw Thread allocation per SMS.
        captureExecutor.execute {
            var handedOffToRunner = false
            try {
                if (SmsIntakeMode.isNotificationMode(appContext)) {
                    // Mutually exclusive Mode 3: notification listener is the sole upload path.
                    SmsRelayStatusStore(appContext).record("免短信权限模式：短信已由通知直收通道处理")
                    return@execute
                }
                val config = SmsRelayRuntime.config(appContext)
                if (config == null) {
                    SmsRelayStatusStore(appContext).record("失败：尚未配置设备")
                    return@execute
                }
                if (SmsCrossChannelDeduplicator.checkAndMark(appContext, sender, body, broadcastReceivedAtMillis)) {
                    SmsRelayStatusStore(appContext).record("已由兜底通道捕获（跨通道去重跳过）")
                    return@execute
                }
                // Start TCP/TLS handshake immediately, in parallel with SIM lookup and local DB encryption.
                RelayHttp.warmUpAsync(config.baseUrl)

                // If the OEM broadcast omitted slot/sub_id extras, give the system SMS provider a brief
                // moment to finish writing the row and read only the matching row's sub_id (never read=0,
                // never latest-1, so back-to-back SMS keep their own SIM and none is dropped).
                var effectiveSlotHint = subscriptionHints.slotIndex
                var effectiveSubIdHint = subscriptionHints.subscriptionId
                if (effectiveSlotHint == null && effectiveSubIdHint == null) {
                    try {
                        Thread.sleep(INBOX_ENRICH_DELAY_MS)
                        val enriched = SmsInboxSubscriptionLookup.enrich(
                            appContext,
                            body,
                            broadcastReceivedAtMillis,
                            effectiveSubIdHint,
                            effectiveSlotHint,
                        )
                        effectiveSlotHint = enriched.slotIndex
                        effectiveSubIdHint = enriched.subscriptionId
                    } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                    } catch (_: Exception) {
                        // Enrichment is strictly best-effort; broadcast still goes out on time.
                    }
                }

                // SIM metadata is enrichment only. A vendor/telephony provider can temporarily reject
                // or omit SubscriptionInfo while the SMS itself is already available.
                var subscriptionMetadataFailed = false
                val subscriptionSnapshot = try {
                    SmsRelayRuntime.captureSubscription(
                        context = appContext,
                        slotIndexHint = effectiveSlotHint,
                        subscriptionIdHint = effectiveSubIdHint,
                    )
                } catch (_: Exception) {
                    subscriptionMetadataFailed = true
                    null
                }
                val payload = SmsRelayPayload.fromSms(
                    sender = sender,
                    body = body,
                    messageDateMillis = messageDate,
                    receivedAtMillis = broadcastReceivedAtMillis,
                    simSlot = effectiveSlotHint,
                    subscriptionSnapshot = subscriptionSnapshot,
                    collectorInstanceId = CollectorIdentityStore(appContext).getOrCreate(),
                    collectorVersion = BuildConfig.VERSION_NAME,
                    collectorMode = "android_app",
                )

                // Persist encrypted row asynchronously on a serial DB executor while the upload
                // runner starts HTTP immediately using the in-memory payload. The runner awaits
                // this Future before marking the DB row uploaded so local state cannot be lost.
                val repository = SmsRelayRuntime.repository(appContext)
                val persistFuture = dbExecutor.submit(Callable { repository.enqueue(payload) })

                // 用户已暂停转发：只落库不上报，恢复后由队列自动补传。
                if (!RelaySwitch.isEnabled(appContext)) {
                    runCatching { persistFuture.get(5, TimeUnit.SECONDS) }
                    SmsRelayStatusStore(appContext).record("已加入本地队列（转发已暂停，恢复后自动补传）")
                    return@execute
                }

                ImmediateUploadPayloadStore.offer(payload, broadcastReceivedElapsedNanos, persistFuture)
                SmsRelayStatusStore(appContext).record(
                    if (subscriptionMetadataFailed) {
                        "已加入同步队列（SIM元数据暂不可用）"
                    } else {
                        "已加入同步队列"
                    },
                )
                // Direct in-process uploader: do not start a new FGS per SMS on Android 15/OPlus.
                // Broadcast finish is tied to pass completion (with runner-side 8s hard cap).
                SmsRelayUploadRunner.triggerImmediate(appContext) {
                    runCatching { pendingResult.finish() }
                }
                handedOffToRunner = true
            } catch (_: Exception) {
                recordCaptureFailure(appContext)
            } finally {
                if (!handedOffToRunner) {
                    runCatching { pendingResult.finish() }
                }
            }
        }
    }

    private fun recordCaptureFailure(context: Context) {
        try {
            SmsRelayStatusStore(context).record(CAPTURE_FAILURE_STATUS)
        } catch (_: Exception) {
            // Status persistence must not turn a handled capture failure into an uncaught exception.
        }
    }

    private fun readSubscriptionExtras(intent: Intent): Map<String, Any?> = buildMap {
        SmsSubscriptionHintResolver.relevantKeys().forEach { key ->
            val value = try {
                intent.extras?.get(key)
            } catch (_: SecurityException) {
                null
            } catch (_: RuntimeException) {
                null
            }
            if (value != null) put(key, value)
        }
    }

    private fun readMessageSubscriptionId(message: SmsMessage): Int? {
        val methodValue = listOf("getSubscriptionId", "getSubId").firstNotNullOfOrNull { methodName ->
            runCatching {
                message.javaClass.getMethod(methodName).invoke(message)
            }.getOrNull() as? Number
        }?.toInt()?.takeIf { it >= 0 }
        if (methodValue != null) return methodValue

        return listOf("mSubId", "mSubscriptionId").firstNotNullOfOrNull { fieldName ->
            runCatching {
                message.javaClass.getDeclaredField(fieldName).apply { isAccessible = true }.get(message)
            }.getOrNull()
                .let { it as? Number }
                ?.toInt()
                ?.takeIf { it >= 0 }
        }
    }

    private companion object {
        const val CAPTURE_FAILURE_STATUS = "SMS capture failed"
        const val INBOX_ENRICH_DELAY_MS = 600L
        val captureExecutor = Executors.newFixedThreadPool(4) { task ->
            Thread(task, "sms-relay-capture").apply { isDaemon = true }
        }
        val dbExecutor = Executors.newSingleThreadExecutor { task ->
            Thread(task, "sms-relay-db-enqueue").apply { isDaemon = true }
        }
    }
}
