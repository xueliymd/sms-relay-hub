package io.smsrelay.collector

import android.content.BroadcastReceiver
import android.content.Context
import android.content.IntentFilter
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Telephony
import android.util.Log

/**
 * Runtime SMS broadcast registration (pattern from upstream capcom6/android-sms-gateway).
 *
 * CRITICAL: we hand a real SmsReceivedReceiver() instance to framework registerReceiver() so the
 * system itself invokes onReceive() with a valid mPendingResult. Never call onReceive() manually on
 * a new instance — goAsync() would throw because mPendingResult is only populated by the framework.
 *
 * Both manifest and runtime paths enforce `android.permission.BROADCAST_SMS` so third-party apps
 * cannot forge SMS broadcasts into us. Exact fingerprint dedup in SmsReceivedReceiver prevents
 * double upload when both receivers fire for the same broadcast.
 */
object SmsBroadcastRegistrar {
    private const val TAG = "SmsBroadcastReg"
    private const val BROADCAST_PERMISSION = "android.permission.BROADCAST_SMS"
    private const val OPPO_SPEECH_SMS_ACTION = "android.provider.OppoSpeechAssist.SMS_RECEIVED"

    @Volatile
    private var registered: Boolean = false
    private var activeReceiver: BroadcastReceiver? = null

    @Synchronized
    fun start(context: Context) {
        if (registered) return
        if (!RelaySwitch.isEnabled(context) || SmsIntakeMode.isNotificationMode(context)) {
            return
        }
        val appContext = context.applicationContext
        val receiver: BroadcastReceiver = SmsReceivedReceiver()
        val handler = Handler(Looper.getMainLooper())
        val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            Context.RECEIVER_EXPORTED
        } else {
            0
        }

        val filters = listOf(
            // Single filter so a single registerReceiver() handles unregister cleanly.
            IntentFilter().apply {
                addAction(Telephony.Sms.Intents.SMS_RECEIVED_ACTION)
                addAction(OPPO_SPEECH_SMS_ACTION)
                priority = 2147483647
            },
        )

        var anyRegistered = false
        for (filter in filters) {
            val ok = runCatching {
                if (Build.VERSION.SDK_INT >= 33) {
                    appContext.registerReceiver(
                        receiver,
                        filter,
                        BROADCAST_PERMISSION,
                        handler,
                        flags,
                    )
                } else {
                    appContext.registerReceiver(
                        receiver,
                        filter,
                        BROADCAST_PERMISSION,
                        handler,
                    )
                }
                true
            }.onFailure { Log.w(TAG, "registerReceiver failed for ${filter.toString()}", it) }
                .getOrDefault(false)
            if (ok) anyRegistered = true
        }

        if (anyRegistered) {
            activeReceiver = receiver
            registered = true
        }
    }

    @Synchronized
    fun stop(context: Context) {
        if (!registered) return
        val receiver = activeReceiver
        if (receiver != null) {
            runCatching { context.applicationContext.unregisterReceiver(receiver) }
        }
        activeReceiver = null
        registered = false
    }
}
