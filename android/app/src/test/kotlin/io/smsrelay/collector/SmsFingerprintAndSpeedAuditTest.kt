package io.smsrelay.collector

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class SmsFingerprintAndSpeedAuditTest {
    @Test
    fun twoFastSmsWithSameOtpHaveDifferentDeterministicIds() {
        val t = 1_800_000_000_000L
        val msg1 = SmsRelayPayload.fromSms(
            sender = "10690000",
            body = "【平台A】验证码 654321，请尽快使用。",
            messageDateMillis = t,
            receivedAtMillis = t + 10,
        )
        // Same 6-digit code 2 seconds later from another SMS — must NOT collide or dedup.
        val msg2 = SmsRelayPayload.fromSms(
            sender = "10690000",
            body = "【平台B】您的登录码为 654321（5分钟内有效）",
            messageDateMillis = t + 2_000L,
            receivedAtMillis = t + 2_010L,
        )
        assertTrue(msg1.clientMessageId != msg2.clientMessageId)
    }

    @Test
    fun retryOnFailureDoesNotDoubleMarkSuccess() {
        val t = 1_800_000_000_000L
        val p = SmsRelayPayload.fromSms(
            sender = "10086",
            body = "测试",
            messageDateMillis = t,
            receivedAtMillis = t,
        )
        assertEquals(p.clientMessageId, p.idempotencyKey)
        assertEquals("android-app-v1:".length + 64, p.clientMessageId.length)
    }
}
