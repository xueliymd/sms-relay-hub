package io.smsrelay.collector

import java.security.MessageDigest

/**
 * 纯 Kotlin 语音接听策略与通话会话状态机（不引用 Android 框架类，便于 JVM 单元测试）。
 *
 * 窗口语义与后端 store._serialize_voice_policy / Web 文案保持一致：
 * - window：仅在接听窗口内自动接听；窗口外一律不接（绝不穿透去匹配常驻号段）；
 * - always：不依赖窗口，按常驻号段前缀 / 未知号码开关判断；
 * - hybrid：窗口内接所有号码；窗口外按常驻号段前缀 / 未知号码开关判断。
 */
data class VoicePolicyState(
    val enabled: Boolean = false,
    val mode: String = "window",
    val windowActive: Boolean = false,
    val windowExpiresEpoch: Long? = null,
    val shouldAutoAnswerNow: Boolean = false,
    val answerDelaySeconds: Int = 2,
    val maxRecordSeconds: Int = 30,
    val autoHangup: Boolean = true,
    val callerPrefixes: List<String> = listOf("95", "400", "106", "0"),
    val allowUnknownCallers: Boolean = true,
) {
    fun isWindowActiveAt(nowEpochSeconds: Long): Boolean {
        val expires = windowExpiresEpoch
        return if (expires != null && expires > 0L) {
            nowEpochSeconds < expires
        } else {
            windowActive
        }
    }

    /** 当前时刻是否应当进入自动接听流程（与号码规则分开，先判总开关与模式窗口）。 */
    fun autoAnswerEnabledAt(nowEpochSeconds: Long): Boolean {
        if (!enabled) return false
        return when (mode) {
            "window" -> isWindowActiveAt(nowEpochSeconds)
            "always", "hybrid" -> true
            else -> false
        }
    }

    fun matchesCallerAt(caller: String?, nowEpochSeconds: Long): Boolean {
        val windowNow = isWindowActiveAt(nowEpochSeconds)
        if (mode == "window") return windowNow
        if (mode == "hybrid" && windowNow) return true
        if (mode != "always" && mode != "hybrid") return false

        val cleaned = caller.orEmpty().trim()
        if (cleaned.isEmpty()) return allowUnknownCallers
        if (callerPrefixes.isEmpty()) return true

        val compact = cleaned.filterNot { it == '-' || it == ' ' || it == '(' || it == ')' }
        val digitsOnly = compact.filter { it.isDigit() }
        return callerPrefixes.any { prefix ->
            val p = prefix.trim().filterNot { it == '-' || it == ' ' }
            if (p.isEmpty()) {
                false
            } else {
                val pDigits = p.filter { it.isDigit() }
                compact.startsWith(p) || (pDigits.isNotEmpty() && digitsOnly.startsWith(pDigits))
            }
        }
    }

    fun matchesCaller(caller: String?): Boolean =
        matchesCallerAt(caller, System.currentTimeMillis() / 1000L)

    fun shouldAutoAnswer(caller: String?, nowEpochSeconds: Long = System.currentTimeMillis() / 1000L): Boolean =
        autoAnswerEnabledAt(nowEpochSeconds) && matchesCallerAt(caller, nowEpochSeconds)
}

enum class VoiceCallPhase {
    IDLE,
    RINGING_HANDLED,
    ANSWER_SCHEDULED,
    OFFHOOK_HANDLED,
}

data class RingPlan(
    val generation: Long,
    val shouldAutoAnswer: Boolean,
    val delayMillis: Long,
)

data class EndedVoiceSession(
    val generation: Long,
    val handled: Boolean,
    val wasOffhook: Boolean,
    val caller: String,
    val simSlot: Int?,
    val simSubscriptionId: Int?,
    val ringingAtMillis: Long,
    val offhookAtMillis: Long,
    val idleAtMillis: Long,
)

/**
 * 代次（generation）令牌状态机：
 * - 每次新 RINGING 递增 generation，旧通话遗留的所有延迟回调立即失效；
 * - IDLE 立即使当前 generation 失效并清空状态，确保延迟接听、延迟挂断绝不错杀下一通电话；
 * - 挂断计时只能从 OFFHOOK（真正接通）起算，未接通的响铃绝不上传录音。
 */
class VoiceCallSessionGuard {
    var generation: Long = 0L
        private set
    var phase: VoiceCallPhase = VoiceCallPhase.IDLE
        private set

