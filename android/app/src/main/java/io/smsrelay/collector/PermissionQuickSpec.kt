package io.smsrelay.collector

/**
 * Pure specification data for quick permission dialogs and OEM autostart routing.
 *
 * Kept free of Android framework calls so the brand mapping, candidate ordering and
 * permission checklist summaries can be verified by local JVM unit tests.
 */
object PermissionQuickSpec {
    const val PERM_SMS = "sms"
    const val PERM_SIM = "sim"
    const val PERM_NOTIF_POST = "notif_post"
    const val PERM_BATTERY = "battery"
    const val PERM_AUTOSTART = "autostart"
    const val PERM_NOTIF_ACCESS = "notif_access"
    const val PERM_OVERLAY = "overlay"
    const val PERM_ACCESSIBILITY = "accessibility"
    const val PERM_VOICE_GROUP = "voice_group"
    const val PERM_IMAGES = "images"
    const val PERM_DEVICE_ADMIN = "device_admin"
    const val PERM_MIUI_NOTIFY_SMS = "miui_notify_sms"
    const val PERM_DB_FALLBACK = "db_fallback"

    const val BRAND_XIAOMI = "xiaomi"
    const val BRAND_OPPO = "oppo"
    const val BRAND_VIVO = "vivo"
    const val BRAND_HUAWEI = "huawei"
    const val BRAND_HONOR = "honor"
    const val BRAND_SAMSUNG = "samsung"
    const val BRAND_GENERIC = "generic"

    data class ComponentTarget(val packageName: String, val className: String)

    fun autostartBrandProfile(manufacturer: String?, brand: String?): String {
        val haystack = "${manufacturer.orEmpty()} ${brand.orEmpty()}".lowercase(java.util.Locale.ROOT)
        return when {
            "xiaomi" in haystack || "redmi" in haystack || "poco" in haystack || "miui" in haystack ->
                BRAND_XIAOMI
            "oneplus" in haystack || "oppo" in haystack || "realme" in haystack ||
                "oplus" in haystack || "coloros" in haystack ->
                BRAND_OPPO
            "vivo" in haystack || "iqoo" in haystack ->
                BRAND_VIVO
            "honor" in haystack || "hihonor" in haystack ->
                BRAND_HONOR
            "huawei" in haystack ->
                BRAND_HUAWEI
            "samsung" in haystack ->
                BRAND_SAMSUNG
            else -> BRAND_GENERIC
        }
    }

    fun autostartGuideText(profile: String): String = when (profile) {
        BRAND_XIAOMI ->
            "已识别为小米 / 红米（MIUI / 澎湃 OS）：\n\n" +
                "1. 点「去开启」直达「自启动管理」，找到 Relay短信转发 并打开开关；\n" +
                "2. 若列表内提示「允许后台运行」或「省电策略」，请选「无限制」；\n" +
                "3. 若提示「受限制的设置」，请先在应用详情右上角 ⋮ 开启「允许受限制的设置」。"
        BRAND_OPPO ->
            "已识别为 OPPO / 一加 / realme（ColorOS）：\n\n" +
                "1. 点「去开启」直达「自启动管理」，找到 Relay短信转发 并开启；\n" +
                "2. 在「耗电管理 / 应用耗电详情」中选择「完全允许后台行为」或「允许后台运行」；\n" +
                "3. 按系统返回键回到本应用会自动刷新状态。"
        BRAND_VIVO ->
            "已识别为 vivo / iQOO（OriginOS / Funtouch）：\n\n" +
                "1. 点「去开启」进入「后台耗电管理 / 自启动」页面；\n" +
                "2. 允许 Relay短信转发「后台高耗电」与「自启动」，或设为「不限制」。"
        BRAND_HUAWEI ->
            "已识别为华为设备：\n\n" +
                "1. 点「去开启」进入「应用启动管理」；\n" +
                "2. 找到 Relay短信转发，关闭自动管理后手动勾选「允许自启动、允许关联启动、允许后台活动」。"
        BRAND_HONOR ->
            "已识别为荣耀设备：\n\n" +
                "1. 点「去开启」进入「应用启动管理」；\n" +
                "2. 找到 Relay短信转发，手动允许「自启动、关联启动、后台活动」。"
        BRAND_SAMSUNG ->
            "已识别为三星设备：\n\n" +
                "1. 点「去开启」进入电池后台使用限制页面；\n" +
                "2. 将 Relay短信转发 设为「不受限制」（Never sleeping apps / 不受限制的应用）。"
        else ->
            "将在系统设置中查找「自启动 / 后台耗电管理 / 电池使用」页面：\n\n" +
                "1. 请把 Relay短信转发 设为「自启动允许」和「后台运行不受限制」；\n" +
                "2. 若未跳到自启动页，将自动打开本应用的电池使用或详情页供手动设置。"
    }

