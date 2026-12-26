package io.smsrelay.collector

import java.security.MessageDigest
import java.util.Locale

/**
 * Pure JVM rules shared by the SMS broadcast, inbox ContentObserver and RCS notification channels.
 *
 * Kept free of Android framework types so every matching/redaction/filter rule is unit-testable
 * on a plain JVM without Robolectric.
 */
object RcsMessageCore {
    const val DEDUP_WINDOW_MS: Long = 90_000L
    const val CODE_TOKEN_DEDUP_WINDOW_MS: Long = 45_000L
    const val DEDUP_RETAIN_MS: Long = 180_000L
    const val NOTIFICATION_SETTLE_DELAY_MS: Long = 2_500L
    const val PREEXISTING_GRACE_MS: Long = 10_000L
    const val FRESH_MESSAGE_WINDOW_MS: Long = 60_000L
    private const val PREFIX_CHARS = 96
    private const val MAX_ENTRIES = 160

    data class DedupEntry(
        val capturedAtMs: Long,
        val bodyHash: String,
        val prefixHash: String,
        val bodyLength: Int,
        val senderHash: String,
        val senderTailHash: String,
        val tokenHashes: Set<String> = emptySet(),
    )

    data class RawCandidate(
        val sender: String?,
        val body: String?,
        val timestampMs: Long,
        val personPresent: Boolean,
        val isUserPerson: Boolean,
    )

    enum class SettingKind { RCS_CHANNEL, VERIFICATION_PROTECTION }

    data class SettingRule(
        val key: String,
        val label: String,
        val kind: SettingKind,
        val namespaces: List<String> = listOf("system", "secure", "global"),
    )

    val SETTING_RULES: List<SettingRule> = listOf(
        SettingRule("pref_rcs_maap_enable", "MAAP 行业 5G 消息/Chatbot", SettingKind.RCS_CHANNEL, listOf("system", "secure")),
        SettingRule("pref_rcs_enable", "RCS / 5G 消息主开关", SettingKind.RCS_CHANNEL, listOf("system", "secure")),
        SettingRule("switch_key_rcs_message", "5G 消息 / RCS 开关", SettingKind.RCS_CHANNEL, listOf("system", "secure")),
        SettingRule("rcs_enable_cm", "移动 RCS 通道", SettingKind.RCS_CHANNEL, listOf("system", "secure")),
        SettingRule("pref_free_network_sms_enable", "免费网络短信", SettingKind.RCS_CHANNEL, listOf("system", "secure")),
        SettingRule("rcs_switch", "增强信息 / RCS", SettingKind.RCS_CHANNEL, listOf("system", "secure", "global")),
        SettingRule("hw_rcs_switch", "增强信息 / RCS", SettingKind.RCS_CHANNEL, listOf("system", "secure", "global")),
        SettingRule("pref_key_forbid_read_verification_code", "禁止读取验证码保护", SettingKind.VERIFICATION_PROTECTION, listOf("system", "secure")),
        SettingRule("sms_verify_code_protect", "验证码安全保护", SettingKind.VERIFICATION_PROTECTION, listOf("system", "secure")),
        SettingRule("key_sms_verify_code_protect", "验证码安全保护", SettingKind.VERIFICATION_PROTECTION, listOf("system", "secure")),
    )

    /**
     * Well-known OEM/carrier messaging and RCS packages. This is only the seed:
     * runtime resolution also adds the default SMS role holder, apps handling sms: SENDTO,
     * and user-configured custom packages.
     */
    val KNOWN_MESSAGING_PACKAGES: Set<String> = setOf(
        "com.android.mms",
        "com.android.mms.service",
        "com.google.android.apps.messaging",
        "com.samsung.android.messaging",
        "com.samsung.android.mms",
        "com.coloros.mms",
        "com.oneplus.mms",
        "com.oplus.mms",
        "com.miui.smsextra",
        "com.miui.messaging",
        "com.xiaomi.mircs",
        "com.miui.mms",
        "com.vivo.messaging",
        "com.bbk.mms",
        "com.vivo.mms",
        "com.huawei.mms",
        "com.hihonor.mms",
        "com.honor.mms",
        "com.meizu.mmessage",
        "com.motorola.messaging",
        "com.motorola.mms",
        "com.asus.message",
        "com.asus.mms",
        "com.zte.mms",
        "com.nubia.mms",
        "com.redmagic.mms",
        "com.sonyericsson.textmessaging",
        "com.sony.mobile.messaging",
        "com.lenovo.mms",
        "com.nothing.messaging",
        "org.lineageos.messaging",
    )

