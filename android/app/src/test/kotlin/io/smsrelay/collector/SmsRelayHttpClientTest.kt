package io.smsrelay.collector

import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import okhttp3.ConnectionPool
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer

class SmsRelayHttpClientTest {
    private fun testConfig(baseUrl: String) = SmsRelayConfig(
        baseUrl = baseUrl,
        deviceId = "device-test-01",
        hmacSecret = "c2FtcGxlLXNlY3JldC1rZXktZm9yLXRlc3RzLTEyMzQ1Ng",
    )

    @Test
    fun postSendsHmacHeadersAndReusesKeepAliveConnection() {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setResponseCode(201).setBody("{\"accepted\":true}"))
            server.enqueue(MockResponse().setResponseCode(200).setBody("{\"duplicate\":true}"))
            server.start()

            val pool = ConnectionPool(4, 2, TimeUnit.MINUTES)
            val client = OkHttpClient.Builder()
                .connectionPool(pool)
                .connectTimeout(3, TimeUnit.SECONDS)
                .readTimeout(3, TimeUnit.SECONDS)
                .build()
            try {
                val http = SmsRelayHttpClient(client)
                val config = testConfig(server.url("/").toString().trimEnd('/'))
                val payload = SmsRelayPayload(1, "msg-conn-1", "2026-12-24T00:00:00Z", "1069", "验证码 482910")

                val r1 = http.post(config, payload)
                val r2 = http.post(config, payload.copy(clientMessageId = "msg-conn-2"))

                assertEquals(201, r1.statusCode)
                assertEquals(200, r2.statusCode)
                assertTrue(r1.elapsedMillis >= 0L)

                val req1 = server.takeRequest(2, TimeUnit.SECONDS)
                val req2 = server.takeRequest(2, TimeUnit.SECONDS)
                assertNotNull(req1)
                assertNotNull(req2)
                req1!!
                req2!!
                assertEquals("/api/v1/ingest/messages", req1.path)
                assertEquals(config.deviceId, req1.getHeader("X-Device-Id"))
                assertEquals(payload.idempotencyKey, req1.getHeader("X-Idempotency-Key"))
                assertNotNull(req1.getHeader("X-Timestamp"))
                assertNotNull(req1.getHeader("X-Nonce"))
                val bodyText = req1.body.readUtf8()
                val expectedSig = SmsRelaySigner.sign(
                    config.hmacSecret,
                    req1.getHeader("X-Timestamp")!!,
                    req1.getHeader("X-Nonce")!!,
                    bodyText,
                )
                assertEquals(expectedSig, req1.getHeader("X-Signature"))
                assertEquals(payload.body, org.json.JSONObject(bodyText).getString("body"))

                // Body content was consumed into request log; verify request count & pooled idle connection reuse.
                assertEquals(2, server.requestCount)
                assertEquals(1, pool.connectionCount(), "Expected HTTP keep-alive connection reuse across two POSTs")
            } finally {
                pool.evictAll()
            }
        }
    }

    @Test
    fun serverErrorStatusReturnsResponseInsteadOfThrowingOrLeakingConnection() {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setResponseCode(500).setBody("temporary error"))
            server.start()
            val http = SmsRelayHttpClient()
            val config = testConfig(server.url("/").toString().trimEnd('/'))
            val payload = SmsRelayPayload(1, "msg-500", "2026-12-24T00:00:00Z", "1069", "123456")

            val response = http.post(config, payload)
            assertEquals(500, response.statusCode)
            assertEquals(UploadOutcome.Retryable, UploadOutcome.fromStatus(response.statusCode))
        }
    }
}
