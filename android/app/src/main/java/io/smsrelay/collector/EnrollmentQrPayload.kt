package io.smsrelay.collector

import org.json.JSONObject
import java.io.IOException
import java.net.SocketTimeoutException
import java.net.URL
import java.time.Instant
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.UUID

data class EnrollmentQrPayload(
    val baseUrl: String,
    val deviceId: String,
    val token: String,
    val expiresAt: Instant,
) {
    companion object {
        private const val TYPE = "sms-relay-enroll"

        fun parse(raw: String, now: Instant = Instant.now()): EnrollmentQrPayload {
            val json = runCatching { JSONObject(raw.trim()) }
                .getOrElse { throw IllegalArgumentException("二维码内容不是有效配置") }
            require(json.optInt("v", -1) == 1) { "二维码版本不支持" }
            require(json.optString("type") == TYPE) { "这不是 Relay 设备配置二维码" }
            val baseUrl = SmsRelayConfig.validateBaseUrl(json.optString("url"))
            val deviceId = json.optString("device_id").trim()
            runCatching { UUID.fromString(deviceId) }
                .getOrElse { throw IllegalArgumentException("二维码中的设备 ID 无效") }
            val token = json.optString("token").trim()
            require(token.length in 32..256) { "二维码授权已损坏" }
            val rawExpires = json.optString("expires_at").trim()
            val expiresAt = parseExpiresAt(rawExpires)
                .getOrElse { throw IllegalArgumentException("二维码有效期无效") }
            require(expiresAt.isAfter(now)) { "二维码已过期，请在后台重新生成" }
            return EnrollmentQrPayload(baseUrl, deviceId, token, expiresAt)
        }

        /**
         * Android 12 (libcore) 的 Instant.parse 不支持 ISO_OFFSET_DATE_TIME 里的 `+00:00` 后缀
         * （后端 datetime.isoformat() 输出的正是 `2026-12-27T16:05:00.123456+00:00`），
         * 在真机上会直接抛 DateTimeParseException: could not be parsed at index 19/26。
         * 这里按兼容顺序尝试 Z 后缀、带时区偏移、以及无时区后缀（视为 UTC）。
         */
        fun parseExpiresAt(raw: String): Result<Instant> = runCatching {
            val s = raw.trim()
            require(s.isNotEmpty()) { "empty expires_at" }
            runCatching { Instant.parse(s) }.getOrElse {
                runCatching { OffsetDateTime.parse(s, DateTimeFormatter.ISO_OFFSET_DATE_TIME).toInstant() }
                    .getOrElse { LocalDateTime.parse(s, DateTimeFormatter.ISO_LOCAL_DATE_TIME).toInstant(ZoneOffset.UTC) }
            }
        }
    }
}

data class EnrollmentResponse(val config: SmsRelayConfig, val deviceName: String?)

/**
 * 选择「粘贴 JSON 导入」时要提交的候选文本：
 * 剪贴板里有新的配置 JSON 时优先用剪贴板；输入框内容若与剪贴板不同（用户手工改/输入），允许用户手动输入优先。
 * 但为避免旧失败残留一直覆盖新复制的 JSON，提供 lastImportedText 记录上次提交的文本。
 */
internal object EnrollmentCandidateResolver {
    fun resolve(typedRaw: String, clipRaw: String, lastSubmittedRaw: String?): String? {
        val typed = typedRaw.trim()
        val clip = clipRaw.trim()
        val clipIsJson = clip.startsWith("{")
        val typedIsJson = typed.startsWith("{")

        if (clipIsJson) {
            // 输入框里残留的是上一次已经提交过的旧 JSON（或未手动改动的内容），剪贴板有新 JSON -> 优先剪贴板。
            if (!typedIsJson) return clip
            val normalizedLast = lastSubmittedRaw?.trim()
            if (typed == normalizedLast) return clip
            if (typed == clip) return clip
            // 输入框内容与上次提交不同且与剪贴板不同：用户刚手改过输入框，优先用户手改内容。
            return typed
        }
        if (typedIsJson) return typed
        if (typed.isNotBlank()) return typed
        if (clip.isNotBlank()) return clip
        return null
    }
}

