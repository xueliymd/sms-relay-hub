package io.smsrelay.manager.state

import io.smsrelay.manager.time.MessageTime
import org.json.JSONObject

data class RecentSmsPreview(
    val sender: String,
    val timeText: String,
    val body: String,
)

data class CommandResultDetails(
    val errorText: String?,
    val messages: List<RecentSmsPreview>,
)

object DeviceCommandResultParser {
    fun parseRecentSms(resultJson: String): CommandResultDetails =
        runCatching {
            val root = JSONObject(resultJson)
            val errorCode = root.nullableTrimmedString("error")
            val message = root.nullableTrimmedString("message")
            val errorText = when {
                message != null -> message
                errorCode != null -> "指令执行失败：$errorCode"
                else -> null
            }
            val array = root.optJSONArray("messages")
            val messages = buildList {
                if (array != null) {
                    for (index in 0 until array.length()) {
                        val item = array.optJSONObject(index) ?: continue
                        val sender = item.nullableTrimmedString("sender") ?: "未知发件人"
                        val rawBody = if (item.has("body") && !item.isNull("body")) item.optString("body", "") else ""
                        val body = rawBody.ifBlank { "（正文为空）" }
                        val receivedAt = if (item.has("received_at") && !item.isNull("received_at")) {
                            item.opt("received_at")
                        } else {
                            null
                        }
                        add(
                            RecentSmsPreview(
                                sender = sender,
                                timeText = formatReceivedAt(receivedAt),
                                body = body,
                            ),
                        )
                    }
                }
            }
            CommandResultDetails(errorText = errorText, messages = messages)
        }.getOrElse {
            CommandResultDetails(errorText = "指令结果格式异常，无法解析短信明细", messages = emptyList())
        }

    private fun JSONObject.nullableTrimmedString(key: String): String? {
        if (!has(key) || isNull(key)) return null
        return optString(key, "").trim().takeIf { it.isNotEmpty() && it != "null" }
    }

    private fun formatReceivedAt(value: Any?): String {
        if (value == null || value == JSONObject.NULL) return "时间未知"
        val raw = value.toString().trim()
        if (raw.isEmpty()) return "时间未知"
        val numeric = raw.toDoubleOrNull()
        val normalized = if (numeric != null && numeric.isFinite()) numeric.toLong().toString() else raw
        return MessageTime.format(normalized)
    }
}
