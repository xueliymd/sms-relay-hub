package io.smsrelay.collector

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings

/**
 * Direct system-settings / system-dialog launcher for quick permission dialogs.
 *
 * Unlike resolveActivity()-first probes (which return null under Android 11+ package
 * visibility for OEM settings packages), we try startActivity() directly inside
 * runCatching and fall through to the next candidate when a ROM rejects the intent.
 */
object PermissionQuickLauncher {
    fun startFirst(context: Context, intents: List<Intent>): Boolean {
        for (raw in intents) {
            val intent = Intent(raw)
            if (context !is android.app.Activity) {
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            val ok = runCatching { context.startActivity(intent) }.isSuccess
            if (ok) return true
        }
        return false
    }

    fun appDetailsIntent(context: Context): Intent =
        Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, packageUri(context))

    fun appNotificationIntent(context: Context): Intent =
        Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
            .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)

    fun overlayIntent(context: Context): Intent =
        Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, packageUri(context))

    fun accessibilityIntent(): Intent = Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)

    fun batteryListIntent(): Intent = Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)

    fun batteryRequestIntent(context: Context): Intent =
        Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, packageUri(context))

    /** Candidates for direct vendor autostart / power-management pages, ending with safe fallbacks. */
    fun autostartIntents(context: Context, manufacturer: String = Build.MANUFACTURER, brand: String = Build.BRAND): List<Intent> {
        val profile = PermissionQuickSpec.autostartBrandProfile(manufacturer, brand)
        val out = ArrayList<Intent>()
        for (target in PermissionQuickSpec.autostartCandidates(profile)) {
            out.add(Intent().setComponent(ComponentName(target.packageName, target.className)))
        }
        if (profile == PermissionQuickSpec.BRAND_XIAOMI) {
            out.add(
                Intent("miui.intent.action.APP_PERM_EDITOR")
                    .putExtra("extra_pkgname", context.packageName),
            )
        }
        // Generic per-app battery page + battery whitelist list + app details are universal fallbacks.
        out.add(Intent("android.settings.APP_BATTERY_USAGE_SETTINGS", packageUri(context)))
        out.add(batteryListIntent())
        out.add(appDetailsIntent(context))
        return out
    }

    fun openAutostartSettings(context: Context): Boolean =
        startFirst(context, autostartIntents(context))

    fun openNotificationAccessSettings(context: Context): Boolean {
        val pages = buildList {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val service = ComponentName(context, RcsNotificationListenerService::class.java)
                add(
                    Intent(Settings.ACTION_NOTIFICATION_LISTENER_DETAIL_SETTINGS)
                        .putExtra(Settings.EXTRA_NOTIFICATION_LISTENER_COMPONENT_NAME, service.flattenToString()),
                )
            }
            add(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
            add(appDetailsIntent(context))
        }
        return startFirst(context, pages)
    }

    private fun packageUri(context: Context): Uri = Uri.parse("package:${context.packageName}")
}
