package io.smsrelay.collector

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class VoiceSessionAndPolicyCoreTest {
    private val nowEpoch = 1_800_000_000L

    @Test
    fun expiredWindowNeverAutoAnswersEvenWhenWindowActiveBooleanIsStaleTrue() {
        val policy = VoicePolicyState(
            enabled = true,
            mode = "window",
            windowActive = true,
            windowExpiresEpoch = nowEpoch - 5,
            shouldAutoAnswerNow = true,
            callerPrefixes = listOf("95"),
        )
        assertFalse(policy.isWindowActiveAt(nowEpoch))
        assertFalse(policy.shouldAutoAnswer("95588", nowEpoch))
        assertFalse(policy.matchesCallerAt("18712340000", nowEpoch))
    }

    @Test
    fun activeWindowModeNeverFallsThroughToPrefixesOutsideWindow() {
        val policy = VoicePolicyState(
            enabled = true,
            mode = "window",
            windowActive = false,
            windowExpiresEpoch = nowEpoch - 10,
            callerPrefixes = listOf("95", "0"),
        )
        assertFalse(policy.shouldAutoAnswer("95588", nowEpoch))
        assertFalse(policy.matchesCallerAt("95588", nowEpoch))
        val futurePolicy = policy.copy(windowExpiresEpoch = nowEpoch + 60, windowActive = true)
        assertTrue(futurePolicy.shouldAutoAnswer("18712340000", nowEpoch + 30))
        assertFalse(futurePolicy.shouldAutoAnswer("18712340000", nowEpoch + 61))
    }

    @Test
    fun hybridMatchesPrefixesOutsideWindowAndAnyCallerInsideWindow() {
        val policy = VoicePolicyState(
            enabled = true,
            mode = "hybrid",
            windowActive = true,
            windowExpiresEpoch = nowEpoch + 30,
            callerPrefixes = listOf("95"),
            allowUnknownCallers = false,
        )
        assertTrue(policy.shouldAutoAnswer("18712340000", nowEpoch))
        assertTrue(policy.shouldAutoAnswer("95588", nowEpoch + 31))
        assertFalse(policy.shouldAutoAnswer("18712340000", nowEpoch + 31))
        assertFalse(policy.shouldAutoAnswer("", nowEpoch + 31))
    }

    @Test
    fun alwaysModeMatchesPrefixesAndUnknownPolicy() {
        val policy = VoicePolicyState(
            enabled = true,
            mode = "always",
            callerPrefixes = listOf("+400"),
            allowUnknownCallers = false,
        )
        assertTrue(policy.shouldAutoAnswer("+400-123-456", nowEpoch))
        assertFalse(policy.shouldAutoAnswer("18712340000", nowEpoch))
        assertFalse(policy.shouldAutoAnswer("", nowEpoch))
        assertFalse(policy.copy(enabled = false).shouldAutoAnswer("400123", nowEpoch))
        assertFalse(policy.copy(mode = "off").shouldAutoAnswer("400123", nowEpoch))
    }

    @Test
    fun sessionGuardCancelsDelayedAnswerWhenCallerHangsUpFirst() {
        val guard = VoiceCallSessionGuard()
        val policy = VoicePolicyState(enabled = true, mode = "window", windowActive = true, windowExpiresEpoch = nowEpoch + 60)
        val plan = guard.beginRinging("10086", 1, 10_000L, policy, localEnabled = true, relayEnabled = true)
        assertTrue(plan.shouldAutoAnswer)
        assertTrue(guard.canRunDelayed(plan.generation, VoiceCallPhase.RINGING_HANDLED))

        val ended = guard.onIdle(11_000L)
        assertTrue(ended.handled)
        assertFalse(ended.wasOffhook)
        assertFalse(guard.canRunDelayed(plan.generation, VoiceCallPhase.RINGING_HANDLED, VoiceCallPhase.ANSWER_SCHEDULED))
        assertNull(guard.onOffhook(12_000L))
    }

    @Test
    fun sessionGuardDoesNotHangupUnrelatedNextCallAfterOldHangupTimerWouldFire() {
        val guard = VoiceCallSessionGuard()
        val policy = VoicePolicyState(enabled = true, mode = "window", windowActive = true, windowExpiresEpoch = nowEpoch + 60)
        val first = guard.beginRinging("95588", 1, 10_000L, policy, true, true)
        assertNotNull(guard.onOffhook(12_000L))
        assertTrue(guard.isOffhookGeneration(first.generation))

        // 用户在自动挂断前手动挂断，随后立刻打进来一通私人电话（非受管）
        val ended = guard.onIdle(20_000L)
        assertTrue(ended.wasOffhook)
        assertEquals("95588", ended.caller)
        assertEquals(1, ended.simSlot)

        val privateCall = guard.beginRinging("18712340000", 1, 22_000L, policy.copy(enabled = false), true, true)
        assertFalse(privateCall.shouldAutoAnswer)
        assertFalse(guard.isOffhookGeneration(first.generation))
        assertFalse(guard.canRunDelayed(first.generation, VoiceCallPhase.OFFHOOK_HANDLED))
    }

    @Test
    fun manualAnswerWithinDelayDoesNotScheduleSecondAnswerAndCountsDurationFromOffhook() {
        val guard = VoiceCallSessionGuard()
        val policy = VoicePolicyState(enabled = true, mode = "window", windowActive = true, windowExpiresEpoch = nowEpoch + 60)
        val plan = guard.beginRinging("400800", 0, 10_000L, policy, true, true)
        assertTrue(guard.markAnswerScheduled(plan.generation))
        val offhookGen = guard.onOffhook(11_000L)
        assertEquals(plan.generation, offhookGen)
        // 第二次 OFFHOOK 不重复触发
        assertNull(guard.onOffhook(11_500L))
        // 延迟接听检查 RINGING_HANDLED 已不通过
        assertFalse(guard.canRunDelayed(plan.generation, VoiceCallPhase.RINGING_HANDLED))
        assertTrue(guard.isOffhookGeneration(plan.generation))
    }

    @Test
    fun manualCallOutsidePolicyIsNeverMarkedHandled() {
        val guard = VoiceCallSessionGuard()
        val policy = VoicePolicyState(enabled = true, mode = "window", windowActive = false)
        val plan = guard.beginRinging("18712340000", null, 10_000L, policy, true, true)
        assertFalse(plan.shouldAutoAnswer)
        assertNull(guard.onOffhook(11_000L))
        val ended = guard.onIdle(15_000L)
        assertFalse(ended.handled)
        assertFalse(ended.wasOffhook)
    }

    @Test
    fun simSlotExtractionAndNormalization() {
        assertEquals(1, extractVoiceSimSlot(mapOf("android.telephony.extra.SLOT_INDEX" to 1)))
        assertEquals(0, extractVoiceSimSlot(mapOf("slot" to "0")))
        assertNull(extractVoiceSimSlot(mapOf("slot" to -1)))
        assertNull(extractVoiceSimSlot(mapOf("slot" to 9)))
        assertNull(normalizeSimSlot(8))
        assertNull(normalizeSimSlot(null))
    }

    @Test
    fun idempotencyKeyAndDurationAreStable() {
        val audio = ByteArray(4096) { (it % 251).toByte() }
        assertEquals(voiceAudioIdempotencyKey(audio), voiceAudioIdempotencyKey(audio.copyOf()))
        assertTrue(voiceAudioIdempotencyKey(audio).startsWith("voice-"))
        assertEquals(12.35, roundDurationSeconds(12.345))
        assertEquals(1.0, roundDurationSeconds(0.0))
        assertEquals(1.0, roundDurationSeconds(Double.NaN))
    }

    @Test
    fun sanitizeVoiceStatusCleansLegacyNullText() {
        assertEquals(
            "录音已上传，未提取到语音验证码（voice_fallback_1.m4a）",
            sanitizeVoiceStatus("识别成功（voice_fallback_1.m4a），验证码 null"),
        )
        assertEquals("未提取到验证码", sanitizeVoiceStatus("验证码 null"))
        assertEquals("录音已上传，未提取到语音验证码", sanitizeVoiceStatus("null"))
        assertEquals("未触发语音识别", sanitizeVoiceStatus(""))
        assertEquals("识别成功（a.mp3），验证码 123456", sanitizeVoiceStatus("识别成功（a.mp3），验证码 123456"))
    }

    @Test
    fun retryableHttpClassification() {
        assertTrue(isRetryableVoiceHttpStatus(null))
        assertTrue(isRetryableVoiceHttpStatus(408))
        assertTrue(isRetryableVoiceHttpStatus(429))
        assertTrue(isRetryableVoiceHttpStatus(503))
        assertFalse(isRetryableVoiceHttpStatus(400))
        assertFalse(isRetryableVoiceHttpStatus(401))
        assertFalse(isRetryableVoiceHttpStatus(409))
        assertFalse(isRetryableVoiceHttpStatus(422))
    }

    @Test
    fun systemRecordingScoringRejectsUnrelatedAudioAndMatchesCaller() {
        val now = 1_000_000L
        val start = now - 30_000L
        // ColorOS 通话录音：<caller>-yyMMddHHmm.mp3 在 Call Recordings 目录
        val oplusScore = scoreSystemRecordingCandidate(
            displayName = "18712340000-2612240043.mp3",
            relativePath = "Music/Recordings/Call Recordings/",
            modifiedMillis = now - 1_000L,
            sizeBytes = 123_281L,
            caller = "18712340000",
            callStartMillis = start,
            nowMillis = now,
        )
        assertTrue(oplusScore > 500)

        // 普通音乐目录绝不选
        assertEquals(
            -1,
            scoreSystemRecordingCandidate(
                displayName = "song.mp3",
                relativePath = "Music/",
                modifiedMillis = now - 1_000L,
                sizeBytes = 5_000_000L,
                caller = "18712340000",
                callStartMillis = start,
                nowMillis = now,
            ),
        )
        // 标准录音机普通录音目录绝不选
        assertEquals(
            -1,
            scoreSystemRecordingCandidate(
                displayName = "meeting.m4a",
                relativePath = "Music/Recordings/Standard Recordings/",
                modifiedMillis = now - 1_000L,
                sizeBytes = 300_000L,
                caller = "18712340000",
                callStartMillis = start,
                nowMillis = now,
            ),
        )
        // 很旧的通话录音不选
        assertEquals(
            -1,
            scoreSystemRecordingCandidate(
                displayName = "old.mp3",
                relativePath = "Music/Recordings/Call Recordings/",
                modifiedMillis = start - 600_000L,
                sizeBytes = 100_000L,
                caller = "18712340000",
                callStartMillis = start,
                nowMillis = now,
            ),
        )
    }
}
