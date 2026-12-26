package io.smsrelay.collector

import android.app.AppOpsManager
import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.provider.Telephony
import androidx.core.app.NotificationManagerCompat

/** Reads real per-ROM RCS/verification-code switches and resolves messaging packages dynamically. */
object RcsEnvironmentProbe {
    // AppOpsManager APIs require the canonical OPSTR ("android:..."); passing the short shell name
    // ("RECEIVE_SENSITIVE_NOTIFICATIONS") throws IllegalArgumentException inside strOpToOp on API 35.
    // Short name is only for `adb shell appops` commands, which resolve short names via sOpToShortName.
    private const val OPSTR_RECEIVE_SENSITIVE = "android:receive_sensitive_notifications"
    private const val OP_ADB_SHORT_NAME = "RECEIVE_SENSITIVE_NOTIFICATIONS"
    private const val PACKAGE_CACHE_TTL_MS = 30_000L

    data class SettingObservation(
        val rule: RcsMessageCore.SettingRule,
        val namespace: String,
        val value: Int,
    ) {
        val isOn: Boolean get() = value > 0

        fun summaryText(): String = when (rule.kind) {
            RcsMessageCore.SettingKind.RCS_CHANNEL ->
                "${rule.label}：" + (if (isOn) "开启" else "已关闭")
            RcsMessageCore.SettingKind.VERIFICATION_PROTECTION ->
                "${rule.label}：" + (if (isOn) "已开启（限制读取）" else "未限制")
        }
    }

    @Volatile
    private var cachedPackages: Set<String>? = null
    @Volatile
    private var cachedPackagesAtMs: Long = 0L

    fun invalidatePackageCache() {
        cachedPackages = null
        cachedPackagesAtMs = 0L
    }

    fun defaultSmsPackage(context: Context): String? {
        val appContext = context.applicationContext
        val direct = runCatching { Telephony.Sms.getDefaultSmsPackage(appContext) }.getOrNull()
        if (!direct.isNullOrBlank()) return direct
        val legacy = runCatching {
            Settings.Secure.getString(appContext.contentResolver, "sms_default_application")
        }.getOrNull()?.takeIf { it.isNotBlank() }
        if (!legacy.isNullOrBlank()) return legacy
        return runCatching {
            val sendTo = Intent(Intent.ACTION_SENDTO, Uri.parse("sms:"))
            val resolved = appContext.packageManager.resolveActivity(sendTo, 0)
            resolved?.activityInfo?.packageName?.takeIf { it != "android" && it != "com.android.internal.app" }
        }.getOrNull()
    }

    fun isNotificationAccessGranted(context: Context): Boolean {
        val appContext = context.applicationContext
        val fromCompat = runCatching {
            NotificationManagerCompat.getEnabledListenerPackages(appContext).contains(appContext.packageName)
        }.getOrDefault(false)
        if (fromCompat) return true
        val flat = runCatching {
            Settings.Secure.getString(appContext.contentResolver, "enabled_notification_listeners")
        }.getOrNull().orEmpty()
        return flat.split(':').any { component ->
            ComponentName.unflattenFromString(component)?.packageName == appContext.packageName
        }
    }

    /**
     * @return null on Android < 15 where this appop does not exist, otherwise whether sensitive
     * notification content is allowed for our process.
     */
    fun isSensitiveNotificationContentAllowed(context: Context): Boolean? {
        if (Build.VERSION.SDK_INT < 35) return null
        val appContext = context.applicationContext
        return runCatching {
            val appOps = appContext.getSystemService(AppOpsManager::class.java) ?: return null
            appOps.unsafeCheckOpNoThrow(
                OPSTR_RECEIVE_SENSITIVE,
                android.os.Process.myUid(),
                appContext.packageName,
            ) == AppOpsManager.MODE_ALLOWED
        }.getOrNull()
    }

    fun sensitiveAdbCommand(context: Context): String =
        "adb shell appops set ${context.packageName} $OP_ADB_SHORT_NAME allow"

    fun probeSettings(context: Context): List<SettingObservation> {
        val cr = context.applicationContext.contentResolver
        val out = ArrayList<SettingObservation>()
        for (rule in RcsMessageCore.SETTING_RULES) {
            var found: SettingObservation? = null
            for (namespace in rule.namespaces) {
                val raw = when (namespace) {
                    "system" -> runCatching { Settings.System.getString(cr, rule.key) }.getOrNull()
                    "secure" -> runCatching { Settings.Secure.getString(cr, rule.key) }.getOrNull()
                    else -> runCatching { Settings.Global.getString(cr, rule.key) }.getOrNull()
                } ?: continue
                val parsed = when (raw.trim().lowercase()) {
                    "true" -> 1
                    "false" -> 0
                    else -> raw.trim().toIntOrNull()
                } ?: continue
                found = SettingObservation(rule, namespace, parsed)
                break
            }
            if (found != null) out.add(found)
        }
        return out
    }

