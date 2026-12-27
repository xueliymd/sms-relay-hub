package io.smsrelay.collector

import android.content.Context

/** Persistent switches, custom package list and non-sensitive counters for RCS/DB fallbacks. */
object RcsFallbackSettings {
    private const val PREFS = "rcs_fallback_settings"
    private const val KEY_NOTIF_ENABLED = "notif_enabled"
    private const val KEY_DB_ENABLED = "db_observer_enabled"
    private const val KEY_CUSTOM_PACKAGES = "custom_packages"
    private const val KEY_CLEAR_NOTIF_AFTER_FORWARD = "clear_notif_after_forward"
    private const val KEY_NOTIF_FORWARDED = "stat_notif_forwarded"
    private const val KEY_DB_FORWARDED = "stat_db_forwarded"
    private const val KEY_DEDUP_SKIPPED = "stat_dedup_skipped"
    private const val KEY_REDACTED_SKIPPED = "stat_redacted_skipped"
    private const val KEY_HISTORY_SKIPPED = "stat_history_skipped"
    private const val KEY_LAST_CAPTURE_AT = "stat_last_capture_at"
    private const val KEY_LAST_CAPTURE_CHANNEL = "stat_last_capture_channel"

    data class Stats(
        val notifForwarded: Int,
        val dbForwarded: Int,
        val dedupSkipped: Int,
        val redactedSkipped: Int,
        val historySkipped: Int,
        val lastCaptureAt: Long,
        val lastCaptureChannel: String,
    )

    fun isNotifEnabled(context: Context): Boolean =
        // Default OFF (1.0.36+): on ColorOS/MIUI 5G messages usually also emit SMS_RECEIVED with
        // exact SIM/sub_id, while notification summaries rewrite text, arrive seconds later and
        // lack reliable sub_id — breaking phone-number-scoped OTP scripts and duplicating records.
        // In pure notification intake mode (免短信权限模式), notification delivery is mandatory.
        SmsIntakeMode.isNotificationMode(context) || prefs(context).getBoolean(KEY_NOTIF_ENABLED, false)

    fun setNotifEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_NOTIF_ENABLED, enabled).apply()
    }

    fun isDbObserverEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_DB_ENABLED, true)

    fun setDbObserverEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_DB_ENABLED, enabled).apply()
    }

    fun customPackages(context: Context): String =
        prefs(context).getString(KEY_CUSTOM_PACKAGES, "").orEmpty()

    fun setCustomPackages(context: Context, raw: String) {
        prefs(context).edit().putString(KEY_CUSTOM_PACKAGES, raw.trim().take(2000)).apply()
    }

    /** 参考双卡助手：模式三/通知直收转发成功后，自动清除通知栏里对应的那条短信原通知。 */
    fun isClearNotifAfterForward(context: Context): Boolean =
        prefs(context).getBoolean(KEY_CLEAR_NOTIF_AFTER_FORWARD, false)

    fun setClearNotifAfterForward(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_CLEAR_NOTIF_AFTER_FORWARD, enabled).apply()
    }

    fun parsedCustomPackages(context: Context): Set<String> =
        parseCustomPackageNames(customPackages(context))

    fun parseCustomPackageNames(raw: String): Set<String> =
        RcsMessageCore.parseCustomPackageNames(raw)

    fun stats(context: Context): Stats {
        val p = prefs(context)
        return Stats(
            notifForwarded = p.getInt(KEY_NOTIF_FORWARDED, 0),
            dbForwarded = p.getInt(KEY_DB_FORWARDED, 0),
            dedupSkipped = p.getInt(KEY_DEDUP_SKIPPED, 0),
            redactedSkipped = p.getInt(KEY_REDACTED_SKIPPED, 0),
            historySkipped = p.getInt(KEY_HISTORY_SKIPPED, 0),
            lastCaptureAt = p.getLong(KEY_LAST_CAPTURE_AT, 0L),
            lastCaptureChannel = p.getString(KEY_LAST_CAPTURE_CHANNEL, "").orEmpty(),
        )
    }

    fun recordForwarded(context: Context, channel: String) {
        val p = prefs(context)
        val editor = p.edit()
        if (channel == "db") {
            editor.putInt(KEY_DB_FORWARDED, p.getInt(KEY_DB_FORWARDED, 0) + 1)
        } else {
            editor.putInt(KEY_NOTIF_FORWARDED, p.getInt(KEY_NOTIF_FORWARDED, 0) + 1)
        }
        editor.putLong(KEY_LAST_CAPTURE_AT, System.currentTimeMillis())
            .putString(KEY_LAST_CAPTURE_CHANNEL, channel)
            .apply()
    }

    fun recordDedupSkipped(context: Context) {
        val p = prefs(context)
        p.edit().putInt(KEY_DEDUP_SKIPPED, p.getInt(KEY_DEDUP_SKIPPED, 0) + 1).apply()
    }

    fun recordRedactedSkipped(context: Context) {
        val p = prefs(context)
        p.edit().putInt(KEY_REDACTED_SKIPPED, p.getInt(KEY_REDACTED_SKIPPED, 0) + 1).apply()
    }

    fun recordHistorySkipped(context: Context) {
        val p = prefs(context)
        p.edit().putInt(KEY_HISTORY_SKIPPED, p.getInt(KEY_HISTORY_SKIPPED, 0) + 1).apply()
    }

    fun resetStats(context: Context) {
        prefs(context).edit()
            .putInt(KEY_NOTIF_FORWARDED, 0)
            .putInt(KEY_DB_FORWARDED, 0)
            .putInt(KEY_DEDUP_SKIPPED, 0)
            .putInt(KEY_REDACTED_SKIPPED, 0)
            .putInt(KEY_HISTORY_SKIPPED, 0)
            .putLong(KEY_LAST_CAPTURE_AT, 0L)
            .putString(KEY_LAST_CAPTURE_CHANNEL, "")
            .apply()
    }

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
}
