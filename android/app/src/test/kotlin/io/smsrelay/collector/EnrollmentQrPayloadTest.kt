package io.smsrelay.collector

import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject

class EnrollmentQrPayloadTest {
    private val deviceId = "123e4567-e89b-12d3-a456-426614174000"
    private val now = Instant.parse("2026-09-02T12:00:00Z")

    @Test
    fun parsesSupportedPayload() {
        val payload = EnrollmentQrPayload.parse(
            """{"v":1,"type":"sms-relay-enroll","url":"https://relay.example","device_id":"$deviceId","token":"${"a".repeat(43)}","expires_at":"2026-09-02T12:05:00Z"}""",
            now,
        )

        assertEquals("https://relay.example", payload.baseUrl)
        assertEquals(deviceId, payload.deviceId)
    }

    @Test
    fun rejectsExpiredPayload() {
        assertFailsWith<IllegalArgumentException> {
            EnrollmentQrPayload.parse(
                """{"v":1,"type":"sms-relay-enroll","url":"https://relay.example","device_id":"$deviceId","token":"${"a".repeat(43)}","expires_at":"2026-09-02T11:59:59Z"}""",
                now,
            )
        }
    }

    @Test
    fun rejectsForeignPayloadType() {
        assertFailsWith<IllegalArgumentException> {
            EnrollmentQrPayload.parse(
                """{"v":1,"type":"other-app","url":"https://relay.example","device_id":"$deviceId","token":"${"a".repeat(43)}","expires_at":"2026-09-02T12:05:00Z"}""",
                now,
            )
        }
    }

    @Test
    fun parseExpiresAtHandlesBackendIsoformatOffsetFormats() {
        // Backend datetime.isoformat() on Python produces `+00:00` with microseconds — this exact string
        // failed with "二维码有效期无效" on Xiaomi 11 Android 12 Instant.parse (index 26).
        assertEquals(
            Instant.parse("2026-12-27T16:05:00.123456Z"),
            EnrollmentQrPayload.parseExpiresAt("2026-12-27T16:05:00.123456+00:00").getOrThrow(),
        )
        assertEquals(
            Instant.parse("2026-12-27T16:05:00Z"),
            EnrollmentQrPayload.parseExpiresAt("2026-12-27T16:05:00+00:00").getOrThrow(),
        )
        assertEquals(
            Instant.parse("2026-12-27T16:05:00.5Z"),
            EnrollmentQrPayload.parseExpiresAt("2026-12-27T16:05:00.5Z").getOrThrow(),
        )
        assertEquals(
            Instant.parse("2026-12-27T16:05:00Z"),
            EnrollmentQrPayload.parseExpiresAt("2026-12-28T00:05:00+08:00").getOrThrow(),
        )
        assertEquals(
            Instant.parse("2026-12-27T16:05:00Z"),
            EnrollmentQrPayload.parseExpiresAt("2026-12-27T16:05:00").getOrThrow(),
        )
    }

    @Test
    fun parsesPayloadWithOffsetExpiresAt() {
        val payload = EnrollmentQrPayload.parse(
            """{"v":1,"type":"sms-relay-enroll","url":"https://relay.example","device_id":"$deviceId","token":"${"a".repeat(43)}","expires_at":"2026-09-02T12:05:00.654321+00:00"}""",
            now,
        )
        assertEquals(Instant.parse("2026-09-02T12:05:00.654321Z"), payload.expiresAt)
    }

    @Test
    fun consumeSendsExpectedClientTypeAndParsesSuccess() {
        val server = MockWebServer()
        server.start()
        try {
            server.enqueue(
                MockResponse().setResponseCode(200).setBody(
                    """{"device_id":"$deviceId","device_name":"小米11","client_type":"android_app","auth_kind":"hmac","hmac_secret":"${"s".repeat(43)}"}""",
                ),
            )
            val url = server.url("/").toString().removeSuffix("/")
            val payload = EnrollmentQrPayload.parse(
                """{"v":1,"type":"sms-relay-enroll","url":"$url","device_id":"$deviceId","token":"${"a".repeat(43)}","expires_at":"2026-09-02T12:05:00Z"}""",
                now,
            )
            val resp = EnrollmentClient().consume(payload)
            assertEquals(deviceId, resp.config.deviceId)
            assertEquals("小米11", resp.deviceName)
            val recorded = server.takeRequest()
            val sent = JSONObject(recorded.body.readUtf8())
            assertEquals("android_app", sent.getString("expected_client_type"))
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun consume409MismatchShowsSpecificFriendlyMessage() {
        val server = MockWebServer()
        server.start()
        try {
            server.enqueue(
                MockResponse().setResponseCode(409).setBody(
                    """{"error":{"code":"device_client_type_mismatch","message":"Enrollment QR belongs to a different client type"}}""",
                ),
            )
            val url = server.url("/").toString().removeSuffix("/")
            val payload = EnrollmentQrPayload.parse(
                """{"v":1,"type":"sms-relay-enroll","url":"$url","device_id":"$deviceId","token":"${"a".repeat(43)}","expires_at":"2026-09-02T12:05:00Z"}""",
                now,
            )
            val err = assertFails { EnrollmentClient().consume(payload) }
            assertTrue(err is EnrollmentClient.ServerRejectException)
            assertTrue(err.message!!.contains("Root 模块"))
            assertTrue(err.message!!.contains("未消耗"))
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun candidateResolverPrefersFreshClipboardOverStaleLastSubmitted() {
        val stale = """{"token":"old"}"""
        val fresh = """{"token":"new"}"""
        assertEquals(fresh, EnrollmentCandidateResolver.resolve(stale, fresh, stale))
        // User manually edited input box to something different from last submission -> respect manual input
        val manual = """{"token":"manual"}"""
        assertEquals(manual, EnrollmentCandidateResolver.resolve(manual, fresh, stale))
        // Empty clipboard -> fallback to typed
        assertEquals(stale, EnrollmentCandidateResolver.resolve(stale, "", stale))
        // Both empty -> null
        assertEquals(null, EnrollmentCandidateResolver.resolve("", "  ", null))
    }
}