    private val skipCategories: Set<String> = setOf(
        "service",
        "status",
        "progress",
        "transport",
        "call",
        "alarm",
        "reminder",
        "error",
        "navigation",
    )

    private val hiddenPhrasesEn = listOf(
        "sensitive notification",
        "content hidden",
        "contents hidden",
        "hidden by android",
        "notification content hidden",
    )

    private val hiddenPhrasesCn = listOf(
        "内容已隐藏",
        "消息内容已隐藏",
        "通知内容已隐藏",
        "消息已隐藏",
        "通知详情已隐藏",
        "已隐藏敏感",
        "敏感内容已隐藏",
        "敏感通知内容",
    )

    private val maskedCodeRegexes = listOf(
        Regex("(?:验证码|校验码|验证代码)[\\s:：，,是为]{0,10}[*•●]{3,}"),
        Regex("(?:verification\\s*code|security\\s*code|code)[\\s:：,isfor]{0,10}[*•●]{3,}", RegexOption.IGNORE_CASE),
    )

    private val primaryCodeRegexes = listOf(
        Regex("(?:验证码|校验码|验证代码|动态码|密码)[^0-9]{0,10}([0-9]{3,8})"),
        Regex("(?:verification\\s*code|security\\s*code|one[- ]time\\s*code|code)[^0-9]{0,10}([0-9]{3,8})", RegexOption.IGNORE_CASE),
    )
    private val anyNumberRegex = Regex("[0-9]{4,8}")

    private fun toAsciiDigits(text: String): String = buildString(text.length) {
        for (ch in text) {
            if (ch in '０'..'９') append((ch.code - '０'.code + '0'.code).toChar()) else append(ch)
        }
    }

    /**
     * Extracts code-relevant digit tokens (ignoring years and 5-digit 106xx port numbers).
     * Primary tokens adjacent to keywords like 验证码/code take priority over generic numbers,
     * so rewritten notification previews ("验证码: 482910...") still match full SMS bodies
     * ("【品牌】验证码482910，15分钟内有效...") without colliding on years or validity minutes.
     */
    fun extractCodeTokens(body: String): Set<String> {
        val text = toAsciiDigits(body)
        val primary = LinkedHashSet<String>()
        for (re in primaryCodeRegexes) {
            for (m in re.findAll(text)) {
                val token = m.groupValues[1]
                primary.add(token)
            }
        }
        if (primary.isNotEmpty()) return primary
        val fallback = LinkedHashSet<String>()
        for (m in anyNumberRegex.findAll(text)) {
            val token = m.value
            if (token.length == 4 && (token.startsWith("19") || token.startsWith("20"))) continue
            if (token.length == 5 && token.startsWith("106")) continue
            fallback.add(token)
        }
        return fallback
    }

    fun normalizeBody(body: String): String = body.trim().replace(Regex("\\s+"), " ")

    fun normalizeSenderKey(sender: String?): String {
        val raw = sender.orEmpty().trim()
        if (raw.isEmpty()) return ""
        val withoutTel = if (raw.startsWith("tel:", ignoreCase = true)) raw.substring(4).trim() else raw
        return withoutTel
            .filterNot { it.isWhitespace() || it == '-' || it == '(' || it == ')' }
            .lowercase(Locale.ROOT)
    }

    fun sha256Hex(value: String): String =
        MessageDigest.getInstance("SHA-256")
            .digest(value.toByteArray(Charsets.UTF_8))
            .joinToString("") { byte -> "%02x".format(byte.toInt() and 0xff) }

    fun parseCustomPackageNames(raw: String): Set<String> =
        raw.split(',', '\n', '\r', ' ', ';', '，', '；')
            .map { it.trim() }
            .filter { it.length <= 150 && it.matches(Regex("^[A-Za-z_][A-Za-z0-9_]*(\\.[A-Za-z_][A-Za-z0-9_]*)+$")) }
            .toSet()

