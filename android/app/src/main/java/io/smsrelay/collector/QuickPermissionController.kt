package io.smsrelay.collector

import android.Manifest
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.service.notification.NotificationListenerService
import android.widget.Toast

/**
 * Direct, ROM-adaptive permission actions modelled on SMSHelper (双卡助手):
 * - Runtime permissions go straight to the system's native permission dialogs (drawn by each ROM).
 * - Special permissions go straight to the system confirmation dialog or their Settings page.
 * - No app-level explanation dialog before granting (only shown when permissions are blocked/denied).
 * - Batched runtime requests never split one Android permission group across batches and advance
 *   automatically in onRequestPermissionsResult (with a watchdog timeout so blocked requests never stall).
 */
class QuickPermissionController(
    private val activity: Activity,
    private val onStatusChanged: () -> Unit,
) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val prefs get() = activity.getSharedPreferences(STATE_PREFS, Context.MODE_PRIVATE)

    private var chainBatches: List<Array<String>> = emptyList()
    private var chainCandidates: List<String> = emptyList()
    private var chainIndex: Int = 0
    private var chainRequestInFlight: Boolean = false
    private var chainRequestBatteryAfter: Boolean = false
    private var chainGeneration: Int = 0
    private var activeChainRequestCode: Int = -1
    private var chainBatchStartedAtMs: Long = 0L

    private fun dp(value: Int): Int =
        (value * activity.resources.displayMetrics.density + 0.5f).toInt()

    private fun isGranted(permission: String): Boolean =
        activity.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED

    private fun permissionLabel(permission: String): String = when (permission) {
        Manifest.permission.RECEIVE_SMS -> "接收短信"
        Manifest.permission.READ_SMS -> "读取短信"
        Manifest.permission.READ_PHONE_STATE -> "电话/手机状态"
        Manifest.permission.READ_PHONE_NUMBERS -> "本机号码"
        Manifest.permission.ANSWER_PHONE_CALLS -> "接听电话"
        Manifest.permission.READ_CALL_LOG -> "通话记录"
        Manifest.permission.READ_MEDIA_AUDIO -> "音频文件读取"
        Manifest.permission.READ_EXTERNAL_STORAGE -> "存储读取"
        Manifest.permission.RECORD_AUDIO -> "麦克风录音"
        Manifest.permission.POST_NOTIFICATIONS -> "后台通知"
        Manifest.permission.CAMERA -> "相机"
        else -> permission.substringAfterLast('.')
    }

    fun open(kind: String) {
        when (kind) {
            PermissionQuickSpec.PERM_SMS -> {
                val missing = listOf(Manifest.permission.RECEIVE_SMS, Manifest.permission.READ_SMS)
                    .filterNot { isGranted(it) }.toTypedArray()
                if (missing.isNotEmpty()) {
                    requestPermissions(missing, RECEIVE_SMS_REQUEST)
                } else {
                    showInfoDialog(
                        "短信权限已全部授予",
                        "RECEIVE_SMS + READ_SMS 均已授予，可正常接收短信并补齐卡槽。",
                    )
                }
            }
            PermissionQuickSpec.PERM_SIM -> {
                val perms = buildList {
                    add(Manifest.permission.READ_PHONE_STATE)
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) add(Manifest.permission.READ_PHONE_NUMBERS)
                }.toTypedArray()
                val missing = perms.filterNot { isGranted(it) }.toTypedArray()
                if (missing.isNotEmpty()) {
                    requestPermissions(missing, OPTIONAL_PHONE_REQUEST)
                } else if (SmsDeliveryRestriction.isSimReadBlockedByPrivacy(activity)) {
                    showMiuiRealPhoneStateDialog()
                } else {
                    val simSummary = runCatching {
                        SubscriptionSnapshotProvider(activity).captureActiveSimList()
                    }.getOrDefault(emptyList())
                    val miuiNumberAllowed = SmsDeliveryRestriction.isMiuiOperatorNumberAllowed(activity)
                    if (simSummary.isNotEmpty() && simSummary.none { !it.phoneNumber.isNullOrBlank() } && miuiNumberAllowed == false) {
                        showMiuiPhoneNumberHiddenDialog()
                        return
                    }
                    val detail = if (simSummary.isNotEmpty()) {
                        simSummary.joinToString("\n") { item ->
                            val carrier = item.carrierName ?: "运营商未识别"
                            val phone = item.phoneNumber ?: "本机号码未读出（SIM 未写入号码或被隐私策略隐藏）"
                            "卡${(item.slotIndex ?: 0) + 1}：$carrier · $phone"
                        } + "\n\n卡槽与号码会在首次/变化时自动上报到平台；若号码为空不影响卡槽识别。"
                    } else {
                        "未检测到正在使用的 SIM 卡，或系统隐私策略返回了空 SIM 列表。\n\n" +
                            "若你使用了系统「隐私替身 / 空白通行证 / 隐私保护」功能，请在系统设置中将本应用设为「真实信息」后重试。\n" +
                            "另外部分运营商的 SIM 卡本身未写入本机号码（MSISDN），这种属于正常现象，平台可绑定一次后按卡槽自动匹配。"
                    }
                    showInfoDialog("电话 / SIM 号码权限已授予", detail)
                }
            }
            PermissionQuickSpec.PERM_VOICE_GROUP -> {
                val missing = voiceGroupPermissions().filterNot { isGranted(it) }
                if (missing.isNotEmpty()) {
                    startChain(
                        PermissionQuickSpec.buildVoicePermissionBatches(Build.VERSION.SDK_INT),
                        requestBatteryAfter = false,
                    )
                } else {
                    showInfoDialog(
                        "语音接听与录音权限已全部授予",
                        "电话接听、通话记录、麦克风录音与音频文件读取权限均已授予。",
                    )
                }
            }
            PermissionQuickSpec.PERM_NOTIF_POST -> {
                val granted = !BackgroundRuntime.needsNotificationPermission(Build.VERSION.SDK_INT) ||
                    BackgroundRuntime.hasNotificationPermission(activity)
                if (!granted) {
                    prefs.edit().putBoolean(KEY_NOTIF_FALLBACK_ON_DENY, true).apply()
                    requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), POST_NOTIF_REQUEST)
                } else {
                    PermissionQuickLauncher.startFirst(
                        activity,
                        listOf(
                            PermissionQuickLauncher.appNotificationIntent(activity),
                            PermissionQuickLauncher.appDetailsIntent(activity),
                        ),
                    )
                }
            }
            PermissionQuickSpec.PERM_BATTERY -> {
                if (BackgroundRuntime.isIgnoringBatteryOptimizations(activity)) {
                    Toast.makeText(activity, "已在后台运行白名单中（电池优化已关闭）", Toast.LENGTH_SHORT).show()
                } else {
                    launchBatteryConfirmationPage()
                }
            }
            PermissionQuickSpec.PERM_AUTOSTART -> {
                PermissionQuickLauncher.openAutostartSettings(activity)
                Toast.makeText(activity, "请在打开的页面中找到 Relay短信转发 并允许自启动/后台运行", Toast.LENGTH_LONG).show()
            }
            PermissionQuickSpec.PERM_NOTIF_ACCESS -> openNotificationAccess()
            PermissionQuickSpec.PERM_OVERLAY -> {
                val ok = Build.VERSION.SDK_INT < Build.VERSION_CODES.M || Settings.canDrawOverlays(activity)
                PermissionQuickLauncher.startFirst(
                    activity,
                    listOf(
                        PermissionQuickLauncher.overlayIntent(activity),
                        PermissionQuickLauncher.appDetailsIntent(activity),
                    ),
                )
                if (!ok) {
                    Toast.makeText(activity, "请打开「允许显示在其他应用上层」开关", Toast.LENGTH_SHORT).show()
                }
            }
            PermissionQuickSpec.PERM_ACCESSIBILITY -> {
                when {
                    AccessibilityKeepAlive.isEnabled(activity) -> {
                        Toast.makeText(activity, "无障碍保活已开启并生效", Toast.LENGTH_SHORT).show()
                    }
                    AccessibilityAutoToggle.canWriteSecureSettings(activity) -> {
                        Thread {
                            val ok = AccessibilityAutoToggle.enable(activity)
                            mainHandler.post {
                                if (ok) {
                                    activity.getSharedPreferences("keep_alive_prefs", Context.MODE_PRIVATE)
                                        .edit().putBoolean("a11y_wanted", true).apply()
                                }
                                Toast.makeText(
                                    activity,
                                    if (AccessibilityKeepAlive.isEnabled(activity)) "无障碍保活已一键开启并生效" else "写入未完成，请在无障碍设置中手动开启",
                                    Toast.LENGTH_SHORT,
                                ).show()
                                onStatusChanged()
                            }
                        }.start()
                    }
                    else -> {
                        PermissionQuickLauncher.startFirst(
                            activity,
                            listOf(
                                PermissionQuickLauncher.accessibilityIntent(),
                                PermissionQuickLauncher.appDetailsIntent(activity),
                            ),
                        )
                        Toast.makeText(
                            activity,
                            "请开启「Relay 可选保活辅助服务」；若提示受限制的设置，先在应用详情右上角 ⋮ 允许受限制的设置",
                            Toast.LENGTH_LONG,
                        ).show()
                    }
                }
            }
            PermissionQuickSpec.PERM_IMAGES -> {
                val imagePerm = if (Build.VERSION.SDK_INT >= 33) {
                    Manifest.permission.READ_MEDIA_IMAGES
                } else {
                    Manifest.permission.READ_EXTERNAL_STORAGE
                }
                if (!isGranted(imagePerm)) {
                    requestPermissions(arrayOf(imagePerm), IMAGES_REQUEST)
                } else {
                    Toast.makeText(activity, "相册图片读取权限已授予", Toast.LENGTH_SHORT).show()
                }
            }
            PermissionQuickSpec.PERM_MIUI_NOTIFY_SMS -> openMiuiNotificationSmsFlow()
            PermissionQuickSpec.PERM_DB_FALLBACK -> {
                val readGranted = isGranted(Manifest.permission.READ_SMS)
                if (!readGranted) {
                    val target = arrayOf(Manifest.permission.READ_SMS)
                    requestPermissions(target, RECEIVE_SMS_REQUEST)
                } else {
                    RcsFallbackSettings.setDbObserverEnabled(activity, true)
                    runCatching { SmsInboxObserverController.refresh(activity) }
                    onStatusChanged()
                    Toast.makeText(
                        activity,
                        "数据库补漏已开启：" + (if (SmsInboxObserverController.isRegistered()) "监听运行中" else "监听已刷新"),
                        Toast.LENGTH_LONG,
                    ).show()
                }
            }
            PermissionQuickSpec.PERM_DEVICE_ADMIN -> openDeviceAdminFlow()
        }
    }

    private fun openMiuiNotificationSmsFlow() {
        if (!SmsDeliveryRestriction.isMiuiRom(activity)) {
            Toast.makeText(activity, "当前不是 MIUI 系统，无需开启此开关", Toast.LENGTH_SHORT).show()
            return
        }
        if (SmsDeliveryRestriction.isMiuiNotificationSmsAllowed(activity)) {
            Toast.makeText(activity, "「通知类短信」已允许，服务号短信通道畅通", Toast.LENGTH_LONG).show()
            runCatching { SmsInboxObserverController.refresh(activity) }
            onStatusChanged()
            return
        }
        // 直接拉起 MIUI 原生单项权限确认弹窗（仍需用户亲自点「允许」）
        val opened = SmsDeliveryRestriction.openSystemGrantPage(activity)
        if (!opened) {
            showMiuiNotificationSmsFallbackDialog()
            return
        }
        Toast.makeText(
            activity,
            "请在弹出的「通知类短信」窗口中选择「允许」，返回后自动生效",
            Toast.LENGTH_LONG,
        ).show()
        mainHandler.postDelayed({ onStatusChanged() }, 1500L)
    }

    private fun showMiuiRealPhoneStateDialog() {
        ModernDialog(activity, "系统正在拦截 SIM 真实数据（隐私保护）").apply {
            addText(
                "电话权限在系统里虽然显示「已允许」，但 MIUI / 澎湃 OS 的「隐私保护 / 返回空数据」正在拦截本应用的真实手机信息（AppOps 10032 未允许）。\n\n" +
                    "这会导致：SIM 卡列表返回空、读不到卡槽和本机号码。\n\n" +
                    "处理方法（任选其一，开启后返回本应用会自动重新识别并上报）：\n" +
                    "1. 点「去系统权限页开启」→ 找到「电话 / 获取手机信息」→ 设为「允许」（不要选“仅使用时”返回空数据的隐私选项）；\n" +
                    "2. 用电脑执行下方复制的 ADB 命令；\n" +
                    "3. 本机已 Root 可点「Root 一键允许」。",
                13.5f,
            )
            addButton("去系统权限页开启", ModernDialog.Action.PRIMARY) {
                SmsDeliveryRestriction.openMiuiRealPhoneStatePage(activity)
            }
            addButton("复制 ADB 命令", ModernDialog.Action.SECONDARY) {
                copyText(SmsDeliveryRestriction.realPhoneAdbCommand(activity))
            }
            addButton("Root 一键允许", ModernDialog.Action.SECONDARY) {
                Thread {
                    val ok = SmsDeliveryRestriction.grantRealPhoneViaRootOnUserTap(activity)
                    mainHandler.post {
                        onStatusChanged()
                        runCatching { SimProfileReporter.scheduleCheck(activity, force = true) }
                        Toast.makeText(
                            activity,
                            if (ok) "已开启真实手机信息权限，正在重新读取 SIM 并上报" else "本机无可用 Root 或未授权，请用系统设置或 ADB",
                            Toast.LENGTH_LONG,
                        ).show()
                    }
                }.start()
            }
            addButton("关闭", ModernDialog.Action.SUBTLE) {}
        }.show()
    }

    private fun showMiuiPhoneNumberHiddenDialog() {
        ModernDialog(activity, "卡槽已识别，但手机号被隐私开关隐藏").apply {
            addText(
                "已成功识别当前在用卡槽，但 MIUI 的「获取本机号码 / 运营商号码」（AppOps 10039）当前未设为「允许」，系统把手机号隐藏了。\n\n" +
                    "点「去系统权限页开启」后，在本应用权限列表中找到「本机号码 / 获取手机信息 / 运营商号码」设为「允许」。开启后返回本应用，会自动重新读取号码并上报到平台（无需重启、无需重发短信）。",
                13.5f,
            )
            addButton("去系统权限页开启", ModernDialog.Action.PRIMARY) {
                SmsDeliveryRestriction.openMiuiRealPhoneStatePage(activity)
            }
            addButton("复制 ADB 命令", ModernDialog.Action.SECONDARY) {
                copyText(SmsDeliveryRestriction.realPhoneAdbCommand(activity))
            }
            addButton("关闭", ModernDialog.Action.SUBTLE) {}
        }.show()
    }

    private fun showMiuiNotificationSmsFallbackDialog() {
        ModernDialog(activity, "开启「通知类短信」权限").apply {
            addText(
                "小米系统默认把第三方应用的「通知类短信」设为拒绝。它同时控制：\n" +
                    "1. 服务号短信广播是否发给本应用；\n" +
                    "2. 数据库里服务号/通知类短信是否对非默认短信 App 可见。\n\n" +
                    "无 Root 手机也可在系统弹窗中手动允许，或用电脑执行一条 ADB 命令立即解除。",
                13.5f,
            )
            addButton("去系统设置开启", ModernDialog.Action.PRIMARY) {
                SmsDeliveryRestriction.openSystemGrantPage(activity)
            }
            addButton("复制 ADB 命令", ModernDialog.Action.SECONDARY) {
                copyText("adb shell appops set ${activity.packageName} 10018 allow")
            }
            addButton("Root 一键开启", ModernDialog.Action.SECONDARY) {
                Thread {
                    val ok = SmsDeliveryRestriction.grantViaRootOnUserTap(activity)
                    mainHandler.post {
                        onStatusChanged()
                        Toast.makeText(
                            activity,
                            if (ok) "已通过 Root 开启「通知类短信」权限" else "本机无可用 Root 或未授权，请用系统弹窗或 ADB",
                            Toast.LENGTH_LONG,
                        ).show()
                    }
                }.start()
            }
            addButton("关闭", ModernDialog.Action.SUBTLE) {}
        }.show()
    }

    private fun copyText(text: String) {
        val cm = activity.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("adb", text))
        Toast.makeText(activity, "已复制 ADB 命令", Toast.LENGTH_SHORT).show()
    }

    fun isDeviceAdminActive(): Boolean = runCatching {
        val dpm = activity.getSystemService(android.app.admin.DevicePolicyManager::class.java)
        dpm?.isAdminActive(ComponentName(activity, RelayDeviceAdminReceiver::class.java)) == true
    }.getOrDefault(false)

    fun deviceAdminSummary(): String =
        if (isDeviceAdminActive()) {
            "已激活（增强后台保活与远程锁屏；点按可查看解除方法）"
        } else {
            "未激活（可选增强保活，点击弹说明确认后直达系统开启页）"
        }

    private fun openDeviceAdminFlow() {
        if (isDeviceAdminActive()) {
            ModernDialog(activity, "设备管理器已激活").apply {
                addText(
                    "设备管理器正在保护本应用后台保活与锁屏能力。\n\n" +
                        "注意：开启状态下系统不允许直接卸载本应用。如需卸载或关闭，请先点下方「去解除激活」，在设备管理器列表中找到本应用并取消激活。",
                    14f,
                )
                addButtons(
                    listOf(
                        ModernDialog.Action("关闭", ModernDialog.Action.SUBTLE) {},
                        ModernDialog.Action("去解除激活", ModernDialog.Action.SECONDARY) {
                            openDeviceAdminSettingsList()
                        },
                    ),
                )
            }.show()
            return
        }

        ModernDialog(
            activity,
            "开启设备管理器",
            "可选增强保活能力（不强制开启）",
        ).apply {
            addText(
                "开启后的作用：\n" +
                    "· 增强后台进程保活优先级，减少被系统清理；\n" +
                    "· 支持平台远程锁屏能力。\n\n" +
                    "重要提醒：开启后如果想卸载本应用，必须先到「系统设置 → 安全 → 设备管理器」里解除本应用的激活，否则系统会阻止卸载。",
                14f,
            )
            addButtons(
                listOf(
                    ModernDialog.Action("取消", ModernDialog.Action.SUBTLE) {},
                    ModernDialog.Action("确认去开启", ModernDialog.Action.PRIMARY) {
                        launchSystemDeviceAdminPrompt()
                    },
                ),
            )
        }.show()
    }

    private fun launchSystemDeviceAdminPrompt() {
        val cn = ComponentName(activity, RelayDeviceAdminReceiver::class.java)
        val intent = Intent(android.app.admin.DevicePolicyManager.ACTION_ADD_DEVICE_ADMIN)
            .putExtra(android.app.admin.DevicePolicyManager.EXTRA_DEVICE_ADMIN, cn)
            .putExtra(
                android.app.admin.DevicePolicyManager.EXTRA_ADD_EXPLANATION,
                "允许 Relay短信转发 作为设备管理器运行，用于增强后台保活与远程锁屏。开启后如需卸载，请先在此取消激活。",
            )
        try {
            activity.startActivity(intent)
        } catch (_: Throwable) {
            val fallbackOk = openDeviceAdminSettingsList()
            Toast.makeText(
                activity,
                if (fallbackOk) "请在设备管理器列表中勾选「Relay短信转发」激活" else "本机不支持设备管理器设置页",
                Toast.LENGTH_LONG,
            ).show()
        }
    }

    private fun openDeviceAdminSettingsList(): Boolean = PermissionQuickLauncher.startFirst(
        activity,
        listOf(
            Intent("android.app.action.SECURITY_SETTINGS"),
            Intent().setComponent(
                ComponentName("com.android.settings", "com.android.settings.applications.DeviceAdminSettings"),
            ),
            Intent(Settings.ACTION_SECURITY_SETTINGS),
        ),
    )

    private fun showNotificationAccessSettings() {
        if (!PermissionQuickLauncher.openNotificationAccessSettings(activity)) {
            Toast.makeText(activity, "无法打开系统设置，请在设置中搜索「通知使用权」", Toast.LENGTH_LONG).show()
        }
    }

    private fun openNotificationAccess() {
        if (!RcsEnvironmentProbe.isNotificationAccessGranted(activity)) {
            showNotificationAccessSettings()
            return
        }
        val intakeNeedsListener = SmsIntakeMode.isNotificationMode(activity) || RcsFallbackSettings.isNotifEnabled(activity)
        if (!RcsNotificationListenerService.listenerConnected && intakeNeedsListener) {
            ModernDialog(activity, "通知服务未连接", "权限已授权，但系统尚未绑定通知监听服务").apply {
                addText("可先让系统立即重连服务；若重连后仍未连接，去设置页把开关关闭再重新打开一次即可。")
                addButtons(
                    listOf(
                        ModernDialog.Action("去设置页", ModernDialog.Action.SECONDARY) {
                            showNotificationAccessSettings()
                        },
                        ModernDialog.Action("立即重连", ModernDialog.Action.PRIMARY) {
                            requestNotificationListenerRebind()
                        },
                    ),
                )
            }.show()
        } else {
            showNotificationAccessSettings()
        }
    }

    private fun requestNotificationListenerRebind() {
        runCatching {
            NotificationListenerService.requestRebind(
                ComponentName(activity, RcsNotificationListenerService::class.java),
            )
        }
        Toast.makeText(activity, "已请求系统重连通知监听服务…", Toast.LENGTH_SHORT).show()
        mainHandler.postDelayed({
            onStatusChanged()
            val connected = RcsNotificationListenerService.listenerConnected
            Toast.makeText(
                activity,
                if (connected) "重连成功，监听服务已连接！" else "暂未连接，请去设置页关闭再打开一次开关",
                Toast.LENGTH_LONG,
            ).show()
        }, 1500L)
    }

    /** Starts sequential permission-group batches. */
    fun startChain(rawBatches: List<List<String>>, requestBatteryAfter: Boolean) {
        val declared = runCatching {
            activity.packageManager.getPackageInfo(activity.packageName, PackageManager.GET_PERMISSIONS)
                .requestedPermissions?.toSet().orEmpty()
        }.getOrDefault(emptySet())
        val batches = rawBatches.map { batch ->
            batch.filter { it in declared }.distinct().toTypedArray()
        }.filter { arr ->
            arr.isNotEmpty() && PermissionQuickSpec.shouldPromptBatch(arr.toList(), ::isGranted)
        }
        chainBatches = batches
        chainCandidates = batches.flatMap { it.toList() }.distinct()
        chainIndex = 0
        chainRequestBatteryAfter = requestBatteryAfter
        chainRequestInFlight = false
        chainGeneration++
        onStatusChanged()
        if (batches.isEmpty()) {
            finishChain()
        } else {
            launchNextBatch()
        }
    }

    private fun launchNextBatch() {
        if (activity.isFinishing || activity.isDestroyed) return
        while (chainIndex < chainBatches.size) {
            val batch = chainBatches[chainIndex]
            if (PermissionQuickSpec.shouldPromptBatch(batch.toList(), ::isGranted)) break
            chainIndex++
        }
        if (chainIndex >= chainBatches.size) {
            finishChain()
            return
        }
        val batch = chainBatches[chainIndex]
        val reqCode = CHAIN_PERMISSION_REQUEST + chainIndex
        chainRequestInFlight = true
        activeChainRequestCode = reqCode
        chainBatchStartedAtMs = System.currentTimeMillis()
        val gen = ++chainGeneration
        val watchdog = object : Runnable {
            override fun run() {
                if (gen != chainGeneration || !chainRequestInFlight || activity.isFinishing || activity.isDestroyed) return
                // While a system permission dialog is covering our activity, window focus is NOT ours.
                // Never advance on a timer while the user is reading/tapping the system dialog!
                if (!activity.hasWindowFocus() && System.currentTimeMillis() - chainBatchStartedAtMs < 120_000L) {
                    mainHandler.postDelayed(this, 1000L)
                    return
                }
                chainRequestInFlight = false
                activeChainRequestCode = -1
                chainIndex++
                launchNextBatch()
            }
        }
        mainHandler.postDelayed(watchdog, 2500L)
        try {
            activity.requestPermissions(batch, reqCode)
        } catch (_: Throwable) {
            if (gen == chainGeneration) {
                chainRequestInFlight = false
                activeChainRequestCode = -1
                chainGeneration++
                chainIndex++
                mainHandler.postDelayed({ if (!activity.isFinishing) launchNextBatch() }, 300L)
            }
        }
    }

    fun handleResult(requestCode: Int): Boolean {
        if (requestCode in CHAIN_PERMISSION_REQUEST until (CHAIN_PERMISSION_REQUEST + 64)) {
            if (!chainRequestInFlight || requestCode != activeChainRequestCode) return true
            chainRequestInFlight = false
            activeChainRequestCode = -1
            chainGeneration++
            chainIndex++
            mainHandler.postDelayed({ if (!activity.isFinishing) launchNextBatch() }, 350L)
            return true
        }

        if (requestCode == POST_NOTIF_REQUEST) {
            val fallback = prefs.getBoolean(KEY_NOTIF_FALLBACK_ON_DENY, false)
            prefs.edit().putBoolean(KEY_NOTIF_FALLBACK_ON_DENY, false).apply()
            onStatusChanged()
            if (!isGranted(Manifest.permission.POST_NOTIFICATIONS) && fallback) {
                mainHandler.postDelayed({
                    if (!activity.isFinishing) {
                        ModernDialog(activity, "后台通知未允许").apply {
                            addText("通知权限未授予（可能被设为不再询问）。点「去通知设置」打开「允许通知」即可。")
                            addButtons(
                                listOf(
                                    ModernDialog.Action("取消", ModernDialog.Action.SUBTLE) {},
                                    ModernDialog.Action("去通知设置", ModernDialog.Action.PRIMARY) {
                                        PermissionQuickLauncher.startFirst(
                                            activity,
                                            listOf(
                                                PermissionQuickLauncher.appNotificationIntent(activity),
                                                PermissionQuickLauncher.appDetailsIntent(activity),
                                            ),
                                        )
                                    },
                                ),
                            )
                        }.show()
                    }
                }, 400L)
            }
            return true
        }

        if (requestCode in setOf(RECEIVE_SMS_REQUEST, OPTIONAL_PHONE_REQUEST, IMAGES_REQUEST)) {
            onStatusChanged()
            val permanentlyBlocked = requestedOrFallbackPermissions(requestCode).filter {
                !isGranted(it) && !activity.shouldShowRequestPermissionRationale(it)
            }
            if (permanentlyBlocked.isNotEmpty()) {
                showRestrictedDialog(permanentlyBlocked.toTypedArray())
            } else if (requestCode == RECEIVE_SMS_REQUEST &&
                (isGranted(Manifest.permission.RECEIVE_SMS) || isGranted(Manifest.permission.READ_SMS))
            ) {
                Toast.makeText(activity, "部分短信权限未授予，可再次点击开启", Toast.LENGTH_SHORT).show()
            } else if (requestCode == OPTIONAL_PHONE_REQUEST &&
                SmsDeliveryRestriction.isSimReadBlockedByPrivacy(activity)
            ) {
                mainHandler.postDelayed({ if (!activity.isFinishing) showMiuiRealPhoneStateDialog() }, 350L)
            }
            return true
        }
        return false
    }

    private fun requestedOrFallbackPermissions(requestCode: Int): List<String> = when (requestCode) {
        RECEIVE_SMS_REQUEST -> listOf(Manifest.permission.RECEIVE_SMS, Manifest.permission.READ_SMS)
        OPTIONAL_PHONE_REQUEST -> buildList {
            add(Manifest.permission.READ_PHONE_STATE)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) add(Manifest.permission.READ_PHONE_NUMBERS)
        }
        IMAGES_REQUEST -> listOf(if (Build.VERSION.SDK_INT >= 33) Manifest.permission.READ_MEDIA_IMAGES else Manifest.permission.READ_EXTERNAL_STORAGE)
        else -> emptyList()
    }

    private fun requestPermissions(permissions: Array<String>, requestCode: Int) {
        try {
            activity.requestPermissions(permissions, requestCode)
        } catch (_: Throwable) {
            if (requestCode == RECEIVE_SMS_REQUEST) {
                showRestrictedDialog(permissions)
            } else {
                Toast.makeText(activity, "系统拒绝弹出权限框，请前往应用详情手动开启", Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun finishChain() {
        chainRequestInFlight = false
        activeChainRequestCode = -1
        chainGeneration++
        runCatching { SmsInboxObserverController.refresh(activity) }
        onStatusChanged()
        RelayTileService.requestSync(activity)
        val missing = chainCandidates.filterNot { isGranted(it) }
        val batteryAfter = chainRequestBatteryAfter
        chainCandidates = emptyList()
        chainBatches = emptyList()
        chainIndex = 0

        if (missing.isEmpty()) {
            Toast.makeText(activity, "权限已全部开启并生效", Toast.LENGTH_SHORT).show()
            if (batteryAfter) {
                mainHandler.postDelayed({ if (!activity.isFinishing) launchBatteryConfirmationPage() }, 450L)
            }
            return
        }

        val labels = missing.joinToString("、") { permissionLabel(it) }
        val missSet = missing.toSet()
        val retryBatches = PermissionQuickSpec.buildFullRuntimeBatches(Build.VERSION.SDK_INT)
            .filter { batch -> batch.any { it in missSet } }
        ModernDialog(activity, "部分权限未开启", "未授予：$labels").apply {
            addText(
                "若你在系统弹窗中点了「拒绝」，可点「重试未开启权限」重新弹出系统授权框；\n" +
                    "若系统根本没弹框（小米澎湃 / ColorOS 未知来源敏感权限锁），请用「Root 一键授权」或「去应用详情开启」。",
                13.5f,
            )
            val actions = ArrayList<ModernDialog.Action>()
            if (retryBatches.isNotEmpty()) {
                actions.add(ModernDialog.Action("重试未开启权限（重新弹系统框）", ModernDialog.Action.PRIMARY) {
                    startChain(retryBatches, batteryAfter)
                })
            }
            actions.add(ModernDialog.Action("Root 一键授权", ModernDialog.Action.SECONDARY) {
                tryRootGrant(missing.toTypedArray())
                if (batteryAfter) launchBatteryConfirmationPage()
            })
            actions.add(ModernDialog.Action("去应用详情开启", ModernDialog.Action.SECONDARY) {
                PermissionQuickLauncher.startFirst(activity, listOf(PermissionQuickLauncher.appDetailsIntent(activity)))
            })
            actions.add(ModernDialog.Action("复制 ADB 授权命令", ModernDialog.Action.SECONDARY) {
                copyAdbGrant(missing.toTypedArray())
            })
            actions.add(ModernDialog.Action("关闭", ModernDialog.Action.SUBTLE) {
                if (batteryAfter) launchBatteryConfirmationPage()
            })
            addButtons(actions, singleColumn = true)
        }.show()
    }

    private fun showRestrictedDialog(missing: Array<String>) {
        val labels = missing.joinToString("、") { permissionLabel(it) }
        val hasSms = missing.any { it == Manifest.permission.RECEIVE_SMS || it == Manifest.permission.READ_SMS }
        ModernDialog(activity, "权限被系统限制", "未授予：$labels").apply {
            addText(
                "系统未允许直接授予以上权限（常见于小米澎湃 / ColorOS 未知来源应用敏感权限管控），可任选一种方式处理：",
                14f,
            )
            val actions = ArrayList<ModernDialog.Action>()
            if (hasSms) {
                actions.add(ModernDialog.Action("用免短信权限模式（通知直收）", ModernDialog.Action.PRIMARY) {
                    SmsIntakeMode.setMode(activity, SmsIntakeMode.MODE_NOTIFICATION)
                    onStatusChanged()
                    Toast.makeText(activity, "已切到免短信权限模式，接下来请开启通知使用权", Toast.LENGTH_LONG).show()
                    openNotificationAccess()
                })
            }
            actions.add(ModernDialog.Action("Root 一键授权", ModernDialog.Action.SECONDARY) { tryRootGrant(missing) })
            actions.add(ModernDialog.Action("去应用详情开启", ModernDialog.Action.SECONDARY) {
                PermissionQuickLauncher.startFirst(activity, listOf(PermissionQuickLauncher.appDetailsIntent(activity)))
            })
            actions.add(ModernDialog.Action("复制 ADB 授权命令", ModernDialog.Action.SECONDARY) { copyAdbGrant(missing) })
            actions.add(ModernDialog.Action("关闭", ModernDialog.Action.SUBTLE) {})
            addButtons(actions, singleColumn = true)
        }.show()
    }

    private fun copyAdbGrant(permissions: Array<String>) {
        val lines = ArrayList<String>()
        for (permission in permissions) {
            val opShort = permission.removePrefix("android.permission.").lowercase(java.util.Locale.ROOT)
            lines.add("adb shell pm grant ${activity.packageName} $permission")
            lines.add("adb shell appops set ${activity.packageName} $opShort allow")
            lines.add("adb shell appops set ${activity.packageName} android:$opShort allow")
        }
        val clipboard = activity.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText("adb-grant", lines.joinToString("\n")))
        Toast.makeText(activity, "已复制 ${permissions.size} 组 ADB 授权命令", Toast.LENGTH_LONG).show()
    }

    private fun tryRootGrant(permissions: Array<String>) {
        Toast.makeText(activity, "正在尝试 Root 授权…", Toast.LENGTH_SHORT).show()
        Thread {
            val script = buildString {
                for (permission in permissions) {
                    val opShort = permission.removePrefix("android.permission.").lowercase(java.util.Locale.ROOT)
                    appendLine("pm grant ${activity.packageName} $permission")
                    appendLine("appops set ${activity.packageName} $opShort allow 2>/dev/null")
                    appendLine("appops set ${activity.packageName} android:$opShort allow 2>/dev/null")
                }
                appendLine("exit")
            }
            val ok = runCatching {
                val process = Runtime.getRuntime().exec(arrayOf("su", "-c", script))
                process.waitFor() == 0
            }.getOrDefault(false)
            mainHandler.post {
                onStatusChanged()
                Toast.makeText(
                    activity,
                    if (ok) "Root 授权命令已执行，请核对权限状态" else "本机无可用 Root（或拒绝授权），请用应用详情或 ADB",
                    Toast.LENGTH_LONG,
                ).show()
            }
        }.start()
    }

    /** Directly opens the system "要允许应用一直在后台运行吗？" page (plain startActivity, no forResult). */
    fun launchBatteryConfirmationPage() {
        if (BackgroundRuntime.isIgnoringBatteryOptimizations(activity)) return
        val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:${activity.packageName}"))
        try {
            activity.startActivity(intent)
        } catch (_: Throwable) {
            PermissionQuickLauncher.startFirst(activity, listOf(PermissionQuickLauncher.batteryListIntent()))
            Toast.makeText(activity, "已打开电池优化列表，请将 Relay短信转发 设为「无限制」", Toast.LENGTH_LONG).show()
        }
    }

    private fun showInfoDialog(title: String, message: String) {
        ModernDialog(activity, title).apply {
            addText(message)
            addButtons(
                listOf(
                    ModernDialog.Action("权限管理页", ModernDialog.Action.SECONDARY) {
                        PermissionQuickLauncher.startFirst(activity, listOf(PermissionQuickLauncher.appDetailsIntent(activity)))
                    },
                    ModernDialog.Action("关闭", ModernDialog.Action.PRIMARY) {},
                ),
            )
        }.show()
    }

    private fun voiceGroupPermissions(): List<String> = buildList {
        add(Manifest.permission.READ_PHONE_STATE)
        add(Manifest.permission.READ_CALL_LOG)
        add(Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) add(Manifest.permission.ANSWER_PHONE_CALLS)
        if (Build.VERSION.SDK_INT >= 33) add(Manifest.permission.READ_MEDIA_AUDIO) else add(Manifest.permission.READ_EXTERNAL_STORAGE)
    }

    fun voiceSummary(): String {
        val perms = voiceGroupPermissions()
        val grantedCount = perms.count { isGranted(it) }
        return if (grantedCount == perms.size) {
            "已全部授予（自动接听、通话记录、麦克风、语音文件）"
        } else {
            val answer = isGranted(Manifest.permission.ANSWER_PHONE_CALLS)
            val mic = isGranted(Manifest.permission.RECORD_AUDIO)
            val audio = isGranted(if (Build.VERSION.SDK_INT >= 33) Manifest.permission.READ_MEDIA_AUDIO else Manifest.permission.READ_EXTERNAL_STORAGE)
            "已授 $grantedCount/${perms.size} · 接听${if (answer) "✓" else "×"} 麦克风${if (mic) "✓" else "×"} 语音文件${if (audio) "✓" else "×"}（点按开启）"
        }
    }

    companion object {
        private const val STATE_PREFS = "quick_permission_controller"
        private const val KEY_NOTIF_FALLBACK_ON_DENY = "notif_fallback_on_deny"
        const val RECEIVE_SMS_REQUEST = 1041
        const val OPTIONAL_PHONE_REQUEST = 1042
        const val POST_NOTIF_REQUEST = 1043
        const val IMAGES_REQUEST = 1044
        const val CHAIN_PERMISSION_REQUEST = 1045
    }
}