class EnrollmentClient {
    class ServerRejectException(val httpStatus: Int, val serverCode: String?, message: String) : Exception(message)

    fun consume(
        payload: EnrollmentQrPayload,
        expectedClientType: String = "android_app",
    ): EnrollmentResponse {
        val endpoint = URL("${payload.baseUrl}/api/v1/enrollment/consume")
        val connection = endpoint.openConnection() as java.net.HttpURLConnection
        return try {
            connection.requestMethod = "POST"
            connection.connectTimeout = 8_000
            connection.readTimeout = 8_000
            connection.doOutput = true
            connection.setRequestProperty("Content-Type", "application/json")
            val body = JSONObject()
                .put("device_id", payload.deviceId)
                .put("enrollment_token", payload.token)
                .apply { if (expectedClientType.isNotBlank()) put("expected_client_type", expectedClientType) }
                .toString()
            connection.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            val status = connection.responseCode
            val stream = if (status in 200..299) connection.inputStream else connection.errorStream
            val responseBody = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
            if (status !in 200..299) {
                val parsed = runCatching { JSONObject(responseBody).optJSONObject("error") }.getOrNull()
                val code = parsed?.optString("code")?.takeIf { it.isNotBlank() }
                val friendly = when (code) {
                    "device_client_type_mismatch" ->
                        if (expectedClientType == "android_app")
                            "这是给「Root 模块」设备生成的二维码，请在模块控制台导入（本次未消耗二维码，仍可给模块使用）"
                        else
                            "这是给「安卓采集端」设备生成的二维码，请改用采集端扫码导入（本次未消耗二维码）"
                    "enrollment_token_expired" -> "二维码已过期（5分钟有效），请在后台重新生成"
                    "device_enrollment_unavailable" -> "该设备已被停用或删除，无法导入配置"
                    "invalid_enrollment_token" ->
                        if (status == 410) "二维码已过期，请在后台重新生成"
                        else "该二维码已被使用、已被同设备新生成的二维码替换，或已被平台作废。请在后台重新生成后再扫（5分钟内不要重复生成）"
                    else -> when (status) {
                        410 -> "二维码已过期，请在后台重新生成"
                        400 -> "二维码无效或已被使用（HTTP 400）"
                        409 -> "设备当前不可用于扫码配置（HTTP 409）"
                        else -> "平台拒绝导入配置（HTTP $status${code?.let { "：$it" } ?: ""}）"
                    }
                }
                throw ServerRejectException(status, code, friendly)
            }
            val json = JSONObject(responseBody)
            require(json.optString("device_id") == payload.deviceId) { "服务器返回的设备不匹配" }
            val returnedType = json.optString("client_type")
            if (expectedClientType.isNotBlank() && returnedType != expectedClientType) {
                throw IllegalStateException("服务器返回的设备类型（$returnedType）与本端不匹配，请勿混扫安卓采集端和 Root 模块的二维码")
            }
            require(json.optString("auth_kind") == "hmac") { "二维码鉴权类型不支持" }
            val secret = json.optString("hmac_secret").trim()
            require(secret.length >= 16) { "服务器返回的密钥无效" }
            val config = SmsRelayConfig(payload.baseUrl, payload.deviceId, secret)
            EnrollmentResponse(config, json.optString("device_name").takeIf { it.isNotBlank() })
        } catch (timeout: SocketTimeoutException) {
            throw IllegalStateException("连接平台超时（8秒无响应），请检查手机网络或平台地址：${payload.baseUrl}", timeout)
        } catch (io: IOException) {
            throw IllegalStateException("无法连接平台 ${payload.baseUrl}：${io.message ?: "网络异常"}", io)
        } finally {
            connection.disconnect()
        }
    }
}
