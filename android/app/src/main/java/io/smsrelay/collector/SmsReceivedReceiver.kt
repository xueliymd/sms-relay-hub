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
        val action = intent.action ?: return
        if (action != Telephony.Sms.Intents.SMS_RECEIVED_ACTION &&
            action != OPPO_SPEECH_SMS_ACTION
        ) return
        val appContext = context.applicationContext
        val broadcastReceivedAtMillis = System.currentTimeMillis()
        val broadcastReceivedElapsedNanos = SystemClock.elapsedRealtimeNanos()

        // Pure in-memory PDU decode (< 1 ms). Never do Binder/DB/Network calls on main thread.
        val messages = runCatching { Telephony.Sms.Intents.getMessagesFromIntent(intent) }
            .getOrNull().orEmpty()
        if (messages.isEmpty()) return
        val sender = messages.firstNotNullOfOrNull {
            it.displayOriginatingAddress ?: it.originatingAddress
        } ?: "未知号码"
        val body = messages.joinToString(separator = "") { it.messageBody.orEmpty() }
        if (body.isBlank()) return
        val messageDate = messages.minOf { it.timestampMillis }

        // 1) Exact dedup ONLY against duplicate delivery of the SAME broadcast (manifest + runtime
        //    receiver both firing). Pure in-memory O(1) operation on main thread — NO SharedPreferences,
        //    NO JSON, NO Keystore decryption, NO Binder IPC on main thread.
        val bodyHash = SmsCrossChannelDeduplicator.sha256Hex(body)
        // Include sender + explicit subscription hint so two different SIMs or different senders
        // receiving identical text at the same moment are NEVER treated as the same broadcast.
        val subHintExtra = readExplicitSubscriptionRaw(intent)
        if (SmsCrossChannelDeduplicator.checkAndMarkBroadcastExact(
                appContext,
                body,
                messageDate,
                broadcastReceivedAtMillis,
                bodyHash,
                senderKey = sender,
                simKey = subHintExtra,
            )
        ) {
            return
        }

        // 2) Immediately mark handled in memory so DB fallback never races ahead (even if mode/filter check later skips).
        //    Mode/filter skipping also releases the claim below so notification channel isn't blocked by stale mark.
        runCatching {
            SmsInboxObserverController.markBroadcastHandled(
                appContext,
                sender,
                body,
                messageDate,
                broadcastReceivedAtMillis,
                bodyHash,
            )
        }

        // 3) Everything that touches disk/config/SharedPreferences/Keystore/Binder runs on background executor.
        val pendingResult = goAsync()
        captureExecutor.execute {
            var handedOffToRunner = false
            try {
                if (SmsIntakeMode.isNotificationMode(appContext)) {
                    SmsRelayStatusStore(appContext).record("免短信权限模式：短信已由通知直收通道处理")
                    return@execute
                }
                if (!ForwardingFilterSettings.shouldForward(appContext, body)) {
                    SmsRelayStatusStore(appContext).record("已按可选短信过滤规则跳过（非验证码/营销短信）")
                    return@execute
                }
                val config = SmsRelayRuntime.config(appContext)
                if (config != null && RelaySwitch.isEnabled(appContext)) {
                    RelayHttp.warmUpAsync(config.baseUrl)
                }
                val subscriptionHints = SmsSubscriptionHintResolver.resolve(
                    extras = readSubscriptionExtras(intent),
                    messageSubscriptionIds = messages.map(::readMessageSubscriptionId),
                    activeSims = SmsInboxSubscriptionLookup.activeSims(appContext),
                )

                if (config == null) {
                    SmsRelayStatusStore(appContext).record("失败：尚未配置设备")
                    return@execute
                }

                // Only sleep briefly for inbox enrichment when broadcast truly lacked SIM hints.
                var effectiveSlotHint = subscriptionHints.slotIndex
                var effectiveSubIdHint = subscriptionHints.subscriptionId
                if (effectiveSlotHint == null && effectiveSubIdHint != null) {
                    if (android.os.Build.VERSION.SDK_INT >= 29) {
                        effectiveSlotHint = runCatching {
                            android.telephony.SubscriptionManager.getSlotIndex(effectiveSubIdHint)
                        }.getOrNull()?.takeIf { it >= 0 && it < 100 }
                    }
                }
                if (effectiveSlotHint == null) {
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
                        effectiveSubIdHint = enriched.subscriptionId ?: effectiveSubIdHint
                    } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                    } catch (_: Exception) {
                        // Enrichment is strictly best-effort; broadcast still goes out on time.
                    }
                }

                var subscriptionMetadataFailed = false
                val subscriptionSnapshot = try {
                    val primary = SmsRelayRuntime.captureSubscription(
                        context = appContext,
                        slotIndexHint = effectiveSlotHint,
                        subscriptionIdHint = effectiveSubIdHint,
                    )
                    if (primary.slotIndex != null || primary.phoneNumber != null) {
                        primary
                    } else {
                        val fallback = runCatching {
                            SubscriptionSnapshotProvider(appContext).captureActiveSimFallback(allowSingleIdentity = true)
                        }.getOrNull()
                        if (fallback != null && fallback.slotIndex != null) {
                            fallback
                        } else {
                            primary.copy(carrierName = primary.carrierName ?: fallback?.carrierName)
                        }
                    }
                } catch (_: Exception) {
                    subscriptionMetadataFailed = true
                    null
                }
                runCatching { SimProfileReporter.offerObserved(appContext, subscriptionSnapshot) }
                val finalSlotHint = subscriptionSnapshot?.slotIndex ?: effectiveSlotHint

                val payload = SmsRelayPayload.fromSms(
                    sender = sender,
                    body = body,
                    messageDateMillis = messageDate,
                    receivedAtMillis = broadcastReceivedAtMillis,
                    simSlot = finalSlotHint,
                    subscriptionSnapshot = subscriptionSnapshot,
                    collectorInstanceId = CollectorIdentityStore(appContext).getOrCreate(),
                    collectorVersion = BuildConfig.VERSION_NAME,
                    collectorMode = "android_app",
                )

                val repository = SmsRelayRuntime.repository(appContext)
                // Always complete Future with true on completion: insert returning false only means the row
                // ALREADY existed in DB (dedup insert), NOT that persistence failed.
                val persistFuture = dbExecutor.submit(Callable { repository.enqueue(payload); true })

                if (!RelaySwitch.isEnabled(appContext)) {
                    runCatching { persistFuture.get(5, TimeUnit.SECONDS) }
                    SmsRelayStatusStore(appContext).record("已加入本地队列（转发已暂停，恢复后自动补传）")
                    return@execute
                }

                ImmediateUploadPayloadStore.offer(payload, broadcastReceivedElapsedNanos, persistFuture)
                SmsRelayStatusStore(appContext).record(
                    if (subscriptionMetadataFailed) "已加入同步队列（SIM元数据暂不可用）" else "已加入同步队列",
                )
                SmsRelayUploadRunner.triggerImmediate(appContext, payload.clientMessageId) {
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

    private fun readExplicitSubscriptionRaw(intent: Intent): String {
        val extras = intent.extras ?: return ""
        for (key in listOf(
            "android.telephony.extra.SUBSCRIPTION_INDEX", "subscription", "sub_id", "slot",
        )) {
            val v = runCatching { extras.get(key) }.getOrNull()
            if (v != null) return "${'$'}key=${'$'}v"
        }
        return ""
    }

    private fun readSubscriptionExtras(intent: Intent): Map<String, Any?> = buildMap {
        val extras = intent.extras ?: return@buildMap
        val keys = LinkedHashSet<String>().apply {
            addAll(SmsSubscriptionHintResolver.relevantKeys())
            for (key in extras.keySet()) {
                val lower = key.lowercase(java.util.Locale.ROOT)
                if (lower in setOf("simid", "slotindex", "slotnumber", "subid", "phoneid")) add(key)
            }
        }
        for (key in keys) {
            val value = try {
                extras.get(key)
            } catch (_: SecurityException) {
                null
            } catch (_: RuntimeException) {
                null
            }
            if (value != null && (value is Number || value is String || value is IntArray || value is LongArray)) {
                put(key, value)
            }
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
        const val OPPO_SPEECH_SMS_ACTION = "android.provider.OppoSpeechAssist.SMS_RECEIVED"
        const val INBOX_ENRICH_DELAY_MS = 450L
        val captureExecutor = Executors.newFixedThreadPool(4) { task ->
            Thread(task, "sms-relay-capture").apply { isDaemon = true }
        }
        val dbExecutor = Executors.newSingleThreadExecutor { task ->
            Thread(task, "sms-relay-db-enqueue").apply { isDaemon = true }
        }
    }
}
