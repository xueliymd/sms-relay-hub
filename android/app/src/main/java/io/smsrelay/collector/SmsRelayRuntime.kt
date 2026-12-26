package io.smsrelay.collector

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.telephony.SubscriptionManager
import androidx.core.content.ContextCompat

/** Process-local state shared by the SMS receiver and the foreground service. */
object SmsRelayRuntime {
    private val lock = Any()
    @Volatile private var appContext: Context? = null
    @Volatile private var configLoaded = false
    @Volatile private var cachedConfig: SmsRelayConfig? = null
    @Volatile private var snapshotCache: SubscriptionSnapshotCache? = null
    @Volatile private var queueRepository: SmsRelayQueueRepository? = null

    /**
     * 前台服务当前是否真的在运行。由 [SmsRelayForegroundService] 的
     * onCreate/onDestroy 维护。进程被系统杀死时该标志随进程一起消失，
     * 因此磁贴重新绑定时读到 false —— 恰好是"服务确实没在跑"的正确答案。
     */
    @Volatile var serviceActive: Boolean = false

    fun initialize(context: Context) {
        val applicationContext = context.applicationContext
        if (appContext == null) {
            synchronized(lock) {
                if (appContext == null) {
                    appContext = applicationContext
                    SmsRelayDatabase.get(applicationContext)
                    queueRepository = SmsRelayQueueRepository(applicationContext)
                    val cache = SubscriptionSnapshotCache(
                        ttlMillis = SUBSCRIPTION_CACHE_TTL_MS,
                    ) { slotIndex, subscriptionId ->
                        SubscriptionSnapshotProvider(applicationContext).capture(slotIndex, subscriptionId)
                    }
                    snapshotCache = cache
                    registerSubscriptionInvalidation(applicationContext, cache)
                }
            }
        }
        loadConfig(applicationContext)
    }

    private fun registerSubscriptionInvalidation(context: Context, cache: SubscriptionSnapshotCache) {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.READ_PHONE_STATE) !=
            PackageManager.PERMISSION_GRANTED
        ) return
        runCatching {
            val manager = context.getSystemService(SubscriptionManager::class.java) ?: return@runCatching
            manager.addOnSubscriptionsChangedListener(object : SubscriptionManager.OnSubscriptionsChangedListener() {
                override fun onSubscriptionsChanged() {
                    cache.clear()
                }
            })
        }
    }

    fun config(context: Context): SmsRelayConfig? {
        initialize(context)
        return cachedConfig
    }

    fun updateConfig(context: Context, config: SmsRelayConfig) {
        initialize(context)
        synchronized(lock) {
            cachedConfig = config
            configLoaded = true
        }
    }

    fun clearConfig() {
        synchronized(lock) {
            cachedConfig = null
            configLoaded = false
        }
    }

    fun captureSubscription(context: Context, slotIndexHint: Int?, subscriptionIdHint: Int?): SubscriptionSnapshot {
        initialize(context)
        return requireNotNull(snapshotCache).capture(slotIndexHint, subscriptionIdHint)
    }

    fun repository(context: Context): SmsRelayQueueRepository {
        initialize(context)
        return requireNotNull(queueRepository)
    }

    fun invalidateSubscriptionCache() {
        snapshotCache?.clear()
    }

    private fun loadConfig(context: Context) {
        if (configLoaded) return
        synchronized(lock) {
            if (!configLoaded) {
                cachedConfig = SmsRelayConfigStore(context).load()
                configLoaded = true
            }
        }
    }

    private const val SUBSCRIPTION_CACHE_TTL_MS = 60_000L
}

@SuppressLint("HardwareIds")
class SubscriptionSnapshotCache(
    private val ttlMillis: Long = DEFAULT_TTL_MS,
    private val clock: () -> Long = { System.nanoTime() / 1_000_000L },
    private val loader: (slotIndexHint: Int?, subscriptionIdHint: Int?) -> SubscriptionSnapshot,
) {
    private data class Key(val slotIndex: Int?, val subscriptionId: Int?)
    private data class Entry(val snapshot: SubscriptionSnapshot, val cachedAtElapsedMs: Long)

    private val lock = Any()
    private val values = mutableMapOf<Key, Entry>()

    fun capture(slotIndexHint: Int?, subscriptionIdHint: Int?): SubscriptionSnapshot {
        val key = Key(slotIndexHint, subscriptionIdHint)
        val now = clock()
        synchronized(lock) {
            values[key]?.let { entry ->
                val age = now - entry.cachedAtElapsedMs
                if (age in 0 until ttlMillis) return entry.snapshot
            }
        }
        val loaded = loader(slotIndexHint, subscriptionIdHint)
        synchronized(lock) {
            values[key] = Entry(loaded, clock())
        }
        return loaded
    }

    fun clear() {
        synchronized(lock) { values.clear() }
    }

    private companion object {
        const val DEFAULT_TTL_MS = 60_000L
    }
}