    fun isRedactedOrMasked(body: String): Boolean {
        val trimmed = body.trim()
        if (trimmed.isEmpty()) return true
        val lower = trimmed.lowercase(Locale.ROOT)
        if (hiddenPhrasesEn.any { it in lower }) return true
        if (trimmed.length <= 80 && hiddenPhrasesCn.any { it in trimmed }) return true
        return maskedCodeRegexes.any { it.containsMatchIn(trimmed) }
    }

    fun shouldSkipNotification(
        category: String?,
        isOngoing: Boolean,
        isGroupSummary: Boolean,
        isClearable: Boolean,
        hasForegroundServiceFlag: Boolean,
    ): Boolean {
        if (isOngoing) return true
        if (isGroupSummary) return true
        if (hasForegroundServiceFlag) return true
        if (category != null && category in skipCategories) return true
        // Non-clearable "RCS 已连接 / 服务运行中" style cards are not incoming messages.
        if (!isClearable && category != "msg") return true
        return false
    }

    /**
     * Stateful anti-replay guard for NotificationListenerService callbacks.
     *
     * Two real Android behaviors would otherwise flood the platform with OLD verification codes:
     *  1. When a listener binds/rebinds, Android replays every active status-bar notification.
     *  2. MessagingStyle notifications bundle the last N messages of a conversation and re-emit
     *     the whole bundle whenever one new message arrives.
     *
     * This guard baselines pre-existing notifications (records their fingerprints without emitting),
     * emits at most the fresh tail on first sight of a new notification, and on subsequent updates
     * emits only messages not already seen for that notification key.
     */
    class NotificationFreshnessGuard {
        data class Result(
            val messages: List<Pair<String, String>>,
            val skippedPreexisting: Boolean = false,
            val sawFreshRedacted: Boolean = false,
        )

        private data class Item(val timestampMs: Long, val sender: String, val body: String, val fp: String)

        private val maxKeys = 64
        private val maxFingerprintsPerKey = 8
        private val lock = Any()
        private var connectedAtMs: Long = 0L
        private val lastTimestampByKey = LinkedHashMap<String, Long>(32, 0.75f, true)
        private val fingerprintsByKey = LinkedHashMap<String, LinkedHashSet<String>>(32, 0.75f, true)

        fun markConnected(nowMs: Long) {
            synchronized(lock) {
                connectedAtMs = nowMs
                fingerprintsByKey.clear()
                lastTimestampByKey.clear()
            }
        }