    private var caller: String = ""
    private var simSlot: Int? = null
    private var simSubscriptionId: Int? = null
    private var ringingAtMillis: Long = 0L
    private var offhookAtMillis: Long = 0L

    @Synchronized
    fun beginRinging(
        caller: String?,
        simSlot: Int?,
        nowMillis: Long,
        policy: VoicePolicyState,
        localEnabled: Boolean,
        relayEnabled: Boolean,
        simSubscriptionId: Int? = null,
    ): RingPlan {
        generation += 1L
        this.caller = caller.orEmpty().trim()
        this.simSlot = normalizeSimSlot(simSlot)
        this.simSubscriptionId = simSubscriptionId?.takeIf { it >= 0 }
        ringingAtMillis = nowMillis
        offhookAtMillis = 0L
        val auto = localEnabled && relayEnabled && policy.shouldAutoAnswer(caller, nowMillis / 1000L)
        phase = if (auto) VoiceCallPhase.RINGING_HANDLED else VoiceCallPhase.IDLE
        val delay = policy.answerDelaySeconds.coerceIn(0, 15) * 1_000L
        return RingPlan(generation, auto, if (auto) delay else 0L)
    }

    @Synchronized
    fun canRunDelayed(generation: Long, vararg phases: VoiceCallPhase): Boolean {
        return this.generation == generation && phases.any { it == phase }
    }

    @Synchronized
    fun markAnswerScheduled(generation: Long): Boolean {
        if (this.generation != generation || phase != VoiceCallPhase.RINGING_HANDLED) return false
        phase = VoiceCallPhase.ANSWER_SCHEDULED
        return true
    }

    /**
     * OFFHOOK 到来时若处于受管接听流程，则进入 OFFHOOK_HANDLED 并返回 generation；
     * 已经在 OFFHOOK_HANDLED（重复 OFFHOOK 广播）返回 null，保证挂断定时器只排一次。
     */
    @Synchronized
    fun onOffhook(nowMillis: Long): Long? {
        if (phase != VoiceCallPhase.RINGING_HANDLED && phase != VoiceCallPhase.ANSWER_SCHEDULED) {
            return null
        }
        phase = VoiceCallPhase.OFFHOOK_HANDLED
        offhookAtMillis = nowMillis
        return generation
    }

    @Synchronized
    fun isOffhookGeneration(generation: Long): Boolean {
        return this.generation == generation && phase == VoiceCallPhase.OFFHOOK_HANDLED
    }

    /** IDLE 到来：无论当前是什么状态都让 generation 失效；返回结束会话供清理与入队使用。 */
    @Synchronized
    fun onIdle(nowMillis: Long): EndedVoiceSession {
        val ended = EndedVoiceSession(
            generation = generation,
            handled = phase != VoiceCallPhase.IDLE,
            wasOffhook = phase == VoiceCallPhase.OFFHOOK_HANDLED && offhookAtMillis > 0L,
            caller = caller,
            simSlot = simSlot,
            simSubscriptionId = simSubscriptionId,
            ringingAtMillis = ringingAtMillis,
            offhookAtMillis = offhookAtMillis,
            idleAtMillis = nowMillis,
        )
        generation += 1L
        phase = VoiceCallPhase.IDLE
        caller = ""
        simSlot = null
        simSubscriptionId = null
        ringingAtMillis = 0L
        offhookAtMillis = 0L
        return ended
    }
}

fun normalizeSimSlot(value: Int?): Int? = value?.takeIf { it in 0..7 }

fun extractVoiceSimSlot(extras: Map<String, Any?>): Int? =
    normalizeSimSlot(SmsSubscriptionHintResolver.resolve(extras, emptyList()).slotIndex)

fun extractVoiceSubscriptionId(extras: Map<String, Any?>): Int? =
    SmsSubscriptionHintResolver.resolve(extras, emptyList()).subscriptionId?.takeIf { it >= 0 }

fun sha256HexLower(bytes: ByteArray): String {
    val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
    val chars = CharArray(digest.size * 2)
    val alphabet = "0123456789abcdef".toCharArray()
    for (i in digest.indices) {
        val v = digest[i].toInt() and 0xFF
        chars[i * 2] = alphabet[v ushr 4]
        chars[i * 2 + 1] = alphabet[v and 0x0F]
    }
    return String(chars)
}

