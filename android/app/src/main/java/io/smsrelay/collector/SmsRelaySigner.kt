package io.smsrelay.collector

import java.net.URL
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

internal fun ByteArray.toHexLower(): String {
    val digits = HEX_DIGITS
    val out = CharArray(size * 2)
    var index = 0
    for (byte in this) {
        val value = byte.toInt() and 0xFF
        out[index++] = digits[value ushr 4]
        out[index++] = digits[value and 0x0F]
    }
    return String(out)
}

private val HEX_DIGITS = "0123456789abcdef".toCharArray()

object SmsRelaySigner {
    private val keyCache = ConcurrentHashMap<String, SecretKeySpec>()
    private val threadMac = ThreadLocal.withInitial { Mac.getInstance("HmacSHA256") }

    fun sign(secret: String, timestamp: String, nonce: String, body: String): String {
        val keySpec = keySpec(secret)
        val digest = sha256Hex(body.toByteArray(Charsets.UTF_8))
        val canonical = "$timestamp\n$nonce\n$digest".toByteArray(Charsets.UTF_8)
        // 同一线程复用 Mac 实例并重新 init 清空内部状态；init 使用已解码的 SecretKeySpec，
        // 避免每条短信都做 JCA 查找 + Base64 解码。
        val mac = threadMac.get()!!
        synchronized(mac) {
            mac.init(keySpec)
            return Base64.getUrlEncoder().withoutPadding().encodeToString(mac.doFinal(canonical))
        }
    }

    private fun sha256Hex(value: ByteArray): String = MessageDigest.getInstance("SHA-256")
        .digest(value)
        .toHexLower()

    private fun keySpec(secret: String): SecretKeySpec {
        keyCache[secret]?.let { return it }
        val unpaddedSecret = secret.trim().trimEnd('=')
        val key = try {
            Base64.getUrlDecoder().decode(
                unpaddedSecret + "=".repeat((4 - unpaddedSecret.length % 4) % 4),
            )
        } catch (error: IllegalArgumentException) {
            throw IllegalArgumentException("HMAC secret is not valid base64url", error)
        }
        require(key.isNotEmpty()) { "HMAC secret is empty" }
        if (keyCache.size > 8) keyCache.clear()
        val created = SecretKeySpec(key, "HmacSHA256")
        return keyCache.putIfAbsent(secret, created) ?: created
    }
}

data class SmsRelayConfig(val baseUrl: String, val deviceId: String, val hmacSecret: String) {
    init {
        validateBaseUrl(baseUrl)
        require(deviceId.isNotBlank()) { "device ID is required" }
        SmsRelaySigner.sign(hmacSecret, "0", "config-check", "{}")
    }

    companion object {
        fun validateBaseUrl(value: String): String {
            val normalized = value.trim().removeSuffix("/")
            val url = runCatching { URL(normalized) }.getOrNull()
            require(url != null && (url.protocol.equals("http", ignoreCase = true) || url.protocol.equals("https", ignoreCase = true)) && !url.host.isNullOrBlank() && url.userInfo == null && url.query == null && url.ref == null) {
                "base URL must be an HTTP(S) origin"
            }
            return normalized
        }
    }
}