        fun selectFresh(
            key: String,
            postTimeMs: Long,
            nowMs: Long,
            candidates: List<RawCandidate>,
            fallbackTitle: String?,
            fallbackBodies: List<String?>,
        ): Result = synchronized(lock) {
            val safeKey = key.ifBlank { "default" }
            val hasPerson = candidates.any { it.personPresent }
            val nonSelf = if (hasPerson) candidates.filterNot { it.isUserPerson } else candidates
            val items = nonSelf.mapNotNull { raw ->
                val nb = normalizeBody(raw.body.orEmpty())
                if (nb.isEmpty()) null else {
                    val sender = cleanSender(raw.sender, fallbackTitle)
                    val body = nb.take(4096)
                    Item(raw.timestampMs, sender, body, sha256Hex(normalizeSenderKey(sender) + "|" + body))
                }
            }
            val rawFallback = fallbackBodies.firstNotNullOfOrNull { candidate ->
                val nb = normalizeBody(candidate.orEmpty())
                if (nb.isEmpty()) null else nb.take(4096)
            }
            val fallbackItem = rawFallback?.let { body ->
                val sender = cleanSender(null, fallbackTitle)
                Item(0L, sender, body, sha256Hex(normalizeSenderKey(sender) + "|" + body))
            }
            val maxTs = items.maxOfOrNull { it.timestampMs } ?: 0L

            val isKnownKey = fingerprintsByKey.containsKey(safeKey)
            val isPreexisting = !isKnownKey &&
                connectedAtMs > 0L &&
                postTimeMs in 1 until (connectedAtMs - PREEXISTING_GRACE_MS)

            if (!isKnownKey) {
                trimMapsIfNeeded(safeKey)
                val fps = LinkedHashSet<String>()
                if (isPreexisting) {
                    // Baseline pre-existing shade notifications: remember what they already showed
                    // so a later update only emits genuinely new messages.
                    for (entry in items) {
                        if (fps.size < maxFingerprintsPerKey) fps.add(entry.fp)
                    }
                    if (items.isEmpty() && fallbackItem != null && fps.size < maxFingerprintsPerKey) {
                        fps.add(fallbackItem.fp)
                    }
                    fingerprintsByKey[safeKey] = fps
                    lastTimestampByKey[safeKey] = maxTs
                    val hadContent = items.isNotEmpty() || fallbackItem != null
                    return Result(emptyList(), skippedPreexisting = hadContent)
                }
                fingerprintsByKey[safeKey] = fps
                lastTimestampByKey[safeKey] = 0L
            }

            val knownFps = fingerprintsByKey.getOrPut(safeKey) { LinkedHashSet() }
            val baselineTs = lastTimestampByKey[safeKey] ?: 0L
            val freshItems: List<Item> = if (items.isNotEmpty()) {
                items.filter { entry ->
                    val tsOk = if (entry.timestampMs > 0L) {
                        entry.timestampMs in (nowMs - FRESH_MESSAGE_WINDOW_MS)..(nowMs + 60_000L) &&
                            (!isKnownKey || entry.timestampMs > baselineTs - 3_000L)
                    } else {
                        true
                    }
                    tsOk && entry.fp !in knownFps
                }.let { filtered ->
                    if (filtered.any { it.timestampMs <= 0L }) {
                        filtered.takeLast(if (isKnownKey) 3 else 1)
                    } else {
                        filtered.takeLast(3)
                    }
                }
            } else if (fallbackItem != null && fallbackItem.fp !in knownFps) {
                listOf(fallbackItem)
            } else {
                emptyList()
            }

            var sawRedacted = false
            val out = ArrayList<Pair<String, String>>(freshItems.size)
            var emittedMaxTs = 0L
            for (entry in freshItems) {
                rememberFingerprint(knownFps, entry.fp)
                if (isRedactedOrMasked(entry.body)) {
                    sawRedacted = true
                    continue
                }
                out.add(entry.sender to entry.body)
                if (entry.timestampMs > emittedMaxTs) emittedMaxTs = entry.timestampMs
            }
            if (emittedMaxTs > baselineTs) lastTimestampByKey[safeKey] = emittedMaxTs
            return Result(out, sawFreshRedacted = sawRedacted)
        }

        private fun rememberFingerprint(knownFps: LinkedHashSet<String>, fp: String) {
            knownFps.add(fp)
            while (knownFps.size > maxFingerprintsPerKey) {
                val iterator = knownFps.iterator()
                iterator.next()
                iterator.remove()
            }
        }

        private fun trimMapsIfNeeded(incomingKey: String) {
            while (fingerprintsByKey.size >= maxKeys && !fingerprintsByKey.containsKey(incomingKey)) {
                val eldest = fingerprintsByKey.entries.iterator().next().key
                fingerprintsByKey.remove(eldest)
                lastTimestampByKey.remove(eldest)
            }
        }
    }

    fun selectMessages(
        candidates: List<RawCandidate>,
        fallbackTitle: String?,
        fallbackBodies: List<String?>,
    ): List<Pair<String, String>> {
        val clean = candidates.mapNotNull { item ->
            val body = normalizeBody(item.body.orEmpty())
            if (body.isEmpty() || isRedactedOrMasked(body)) null else item to body
        }
        val fromStyle = if (clean.isEmpty()) {
            emptyList()
        } else {
            val hasConcretePerson = clean.any { it.first.personPresent }
            val filtered = clean.filter { (item, _) ->
                when {
                    item.isUserPerson -> false
                    hasConcretePerson && !item.personPresent -> false
                    else -> true
                }
            }
            val source = (if (filtered.isNotEmpty()) filtered else clean).takeLast(8)
            val seen = HashSet<String>()
            val out = ArrayList<Pair<String, String>>(source.size)
            for ((item, body) in source) {
                val sender = cleanSender(item.sender, fallbackTitle)
                val key = normalizeSenderKey(sender) + "|" + body
                if (seen.add(key)) out.add(sender to body.take(4096))
            }
            out
        }
        if (fromStyle.isNotEmpty()) return fromStyle

        val fallbackBody = fallbackBodies.firstNotNullOfOrNull { candidate ->
            val normalized = normalizeBody(candidate.orEmpty())
            if (normalized.isEmpty() || isRedactedOrMasked(normalized)) null else normalized.take(4096)
        } ?: return emptyList()
        return listOf(cleanSender(null, fallbackTitle) to fallbackBody)
    }

