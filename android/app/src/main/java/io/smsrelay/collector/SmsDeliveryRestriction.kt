package io.smsrelay.collector

import android.app.AppOpsManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Process
import android.provider.Settings

/**
 * Detects and helps the user lift ROM-level SMS delivery restrictions that are NOT part of standard
 * Android runtime permissions (so `RECEIVE_SMS` / `READ_SMS` can show "granted" while messages are
 * still silently dropped by the system).
 *
 * Xiaomi MIUI / HyperOS — `OP_READ_NOTIFICATION_SMS` (AppOps op 10018, "通知类短信"):
 * 1. Broadcast layer: `BroadcastQueueImpl` skips delivering `SMS_RECEIVED` to the package when the
 *    message carries `miui.intent.SERVICE_NUMBER=true` and `checkOperation(10018)` != MODE_ALLOWED.
 * 2. Provider layer: `MmsSmsUtils.allowReadNotificationSms()` also checks `checkOp(10018)`; when it
 *    is not allowed, `SmsProvider` restricts non-default SMS apps to `sp_type=0` threads only, so
 *    content://sms inbox queries return ZERO rows for service/notification SMS — breaking BOTH
 *    channels at once even though `READ_SMS` is allowed.
 *
 * Non-MIUI brands never touch MIUI-specific ops; they report unrestricted and rely on standard
 * permissions + broadcast + parent-URI ContentObserver fallback.
 */
object SmsDeliveryRestriction {
    const val MIUI_OP_READ_NOTIFICATION_SMS = 10018
    const val MIUI_OPSTR_READ_NOTIFICATION_SMS = "MIUI:10018"
    // PermissionManager.PERM_ID_READ_NOTIFICATION_SMS = 1L << 53 (9007199254740992L)
    private const val MIUI_PERM_ID_READ_NOTIFICATION_SMS = 9007199254740992L

    /** True when the ROM is MIUI / HyperOS (Xiaomi, Redmi, POCO). */
    fun isMiuiRom(context: Context? = null): Boolean {
        val prop = runCatching {
            val clazz = Class.forName("android.os.SystemProperties")
            val method = clazz.getMethod("get", String::class.java)
            method.invoke(null, "ro.miui.ui.version.name") as? String
        }.getOrNull()
        if (!prop.isNullOrBlank()) return true
        val prop2 = runCatching {
            val clazz = Class.forName("android.os.SystemProperties")
            val method = clazz.getMethod("get", String::class.java)
            method.invoke(null, "ro.miui.version.code_time") as? String
        }.getOrNull()
        if (!prop2.isNullOrBlank()) return true
        val manufacturer = Build.MANUFACTURER.orEmpty().lowercase()
        val brand = Build.BRAND.orEmpty().lowercase()
        return manufacturer.contains("xiaomi") || manufacturer.contains("redmi") ||
            brand.contains("xiaomi") || brand.contains("redmi") || brand.contains("poco")
    }

    /**
     * @return true if MIUI "通知类短信" op (10018) is explicitly MODE_ALLOWED.
     * For non-MIUI ROMs always returns true (not applicable).
     */
    fun isMiuiNotificationSmsAllowed(context: Context): Boolean {
        if (!isMiuiRom(context)) return true
        val appContext = context.applicationContext
        val raw = readRawMode(appContext, MIUI_OPSTR_READ_NOTIFICATION_SMS, MIUI_OP_READ_NOTIFICATION_SMS)
            ?: return false
        return raw == AppOpsManager.MODE_ALLOWED
    }

