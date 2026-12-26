package io.smsrelay.manager.ui

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ApiDocExamplesTest {
    @Test
    fun examplesRequirePhoneNumberAndExplainBoundDeviceFallback() {
        val list = ApiDocExamples.examples("https://sms.example.com/")
        assertEquals("https://sms.example.com/api/v1/otp/claim.txt?phone_number=+15550100005", list[0].copyText)
        assertTrue(list.none { it.label.contains("只按设备") || it.label.contains("（按设备）") })
        assertTrue(list.filter { it.copyText.contains("subscribe") }.all { it.copyText.contains("phone_number") })
        assertTrue(list.filter { it.copyText.startsWith("{\"phone_number") }.all { it.copyText.contains("phone_number") })
        assertTrue(ApiDocExamples.RULES_SUMMARY.contains("手机号必填"))
        assertTrue(ApiDocExamples.RULES_SUMMARY.contains("反查"))
    }
}
