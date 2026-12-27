package io.smsrelay.collector

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.app.NotificationCompat

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action
        if (action != Intent.ACTION_BOOT_COMPLETED &&
            action != Intent.ACTION_MY_PACKAGE_REPLACED &&
            action != "android.intent.action.QUICKBOOT_POWERON" &&
            action != "htc.intent.action.QUICKBOOT_POWERON"
        ) return
        if (action == Intent.ACTION_MY_PACKAGE_REPLACED) {
            // MIUI resets private AppOps (OP_READ_NOTIFICATION_SMS = 10018) back to "ignore" on APK updates.
            // Detect it 3s after package scan settles and remind user with a one-tap system dialog notification.
            val pendingResult = goAsync()
            Thread {
                try {
                    Thread.sleep(3_000L)
                    runCatching { notifyIfMiuiNotificationSmsBlocked(context.applicationContext) }
                    runCatching { SmsInboxObserverController.refresh(context.applicationContext) }
                } finally {
                    runCatching { pendingResult.finish() }
                }
            }.start()
        }
        if (SmsRelayRuntime.config(context) == null) return
        // 用户在磁贴/主界面暂停转发时，开机与应用更新都不应擅自恢复。
        if (!RelaySwitch.isEnabled(context)) return
        runCatching { BackgroundRuntime.start(context) }
        runCatching { KeepAliveWatchdog.enqueuePeriodicWorker(context) }
        runCatching { SmsRelayUploadRunner.trigger(context) }
        runCatching { UploadScheduler.enqueue(context) }
    }

    private fun notifyIfMiuiNotificationSmsBlocked(context: Context) {
        if (!SmsDeliveryRestriction.isMiuiRom(context)) return
        if (SmsDeliveryRestriction.isMiuiNotificationSmsAllowed(context)) return

        val tapIntent = Intent("miui.intent.action.APP_PERM_EDITOR")
            .putExtra("extra_pkgname", context.packageName)
            .putExtra("extra_show_perm", 9007199254740992L)
        val pi = PendingIntent.getActivity(
            context,
            7012,
            tapIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            manager.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "短信拦截提醒", NotificationManager.IMPORTANCE_HIGH),
            )
        }
        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_notify_error)
            .setContentTitle("更新后 MIUI 重置了「通知类短信」权限")
            .setContentText("服务号/平台验证码短信可能被系统拦截，点此一键恢复开启")
            .setContentIntent(pi)
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_REMINDER)
            .build()
        runCatching { manager.notify(7012, notification) }
    }

    private companion object {
        const val CHANNEL_ID = "relay_miui_ops_alert"
    }
}
