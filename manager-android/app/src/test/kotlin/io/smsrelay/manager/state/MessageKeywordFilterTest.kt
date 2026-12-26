package io.smsrelay.manager.state

import io.smsrelay.manager.model.AdminMessage
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue

class MessageKeywordFilterTest {
    @Test
    fun matchesBodySubstringCaseInsensitively() {
        val message = message("m1", body = "【银行】Your Code is AbC-482731", sender = "95588")

        assertTrue(MessageKeywordFilter.matches(message, "code"))
        assertTrue(MessageKeywordFilter.matches(message, "  ABC-482731  "))
        assertTrue(MessageKeywordFilter.matches(message, "银行"))
        assertFalse(MessageKeywordFilter.matches(message, "天气晴朗"))
    }

    @Test
    fun onlyMatchesBodyAndIgnoresSenderPhoneAndSeparateOtpField() {
        val message = message(
            "m1",
            body = "普通通知",
            sender = "106900",
            receivingPhoneMasked = "138****5678",
            otpCode = "778899",
        )

        assertFalse(MessageKeywordFilter.matches(message, "106900"))
        assertFalse(MessageKeywordFilter.matches(message, "5678"))
        assertFalse(MessageKeywordFilter.matches(message, "778899"))
        assertTrue(MessageKeywordFilter.matches(message, "普通"))
    }

    @Test
    fun blankOrNullKeywordOnlyAppliesDeviceAndSimScope() {
        val message = message("m1", body = null, deviceId = "device-a", simSlot = 1)

        assertTrue(MessageKeywordFilter.matches(message, null, deviceId = "device-a", simSlot = 1))
        assertTrue(MessageKeywordFilter.matches(message, "", deviceId = "device-a", simSlot = 1))
        assertTrue(MessageKeywordFilter.matches(message, "   ", deviceId = null, simSlot = null))
        assertFalse(MessageKeywordFilter.matches(message, "   ", deviceId = "device-b"))
        assertFalse(MessageKeywordFilter.matches(message, "", deviceId = "device-a", simSlot = 0))
        assertFalse(MessageKeywordFilter.matches(message, "通知", deviceId = "device-a", simSlot = 1))
    }

    @Test
    fun appliesDeviceAndSimFiltersTogetherWithKeyword() {
        val target = message("m1", body = "Refund done", deviceId = "device-a", simSlot = 0)
        val otherDevice = target.copy(id = "m2", deviceId = "device-b")
        val otherSim = target.copy(id = "m3", simSlot = 1)
        val unknownSim = target.copy(id = "m4", simSlot = null)
        val all = listOf(target, otherDevice, otherSim, unknownSim)

        val matched = all.filter { MessageKeywordFilter.matches(it, "refund", deviceId = "device-a", simSlot = 0) }
        assertEquals(listOf("m1"), matched.map { it.id })
        assertEquals(4, all.count { MessageKeywordFilter.matches(it, "refund") })
    }

    @Test
    fun mergeIncomingInsertsMatchingAtHeadAndDeduplicatesById() {
        val existing = message("old", body = "hello old", createdAt = "2026-09-01T08:00:00Z")
        val nonMatching = message("skip", body = "unrelated", createdAt = "2026-09-01T08:05:00Z")
        val incomingNewer = message("new-2", body = "HELLO newer", createdAt = "2026-09-01T08:04:00Z")
        val incomingOlder = message("new-1", body = "hello older", createdAt = "2026-09-01T08:03:00Z")

        val merged = MessageKeywordFilter.mergeIncoming(
            current = listOf(existing),
            incoming = listOf(incomingOlder, nonMatching, incomingNewer),
            keyword = "hello",
        )
        assertEquals(listOf("new-2", "new-1", "old"), merged.map { it.id })

        val updatedExisting = existing.copy(body = "hello updated", readAt = "2026-09-01T09:00:00Z")
        val afterUpdate = MessageKeywordFilter.mergeIncoming(listOf(existing), listOf(updatedExisting), "hello")
        assertEquals(listOf("old"), afterUpdate.map { it.id })
        assertEquals("hello updated", afterUpdate.single().body)

        val original = listOf(existing)
        val untouched = MessageKeywordFilter.mergeIncoming(original, listOf(nonMatching), "hello")
        assertSame(original, untouched)
    }

