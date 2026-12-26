package io.smsrelay.collector

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class RcsMessageCoreTest {
    @Test
    fun detectsSystemRedactionAndMaskedVerificationCodes() {
        assertTrue(RcsMessageCore.isRedactedOrMasked(""))
        assertTrue(RcsMessageCore.isRedactedOrMasked("   "))
        assertTrue(RcsMessageCore.isRedactedOrMasked("Sensitive notification content is hidden"))
        assertTrue(RcsMessageCore.isRedactedOrMasked("通知内容已隐藏"))
        assertTrue(RcsMessageCore.isRedactedOrMasked("【淘宝】您的验证码是 ****，5分钟内有效"))
        assertTrue(RcsMessageCore.isRedactedOrMasked("Your verification code: ••••"))
        assertFalse(RcsMessageCore.isRedactedOrMasked("【淘宝】您的验证码是 482910，5分钟内有效"))
        assertFalse(RcsMessageCore.isRedactedOrMasked("快递已到达驿站，取件码 3812"))
    }

    @Test
    fun skipsOngoingServiceAndGroupSummaryNotifications() {
        assertTrue(RcsMessageCore.shouldSkipNotification("status", true, false, true, false))
        assertTrue(RcsMessageCore.shouldSkipNotification("msg", false, true, true, false))
        assertTrue(RcsMessageCore.shouldSkipNotification(null, false, false, false, false))
        assertTrue(RcsMessageCore.shouldSkipNotification("service", false, false, true, false))
        assertTrue(RcsMessageCore.shouldSkipNotification("msg", false, false, true, true))
        assertFalse(RcsMessageCore.shouldSkipNotification("msg", false, false, true, false))
        assertFalse(RcsMessageCore.shouldSkipNotification(null, false, false, true, false))
    }

    @Test
    fun messagingStyleSelectionFiltersSelfAndKeepsBundledIncoming() {
        val self = RcsMessageCore.RawCandidate("我", "我发的", 1000L, personPresent = true, isUserPerson = true)
        val m1 = RcsMessageCore.RawCandidate("tel:10690001", "第一条测试内容", 1001L, personPresent = true, isUserPerson = false)
        val m2 = RcsMessageCore.RawCandidate("10690001", "第二条 482910", 1002L, personPresent = true, isUserPerson = false)
        val nullPersonSelf = RcsMessageCore.RawCandidate(null, "空 person 的自己消息", 1003L, personPresent = false, isUserPerson = false)

        val selected = RcsMessageCore.selectMessages(listOf(self, m1, m2, nullPersonSelf), "会话标题", emptyList())
        assertEquals(listOf("10690001" to "第一条测试内容", "10690001" to "第二条 482910"), selected)
    }

    @Test
    fun selectMessagesFallsBackCleanlyAndStripsTelPrefix() {
        val allNullPerson = listOf(
            RcsMessageCore.RawCandidate(null, "验证码 112233", 1L, personPresent = false, isUserPerson = false),
        )
        assertEquals(listOf("10690000" to "验证码 112233"), RcsMessageCore.selectMessages(allNullPerson, "10690000", emptyList()))

        val redactedOnly = listOf(
            RcsMessageCore.RawCandidate("1069", "通知内容已隐藏", 1L, personPresent = true, isUserPerson = false),
        )
        assertTrue(RcsMessageCore.selectMessages(redactedOnly, "1069", listOf("通知内容已隐藏")).isEmpty())

        val fallback = RcsMessageCore.selectMessages(emptyList(), "10086", listOf("", "  您的余额\n充足  "))
        assertEquals(listOf("10086" to "您的余额 充足"), fallback)

        val telSender = listOf(RcsMessageCore.RawCandidate("tel:10690000", "正文", 1L, true, false))
        assertEquals("10690000", RcsMessageCore.selectMessages(telSender, null, emptyList()).first().first)
    }

    @Test
    fun crossChannelDedupHandlesWhitespaceAliasTruncationAndWindow() {
        val now = 1_000_000L
        val smsBody = "【测试平台】您的登录验证码为 482910，请在五分钟内完成验证，切勿泄露。"
        val marked = listOfNotNull(RcsMessageCore.buildDedupEntry("10690000", smsBody, now))

        // Same body with whitespace differences from notification -> duplicate.
        assertTrue(RcsMessageCore.isDuplicate(marked, "10690000", smsBody.replace(" ", "  "), now + 5_000))
        // Same body with different sender label (contact/service name) and length >= 10 -> duplicate.
        assertTrue(RcsMessageCore.isDuplicate(marked, "测试平台", smsBody, now + 8_000))
        // Truncated notification preview sharing first 96 chars and sender -> duplicate.
        val longSms = "【运营商服务】" + "尊敬的客户，您本月套餐已自动续订并生效，详情请登录营业厅查询。".repeat(4)
        val preview = longSms.take(110) + "..."
        val longMarked = listOfNotNull(RcsMessageCore.buildDedupEntry("10086", longSms, now))
        assertTrue(RcsMessageCore.isDuplicate(longMarked, "10086", preview, now + 3_000))

        // Different code from same sender inside window must NOT be deduplicated.
        assertFalse(RcsMessageCore.isDuplicate(marked, "10690000", "【测试平台】您的登录验证码为 777777，请在五分钟内完成验证，切勿泄露。", now + 10_000))
        // Short generic body from different sender must NOT be deduplicated.
        val okMarked = listOfNotNull(RcsMessageCore.buildDedupEntry("10086", "OK", now))
        assertFalse(RcsMessageCore.isDuplicate(okMarked, "10010", "OK", now + 1_000))
        assertTrue(RcsMessageCore.isDuplicate(okMarked, "10086", "OK", now + 1_000))
        // After dedup window a new identical message is allowed.
        assertFalse(RcsMessageCore.isDuplicate(marked, "10690000", smsBody, now + RcsMessageCore.DEDUP_WINDOW_MS + 1_000))
    }

    @Test
    fun pruneEntriesRetainsBoundedRecentWindow() {
        val now = 10_000_000L
        val entries = (0 until 200).map {
            RcsMessageCore.DedupEntry(
                capturedAtMs = now - (200 - it) * 1_000L,
                bodyHash = "h$it",
                prefixHash = "p$it",
                bodyLength = 20,
                senderHash = "s$it",
                senderTailHash = "t$it",
            )
        }
        val pruned = RcsMessageCore.pruneEntries(entries, now)
        assertTrue(pruned.size <= 160)
        assertTrue(pruned.all { now - it.capturedAtMs <= RcsMessageCore.DEDUP_RETAIN_MS })
    }

    @Test
    fun rcsPayloadKeepsAndroidAppContractAndStableBucketIdempotency() {
        val baseTime = 1_800_000_000_000L
        val p1 = SmsRelayPayload.fromRcsNotification(
            sender = "10690000",
            body = "验证码 662211",
            capturedAtMillis = baseTime,
            simSlot = 1,
            collectorInstanceId = "inst-1",
        )
        val retry = SmsRelayPayload.fromRcsNotification(
            sender = "10690000",
            body = "验证码 662211",
            capturedAtMillis = baseTime + 60_000L,
            simSlot = 1,
            collectorInstanceId = "inst-1",
        )
        val nextBucket = SmsRelayPayload.fromRcsNotification(
            sender = "10690000",
            body = "验证码 662211",
            capturedAtMillis = baseTime + 11 * 60_000L,
            simSlot = 1,
            collectorInstanceId = "inst-1",
        )
        assertEquals("android_app", p1.source)
        assertTrue(p1.clientMessageId.startsWith("android-app-rcs-v1:"))
        assertEquals(p1.clientMessageId, retry.clientMessageId)
        assertTrue(p1.clientMessageId != nextBucket.clientMessageId)
        assertEquals(1, p1.simSlot)
        assertTrue(p1.toJson().contains("\"delivery_channel\":\"rcs_notification\""))
        assertTrue(p1.toJson().contains("\"source\":\"android_app\""))

        val longBody = "字".repeat(5_000)
        val longSender = "S".repeat(300)
        val limited = SmsRelayPayload.fromRcsNotification(longSender, longBody, baseTime)
        assertEquals(200, limited.sender.length)
        assertEquals(4_096, limited.body.length)
    }

    @Test
    fun customPackageParserAcceptsValidNamesAndRejectsGarbage() {
        val parsed = RcsMessageCore.parseCustomPackageNames("com.foo.rcs, com.bar.mms；not a pkg!!\norg.baz.g5")
        assertEquals(setOf("com.foo.rcs", "com.bar.mms", "org.baz.g5"), parsed)
    }

    @Test
    fun freshnessGuardBlocksPreexistingShadeReplayAndOldBundleHistory() {
        val connectedAt = 10_000_000L
        val guard = RcsMessageCore.NotificationFreshnessGuard()
        guard.markConnected(connectedAt)

        // 1. Android replays active status-bar notifications on listener bind -> never emit them.
        val old1 = RcsMessageCore.RawCandidate("10086", "【运营商】旧验证码 111111，请勿泄露给他人", connectedAt - 3_600_000, true, false)
        val old2 = RcsMessageCore.RawCandidate("10086", "【运营商】旧验证码 222222，请勿泄露给他人", connectedAt - 1_800_000, true, false)
        val preexisting = guard.selectFresh("key-old", connectedAt - 3_600_000, connectedAt, listOf(old1, old2), "10086", emptyList())
        assertTrue(preexisting.skippedPreexisting)
        assertTrue(preexisting.messages.isEmpty())

        // 2. Later update on the SAME notification appends one new RCS message -> only the new one is emitted.
        val now1 = connectedAt + 60_000L
        val newMsg = RcsMessageCore.RawCandidate("10690000", "【新平台】您的验证码为 654321，5分钟内有效", now1 - 1_000, true, false)
        val updated = guard.selectFresh("key-old", connectedAt - 3_600_000, now1, listOf(old1, old2, newMsg), "10086", emptyList())
        assertEquals(listOf("10690000" to "【新平台】您的验证码为 654321，5分钟内有效"), updated.messages)

        // 3. Re-posting the same notification with no new message emits nothing.
        val reposted = guard.selectFresh("key-old", now1, now1 + 500, listOf(old1, old2, newMsg), "10086", emptyList())
        assertTrue(reposted.messages.isEmpty())
    }

    @Test
    fun freshnessGuardHandlesFreshPlainTextRedactionAndTimestampLessUpdates() {
        val now = 20_000_000L
        val guard = RcsMessageCore.NotificationFreshnessGuard()
        guard.markConnected(now)

        // Plain EXTRA_TEXT RCS notification (no MessagingStyle candidates) must deliver on first sight.
        val first = guard.selectFresh("k1", now, now, emptyList(), "10690001", listOf("RCS 验证码 778899 测试正文内容"))
        assertEquals(1, first.messages.size)

        // Repeat update of identical plain text must not duplicate.
        val repeat = guard.selectFresh("k1", now, now + 500, emptyList(), "10690001", listOf("RCS 验证码 778899 测试正文内容"))
        assertTrue(repeat.messages.isEmpty())

        // New plain text on update must deliver.
        val second = guard.selectFresh("k1", now, now + 2_000, emptyList(), "10690001", listOf("RCS 第二条新消息验证码 112233"))
        assertEquals(1, second.messages.size)

        // Redacted content reports sawFreshRedacted and emits nothing.
        val redacted = guard.selectFresh("k2", now + 3_000, now + 3_000, emptyList(), "10086", listOf("Sensitive notification content is hidden"))
        assertTrue(redacted.messages.isEmpty())
        assertTrue(redacted.sawFreshRedacted)

        // Timestamp-less bundle with 8 items on first sight only takes the newest 1, never dumps history.
        val bundle = (1..8).map { idx ->
            RcsMessageCore.RawCandidate("1069", "无时间戳第 $idx 条消息正文内容", 0L, personPresent = true, isUserPerson = false)
        }
        val tsLess = guard.selectFresh("k3", now + 4_000, now + 4_000, bundle, null, emptyList())
        assertEquals(listOf("1069" to "无时间戳第 8 条消息正文内容"), tsLess.messages)
    }

    @Test
    fun dedupMatchesLongTruncatedPreviewEvenWhenSenderIsAlias() {
        val now = 30_000_000L
        val full = "【银行通知】" + "尊敬的客户，您的账户于今日完成一笔快捷支付交易，详情请登录手机银行查询。".repeat(4)
        val truncatedPreview = full.take(108) + "…"
        val marked = listOfNotNull(RcsMessageCore.buildDedupEntry("95588", full, now))
        assertTrue(RcsMessageCore.isDuplicate(marked, "工商银行", truncatedPreview, now + 4_000))
    }

    @Test
    fun rewrittenRcsSummaryMatchesFullSmsBodyByCodeTokenOnlyWithinWindow() {
        val now = 40_000_000L
        // Exact real-world ColorOS 5G message shape: SMS broadcast has full body + long service port sender;
        // notification card arrives 3 seconds later with brand name sender and rewritten summary text.
        val smsSender = "10692209000000000558"
        val smsBody = "【阿里巴巴】验证码482910，您正在进行短信登录，切勿将验证码泄露于他人，验证码15分钟内有效。"
        val notifSender = "阿里巴巴"
        val notifBody = "验证码: 482910，请勿泄露，点击查看详情。"

        val markedBySms = listOfNotNull(RcsMessageCore.buildDedupEntry(smsSender, smsBody, now))
        assertTrue(RcsMessageCore.isDuplicate(markedBySms, notifSender, notifBody, now + 3_000))
        assertTrue(RcsMessageCore.bodiesRepresentSameMessage(smsBody, notifBody))

        // Different verification code from same brand inside the window must NOT be deduplicated.
        val otherCodeSummary = "验证码: 773819，请勿泄露，点击查看详情。"
        assertFalse(RcsMessageCore.isDuplicate(markedBySms, notifSender, otherCodeSummary, now + 5_000))
        assertFalse(RcsMessageCore.bodiesRepresentSameMessage(smsBody, otherCodeSummary))

        // Beyond the 45s code-token window (but inside 90s general window) token-only match expires.
        assertFalse(RcsMessageCore.isDuplicate(markedBySms, notifSender, notifBody, now + 46_000))

        // Year numbers and validity minutes must not cause false positives.
        val smsA = RcsMessageCore.buildDedupEntry("1069", "【甲】2026 年活动验证码 551122，有效期 15 分钟", now)
        val smsB = "【乙】2026 年活动验证码 663344，有效期 15 分钟"
        assertTrue(smsA != null)
        assertFalse(RcsMessageCore.isDuplicate(listOf(smsA!!), "乙", smsB, now + 2_000))

        // Full-width digits normalize to ASCII tokens too.
        assertTrue("482910" in RcsMessageCore.extractCodeTokens("验证码：４８２９１０"))
    }
}