    /**
     * Reads raw AppOps mode without collapsing MODE_DEFAULT(4) to MODE_ALLOWED(0).
     * MIUI's own SmsProvider checks `checkOp(10018) != 0` — meaning MODE_DEFAULT(4) also denies!
     */
    private fun readRawMode(context: Context, opStr: String, opInt: Int): Int? {
        val appOps = context.getSystemService(AppOpsManager::class.java) ?: return null
        val uid = Process.myUid()
        val pkg = context.packageName
        // 1) API 29+ public raw mode API
        if (Build.VERSION.SDK_INT >= 29) {
            runCatching {
                return appOps.javaClass
                    .getMethod(
                        "unsafeCheckOpRawNoThrow",
                        String::class.java,
                        Int::class.javaPrimitiveType,
                        String::class.java,
                    )
                    .invoke(appOps, opStr, uid, pkg) as Int
            }
        }
        // 2) checkOp(String...) returns raw mode (does NOT collapse MODE_DEFAULT 4->0 like checkOpNoThrow).
        runCatching {
            @Suppress("DEPRECATION")
            val m = appOps.javaClass.getMethod(
                "checkOp",
                String::class.java,
                Int::class.javaPrimitiveType,
                String::class.java,
            )
            return m.invoke(appOps, opStr, uid, pkg) as Int
        }
        runCatching {
            val m = appOps.javaClass.getMethod(
                "checkOp",
                Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType,
                String::class.java,
            )
            return m.invoke(appOps, opInt, uid, pkg) as Int
        }
        // 3) Last resort on legacy ROMs without checkOp(String...).
        runCatching {
            @Suppress("DEPRECATION")
            val m = appOps.javaClass.getMethod(
                "checkOpNoThrow",
                String::class.java,
                Int::class.javaPrimitiveType,
                String::class.java,
            )
            return m.invoke(appOps, opStr, uid, pkg) as Int
        }
        return null
    }

    fun summary(context: Context): String {
        if (!isMiuiRom(context)) {
            return if (androidx.core.content.ContextCompat.checkSelfPermission(
                    context, android.Manifest.permission.READ_SMS,
                ) == android.content.pm.PackageManager.PERMISSION_GRANTED
            ) {
                "系统无短信拦截（极速广播 + 数据库兜底均已就绪）"
            } else {
                "系统无短信广播拦截；授予「短信读取」后可开启数据库补漏兜底"
            }
        }
        return if (isMiuiNotificationSmsAllowed(context)) {
            "已允许（服务号/通知类短信广播与读库均不再被 MIUI 拦截）"
        } else {
            "未允许：MIUI 正在拦截服务号短信广播并隐藏服务号短信记录，点按立即开启"
        }
    }

    /**
     * Launches the MIUI native single-permission dialog for "通知类短信" (PERM_ID_READ_NOTIFICATION_SMS).
     * User must still tap "允许" on the system dialog — we never modify it silently.
     */
    fun openSystemGrantPage(context: Context): Boolean {
        if (!isMiuiRom(context)) return false
        val singleDialog = Intent("miui.intent.action.APP_PERM_EDITOR")
            .putExtra("extra_pkgname", context.packageName)
            .putExtra("extra_show_perm", MIUI_PERM_ID_READ_NOTIFICATION_SMS)
        val listEditor = Intent("miui.intent.action.APP_PERM_EDITOR")
            .putExtra("extra_pkgname", context.packageName)
        val itemActivity = Intent().apply {
            setClassName(
                "com.miui.securitycenter",
                "com.miui.permcenter.permissions.AppPermissionItemActivity",
            )
            putExtra("extra_pkgname", context.packageName)
        }
        val details = Intent(
            Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
            Uri.parse("package:${context.packageName}"),
        )
        return PermissionQuickLauncher.startFirst(
            context,
            listOf(singleDialog, listEditor, itemActivity, details),
        )
    }

    fun adbCommand(context: Context): String =
        "adb shell appops set ${context.packageName} 10018 allow"

    /** Executes AppOps grant via su ONLY when the user explicitly taps the Root button. */
    fun grantViaRootOnUserTap(context: Context): Boolean {
        if (!isMiuiRom(context)) return false
        val cmd = "appops set ${context.packageName} 10018 allow"
        val ok = runCatching {
            val process = Runtime.getRuntime().exec(arrayOf("su", "-c", cmd))
            process.waitFor() == 0
        }.getOrDefault(false)
        if (ok) {
            runCatching { SmsInboxObserverController.refresh(context) }
        }
        return ok && isMiuiNotificationSmsAllowed(context)
    }
}
