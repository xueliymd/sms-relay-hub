package io.smsrelay.collector

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ForwardingFilterSettingsTest {
    @Test
    fun defaultsForwardEverything() {
        assertTrue(ForwardingFilterSettings.shouldForward("【店铺】春季大促，全场五折，退订回TD", false, false))
        assertTrue(ForwardingFilterSettings.shouldForward("快递已放在驿站", false, false))
        assertTrue(ForwardingFilterSettings.shouldForward("您的验证码是482910", false, false))
    }

    @Test
    fun onlyCodeSmsForwardsVerificationKeywordsOnly() {
        assertTrue(ForwardingFilterSettings.shouldForward("您的验证码是482910，5分钟内有效", true, false))
        assertTrue(ForwardingFilterSettings.shouldForward("Your OTP code is 7731", true, false))
        assertFalse(ForwardingFilterSettings.shouldForward("快递已放在驿站，请尽快取件", true, false))
        assertFalse(ForwardingFilterSettings.shouldForward("银行扣款通知：支出50元", true, false))
    }

    @Test
    fun skipMarketingNeverBlocksVerificationMessages() {
        assertFalse(ForwardingFilterSettings.shouldForward("【会员】充100送50，退订回TD", false, true))
        assertFalse(ForwardingFilterSettings.shouldForward("限时优惠最后一天，拒收请回复R", false, true))
        assertTrue(ForwardingFilterSettings.shouldForward("验证码 993821，退订回TD无效", false, true))
        assertTrue(ForwardingFilterSettings.shouldForward("快递已放在驿站，请凭取件码领取", false, true))
    }
}