    private fun cleanSender(candidate: String?, fallbackTitle: String?): String {
        val raw = candidate?.trim().orEmpty().ifEmpty { fallbackTitle?.trim().orEmpty() }
            .ifEmpty { "未知发件人" }
        val withoutTel = if (raw.startsWith("tel:", ignoreCase = true)) raw.substring(4).trim() else raw
        return withoutTel.take(200).ifBlank { "未知发件人" }
    }

    fun buildDedupEntry(sender: String, body: String, capturedAtMs: Long): DedupEntry? {
        val nb = normalizeBody(body)
        if (nb.isEmpty()) return null
        val ns = normalizeSenderKey(sender)
        val digits = ns.filter { it.isDigit() }
        val tail = if (digits.length >= 7) digits.takeLast(9) else ns
        return DedupEntry(
            capturedAtMs = capturedAtMs,
            bodyHash = sha256Hex(nb),
            prefixHash = sha256Hex(nb.take(PREFIX_CHARS)),
            bodyLength = nb.length,
            senderHash = sha256Hex(ns),
            senderTailHash = sha256Hex(tail),
            tokenHashes = extractCodeTokens(nb).map(::sha256Hex).toSet(),
        )
    }

    /**
     * Semantic body match used when comparing against raw SMS inbox rows (handles summary
     * notifications whose wording differs from the full SMS body but share the same code).
     */
    fun bodiesRepresentSameMessage(bodyA: String, bodyB: String): Boolean {
        val a = normalizeBody(bodyA)
        val b = normalizeBody(bodyB)
        if (a.isEmpty() || b.isEmpty()) return false
        if (a == b) return true
        if (a.length >= 28 && b.length >= 28 && a.take(PREFIX_CHARS) == b.take(PREFIX_CHARS)) return true
        val ta = extractCodeTokens(a)
        val tb = extractCodeTokens(b)
        return ta.isNotEmpty() && tb.isNotEmpty() && ta.any { it in tb }
    }

    fun pruneEntries(entries: List<DedupEntry>, nowMs: Long): List<DedupEntry> =
        entries
            .filter { nowMs - it.capturedAtMs in 0..DEDUP_RETAIN_MS }
            .takeLast(MAX_ENTRIES)

    fun isDuplicate(
        existing: List<DedupEntry>,
        sender: String,
        body: String,
        nowMs: Long,
        windowMs: Long = DEDUP_WINDOW_MS,
    ): Boolean {
        val candidate = buildDedupEntry(sender, body, nowMs) ?: return false
        val windowStart = nowMs - windowMs
        val windowEnd = nowMs + 15_000L
        for (entry in existing) {
            if (entry.capturedAtMs !in windowStart..windowEnd) continue
            val senderMatch = candidate.senderHash == entry.senderHash ||
                (candidate.senderTailHash == entry.senderTailHash && sender.filter { it.isDigit() }.length >= 7)
            if (candidate.bodyHash == entry.bodyHash) {
                if (candidate.bodyLength >= 10 || senderMatch) return true
            } else if (
                candidate.bodyLength >= 40 &&
                entry.bodyLength >= 28 &&
                candidate.prefixHash == entry.prefixHash
            ) {
                // Notification previews truncate long bodies after ~96 chars; an exact 96-char
                // prefix collision within the window is practically impossible even if sender is an alias.
                return true
            } else if (
                nowMs - entry.capturedAtMs in -15_000L..CODE_TOKEN_DEDUP_WINDOW_MS &&
                candidate.tokenHashes.isNotEmpty() &&
                candidate.tokenHashes.any { it in entry.tokenHashes }
            ) {
                // OEM RCS/5G notification cards often rewrite the body into a short summary
                // ("验证码: 482910...") with brand name as sender, arriving seconds after SMS_RECEIVED.
                return true
            }
        }
        return false
    }
}