    fun riskWarnings(observations: List<SettingObservation>): List<String> {
        val warnings = ArrayList<String>()
        for (obs in observations) {
            if (!obs.isOn) continue
            when (obs.rule.kind) {
                RcsMessageCore.SettingKind.RCS_CHANNEL -> {
                    if (obs.rule.key == "pref_rcs_maap_enable") {
                        warnings.add("MAAP 行业 5G 消息仍开启（即使 5G 消息主开关已关，运营商/商户验证码仍可能走它）")
                    } else {
                        warnings.add("${obs.rule.label}已开启（${obs.rule.key}=${obs.value}）")
                    }
                }
                RcsMessageCore.SettingKind.VERIFICATION_PROTECTION -> {
                    warnings.add("${obs.rule.label}已开启（${obs.rule.key}=${obs.value}，可能拦截或打码第三方读取）")
                }
            }
        }
        return warnings
    }

    /** Dynamic package set: catalog + default SMS app + sms: SENDTO handlers + custom entries. */
    @Suppress("DEPRECATION")
    fun messagingPackages(context: Context): Set<String> {
        val now = System.currentTimeMillis()
        cachedPackages?.let { cached ->
            if (now - cachedPackagesAtMs in 0 until PACKAGE_CACHE_TTL_MS) return cached
        }
        val appContext = context.applicationContext
        val result = LinkedHashSet(RcsMessageCore.KNOWN_MESSAGING_PACKAGES)
        defaultSmsPackage(appContext)?.let { result.add(it) }
        runCatching {
            val intent = Intent(Intent.ACTION_SENDTO, Uri.parse("sms:"))
            appContext.packageManager.queryIntentActivities(intent, 0)
                .mapNotNull { it.activityInfo?.packageName }
                .forEach { result.add(it) }
        }
        result.addAll(RcsFallbackSettings.parsedCustomPackages(appContext))
        result.remove(appContext.packageName)
        cachedPackages = result.toSet()
        cachedPackagesAtMs = now
        return result
    }

    fun openNotificationAccessSettings(context: Context): Boolean {
        val candidates = listOf(
            Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS),
            Intent(Settings.ACTION_SETTINGS),
        )
        return launchFirstAvailable(context, candidates)
    }

    /**
     * Opens the best matching messaging settings page for the current ROM.
     * All generic OEM actions are explicitly scoped with setPackage() — on ColorOS and MIUI
     * APP_SETTINGS is a shared action used by calendar/themes/notes too, and omitting setPackage
     * would open an unrelated app's settings.
     */
    fun openRcsSettings(context: Context): Boolean {
        val appContext = context.applicationContext
        val pkg = defaultSmsPackage(appContext)
        val candidates = ArrayList<Intent>()
        if (!pkg.isNullOrBlank()) {
            candidates.add(
                Intent(Intent.ACTION_VIEW, Uri.parse("sms_setting://netmsg_service"))
                    .setPackage(pkg)
                    .addCategory(Intent.CATEGORY_DEFAULT),
            )
            candidates.add(
                Intent("com.ted.sdk.intent.NETWORK_MESSAGE_SERVICE_SETTING")
                    .setPackage(pkg)
                    .addCategory(Intent.CATEGORY_DEFAULT),
            )
            candidates.add(
                Intent("miui.intent.action.APP_SETTINGS")
                    .setPackage(pkg)
                    .addCategory(Intent.CATEGORY_DEFAULT),
            )
            candidates.add(
                Intent("oppo.intent.action.APP_SETTINGS")
                    .setPackage(pkg)
                    .addCategory(Intent.CATEGORY_DEFAULT),
            )
            candidates.add(
                Intent("oplus.intent.action.APP_SETTINGS")
                    .setPackage(pkg)
                    .addCategory(Intent.CATEGORY_DEFAULT),
            )
            candidates.add(
                Intent("com.oplus.mms.business.netmessage.NET_MSG_SERVICE_HOME_PAGE")
                    .setPackage(pkg)
                    .addCategory(Intent.CATEGORY_DEFAULT),
            )
        }
        if (launchFirstAvailable(appContext, candidates)) return true
        if (!pkg.isNullOrBlank()) {
            val launch = runCatching { appContext.packageManager.getLaunchIntentForPackage(pkg) }.getOrNull()
            if (launch != null && launchFirstAvailable(appContext, listOf(launch))) return true
        }
        val detailPkg = if (!pkg.isNullOrBlank()) pkg else appContext.packageName
        return launchFirstAvailable(
            appContext,
            listOf(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$detailPkg"))),
        )
    }

    fun openSystemEnhancedNotificationSettings(context: Context): Boolean {
        val candidates = listOf(
            Intent("android.settings.ENHANCED_NOTIFICATIONS_SETTINGS"),
            Intent("android.settings.NOTIFICATION_SETTINGS"),
            Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName),
        )
        return launchFirstAvailable(context.applicationContext, candidates)
    }

    private fun launchFirstAvailable(context: Context, intents: List<Intent>): Boolean {
        for (intent in intents) {
            try {
                if (intent.resolveActivity(context.packageManager) == null) continue
                val launch = Intent(intent)
                if (context !is android.app.Activity) {
                    launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                context.startActivity(launch)
                return true
            } catch (_: ActivityNotFoundException) {
                continue
            } catch (_: SecurityException) {
                continue
            } catch (_: RuntimeException) {
                continue
            }
        }
        return false
    }
}
