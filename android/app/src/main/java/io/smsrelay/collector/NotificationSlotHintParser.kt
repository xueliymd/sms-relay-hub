package io.smsrelay.collector

/**
 * Pure parsers for SIM slot / subscription hints found in notification titles,
 * deep-link URIs, group keys, or OEM string extras. Kept Android-free for unit tests.
 */
object NotificationSlotHintParser {
    private val slotParamRegex = Regex(
        """(?:^|[?&#;/,|\s:])(?:slot(?:_index|_id|index|id)?|phone_id|phoneid|sim_slot|simslot)\s*[=:]\s*([0-9]{1,4})(?![0-9])""",
        RegexOption.IGNORE_CASE,
    )
    private val subParamRegex = Regex(
        """(?:^|[?&#;/,|\s:])(?:sub_?id|subscription_?id|subscription)\s*[=:]\s*([0-9]{1,6})(?![0-9])""",
        RegexOption.IGNORE_CASE,
    )
    private val simCnRegex = Regex("""卡\s*([12一二两])(?!\d)""")
    private val simEnRegex = Regex("""\b(?:sim|slot)\s*[-_:：]?\s*([12])\b""", RegexOption.IGNORE_CASE)

    fun parseNonNegativeInt(value: Any?): Int? {
        val raw = when (value) {
            is Number -> value.toLong()
            is String -> value.trim().toLongOrNull() ?: return null
            else -> return null
        }
        return if (raw in 0L..Int.MAX_VALUE.toLong()) raw.toInt() else null
    }

    /** Extract slot index (0-based) from a key=value string or URL/groupKey. */
    fun slotFromKeyValueText(text: String?): Int? {
        if (text.isNullOrBlank()) return null
        val m = slotParamRegex.find(text) ?: return null
        return m.groupValues[1].toIntOrNull()?.takeIf { it in 0..15 }
    }

    /** Extract subscription_id from a key=value string or URL/groupKey. */
    fun subIdFromKeyValueText(text: String?): Int? {
        if (text.isNullOrBlank()) return null
        val m = subParamRegex.find(text) ?: return null
        return m.groupValues[1].toIntOrNull()?.takeIf { it in 0..999999 }
    }

    /**
     * Extract slot index from human-readable title such as:
     * "卡1"、"卡2"、"SIM1"、"SIM 2"、"主卡"、"副卡"、"（卡一）" etc.
     * Never matches bare numbers like verification codes or amounts.
     */
    fun slotFromTitle(title: String?): Int? {
        if (title.isNullOrBlank()) return null
        val t = title.take(120)
        // SIM1 / SIM2 (or slot1 / slot2)
        simEnRegex.find(t)?.let { m ->
            val n = m.groupValues[1].toIntOrNull()
            if (n == 1 || n == 2) return n - 1
        }
        // 卡1 / 卡2 / 卡一 / 卡二 / 卡两
        simCnRegex.find(t)?.let { m ->
            when (m.groupValues[1]) {
                "1", "一" -> return 0
                "2", "二", "两" -> return 1
            }
        }
        // 主卡 / 副卡（独立词或括号标注，避免普通正文误判——仅用于标题）
        if (t.contains("主卡") && !t.contains("副卡")) return 0
        if (t.contains("副卡")) return 1
        return null
    }
}
