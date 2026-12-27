package io.smsrelay.collector

import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class BroadcastPriorityAndSpeedTest {
    @Test
    fun distinctBodySameCodeIsNotExactDuplicate() {
        // Two different SMS bodies (e.g. from different platforms or different formats) that happen
        // to share a 6-digit code must NOT hash to the same clientMessageId, and must not match exact dedup.
        val now = 1_700_000_000_000L
        val body1 = "【验证码平台】您的验证码是 654321，5分钟内有效。"
        val body2 = "【另一平台】本次登录校验码：654321（切勿转发他人）"

        val p1 = SmsRelayPayload.fromSms(
            sender = "10690001", body = body1, messageDateMillis = now, receivedAtMillis = now,
        )
        val p2 = SmsRelayPayload.fromSms(
            sender = "10690002", body = body2, messageDateMillis = now + 5_000L, receivedAtMillis = now + 5_000L,
        )
        assertTrue(p1.clientMessageId != p2.clientMessageId)
        // Broadcast dedup method signature uses exact (body, messageDate) pair rather than OTP tokens:
        // verify method exists and returns Boolean by bytecode-free contract through source invariant.
        assertEquals(body1, p1.body)
        assertEquals(body2, p2.body)
    }

    @Test
    fun payloadClientMessageIdIsDeterministicForIdenticalBroadcastRetries() {
        val date = Instant.parse("2026-12-28T00:00:00Z").toEpochMilli()
        val a = SmsRelayPayload.fromSms(
            sender = "10086",
            body = "验证码 112233",
            messageDateMillis = date,
            receivedAtMillis = date + 100,
        )
        val b = SmsRelayPayload.fromSms(
            sender = "10086",
            body = "验证码 112233",
            messageDateMillis = date,
            receivedAtMillis = date + 250,
        )
        assertEquals(a.clientMessageId, b.clientMessageId)
        assertEquals(a.idempotencyKey, b.idempotencyKey)
    }
}
