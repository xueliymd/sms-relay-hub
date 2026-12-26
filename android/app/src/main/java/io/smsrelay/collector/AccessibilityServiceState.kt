package io.smsrelay.collector

import android.content.Context
import android.provider.Settings

object AccessibilityServiceState {
    fun containsService(
        enabledServices: String?,
        packageName: String,
        serviceClassName: String,
    ): Boolean {
        val fullComponent = "$packageName/$serviceClassName"
        val shortComponent = "$packageName/.RelayKeepAliveAccessibilityService"
        return enabledServices
            ?.split(':')
            ?.asSequence()
            ?.map(String::trim)
            ?.any { it.equals(fullComponent, ignoreCase = true) || it.equals(shortComponent, ignoreCase = true) }
            ?: false
    }

    /**
     * 真正启用 = 系统无障碍总开关打开 + 本应用服务在启用列表中。
     * 只看列表不查总开关，会在系统把无障碍整体关闭后误报“已启用”。
     */
    fun isAccessibilityEnabled(context: Context): Boolean {
        val enabled = try {
            Settings.Secure.getInt(
                context.contentResolver,
                Settings.Secure.ACCESSIBILITY_ENABLED,
                0,
            ) == 1
        } catch (_: Settings.SettingNotFoundException) {
            false
        }
        if (!enabled) return false
        val services = Settings.Secure.getString(
            context.contentResolver,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
        )
        return containsService(
            enabledServices = services,
            packageName = context.packageName,
            serviceClassName = AccessibilityKeepAlive.serviceClassName,
        )
    }
}
