package io.smsrelay.collector

import java.util.UUID
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

class SmsRelayHttpClient(
    private val httpClient: OkHttpClient = RelayHttp.client,
) {
    fun post(config: SmsRelayConfig, payload: SmsRelayPayload): UploadResponse {
        val body = payload.toJson()
        val request = buildRequest(config, payload, body)
        val startedAt = System.nanoTime()
        return httpClient.newCall(request).execute().use { response ->
            // 必须把响应体读完并关闭，OkHttp 才会把底层 socket 放回连接池复用
            response.body?.string()
            UploadResponse(
                statusCode = response.code,
                elapsedMillis = UploadTiming.elapsedMillis(startedAt, System.nanoTime()),
            )
        }
    }

    internal fun buildRequest(config: SmsRelayConfig, payload: SmsRelayPayload, body: String): Request {
        val timestamp = (System.currentTimeMillis() / 1000L).toString()
        val nonce = UUID.randomUUID().toString()
        return Request.Builder()
            .url("${config.baseUrl.trimEnd('/')}/api/v1/ingest/messages")
            .header("Content-Type", "application/json")
            .header("X-Device-Id", config.deviceId)
            .header("X-Timestamp", timestamp)
            .header("X-Nonce", nonce)
            .header("X-Signature", SmsRelaySigner.sign(config.hmacSecret, timestamp, nonce, body))
            .header("X-Idempotency-Key", payload.idempotencyKey)
            .post(body.toRequestBody(JSON_MEDIA_TYPE))
            .build()
    }

    private companion object {
        val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
    }
}

data class UploadResponse(val statusCode: Int, val elapsedMillis: Long)
