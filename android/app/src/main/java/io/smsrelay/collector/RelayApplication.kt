package io.smsrelay.collector

import android.app.Application
import android.net.ConnectivityManager
import android.net.Network
import java.util.concurrent.Executors

class RelayApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        SmsRelayRuntime.initialize(this)
        SmsCrossChannelDeduplicator.preWarm(this)
        SmsInboxObserverController.preWarm(this)
        runCatching { SmsBroadcastRegistrar.start(this) }
        runCatching { SmsInboxObserverController.ensureStarted(this) }

        // 进程被任何入口拉起时把看门狗与初始拉起放到后台线程，避免拖慢 SMS_RECEIVED 冷启动。
        appInitExecutor.execute {
            runCatching {
                runCatching { SmsInboxObserverController.ensureStarted(this) }
                if (SmsRelayRuntime.config(this) != null && RelaySwitch.isEnabled(this)) {
                    BackgroundRuntime.start(this)
                    KeepAliveWatchdog.enqueuePeriodicWorker(this)
                    SmsRelayUploadRunner.trigger(this)
                    runCatching { VoiceUploadQueue.enqueuePendingSweep(this) }
                    SmsRelayRuntime.config(this)?.let { RelayHttp.warmUpAsync(it.baseUrl) }
                }
            }
        }

        // 网络恢复立即预热连接并补传本地队列（不必等 WorkManager 最长 15 分钟/30 秒退避）。
        runCatching {
            val connectivity = getSystemService(ConnectivityManager::class.java)
            connectivity?.registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    appInitExecutor.execute {
                        runCatching {
                            if (!RelaySwitch.isEnabled(this@RelayApplication)) return@runCatching
                            val config = SmsRelayRuntime.config(this@RelayApplication) ?: return@runCatching
                            RelayHttp.warmUpAsync(config.baseUrl)
                            SmsRelayUploadRunner.trigger(this@RelayApplication)
                            runCatching { VoiceUploadQueue.enqueuePendingSweep(this@RelayApplication) }
                        }
                    }
                }
            })
        }
    }

    private companion object {
        val appInitExecutor = Executors.newSingleThreadExecutor { task ->
            Thread(task, "sms-relay-app-init").apply { isDaemon = true }
        }
    }
}
