package io.smsrelay.collector

import android.content.Context

/**
 * Optional local forwarding filters (default OFF).
 *
 * Off = forward every SMS so scripts never miss non-standard codes or delivery notifications.
 * Only turned on when the user explicitly confirms the risk dialog in Settings.
 */
object ForwardingFilterSettings {
    private const val PREFS = "forwarding_filter_settings"
    private const val KEY_ONLY_CODE_SMS = "only_code_sms"
    private const val KEY_SKIP_MARKETING = "skip_marketing"

    private val CODE_KEYWORDS = listOf(
        "验证码", "校验码", "动态码", "确认码", "随机码", "安全码", "短信码",
        "verification code", "security code", "confirmation code", "one-time", "one time",
        "passcode", "otp", "code is", "code:",
    )

    private val MARKETING_HINTS = listOf("退订", "回t退", "回td", "拒收请回复", "td退订", "回t", "回复td")

    fun isOnlyCodeSmsEnabled(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getBoolean(KEY_ONLY_CODE_SMS, false)

    fun setOnlyCodeSmsEnabled(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_ONLY_CODE_SMS, enabled).apply()
    }

    fun isSkipMarketingEnabled(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getBoolean(KEY_SKIP_MARKETING, false)

    fun setSkipMarketingEnabled(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_SKIP_MARKETING, enabled).apply()
    }

    fun shouldForward(context: Context, body: String): Boolean = shouldForward(
        body = body,
        onlyCodeSms = isOnlyCodeSmsEnabled(context),
        skipMarketing = isSkipMarketingEnabled(context),
    )

    fun summary(context: Context): String {
        val onlyCode = isOnlyCodeSmsEnabled(context)
        val skipMarketing = isSkipMarketingEnabled(context)
        return when {
            !onlyCode && !skipMarketing -> "已关闭（全量转发所有短信，默认推荐，绝不漏取码）"
            onlyCode && skipMarketing -> "已开启：仅转发验证码短信 + 跳过营销短信（非验证码短信不会上传）"
            onlyCode -> "已开启：仅转发验证码短信（普通短信不会上传，可能影响非验证码业务）"
            else -> "已开启：跳过营销短信（含「退订」等字样且无验证码词的短信不上传）"
        }
    }

    internal fun shouldForward(body: String, onlyCodeSms: Boolean, skipMarketing: Boolean): Boolean {
        if (!onlyCodeSms && !skipMarketing) return true
        val lower = body.lowercase(java.util.Locale.ROOT)
        val hasCodeKeyword = CODE_KEYWORDS.any { it in lower }
        // Content that explicitly mentions code/verification is never dropped by marketing filter.
        if (hasCodeKeyword) return true
        if (onlyCodeSms) return false
        if (skipMarketing) {
            val looksMarketing = MARKETING_HINTS.any { it in lower }
            if (looksMarketing) return false
        }
        return true
    }
}