    @Test
    fun searchServerOffsetSurvivesWebSocketArrivalsWithoutLosingData() {
        val pageSize = 5
        val serverItems = (1..25).map { index ->
            message(
                id = "m-$index",
                body = "验证码 $index",
                createdAt = java.time.Instant.parse("2026-09-01T08:00:00Z").plusSeconds(index.toLong()).toString(),
            )
        }.reversed()

        val page1 = serverItems.subList(0, pageSize)
        val firstMerge = MessageKeywordFilter.mergeSearchPage(emptyList(), page1, pageSize)
        var serverOffset = 0 + page1.size
        assertTrue(firstMerge.hasMore)
        assertEquals(5, serverOffset)

        val wsMessages = (1..3).map { index ->
            message(
                id = "live-$index",
                body = "验证码 实时 $index",
                createdAt = java.time.Instant.parse("2026-09-01T09:00:00Z").plusSeconds(index.toLong()).toString(),
            )
        }
        val afterWs = MessageKeywordFilter.mergeIncoming(firstMerge.items, wsMessages, "验证码")
        assertEquals(listOf("live-3", "live-2", "live-1"), afterWs.take(3).map { it.id })
        assertEquals(8, afterWs.size)
        assertEquals(5, serverOffset)

        val nextRequestOffset = serverOffset
        val page2 = serverItems.subList(nextRequestOffset, nextRequestOffset + pageSize)
        assertEquals(listOf("m-20", "m-19", "m-18", "m-17", "m-16"), page2.map { it.id })

        val secondMerge = MessageKeywordFilter.mergeSearchPage(afterWs, page2, pageSize)
        serverOffset = nextRequestOffset + page2.size
        assertTrue(secondMerge.hasMore)
        assertEquals(13, secondMerge.items.size)
        assertEquals(13, secondMerge.items.map { it.id }.toSet().size)
        assertEquals(10, serverOffset)
        assertTrue(serverOffset != secondMerge.items.size)
        (16..25).forEach { index -> assertTrue(secondMerge.items.any { it.id == "m-$index" }) }
        assertEquals(listOf("live-3", "live-2", "live-1"), secondMerge.items.take(3).map { it.id })
        assertEquals(
            secondMerge.items.map { java.time.Instant.parse(it.createdAt) },
            secondMerge.items.map { java.time.Instant.parse(it.createdAt) }.sortedDescending(),
        )
    }

    @Test
    fun localRemovalDoesNotChangeServerOffsetAndMergeKeepsNewestFirst() {
        val pageSize = 5
        val page1 = (1..5).map { index ->
            message("m-${5 - index + 1}", body = "验证码", createdAt = "2026-09-01T08:00:0${5 - index + 1}Z")
        }
        val initial = MessageKeywordFilter.mergeSearchPage(emptyList(), page1, pageSize)
        val serverOffset = page1.size
        val afterLocalRemoval = initial.items.filterNot { it.id == "m-3" }

        assertEquals(4, afterLocalRemoval.size)
        assertEquals(5, serverOffset)

        val page2 = listOf(
            message("m-5", body = "验证码", createdAt = "2026-09-01T08:00:05Z"),
            message("n-4", body = "验证码", createdAt = "2026-09-01T07:59:04Z"),
            message("n-3", body = "验证码", createdAt = "2026-09-01T07:59:03Z"),
            message("n-2", body = "验证码", createdAt = "2026-09-01T07:59:02Z"),
            message("n-1", body = "验证码", createdAt = "2026-09-01T07:59:01Z"),
        )
        val merged = MessageKeywordFilter.mergeSearchPage(afterLocalRemoval, page2, pageSize)
        assertTrue(merged.hasMore)
        assertEquals(8, merged.items.size)
        assertEquals(merged.items.size, merged.items.map { it.id }.toSet().size)
        assertTrue(merged.items.zipWithNext().all { (a, b) -> a.createdAt >= b.createdAt })
    }

    @Test
    fun fullPageOfDuplicatesStillHasMoreAndKeepsItemsUnique() {
        val page = (1..5).map { index ->
            message("dup-$index", body = "验证码", createdAt = "2026-09-01T08:00:0${5 - index}Z")
        }
        val live = message("live", body = "验证码", createdAt = "2026-09-01T09:00:00Z")
        val existing = listOf(live) + page

        val merged = MessageKeywordFilter.mergeSearchPage(existing, page, pageSize = 5)

        assertTrue(merged.hasMore)
        assertEquals(6, merged.items.size)
        assertEquals(listOf("live", "dup-1", "dup-2", "dup-3", "dup-4", "dup-5"), merged.items.map { it.id })
    }

    @Test
    fun shortLastPageSetsHasMoreFalse() {
        val older = message("older", body = "验证码", createdAt = "2026-09-01T07:00:00Z")
        val existing = listOf(older)
        val lastPage = listOf(
            message("last-2", body = "验证码", createdAt = "2026-09-01T08:02:00Z"),
            older,
            message("last-1", body = "验证码", createdAt = "2026-09-01T08:01:00Z"),
        )

        val merged = MessageKeywordFilter.mergeSearchPage(existing, lastPage, pageSize = 5)

        assertFalse(merged.hasMore)
        assertEquals(listOf("last-2", "last-1", "older"), merged.items.map { it.id })
    }

    private fun message(
        id: String,
        body: String?,
        sender: String = "10086",
        deviceId: String = "device-a",
        simSlot: Int? = 0,
        receivingPhoneMasked: String? = "138****0000",
        otpCode: String? = null,
        createdAt: String = "2026-09-01T08:00:00Z",
    ) = AdminMessage(
        id = id,
        deviceId = deviceId,
        receivedAt = createdAt,
        createdAt = createdAt,
        sender = sender,
        body = body,
        source = "android_app",
        simSlot = simSlot,
        subscriptionId = null,
        receivingPhoneMasked = receivingPhoneMasked,
        receivingIdentityStatus = "resolved",
        otpCode = otpCode,
    )
}
