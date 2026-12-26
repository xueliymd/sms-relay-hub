package io.smsrelay.collector

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class SmsIntakeModeTest {
    @Test
    fun matchesBackToBackSmsEachWithItsOwnSubIdInsteadOfLatestRowOnly() {
        val t0 = 1_700_000_000_000L
        val rows = listOf(
            // Second SMS arrived 200ms after the first; SMSHelper's LIMIT 1 would attribute both to SIM2.
            SmsIntakeMode.InboxSubCandidate(t0 + 200, "10086", "【中国移动】验证码 222222，请勿泄露", 2),
            SmsIntakeMode.InboxSubCandidate(t0, "10010", "【中国联通】验证码 111111，请勿泄露", 1),
        )
        assertEquals(2, SmsIntakeMode.pickMatchingSubscriptionId(rows, "【中国移动】验证码 222222，请勿泄露", t0 + 210))
        assertEquals(1, SmsIntakeMode.pickMatchingSubscriptionId(rows, "【中国联通】验证码 111111，请勿泄露", t0 + 210))
    }

    @Test
    fun matchesEvenWhenSystemSmsAppAlreadyMarkedRowAsRead() {
        val t0 = 1_700_000_000_000L
        // Candidates carry no read flag at all — read=0 filter is never used.
        val rows = listOf(
            SmsIntakeMode.InboxSubCandidate(t0 - 500, "95588", "您的验证码是 889900", 7),
        )
        assertEquals(7, SmsIntakeMode.pickMatchingSubscriptionId(rows, "您的验证码是 889900", t0))
    }

    @Test
    fun rejectsRowsOutsideTimeWindowOrDifferentBody() {
        val t0 = 1_700_000_000_000L
        val rows = listOf(
            SmsIntakeMode.InboxSubCandidate(t0 - 300_000, "10086", "验证码 222222", 2),
            SmsIntakeMode.InboxSubCandidate(t0 - 10_000, "10086", "验证码 999999", 3),
        )
        assertNull(SmsIntakeMode.pickMatchingSubscriptionId(rows, "验证码 222222", t0))
        assertEquals(3, SmsIntakeMode.pickMatchingSubscriptionId(rows, "验证码 999999", t0))
    }

    @Test
    fun ignoresNegativeOrNullSubIds() {
        val t0 = 1_700_000_000_000L
        val rows = listOf(
            SmsIntakeMode.InboxSubCandidate(t0, "1069", "验证码 123456", -1),
            SmsIntakeMode.InboxSubCandidate(t0, "1069", "验证码 123456", null),
        )
        assertNull(SmsIntakeMode.pickMatchingSubscriptionId(rows, "验证码 123456", t0))
    }
}
