package io.smsrelay.manager.state

import io.smsrelay.manager.time.MessageTime
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class DeviceCommandResultTest {
    @Test
    fun parsesMaskedSenderBodyAndEpochSeconds() {
        val details = DeviceCommandResultParser.parseRecentSms(
            """{"count":2,"messages":[{"sender":"106****","body":"验证码 482731","received_at":1700000000},{"sender":"","body":"第二条","received_at":"1700000060"}]}""",
        )

        assertNull(details.errorText)
        assertEquals(2, details.messages.size)
        assertEquals("106****", details.messages[0].sender)
        assertEquals("验证码 482731", details.messages[0].body)
        assertEquals(MessageTime.format("1700000000"), details.messages[0].timeText)
        assertEquals("未知发件人", details.messages[1].sender)
        assertEquals(MessageTime.format("1700000060"), details.messages[1].timeText)
    }

    @Test
    fun handlesErrorMessageAndMalformedJsonGracefully() {
        val failed = DeviceCommandResultParser.parseRecentSms(
            """{"error":"permission_denied","message":"未授予读取短信权限"}""",
        )
        assertEquals("未授予读取短信权限", failed.errorText)
        assertEquals(emptyList(), failed.messages)

        val errorOnly = DeviceCommandResultParser.parseRecentSms("""{"error":"timeout"}""")
        assertEquals("指令执行失败：timeout", errorOnly.errorText)

        val malformed = DeviceCommandResultParser.parseRecentSms("not-json")
        assertNotNull(malformed.errorText)
        assertEquals(emptyList(), malformed.messages)
    }
}
