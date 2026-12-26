package io.smsrelay.collector

import java.util.Base64
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VoiceRelayClientTest {
    private fun newConfig(baseUrl: String) = SmsRelayConfig(
        baseUrl = baseUrl,
        deviceId = "device-voice-test",
        hmacSecret = Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(32) { it.toByte() }),
    )

    private fun sampleRecording(bytes: ByteArray = ByteArray(2048) { (it % 127).toByte() }) = CapturedRecording(
        fileName = "call-test.mp3",
        extension = "mp3",
        modifiedAtMillis = 1_800_000_000_000L,
        audioBytes = bytes,
        sourceLabel = "system:Music/Recordings/Call Recordings/",
        durationSecondsHint = 12.34,
    )

    @Test
    fun buildPayloadIncludesSimSlotAndStableReceivedAt() {
        val rec = sampleRecording()
        val (body1, key1) = VoiceRelayClient.buildPayloadJson(rec, "10086", 12.3456, simSlot = 1)
        val (body2, key2) = VoiceRelayClient.buildPayloadJson(rec, "10086", 12.3456, simSlot = 1)
        assertEquals(body1, body2)
        assertEquals(key1, key2)
        val json = JSONObject(body1)
        assertEquals(1, json.getInt("sim_slot"))
        assertEquals("2027-01-15T08:00:00Z", json.getString("received_at"))
        assertEquals(12.35, json.getDouble("duration_seconds"), 0.0001)
        val decoded = Base64.getDecoder().decode(json.getString("audio_base64"))
        assertEquals(rec.audioBytes.size, decoded.size)
    }

    @Test
    fun uploadSendsSimSlotAndParsesOtpAndDuplicateWithoutNullString() {
        val server = MockWebServer()
        server.start()
        try {
            server.enqueue(
                MockResponse().setResponseCode(200).setBody(
                    """{"accepted":true,"duplicate":false,"otp_code":"638291","transcript":"您的验证码是六三八二九一"}""",
                ),
            )
            server.enqueue(
                MockResponse().setResponseCode(200).setBody(
                    """{"accepted":true,"duplicate":true,"otp_code":null,"transcript":"您的验证码是六三八二九一"}""",
                ),
            )
            val config = newConfig(server.url("/").toString())
            val rec = sampleRecording()

            val first = VoiceRelayClient.uploadRecording(config, rec, "10086", 12.3, simSlot = 1)
            assertTrue(first.isSuccess)
            assertTrue(first.getOrThrow().contains("638291"))
            val req1 = server.takeRequest()
            assertEquals("/api/v1/ingest/voice-call", req1.path)
            assertEquals(config.deviceId, req1.getHeader("X-Device-Id"))
            val body1 = req1.body.readUtf8()
            assertEquals(1, JSONObject(body1).getInt("sim_slot"))

            // 用第一次完全相同的 body 重传，验证幂等与脏 null 清洗
            val key = voiceAudioIdempotencyKey(rec.audioBytes)
            val second = VoiceRelayClient.uploadRawPayload(config, body1, key, rec.fileName)
            assertTrue(second.isSuccess)
            val msg2 = second.getOrThrow()
            assertFalse(msg2.contains("null", ignoreCase = true))
            assertTrue(msg2.contains("去重"))
            val req2 = server.takeRequest()
            assertEquals(body1, req2.body.readUtf8())
            assertEquals(key, req2.getHeader("X-Idempotency-Key"))
            assertEquals(key, req1.getHeader("X-Idempotency-Key"))
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun http503ReturnsVoiceHttpExceptionRetryableAnd422NonRetryable() {
        val server = MockWebServer()
        server.start()
        try {
            server.enqueue(MockResponse().setResponseCode(503).setBody("""{"error":{"code":"voice_asr_unavailable"}}"""))
            server.enqueue(MockResponse().setResponseCode(422).setBody("""{"error":{"code":"invalid_audio"}}"""))
            val config = newConfig(server.url("/").toString())
            val rec = sampleRecording()

            val r503 = VoiceRelayClient.uploadRecording(config, rec, "10086", 10.0, simSlot = 0)
            assertTrue(r503.isFailure)
            val e503 = r503.exceptionOrNull()
            assertTrue(e503 is VoiceHttpException)
            assertEquals(503, (e503 as VoiceHttpException).statusCode)
            assertTrue(isRetryableVoiceHttpStatus(e503.statusCode))

            val r422 = VoiceRelayClient.uploadRecording(config, rec, "10086", 10.0, simSlot = 0)
            assertNotNull(r422.exceptionOrNull())
            val e422 = r422.exceptionOrNull() as VoiceHttpException
            assertEquals(422, e422.statusCode)
            assertFalse(isRetryableVoiceHttpStatus(e422.statusCode))
        } finally {
            server.shutdown()
        }
    }
}