    fun autostartCandidates(profile: String): List<ComponentTarget> = when (profile) {
        BRAND_XIAOMI -> listOf(
            ComponentTarget("com.miui.securitycenter", "com.miui.permcenter.autostart.AutoStartManagementActivity"),
            ComponentTarget("com.miui.securitycenter", "com.miui.powercenter.PowerSettingsActivity"),
        )
        BRAND_OPPO -> listOf(
            ComponentTarget("com.oplus.safecenter", "com.oplus.safecenter.startupapp.StartupAppListActivity"),
            ComponentTarget("com.coloros.safecenter", "com.coloros.safecenter.startupapp.StartupAppListActivity"),
            ComponentTarget("com.oplus.safecenter", "com.oplus.safecenter.permission.startup.StartupAppListActivity"),
            ComponentTarget("com.coloros.safecenter", "com.coloros.safecenter.permission.startup.StartupAppListActivity"),
            ComponentTarget("com.oplus.battery", "com.oplus.battery.view.BatteryOptimizeActivity"),
            ComponentTarget("com.coloros.battery", "com.coloros.battery.view.BatteryOptimizeActivity"),
        )
        BRAND_VIVO -> listOf(
            ComponentTarget("com.vivo.permissionmanager", "com.vivo.permissionmanager.activity.BgStartUpManagerActivity"),
            ComponentTarget("com.iqoo.secure", "com.iqoo.secure.ui.phoneoptimize.AddWhiteListActivity"),
        )
        BRAND_HUAWEI, BRAND_HONOR -> listOf(
            ComponentTarget("com.huawei.systemmanager", "com.huawei.systemmanager.startupmgr.ui.StartupNormalAppListActivity"),
            ComponentTarget("com.hihonor.systemmanager", "com.hihonor.systemmanager.startupmgr.ui.StartupNormalAppListActivity"),
        )
        BRAND_SAMSUNG -> listOf(
            ComponentTarget("com.samsung.android.lool", "com.samsung.android.sm.ui.battery.BatteryActivity"),
            ComponentTarget("com.samsung.android.lool", "com.samsung.android.sm.battery.ui.BatteryActivity"),
        )
        else -> emptyList()
    }

    data class ChecklistEntry(
        val id: String,
        val label: String,
        val granted: Boolean,
        val stateText: String,
        val optional: Boolean = false,
    )

    /**
     * Groups runtime permissions so that ALL permissions of the same Android permission group
     * stay in the SAME batch and never straddle two batches.
     *
     * Why this matters: ColorOS / MIUI drop or silently deny later permissions when one permission
     * group (e.g. PHONE) is split by another group (e.g. NOTIFICATIONS) in a single request array,
     * or when 8+ permissions from 6 groups are passed at once ("一键开启只开启少部分").
     * Batches are requested sequentially (next batch fires in onRequestPermissionsResult), so every
     * system permission dialog actually appears.
     */
    fun buildFullRuntimeBatches(sdkInt: Int): List<List<String>> {
        val phoneBatch = buildList {
            add("android.permission.READ_PHONE_STATE")
            if (sdkInt >= 26) add("android.permission.READ_PHONE_NUMBERS")
            add("android.permission.READ_CALL_LOG")
            if (sdkInt >= 26) add("android.permission.ANSWER_PHONE_CALLS")
        }
        val batches = mutableListOf(
            listOf("android.permission.RECEIVE_SMS", "android.permission.READ_SMS"),
            phoneBatch,
            listOf("android.permission.RECORD_AUDIO"),
        )
        if (sdkInt >= 33) {
            batches.add(listOf("android.permission.POST_NOTIFICATIONS"))
            batches.add(listOf("android.permission.READ_MEDIA_AUDIO"))
        } else {
            batches.add(listOf("android.permission.READ_EXTERNAL_STORAGE"))
        }
        return batches
    }

    /** Batches only for voice-call auto-answer and call-recording OTP (PHONE group + MIC + media audio). */
    fun buildVoicePermissionBatches(sdkInt: Int): List<List<String>> {
        val phoneBatch = buildList {
            add("android.permission.READ_PHONE_STATE")
            add("android.permission.READ_CALL_LOG")
            if (sdkInt >= 26) add("android.permission.ANSWER_PHONE_CALLS")
        }
        return listOf(
            phoneBatch,
            listOf("android.permission.RECORD_AUDIO"),
            listOf(if (sdkInt >= 33) "android.permission.READ_MEDIA_AUDIO" else "android.permission.READ_EXTERNAL_STORAGE"),
        )
    }

    /** A batch is worth prompting if at least one permission inside it is not granted yet. */
    fun shouldPromptBatch(batch: List<String>, isGranted: (String) -> Boolean): Boolean =
        batch.any { !isGranted(it) }

    /** Summary line shown at the top of the one-tap permission guide. */
    fun checklistSummary(entries: List<ChecklistEntry>): String {
        val requiredMissing = entries.filter { !it.granted && !it.optional }
        val optionalMissing = entries.filter { !it.granted && it.optional }
        return when {
            requiredMissing.isEmpty() && optionalMissing.isEmpty() ->
                "全部权限与后台白名单均已就绪（${entries.size} 项）"
            requiredMissing.isEmpty() ->
                "核心权限已就绪；未开启可选项：" + optionalMissing.joinToString("、") { it.label }
            else ->
                "待开启（${requiredMissing.size} 项）：" +
                    requiredMissing.joinToString("、") { it.label } +
                    if (optionalMissing.isNotEmpty()) "\n可选增强未开：" + optionalMissing.joinToString("、") { it.label } else ""
        }
    }
}
