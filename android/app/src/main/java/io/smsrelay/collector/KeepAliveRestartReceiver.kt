package io.smsrelay.collector

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * 最近任务划掉 / 进程被回收后的延迟复活锚点。
 * AlarmManager + WorkManager 双通道：ROM 限制其中一条时另一条仍能拉回。
 */
class KeepAliveRestartReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != ACTION_RESTART_SERVICE) return
        if (!RelaySwitch.isEnabled(context)) return
        if (SmsRelayRuntime.config(context) == null) return
        runCatching { BackgroundRuntime.tryStart(context) }
        runCatching { KeepAliveWatchdog.enqueuePeriodicWorker(context) }
        runCatching { SmsRelayUploadRunner.trigger(context) }
        runCatching { RelayTileService.requestSync(context) }
    }

    companion object {
        const val ACTION_RESTART_SERVICE = "io.smsrelay.collector.action.RESTART_SERVICE"
        private const val RESTART_FALLBACK_WORK_NAME = "sms-relay-restart-fallback"
        private const val RESTART_REQUEST_CODE = 3101

        fun scheduleRestart(context: Context, delayMs: Long = 1_500L) {
            if (!RelaySwitch.isEnabled(context)) return
            if (SmsRelayRuntime.config(context) == null) return
            val appContext = context.applicationContext

            val pendingIntent = PendingIntent.getBroadcast(
                appContext,
                RESTART_REQUEST_CODE,
                Intent(ACTION_RESTART_SERVICE, null, appContext, KeepAliveRestartReceiver::class.java),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            val alarmManager = appContext.getSystemService(AlarmManager::class.java)
            val triggerAt = System.currentTimeMillis() + delayMs.coerceAtLeast(500L)
            val exactSet = runCatching {
                alarmManager?.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pendingIntent)
            }.isSuccess
            if (!exactSet) {
                runCatching {
                    alarmManager?.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pendingIntent)
                }
            }

            // WorkManager 兜底（延迟 ~10 秒，无网络约束，专门负责拉起进程与服务）。
            runCatching {
                val request = OneTimeWorkRequestBuilder<RestartFallbackWorker>()
                    .setInitialDelay(10, TimeUnit.SECONDS)
                    .build()
                WorkManager.getInstance(appContext)
                    .enqueueUniqueWork(RESTART_FALLBACK_WORK_NAME, ExistingWorkPolicy.REPLACE, request)
            }
        }
    }
}

class RestartFallbackWorker(
    appContext: Context,
    params: WorkerParameters,
) : CoroutineWorker(appContext, params) {
    override suspend fun doWork(): Result {
        val context = applicationContext
        if (!RelaySwitch.isEnabled(context) || SmsRelayRuntime.config(context) == null) return Result.success()
        BackgroundRuntime.tryStart(context)
        KeepAliveWatchdog.enqueuePeriodicWorker(context)
        return withContext(Dispatchers.IO) {
            runCatching { SmsRelayUploadRunner.runOnce(context) }
            Result.success()
        }
    }
}