/** 由音频内容哈希派生的幂等键：同一录音重传多次，服务端只会入库一次。 */
fun voiceAudioIdempotencyKey(audioBytes: ByteArray): String =
    "voice-${sha256HexLower(audioBytes).take(32)}"

fun roundDurationSeconds(value: Double): Double {
    if (!value.isFinite() || value <= 0.0) return 1.0
    return java.math.BigDecimal(value.toString())
        .setScale(2, java.math.RoundingMode.HALF_UP)
        .toDouble()
}

/** HTTP 4xx（除 408/429）属于请求本身或授权问题，重试不会成功；5xx 与网络异常可重试。 */
fun isRetryableVoiceHttpStatus(status: Int?): Boolean {
    if (status == null) return true
    if (status == 408 || status == 429) return true
    return status >= 500
}

/** 清理旧版本把 JSON null 读成字符串写进 SharedPreferences 的脏状态文本。 */
fun sanitizeVoiceStatus(status: String?): String {
    val raw = status.orEmpty().trim()
    if (raw.isEmpty()) return "未触发语音识别"
    val nullCodeMatch = Regex("^识别成功（(.+)），验证码\\s*(?:null|NULL)\\s*$").find(raw)
    if (nullCodeMatch != null) {
        return "录音已上传，未提取到语音验证码（${nullCodeMatch.groupValues[1]}）"
    }
    if (raw.equals("null", ignoreCase = true)) return "录音已上传，未提取到语音验证码"
    return raw.replace(Regex("(?i)验证码\\s*(?:null|NULL)"), "未提取到验证码")
}

private val voiceAudioExtensions = setOf(
    "wav", "m4a", "amr", "aac", "mp3", "ogg", "opus", "3gp", "awb", "flac",
)

/**
 * 系统通话录音候选打分：分数 <= 0 表示不是通话录音或不在本次通话时间范围内。
 * 绝不兜底返回音乐、普通备忘录等非通话音频。
 */
fun scoreSystemRecordingCandidate(
    displayName: String,
    relativePath: String,
    modifiedMillis: Long,
    sizeBytes: Long,
    caller: String,
    callStartMillis: Long,
    nowMillis: Long,
): Int {
    if (sizeBytes <= 1024L || sizeBytes > 10L * 1024L * 1024L) return -1
    val ext = displayName.substringAfterLast('.', "").lowercase()
    if (ext !in voiceAudioExtensions) return -1

    val nameLower = displayName.lowercase()
    val pathLower = relativePath.lowercase().replace('\\', '/')
    // 排除普通录音机里的标准/会议/采访录音目录（它们与 Call Recordings 同级）。
    val nonCallDirs = listOf(
        "standard recording", "meeting recording", "interview recording",
        "普通录音", "会议录音", "采访录音",
    )
    if (nonCallDirs.any { pathLower.contains(it) || nameLower.contains(it) }) return -1

    // 修改时间可能记的是挂断时刻，也可能记的是开始时刻；两边都留足余量。
    val earliest = callStartMillis - 30_000L
    val latest = maxOf(callStartMillis + 1_000L, nowMillis) + 120_000L
    if (modifiedMillis < earliest || modifiedMillis > latest) return -1

    val nameDigits = displayName.filter { it.isDigit() }
    val callerDigits = caller.filter { it.isDigit() }
    val callerTail = if (callerDigits.length >= 5) callerDigits.takeLast(minOf(7, callerDigits.length)) else ""
    val callerMatched = callerTail.isNotEmpty() && nameDigits.contains(callerTail)

    val oplusCallName = Regex(""".*-\d{12}\.[^.]+$""").matches(nameLower)
    val pathIsCall = pathLower.contains("call") || pathLower.contains("通话") ||
        pathLower.contains("call_rec") || pathLower.contains("callrecord")
    val relIsRecordDir = pathLower.contains("record")

    if (!callerMatched && !pathIsCall && !oplusCallName) {
        // 仅在明确属于通话录音目录时才允许路径兜底
        if (!relIsRecordDir || !pathLower.contains("call")) return -1
    }

    var score = 100
    if (callerMatched) score += 1_000
    if (pathIsCall) score += 300
    if (oplusCallName) score += 200
    if (pathLower.contains("call recordings")) score += 200
    // 同分时优先离挂断/现在更近的文件。
    val ageSeconds = ((nowMillis - modifiedMillis).coerceAtLeast(0L)) / 1_000L
    return score - ageSeconds.toInt().coerceAtMost(60)
}
