package io.smsrelay.collector

import android.content.Context
import android.net.ConnectivityManager
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import okhttp3.ConnectionPool
import okhttp3.Dispatcher
import okhttp3.OkHttpClient
import okhttp3.Request

/**
 * 全局共享 OkHttp 连接池：
 * - 不再像旧 HttpURLConnection 那样每次响应不读完就直接 disconnect()（导致每条短信都重新 TCP+TLS 握手）；
 * - HTTP/2 与 HTTP/1.1 keep-alive 自动复用连接，短信上报、指令轮询、指令回传、更新检查、语音上传共用同一连接；
 * - retryOnConnectionFailure(true)：若空闲连接已被对端关闭，OkHttp 自动换新连接透明重试。
 */
object RelayHttp {
    private val pool = ConnectionPool(16, 5, TimeUnit.MINUTES)

    val client: OkHttpClient = OkHttpClient.Builder()
        .connectionPool(pool)
        .dispatcher(
            Dispatcher().apply {
                maxRequests = 32
                maxRequestsPerHost = 8
            },
        )
        .retryOnConnectionFailure(true)
        .connectTimeout(5, TimeUnit.SECONDS)
        .writeTimeout(8, TimeUnit.SECONDS)
        .readTimeout(8, TimeUnit.SECONDS)
        .callTimeout(15, TimeUnit.SECONDS)
        .build()

    /** 大包下载共享同一连接池，但不跟随跨域重定向（保持旧安全约束）且不做整体超时限制。 */
    val downloadClient: OkHttpClient = client.newBuilder()
        .followRedirects(false)
        .followSslRedirects(false)
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .callTimeout(0, TimeUnit.SECONDS)
        .build()

    private val warmClient: OkHttpClient = client.newBuilder()
        .connectTimeout(4, TimeUnit.SECONDS)
        .readTimeout(4, TimeUnit.SECONDS)
        .callTimeout(6, TimeUnit.SECONDS)
        .build()

    private val warming = AtomicBoolean(false)
    private val lastWarmFinishedAt = AtomicLong(0L)

    /** 在后台提前建好 TCP/TLS/HTTP2 连接，短信到达时直接复用。异步非阻塞。 */
    fun warmUpAsync(baseUrl: String) {
        val origin = runCatching { SmsRelayConfig.validateBaseUrl(baseUrl) }.getOrNull() ?: return
        if (!warming.compareAndSet(false, true)) return
        val request = Request.Builder()
            .url("$origin/api/v1/health")
            .header("Accept", "application/json")
            .get()
            .build()
        warmClient.newCall(request).enqueue(object : okhttp3.Callback {
            override fun onFailure(call: okhttp3.Call, e: java.io.IOException) {
                lastWarmFinishedAt.set(System.currentTimeMillis())
                warming.set(false)
            }

            override fun onResponse(call: okhttp3.Call, response: okhttp3.Response) {
                response.use { runCatching { it.body?.string() } }
                lastWarmFinishedAt.set(System.currentTimeMillis())
                warming.set(false)
            }
        })
    }

    /** 仅在未计量网络（Wi-Fi）且距上次预热超过阈值时发轻量预热，避免移动流量浪费。 */
    fun keepWarmTick(context: Context, force: Boolean = false) {
        val config = SmsRelayRuntime.config(context) ?: return
        if (!RelaySwitch.isEnabled(context)) return
        val metered = isMeteredNetwork(context)
        val intervalMs = keepWarmIntervalMillis(metered)
        val now = System.currentTimeMillis()
        if (!force && now - lastWarmFinishedAt.get() < intervalMs) return
        warmUpAsync(config.baseUrl)
    }

    // Keep idle TLS/HTTP2 connection warm on cellular too (~3KB per 4 min = <1MB/month traffic),
    // otherwise the first SMS after an idle period pays 300-1500ms for DNS + TCP + TLS handshake.
    internal fun keepWarmIntervalMillis(metered: Boolean): Long = if (metered) 240_000L else 60_000L

    private fun isMeteredNetwork(context: Context): Boolean = runCatching {
        val manager = context.getSystemService(ConnectivityManager::class.java) ?: return true
        manager.isActiveNetworkMetered
    }.getOrDefault(true)
}
