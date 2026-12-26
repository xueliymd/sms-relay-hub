package io.smsrelay.collector

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class NotificationSlotHintParserTest {
    @Test
    fun parsesNumericAndStringExtras() {
        assertEquals(1, NotificationSlotHintParser.parseNonNegativeInt("1"))
        assertEquals(2, NotificationSlotHintParser.parseNonNegativeInt(2L))
        assertEquals(0, NotificationSlotHintParser.parseNonNegativeInt("0"))
        assertNull(NotificationSlotHintParser.parseNonNegativeInt("-1"))
        assertNull(NotificationSlotHintParser.parseNonNegativeInt("abc"))
        assertNull(NotificationSlotHintParser.parseNonNegativeInt(null))
    }

    @Test
    fun parsesSlotAndSubIdFromUriAndGroupKey() {
        assertEquals(1, NotificationSlotHintParser.slotFromKeyValueText("content://mms-sms/conversations?sub_id=5&slot=1"))
        assertEquals(5, NotificationSlotHintParser.subIdFromKeyValueText("content://mms-sms/conversations?sub_id=5&slot=1"))
        assertEquals(0, NotificationSlotHintParser.slotFromKeyValueText("com.android.mms|0|slot_index=0"))
        assertNull(NotificationSlotHintParser.slotFromKeyValueText("验证码 482731"))
    }

    @Test
    fun parsesTitleHintsWithoutFalsePositives() {
        assertEquals(0, NotificationSlotHintParser.slotFromTitle("阿里巴巴（卡1）"))
        assertEquals(1, NotificationSlotHintParser.slotFromTitle("SIM2"))
        assertEquals(1, NotificationSlotHintParser.slotFromTitle("【卡二】验证码通知"))
        assertEquals(0, NotificationSlotHintParser.slotFromTitle("主卡短信"))
        assertEquals(1, NotificationSlotHintParser.slotFromTitle("副卡"))
        assertNull(NotificationSlotHintParser.slotFromTitle("阿里巴巴"))
        assertNull(NotificationSlotHintParser.slotFromTitle("验证码：2918"))
    }
}
