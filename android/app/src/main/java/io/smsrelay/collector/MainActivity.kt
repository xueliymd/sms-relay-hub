package io.smsrelay.collector

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.MediaStore
import android.provider.Settings
import android.text.InputType
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.MultiFormatReader
import com.google.zxing.NotFoundException
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.integration.android.IntentIntegrator
import com.google.zxing.integration.android.IntentResult
import java.io.InputStream

class MainActivity : Activity() {
    private lateinit var baseUrlInput: EditText
    private lateinit var deviceIdInput: EditText
    private lateinit var secretInput: EditText
    private lateinit var voiceRecordDirInput: EditText
    private lateinit var voiceStatusView: TextView
    private lateinit var uploadStatus: TextView
    private lateinit var updateStatus: TextView
    private var enrollResultView: TextView? = null
    private var lastSubmittedEnrollText: String? = null
    private var lastEnrollBanner: String? = null
    private lateinit var installUpdateButton: Button

    // 分散在首页与“设置”页的控件：不在当前页时为 null，刷新时安全跳过。
    private var relaySwitch: Switch? = null
    private var voiceSwitch: Switch? = null
    private var serviceSubtitleView: TextView? = null
    private var permissionStatus: TextView? = null
    private var optionalPermissionStatus: TextView? = null
    private var accessibilityStatus: TextView? = null
    private var batteryStatus: TextView? = null
    private var notificationStatus: TextView? = null
    private var intakeModeStatus: TextView? = null
    private var overlayStatus: TextView? = null
    private var notifListenerRowStatus: TextView? = null
    private var oneTapGuideStatus: TextView? = null
    private var pendingRequestedPermissions: Array<String> = emptyArray()
    private var pendingAfterPermissionGrant: (() -> Unit)? = null
    private var voicePermRowStatus: TextView? = null
    private var deviceAdminRowStatus: TextView? = null
    private var filterRowStatus: TextView? = null
    private var miuiNotifySmsRowStatus: TextView? = null
    private var dbFallbackRowStatus: TextView? = null
    private val quickPermissionController by lazy { QuickPermissionController(this) { refreshStatus() } }
    private var startupCheckHandled = false
    private var quickReturnRefreshPending = false
    private var activeQuickDialog: android.app.Dialog? = null
    private val mainHandler by lazy { android.os.Handler(android.os.Looper.getMainLooper()) }
    private val rcsDynamicViews = mutableListOf<Pair<TextView, () -> String>>()
    private var onSecondaryPage = false
    private val configStore by lazy { SmsRelayConfigStore(this) }
    private val voiceStore by lazy { VoiceSettingsStore(this) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setupStatusBarChrome()
        BackgroundRuntime.applyHideFromRecents(this)
        if (handleLaunchIntent(intent)) return
        setContentView(buildContent())
        BackgroundRuntime.applyHideFromRecents(this)
        val config = SmsRelayRuntime.config(this)
        config?.let {
            baseUrlInput.setText(it.baseUrl)
            deviceIdInput.setText(it.deviceId)
            // 用户已暂停转发时不要在打开应用时偷偷恢复，状态由开关显式控制。
            if (RelaySwitch.isEnabled(this)) BackgroundRuntime.start(this)
        }
        refreshStatus()
        refreshUpdateStatus()
        showInitialPermissionWizardOnce()
        if (config != null) checkForUpdate()
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        if (intent != null) setIntent(intent)
        handleLaunchIntent(intent)
        refreshStatus()
    }

    /**
     * Handles intents from the QS tile. Always consumes and removes one-shot
     * extras so a stale extra never causes a later normal launch to auto-finish (black flash).
     */
    private fun handleLaunchIntent(launchIntent: Intent?): Boolean {
        val source = launchIntent ?: return false
        val autoResume = source.getBooleanExtra(RelayTileService.EXTRA_TILE_AUTO_RESUME, false)
        if (autoResume) source.removeExtra(RelayTileService.EXTRA_TILE_AUTO_RESUME)
        if (autoResume) {
            val config = SmsRelayRuntime.config(this)
            if (config != null && RelaySwitch.isEnabled(this)) {
                BackgroundRuntime.tryStart(this)
                KeepAliveWatchdog.enqueuePeriodicWorker(this)
                RelayTileService.requestSync(this)
                // finish() only closes this activity instance; finishAndRemoveTask() would also
                // wipe the background task the user expects to stay alive.
                finish()
                overridePendingTransition(0, 0)
                return true
            }
        }
        return false
    }

    /**
     * 浅色 GKD 风格：状态栏与页面同为浅底色，状态栏/导航栏图标用深色，清晰可读。
     */
    private fun setupStatusBarChrome() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        @Suppress("DEPRECATION")
        window.statusBarColor = Color.parseColor("#F7F8FC")
        @Suppress("DEPRECATION")
        window.navigationBarColor = Color.parseColor("#E9EDFA")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            window.attributes = window.attributes.apply {
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            window.isStatusBarContrastEnforced = false
            window.isNavigationBarContrastEnforced = false
        }
        val controller = WindowCompat.getInsetsController(window, window.decorView)
        controller.isAppearanceLightStatusBars = true
        controller.isAppearanceLightNavigationBars = true
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private fun roundedBg(fillHex: String, strokeHex: String? = null, radiusDp: Int = 16): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(radiusDp).toFloat()
            setColor(Color.parseColor(fillHex))
            if (strokeHex != null) setStroke(dp(1), Color.parseColor(strokeHex))
        }

    private fun applyRipple(view: View) {
        val attrs = obtainStyledAttributes(intArrayOf(android.R.attr.selectableItemBackground))
        view.foreground = attrs.getDrawable(0)
        attrs.recycle()
    }

    private fun styleSwitch(switch: Switch) {
        // PillSwitch draws its own pill/thumb in onDraw; no OEM drawable styling needed.
    }

    /** Deterministic pill toggle: bypasses ColorOS/MIUI Switch track/thumb offset overrides. */
    private class PillSwitch(context: android.content.Context) : Switch(context) {
        private val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG)
        private val density = resources.displayMetrics.density

        init {
            setPadding(0, 0, 0, 0)
            setBackgroundColor(Color.TRANSPARENT)
            foreground = null
            isClickable = false // row-level click handler toggles isChecked
            isFocusable = false
        }

        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            setMeasuredDimension((52 * density).toInt(), (32 * density).toInt())
        }

        override fun onDraw(canvas: android.graphics.Canvas) {
            val w = width.toFloat()
            val h = height.toFloat()
            paint.style = android.graphics.Paint.Style.FILL
            paint.color = Color.parseColor(if (isChecked) "#0B57D0" else "#E4E8F2")
            canvas.drawRoundRect(0f, 0f, w, h, h / 2f, h / 2f, paint)
            val radius = 10.5f * density
            val pad = 5.5f * density
            val cx = if (isChecked) w - pad - radius else pad + radius
            paint.color = Color.WHITE
            canvas.drawCircle(cx, h / 2f, radius, paint)
            if (!isChecked) {
                paint.style = android.graphics.Paint.Style.STROKE
                paint.strokeWidth = 1.5f * density
                paint.color = Color.parseColor("#C6CDE0")
                canvas.drawCircle(cx, h / 2f, radius - 0.75f * density, paint)
            }
        }
    }

    private fun iconCircle(iconRes: Int, sizeDp: Int = 44): FrameLayout {
        val size = dp(sizeDp)
        val iconSize = dp((sizeDp * 0.56).toInt())
        return FrameLayout(this).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.parseColor("#D6E3FF"))
            }
            layoutParams = LinearLayout.LayoutParams(size, size)
            addView(ImageView(this@MainActivity).apply {
                setImageResource(iconRes)
                setColorFilter(Color.parseColor("#0B57D0"))
                layoutParams = FrameLayout.LayoutParams(iconSize, iconSize, Gravity.CENTER)
            })
        }
    }

    private fun chevronView(): ImageView = ImageView(this).apply {
        setImageResource(R.drawable.ic_chevron_right)
        setColorFilter(Color.parseColor("#6B7280"))
        layoutParams = LinearLayout.LayoutParams(dp(24), dp(24))
    }

    private fun sectionHeader(text: String): TextView = TextView(this).apply {
        this.text = text
        textSize = 14f
        setTypeface(null, Typeface.BOLD)
        setTextColor(Color.parseColor("#0B57D0"))
        setPadding(dp(6), dp(12), dp(6), dp(4))
    }

    private fun sectionHint(text: String, bottomPad: Int = 4): TextView = TextView(this).apply {
        this.text = text
        textSize = 12.5f
        setTextColor(Color.parseColor("#6B7280"))
        setPadding(dp(6), dp(2), dp(6), dp(bottomPad))
    }

    private fun homeCard(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        background = roundedBg("#ECEFFA", null, 22)
        setPadding(dp(16), dp(14), dp(16), dp(14))
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        ).apply { bottomMargin = dp(14) }
    }

    private fun cardDivider(): View = View(this).apply {
        setBackgroundColor(Color.parseColor("#D8DFF0"))
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1)).apply {
            marginStart = dp(56)
            topMargin = dp(10)
            bottomMargin = dp(6)
        }
    }

    private fun iconRow(
        iconRes: Int,
        title: String,
        subtitle: String?,
        rightView: View? = null,
        onClick: (() -> Unit)? = null,
    ): Pair<LinearLayout, TextView?> {
        val (row, subtitleView) = settingRow(title, subtitle, rightView ?: View(this), onClick)
        row.removeViewAt(row.childCount - 1)
        if (rightView != null) {
            rightView.layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { marginStart = dp(10) }
            row.addView(rightView)
        }
        row.addView(iconCircle(iconRes, 44), 0, LinearLayout.LayoutParams(dp(44), dp(44)).apply { marginEnd = dp(12) })
        return row to subtitleView
    }

    private fun settingRow(
        title: String,
        subtitle: String?,
        rightView: View,
        onClick: (() -> Unit)? = null,
    ): Pair<LinearLayout, TextView?> {
        val textColumn = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        textColumn.addView(TextView(this).apply {
            text = title
            textSize = 16f
            setTextColor(Color.parseColor("#111318"))
            includeFontPadding = false
        })
        var subtitleView: TextView? = null
        if (subtitle != null) {
            subtitleView = TextView(this).apply {
                text = subtitle
                textSize = 13f
                setTextColor(Color.parseColor("#5F6368"))
                setPadding(0, dp(4), 0, 0)
            }
            textColumn.addView(subtitleView)
        }
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(56)
            setPadding(dp(6), dp(10), dp(6), dp(10))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            )
            addView(textColumn)
            rightView.layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { marginStart = dp(10) }
            addView(rightView)
            if (onClick != null) {
                isClickable = true
                isFocusable = true
                applyRipple(this)
                setOnClickListener { onClick() }
            }
        }
        return row to subtitleView
    }

    private fun switchRow(title: String, subtitle: String, initial: Boolean, onChanged: (Boolean) -> Unit): LinearLayout {
        lateinit var toggle: PillSwitch
        val (row, _) = settingRow(
            title,
            subtitle,
            PillSwitch(this).apply {
                styleSwitch(this)
                isChecked = initial
                setOnCheckedChangeListener { _, checked -> onChanged(checked) }
                toggle = this
            },
            null,
        )
        row.setOnClickListener { toggle.isChecked = !toggle.isChecked }
        return row
    }

    private fun pillButton(label: String, primary: Boolean = false, onClick: () -> Unit): Button = Button(this).apply {
        text = label
        isAllCaps = false
        textSize = 14f
        gravity = Gravity.CENTER
        textAlignment = View.TEXT_ALIGNMENT_CENTER
        includeFontPadding = false
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
        setTypeface(null, Typeface.BOLD)
        setTextColor(if (primary) Color.WHITE else Color.parseColor("#0B57D0"))
        background = roundedBg(if (primary) "#0B57D0" else "#FFFFFF", if (primary) null else "#D5DBEF", 22)
        minHeight = dp(44)
        minimumHeight = dp(44)
        setPadding(dp(14), dp(10), dp(14), dp(10))
        applyRipple(this)
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        ).apply { topMargin = dp(10) }
        setOnClickListener { onClick() }
    }

    private fun buttonRow(left: Button, right: Button): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        ).apply { topMargin = dp(10) }
        left.layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
            marginEnd = dp(6)
        }
        right.layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
            marginStart = dp(6)
        }
        addView(left)
        addView(right)
    }

    private fun buildBottomBar(selectedTab: Int): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        setBackgroundColor(Color.parseColor("#E9EDFA"))
        setPadding(dp(12), dp(8), dp(12), dp(8))
        addView(
            buildBottomTab(selectedTab == 0, R.drawable.ic_home, "首页") {
                if (onSecondaryPage) openMainPage()
            },
        )
        addView(
            buildBottomTab(selectedTab == 1, R.drawable.ic_settings_gear, "权限与设置") {
                openSettingsPage()
            },
        )
    }

    private fun buildBottomTab(selected: Boolean, iconRes: Int, label: String, onClick: () -> Unit): LinearLayout {
        val slot = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(0, dp(2), 0, 0)
            isClickable = true
            isFocusable = true
            applyRipple(this)
            setOnClickListener { onClick() }
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        slot.addView(FrameLayout(this).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(16).toFloat()
                setColor(if (selected) Color.parseColor("#D6E3FF") else Color.TRANSPARENT)
            }
            layoutParams = LinearLayout.LayoutParams(dp(56), dp(30))
            addView(ImageView(this@MainActivity).apply {
                setImageResource(iconRes)
                setColorFilter(Color.parseColor(if (selected) "#0B57D0" else "#4E5562"))
                layoutParams = FrameLayout.LayoutParams(dp(22), dp(22), Gravity.CENTER)
            })
        })
        slot.addView(TextView(this).apply {
            text = label
            textSize = 12.5f
            gravity = Gravity.CENTER
            includeFontPadding = false
            setTypeface(null, if (selected) Typeface.BOLD else Typeface.NORMAL)
            setTextColor(Color.parseColor(if (selected) "#0B57D0" else "#4E5562"))
            setPadding(0, dp(4), 0, 0)
        })
        return slot
    }

    /** 顶栏上方让出状态栏/刘海安全区，底部导航栏下方让出手势条/输入法区域。 */
    private fun applyPageInsets(root: View, topBar: View, bottomBar: View) {
        val topLeft = topBar.paddingLeft
        val topTop = topBar.paddingTop
        val topRight = topBar.paddingRight
        val topBottom = topBar.paddingBottom
        val bottomLeft = bottomBar.paddingLeft
        val bottomTop = bottomBar.paddingTop
        val bottomRight = bottomBar.paddingRight
        val bottomBottom = bottomBar.paddingBottom
        ViewCompat.setOnApplyWindowInsetsListener(root) { _, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            val imeBottom = insets.getInsets(WindowInsetsCompat.Type.ime()).bottom
            topBar.setPadding(topLeft, topTop + bars.top, topRight, topBottom)
            bottomBar.setPadding(bottomLeft, bottomTop, bottomRight, bottomBottom + maxOf(bars.bottom, imeBottom))
            insets
        }
        ViewCompat.requestApplyInsets(root)
    }

    /**
     * 「权限与设置」二级页：权限与后台保活 + 远程控制指令授权。
     * 顶部只保留大标题；切换统一在底部「首页 / 权限与设置」导航栏，也支持系统返回键回首页。
     */
    private fun buildSettingsPage(): LinearLayout {
        permissionStatus = null
        optionalPermissionStatus = null
        accessibilityStatus = null
        batteryStatus = null
        notificationStatus = null
        intakeModeStatus = null
        overlayStatus = null
        notifListenerRowStatus = null
        oneTapGuideStatus = null
        voicePermRowStatus = null
        deviceAdminRowStatus = null
        filterRowStatus = null
        rcsDynamicViews.clear()

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#F7F8FC"))
        }
        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#F7F8FC"))
            setPadding(dp(20), dp(12), dp(20), dp(6))
            addView(TextView(this@MainActivity).apply {
                text = "权限与设置"
                textSize = 27f
                setTypeface(null, Typeface.NORMAL)
                setTextColor(Color.parseColor("#111318"))
            })
        }

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(4), dp(12), dp(20))
        }

        container.addView(sectionHeader("权限与后台保活"))
        val (guideRow, guideSub) = settingRow("一键权限引导", oneTapGuideSummary(), chevronView()) {
            showOneTapPermissionGuideDialog()
        }
        oneTapGuideStatus = guideSub
        container.addView(guideRow)
        container.addView(cardDivider())

        val (smsRow, smsSub) = settingRow("短信权限", smsPermissionSummary(), chevronView()) {
            openQuickPermissionDialog(PermissionQuickSpec.PERM_SMS)
        }
        smsRow.setOnLongClickListener {
            showSmsPermissionGuideDialog()
            true
        }
        permissionStatus = smsSub
        container.addView(smsRow)

        if (SmsDeliveryRestriction.isMiuiRom(this)) {
            val (miuiRow, miuiSub) = settingRow(
                "MIUI 通知类短信权限",
                SmsDeliveryRestriction.summary(this),
                chevronView(),
            ) {
                quickPermissionController.open(PermissionQuickSpec.PERM_MIUI_NOTIFY_SMS)
            }
            miuiNotifySmsRowStatus = miuiSub
            container.addView(miuiRow)
        }
        val (dbRow, dbSub) = settingRow(
            "数据库补漏兜底",
            dbObserverSummary(),
            chevronView(),
        ) {
            showDbFallbackDialog()
        }
        dbFallbackRowStatus = dbSub
        container.addView(dbRow)

        val (modeRow, modeSub) = settingRow("短信接收模式", smsIntakeModeSummary(), chevronView()) {
            showSmsIntakeModeDialog()
        }
        intakeModeStatus = modeSub
        container.addView(modeRow)

        val (simRow, simSub) = settingRow("SIM 号码权限", simMetadataPermissionSummary(), chevronView()) {
            openQuickPermissionDialog(PermissionQuickSpec.PERM_SIM)
        }
        optionalPermissionStatus = simSub
        container.addView(simRow)

        val (voicePermRow, voicePermSub) = settingRow("语音接听与录音权限", quickPermissionController.voiceSummary(), chevronView()) {
            openQuickPermissionDialog(PermissionQuickSpec.PERM_VOICE_GROUP)
        }
        voicePermRowStatus = voicePermSub
        container.addView(voicePermRow)

        val (a11yRow, a11ySub) = settingRow("无障碍保活", accessibilityStatusSummary(), chevronView()) {
            openQuickPermissionDialog(PermissionQuickSpec.PERM_ACCESSIBILITY)
        }
        accessibilityStatus = a11ySub
        container.addView(a11yRow)

        val (batRow, batSub) = settingRow("电池优化", batterySummaryText(), chevronView()) {
            openQuickPermissionDialog(PermissionQuickSpec.PERM_BATTERY)
        }
        batteryStatus = batSub
        container.addView(batRow)

        container.addView(
            settingRow("省电/自启动设置", "厂商耗电管理与自启动白名单（点按按机型直达设置页）", chevronView()) {
                openQuickPermissionDialog(PermissionQuickSpec.PERM_AUTOSTART)
            }.first,
        )
        val (daRow, daSub) = settingRow("设备管理器保活", quickPermissionController.deviceAdminSummary(), chevronView()) {
            openQuickPermissionDialog(PermissionQuickSpec.PERM_DEVICE_ADMIN)
        }
        deviceAdminRowStatus = daSub
        container.addView(daRow)
        container.addView(
            switchRow(
                "后台隐藏",
                "不在最近任务显示卡片，后台转发照常运行",
                BackgroundRuntime.isHideFromRecentsEnabled(this),
            ) { checked ->
                BackgroundRuntime.setHideFromRecents(this, checked)
            },
        )
        container.addView(
            switchRow(
                "启动时检查权限",
                "每次打开应用检查必要权限，缺失时弹出提醒快捷开启（对齐双卡助手）",
                isStartupPermissionCheckEnabled(),
            ) { checked -> setStartupPermissionCheckEnabled(checked) },
        )

        val (notifRow, notifSub) = settingRow("后台通知权限", notificationSummaryText(), chevronView()) {
            openQuickPermissionDialog(PermissionQuickSpec.PERM_NOTIF_POST)
        }
        notificationStatus = notifSub
        container.addView(notifRow)

        val (nlRow, nlSub) = settingRow("通知使用权（免短信权限）", notifAccessSummary(), chevronView()) {
            openQuickPermissionDialog(PermissionQuickSpec.PERM_NOTIF_ACCESS)
        }
        notifListenerRowStatus = nlSub
        container.addView(nlRow)

        val (overlayRow, overlaySub) = settingRow("悬浮窗权限（辅助保活）", overlayPermissionSummary(), chevronView()) {
            openQuickPermissionDialog(PermissionQuickSpec.PERM_OVERLAY)
        }
        overlayStatus = overlaySub
        container.addView(overlayRow)
        val (filterRow, filterSub) = settingRow("可选短信过滤（默认关闭）", ForwardingFilterSettings.summary(this), chevronView()) {
            showForwardingFilterDialog()
        }
        filterRowStatus = filterSub
        container.addView(filterRow)
        container.addView(sectionHint("点按条目直接弹系统授权框或跳对应开启页，从系统设置返回后自动刷新；长按「短信权限」可查看用途说明。"))

        buildRcsSettingsSection(container)

        container.addView(sectionHeader("远程控制指令授权"))
        container.addView(sectionHint("关闭时设备仅回传未授权说明，不会静默执行。", bottomPad = 6))
        val commandSettings = CommandSettingsStore(this)
        container.addView(
            switchRow(
                "允许查询电量",
                "允许平台远程查询本机电池电量",
                commandSettings.isAuthorized(CommandSettingsStore.COMMAND_QUERY_BATTERY),
            ) { checked -> commandSettings.setAuthorized(CommandSettingsStore.COMMAND_QUERY_BATTERY, checked) },
        )
        container.addView(
            switchRow(
                "允许查询最近短信",
                "需短信读取权限，未授权时不读取",
                commandSettings.isAuthorized(CommandSettingsStore.COMMAND_QUERY_RECENT_SMS),
            ) { checked -> commandSettings.setAuthorized(CommandSettingsStore.COMMAND_QUERY_RECENT_SMS, checked) },
        )
        container.addView(
            switchRow(
                "允许触发立即上报",
                "收到指令后立即上传待上报短信",
                commandSettings.isAuthorized(CommandSettingsStore.COMMAND_TRIGGER_UPLOAD),
            ) { checked -> commandSettings.setAuthorized(CommandSettingsStore.COMMAND_TRIGGER_UPLOAD, checked) },
        )
        container.addView(
            settingRow("授予短信读取权限", "「查询最近短信」指令所需的 READ_SMS 权限", chevronView()) {
                openQuickPermissionDialog(PermissionQuickSpec.PERM_SMS)
            }.first,
        )
        container.addView(
            settingRow("立即隐藏卡片", "本次从最近任务移除应用卡片，后台转发不受影响", chevronView()) {
                finishAndRemoveTask()
            }.first,
        )

        val scroll = ScrollView(this).apply {
            setBackgroundColor(Color.parseColor("#F7F8FC"))
            isFillViewport = true
            overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
            addView(container, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        val bottomBar = buildBottomBar(1)
        root.addView(topBar)
        root.addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        root.addView(bottomBar)
        applyPageInsets(root, topBar, bottomBar)
        return root
    }

    private fun toggleAccessibilityKeepAliveDirect() {
        if (AccessibilityKeepAlive.isEnabled(this)) {
            openAccessibilitySettingsDirect()
            return
        }
        if (AccessibilityAutoToggle.canWriteSecureSettings(this)) {
            Thread {
                val ok = AccessibilityAutoToggle.enable(this)
                runOnUiThread {
                    if (ok) {
                        getSharedPreferences(KEEP_ALIVE_PREFS, MODE_PRIVATE)
                            .edit().putBoolean(KEY_A11Y_WANTED, true).apply()
                    }
                    refreshStatus()
                    if (!ok || !AccessibilityKeepAlive.isEnabled(this)) openAccessibilitySettingsDirect()
                }
            }.start()
        } else {
            openAccessibilitySettingsDirect()
        }
    }

    private fun openAccessibilitySettingsDirect() {
        runCatching {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }.onFailure {
            runCatching {
                startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
            }
        }
    }

    private fun toggleAccessibilityKeepAlive() {
        if (AccessibilityAutoToggle.canWriteSecureSettings(this@MainActivity)) {
            Thread {
                val ok = if (AccessibilityKeepAlive.isEnabled(this@MainActivity)) {
                    AccessibilityAutoToggle.restart(this@MainActivity)
                } else {
                    AccessibilityAutoToggle.enable(this@MainActivity)
                }
                runOnUiThread {
                    if (ok) {
                        getSharedPreferences(KEEP_ALIVE_PREFS, MODE_PRIVATE)
                            .edit().putBoolean(KEY_A11Y_WANTED, true).apply()
                    }
                    Toast.makeText(
                        this@MainActivity,
                        when {
                            ok && AccessibilityKeepAlive.isEnabled(this@MainActivity) -> "无障碍保活已开启并已生效"
                            ok -> "已写入设置，但系统尚未启用该服务，请到无障碍设置确认"
                            else -> "开启失败，请尝试手动开启"
                        },
                        Toast.LENGTH_SHORT,
                    ).show()
                    refreshStatus()
                }
            }.start()
        } else {
            AccessibilityKeepAlive.openSettings(this@MainActivity)
        }
    }

    private fun batterySummaryText(): String =
        if (BackgroundRuntime.isIgnoringBatteryOptimizations(this)) {
            "已关闭电池优化（后台不受限）"
        } else {
            "仍受系统电池优化限制，点按前往关闭"
        }

    private fun notificationSummaryText(): String =
        if (!BackgroundRuntime.needsNotificationPermission(Build.VERSION.SDK_INT) ||
            BackgroundRuntime.hasNotificationPermission(this)
        ) {
            "已允许（后台常驻通知正常显示）"
        } else {
            "未允许（点按授予，确保常驻通知正常显示）"
        }

    private fun requestOrOpenNotificationSettings() {
        if (BackgroundRuntime.needsNotificationPermission(Build.VERSION.SDK_INT) &&
            !BackgroundRuntime.hasNotificationPermission(this)
        ) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), NOTIFICATION_REQUEST)
            return
        }
        runCatching {
            startActivity(
                Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                    .putExtra(Settings.EXTRA_APP_PACKAGE, packageName),
            )
        }.onFailure {
            startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
        }
    }

    override fun onResume() {
        super.onResume()
        BackgroundRuntime.applyHideFromRecents(this)
        runCatching { SmsInboxObserverController.refresh(this) }
        // 从系统权限页返回前台时做一次 SIM 指纹比对（内容没变不发包；开启 10032/号码权限后立即可读）。
        runCatching { SimProfileReporter.scheduleCheck(this) }
        refreshStatus()
        refreshUpdateStatus()
        // System settings (notification access / accessibility) persist asynchronously; re-check
        // after a short delay so returning from Settings doesn't briefly report a false negative.
        mainHandler.postDelayed({ if (!isFinishing && !isDestroyed) refreshStatus() }, 700L)
        if (quickReturnRefreshPending) {
            quickReturnRefreshPending = false
            mainHandler.postDelayed({ if (!isFinishing && !isDestroyed) refreshStatus() }, 1500L)
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (onSecondaryPage) {
            openMainPage()
            return
        }
        @Suppress("DEPRECATION")
        super.onBackPressed()
    }

    /** 进入二级页（权限与后台保活 + 远程控制指令授权），再按返回回到主页面。 */
    private fun openSettingsPage() {
        if (onSecondaryPage) return
        onSecondaryPage = true
        setContentView(buildSettingsPage())
        refreshStatus()
    }

    private fun openMainPage() {
        onSecondaryPage = false
        setContentView(buildContent())
        val config = SmsRelayRuntime.config(this)
        config?.let {
            baseUrlInput.setText(it.baseUrl)
            deviceIdInput.setText(it.deviceId)
        }
        refreshStatus()
        refreshUpdateStatus()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (quickPermissionController.handleResult(requestCode)) {
            runCatching { SmsInboxObserverController.refresh(this) }
            refreshStatus()
            return
        }
        val handled = requestCode in setOf(
            RECEIVE_SMS_REQUEST,
            OPTIONAL_PHONE_METADATA_REQUEST,
            CAMERA_REQUEST,
            NOTIFICATION_REQUEST,
            READ_SMS_REQUEST,
            VOICE_CALL_REQUEST,
            IMAGE_PICK_REQUEST,
            ALL_PERMISSIONS_REQUEST,
        )
        if (handled) {
            val requested = if (pendingRequestedPermissions.isNotEmpty()) {
                pendingRequestedPermissions
            } else {
                Array(permissions.size) { permissions[it] }
            }
            pendingRequestedPermissions = emptyArray()
            notifyPermissionResult(requestCode, requested, grantResults)
            runCatching { SmsInboxObserverController.refresh(this) }
            refreshStatus()
            val stillMissingRequested = requested.filterNot { isGranted(it) }
            if (requestCode == ALL_PERMISSIONS_REQUEST || requestCode == RECEIVE_SMS_REQUEST) {
                if (firstRunWizardRequestInFlight) {
                    firstRunWizardRequestInFlight = false
                    if (stillMissingRequested.none { it == Manifest.permission.RECEIVE_SMS }) {
                        promptBatteryOptimizationAfterPermissions()
                    }
                }
            }
            if (requestCode == NOTIFICATION_REQUEST) {
                if (stillMissingRequested.isEmpty()) {
                    val next = pendingAfterPermissionGrant
                    pendingAfterPermissionGrant = null
                    next?.invoke()
                    notificationSettingsFallbackOnDeny = false
                } else {
                    pendingAfterPermissionGrant = null
                    if (notificationSettingsFallbackOnDeny) {
                        notificationSettingsFallbackOnDeny = false
                        mainHandler.postDelayed({
                            if (!isFinishing) {
                                showQuickDialog(
                                    title = "后台通知未允许",
                                    message = "系统通知授权框未授予权限（可能已被设为「不再询问」或手动取消）。\n\n点「去通知设置」直达本应用通知管理页，手动打开「允许通知」开关即可。",
                                    confirmLabel = "去通知设置",
                                    onConfirm = {
                                        quickReturnRefreshPending = true
                                        PermissionQuickLauncher.startFirst(
                                            this,
                                            listOf(PermissionQuickLauncher.appNotificationIntent(this), PermissionQuickLauncher.appDetailsIntent(this)),
                                        )
                                    },
                                )
                            }
                        }, 450L)
                    }
                }
            }
        }
        if (requestCode == CAMERA_REQUEST && grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) {
            startQrEnrollment()
        }
        if (requestCode == IMAGE_PICK_REQUEST && grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) {
            pickQrImage()
        }
    }

    private fun buildContent(): LinearLayout {
        // 清理只在二级页使用的状态引用，避免刷新已分离的旧视图。
        permissionStatus = null
        optionalPermissionStatus = null
        accessibilityStatus = null
        batteryStatus = null
        notificationStatus = null
        intakeModeStatus = null
        overlayStatus = null
        notifListenerRowStatus = null
        oneTapGuideStatus = null
        voicePermRowStatus = null
        rcsDynamicViews.clear()

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#F7F8FC"))
        }
        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(12), dp(20), dp(6))
            addView(TextView(this@MainActivity).apply {
                text = "Relay短信转发"
                textSize = 27f
                setTypeface(null, Typeface.NORMAL)
                setTextColor(Color.parseColor("#111318"))
            })
        }

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(8), dp(16), dp(16))
        }

        // 卡片 1：服务状态（GKD 风格：图标圆点 + 标题副标题 + 右侧开关）
        val serviceCard = homeCard()
        val relayToggle = PillSwitch(this).apply {
                styleSwitch(this)
            isChecked = RelaySwitch.isEnabled(this@MainActivity)
            setOnCheckedChangeListener { _, checked ->
                if (checked != RelaySwitch.isEnabled(this@MainActivity)) toggleRelaySwitch()
            }
        }
        relaySwitch = relayToggle
        val (serviceRow, serviceSub) = iconRow(R.drawable.ic_chip, "服务状态", "", relayToggle) { relayToggle.isChecked = !relayToggle.isChecked }
        serviceSubtitleView = serviceSub
        serviceCard.addView(serviceRow)
        container.addView(serviceCard)

        val tileCard = homeCard()
        tileCard.addView(
            iconRow(
                R.drawable.ic_relay_tile,
                "控制中心磁贴",
                ControlCenterTile.subtitle(Build.VERSION.SDK_INT, Build.VERSION.RELEASE),
            ).first,
        )
        tileCard.addView(TextView(this).apply {
            textSize = 12.5f
            setTextColor(Color.parseColor("#4B5563"))
            setPadding(0, dp(10), 0, dp(2))
            ControlCenterTile.bindPlacement(this)
        })
        val tileAction = ControlCenterTile.buttonLabel(Build.VERSION.SDK_INT)
        tileCard.addView(pillButton(tileAction, primary = true) { performRequestAddQsTile() })
        container.addView(tileCard)

        // 卡片 2：平台连接配置（扫码 / 相册识别 / 手动填写）
        val connectCard = homeCard()
        connectCard.addView(iconRow(R.drawable.ic_link, "平台连接配置", "扫码自动填充，也可手动填写后保存").first)
        baseUrlInput = input("平台地址，例如 http://192.168.5.7:39300")
        deviceIdInput = input("设备 ID")
        secretInput = input("HMAC 密钥（只在保存时填写）").apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        connectCard.addView(baseUrlInput)
        connectCard.addView(deviceIdInput)
        connectCard.addView(secretInput)
        connectCard.addView(
            buttonRow(
                pillButton("扫码自动配置", primary = true) { startQrEnrollment() },
                pillButton("保存并启用") { saveConfig() },
            ),
        )
        connectCard.addView(pillButton("从相册选择二维码") { startQrFromGallery() })
        enrollResultView = TextView(this).apply {
            textSize = 12.5f
            setTextColor(Color.parseColor("#4B5563"))
            setLineSpacing(dp(2).toFloat(), 1.15f)
            setPadding(0, dp(8), 0, 0)
            visibility = View.GONE
        }.also { connectCard.addView(it) }
        val enrollJsonInput = input("粘贴配置 JSON（{\"v\":1,\"type\":\"sms-relay-enroll\",...}）").apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
            setSingleLine(false)
            minLines = 2
        }
        enrollJsonInput.tag = "enrollJsonInput"
        connectCard.addView(enrollJsonInput)
        connectCard.addView(
            pillButton("粘贴 JSON 导入配置（自动读取剪贴板）") {
                val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
                val clipText = clipboard.primaryClip?.takeIf { it.itemCount > 0 }
                    ?.getItemAt(0)?.coerceToText(this)?.toString().orEmpty().trim()
                val typed = enrollJsonInput.text.toString().trim()
                val candidate = EnrollmentCandidateResolver.resolve(typed, clipText, lastSubmittedEnrollText)
                if (candidate.isNullOrBlank()) {
                    showEnrollBanner("未读取到剪贴板内容：请先在管理端点「复制扫码内容」，或手动把 JSON 粘贴到上方输入框", ok = false)
                    Toast.makeText(this, "剪贴板为空，请先复制扫码内容或粘贴 JSON", Toast.LENGTH_LONG).show()
                    return@pillButton
                }
                if (enrollJsonInput.text.toString().trim() != candidate) {
                    enrollJsonInput.setText(candidate)
                }
                enrollFromQr(candidate)
            },
        )
        container.addView(connectCard)

        // 卡片 3：语音验证码自动接听与识别
        val voiceCard = homeCard()
        val vSwitch = PillSwitch(this).apply {
                styleSwitch(this)
            isChecked = voiceStore.isLocalEnabled()
            setOnCheckedChangeListener { _, checked ->
                voiceStore.setLocalEnabled(checked)
                if (checked) {
                    if (voiceCallPermissions().any { !isGranted(it) }) {
                        openQuickPermissionDialog(PermissionQuickSpec.PERM_VOICE_GROUP)
                    }
                    VoicePolicySync.refreshAsync(this@MainActivity, force = true)
                }
                refreshStatus()
            }
        }
        voiceSwitch = vSwitch
        voiceCard.addView(
            iconRow(
                R.drawable.ic_mic,
                "语音验证码识别",
                "自动接听并上传录音；验证码见平台「语音识别」页与取码池（10分钟有效，取一次即消耗）",
                vSwitch,
            ) { vSwitch.isChecked = !vSwitch.isChecked }.first,
        )
        voiceStatusView = TextView(this).apply {
            textSize = 12.5f
            setTextColor(Color.parseColor("#4B5563"))
            setPadding(0, dp(10), 0, 0)
        }
        voiceCard.addView(voiceStatusView)
        voiceRecordDirInput = input("可选：自定义通话录音目录（留空自动扫描常见 ROM/BCR 目录）").apply {
            setText(voiceStore.customRecordDir())
        }
        voiceCard.addView(voiceRecordDirInput)
        voiceCard.addView(
            buttonRow(
                pillButton("接听与录音权限") {
                    openQuickPermissionDialog(PermissionQuickSpec.PERM_VOICE_GROUP)
                },
                pillButton("保存录音目录") {
                    voiceStore.setCustomRecordDir(voiceRecordDirInput.text.toString())
                    Toast.makeText(this@MainActivity, "录音目录已保存", Toast.LENGTH_SHORT).show()
                    refreshStatus()
                },
            ),
        )
        container.addView(voiceCard)

        // 卡片 4：运行状态与版本更新
        val statusCard = homeCard()
        statusCard.addView(iconRow(R.drawable.ic_info, "运行状态与版本更新", "上报状态、软件版本与在线更新").first)
        uploadStatus = TextView(this).apply {
            textSize = 13f
            setTextColor(Color.parseColor("#1F2937"))
            setLineSpacing(dp(2).toFloat(), 1.15f)
            setPadding(0, dp(10), 0, 0)
        }
        updateStatus = TextView(this).apply {
            textSize = 12.5f
            setTextColor(Color.parseColor("#6B7280"))
            setPadding(0, dp(8), 0, dp(2))
        }
        installUpdateButton = pillButton("下载并安装更新", primary = true) { downloadOrInstallUpdate() }.apply {
            visibility = View.GONE
        }
        statusCard.addView(uploadStatus)
        statusCard.addView(updateStatus)
        statusCard.addView(pillButton("检查软件更新") { checkForUpdate() })
        statusCard.addView(installUpdateButton)
        container.addView(statusCard)

        val scroll = ScrollView(this).apply {
            setBackgroundColor(Color.parseColor("#F7F8FC"))
            isFillViewport = true
            overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
            addView(container, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        val bottomBar = buildBottomBar(0)
        root.addView(topBar)
        root.addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        root.addView(bottomBar)
        applyPageInsets(root, topBar, bottomBar)
        return root
    }

    private fun input(hintText: String): EditText = EditText(this).apply {
        hint = hintText
        inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
        setSingleLine(true)
        textSize = 14f
        gravity = Gravity.CENTER_VERTICAL
        minHeight = dp(44)
        setTextColor(Color.parseColor("#111318"))
        setHintTextColor(Color.parseColor("#8A92A6"))
        setPadding(dp(12), dp(10), dp(12), dp(10))
        background = roundedBg("#FFFFFF", "#DDE2F0", 12)
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        ).apply { topMargin = dp(10) }
    }

    private fun saveConfig() {
        try {
            val existing = SmsRelayRuntime.config(this)
            val secret = secretInput.text.toString().trim().ifBlank { existing?.hmacSecret.orEmpty() }
            val config = SmsRelayConfig(
                baseUrl = SmsRelayConfig.validateBaseUrl(baseUrlInput.text.toString()),
                deviceId = deviceIdInput.text.toString().trim(),
                hmacSecret = secret,
            )
            configStore.save(config)
            SmsRelayRuntime.updateConfig(this, config)
            secretInput.text.clear()
            // 显式保存配置 = 用户要求开始转发，覆盖之前的"暂停"状态。
            RelaySwitch.setEnabled(this, true)
            BackgroundRuntime.start(this)
            KeepAliveWatchdog.enqueuePeriodicWorker(this)
            Thread {
                SmsRelayRuntime.repository(this).resumeAfterCredentialUpdate()
                BackgroundRuntime.requestImmediateUpload(this)
            }.start()
            // 对齐 GKD：若已授予 WRITE_SECURE_SETTINGS，保存配置时自动开启无障碍保活，
            // 无需用户手动进系统设置页——这是"被杀后系统能自动拉回进程"的核心前提。
            if (AccessibilityAutoToggle.canWriteSecureSettings(this) &&
                !AccessibilityKeepAlive.isEnabled(this)
            ) {
                if (AccessibilityAutoToggle.enable(this)) {
                    getSharedPreferences(KEEP_ALIVE_PREFS, MODE_PRIVATE)
                        .edit().putBoolean(KEY_A11Y_WANTED, true).apply()
                }
            }
            Toast.makeText(this, "配置已保存", Toast.LENGTH_SHORT).show()
            refreshStatus()
        } catch (error: IllegalArgumentException) {
            Toast.makeText(this, error.message ?: "配置无效", Toast.LENGTH_LONG).show()
        }
    }

    private fun startQrEnrollment() {
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.CAMERA), CAMERA_REQUEST)
            return
        }
        IntentIntegrator(this)
            .setDesiredBarcodeFormats(IntentIntegrator.QR_CODE)
            .setPrompt("扫描后台生成的设备配置二维码")
            .setBeepEnabled(false)
            .setOrientationLocked(true)
            .initiateScan()
    }

    private fun startQrFromGallery() {
        val permission = Build.VERSION.SDK_INT.let { sdk ->
            if (sdk >= 33) Manifest.permission.READ_MEDIA_IMAGES else Manifest.permission.READ_EXTERNAL_STORAGE
        }
        if (Build.VERSION.SDK_INT < 33 &&
            checkSelfPermission(permission) != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(permission), IMAGE_PICK_REQUEST)
            return
        }
        pickQrImage()
    }

    private fun pickQrImage() {
        val intent = Intent(Intent.ACTION_PICK, MediaStore.Images.Media.EXTERNAL_CONTENT_URI).apply {
            type = "image/*"
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        runCatching { startActivityForResult(intent, IMAGE_PICK_REQUEST) }.onFailure {
            uploadStatus.text = "相册打开失败：${it.message ?: "当前设备不支持"} "
            Toast.makeText(this, "相册打开失败", Toast.LENGTH_LONG).show()
        }
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        if (requestCode == IMAGE_PICK_REQUEST) {
            if (resultCode != RESULT_OK || data?.data == null) {
                Toast.makeText(this, "已取消选择图片", Toast.LENGTH_SHORT).show()
                return
            }
            decodeQrFromUriAsync(data.data!!)
            return
        }
        val result: IntentResult? = IntentIntegrator.parseActivityResult(requestCode, resultCode, data)
        if (result != null) {
            if (!result.contents.isNullOrBlank()) enrollFromQr(result.contents)
            else Toast.makeText(this, "已取消扫码", Toast.LENGTH_SHORT).show()
            return
        }
        super.onActivityResult(requestCode, resultCode, data)
    }

    private fun decodeQrFromUriAsync(uri: Uri) {
        uploadStatus.text = "正在从相册识别二维码…"
        Thread {
            val decoded = runCatching { decodeQrFromUri(uri) }
            runOnUiThread {
                val payload = decoded.getOrNull()
                if (!payload.isNullOrBlank()) {
                    enrollFromQr(payload)
                } else {
                    val reason = decoded.exceptionOrNull()?.message ?: "图片里没有找到二维码"
                    uploadStatus.text = "相册二维码识别失败：$reason"
                    Toast.makeText(this, reason, Toast.LENGTH_LONG).show()
                }
            }
        }.start()
    }

    private fun decodeQrFromUri(uri: Uri): String {
        val bytes = contentResolver.openInputStream(uri)?.use { it.readLimited(MAX_QR_IMAGE_BYTES) }
            ?: throw IllegalStateException("无法读取所选图片")
        if (bytes.isEmpty()) throw IllegalStateException("所选图片为空")
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) throw IllegalStateException("不是有效图片")
        val sample = calculateInSampleSize(bounds.outWidth, bounds.outHeight, MAX_QR_DECODE_SIDE)
        val bitmap = BitmapFactory.decodeByteArray(
            bytes, 0, bytes.size,
            BitmapFactory.Options().apply { inSampleSize = sample },
        ) ?: throw IllegalStateException("图片解码失败")
        return try {
            decodeQrFromBitmap(bitmap)
        } finally {
            bitmap.recycle()
        }
    }

    private fun calculateInSampleSize(width: Int, height: Int, maxSide: Int): Int {
        var sample = 1
        while (width / sample > maxSide || height / sample > maxSide) sample *= 2
        return sample
    }

    private fun decodeQrFromBitmap(bitmap: Bitmap): String {
        val width = bitmap.width
        val height = bitmap.height
        val pixels = IntArray(width * height)
        bitmap.getPixels(pixels, 0, width, 0, 0, width, height)
        val reader = MultiFormatReader().apply {
            setHints(
                mapOf(
                    DecodeHintType.POSSIBLE_FORMATS to listOf(BarcodeFormat.QR_CODE),
                    DecodeHintType.TRY_HARDER to true,
                    DecodeHintType.CHARACTER_SET to "UTF-8",
                ),
            )
        }
        val sources = listOf(
            RGBLuminanceSource(width, height, pixels),
            PlanarYUVLuminanceSource(
                grayscaleBytes(pixels, width, height), width, height, 0, 0, width, height, false,
            ),
        )
        for (source in sources) {
            val attempts = listOf(
                BinaryBitmap(HybridBinarizer(source)),
                runCatching { BinaryBitmap(com.google.zxing.common.GlobalHistogramBinarizer(source)) }.getOrNull(),
            )
            for (attempt in attempts) {
                if (attempt == null) continue
                val text = runCatching { reader.decodeWithState(attempt).text }.getOrNull()
                if (!text.isNullOrBlank()) return text
            }
        }
        throw IllegalStateException("图片里没有找到可用的二维码，请换一张更清晰的截图")
    }

    private fun grayscaleBytes(pixels: IntArray, width: Int, height: Int): ByteArray {
        val out = ByteArray(width * height)
        for (i in pixels.indices) {
            val color = pixels[i]
            val r = (color shr 16) and 0xFF
            val g = (color shr 8) and 0xFF
            val b = color and 0xFF
            out[i] = ((r * 299 + g * 587 + b * 114) / 1000).toByte()
        }
        return out
    }

    private fun InputStream.readLimited(limit: Int): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        val buffer = ByteArray(16 * 1024)
        var total = 0
        while (true) {
            val read = read(buffer)
            if (read < 0) break
            total += read
            if (total > limit) throw IllegalStateException("图片过大（超过 ${limit / 1024 / 1024} MB）")
            out.write(buffer, 0, read)
        }
        return out.toByteArray()
    }

    private fun enrollFromQr(raw: String) {
        lastSubmittedEnrollText = raw.trim()
        showEnrollBanner("正在向平台验证二维码并获取设备配置…", ok = null)
        uploadStatus.text = "正在验证二维码并获取设备配置…"
        Thread {
            val result = runCatching {
                EnrollmentClient().consume(EnrollmentQrPayload.parse(raw))
            }
            runOnUiThread {
                result.onSuccess { enrollment ->
                    configStore.save(enrollment.config)
                    SmsRelayRuntime.updateConfig(this, enrollment.config)
                    baseUrlInput.setText(enrollment.config.baseUrl)
                    deviceIdInput.setText(enrollment.config.deviceId)
                    secretInput.text.clear()
                    RelaySwitch.setEnabled(this, true)
                    BackgroundRuntime.start(this)
                    val msg = "配置导入成功${enrollment.deviceName?.let { "：$it" } ?: ""}（设备 ${enrollment.config.deviceId.take(8)}…）"
                    showEnrollBanner(msg, ok = true)
                    Toast.makeText(
                        this,
                        "配置导入成功${enrollment.deviceName?.let { "：$it" } ?: ""}",
                        Toast.LENGTH_LONG,
                    ).show()
                    refreshStatus()
                }.onFailure { error ->
                    val reason = error.message?.takeIf { it.isNotBlank() } ?: "配置无效"
                    showEnrollBanner("配置导入失败：$reason", ok = false)
                    Toast.makeText(this, reason, Toast.LENGTH_LONG).show()
                }
            }
        }.start()
    }

    private fun showEnrollBanner(text: String, ok: Boolean?) {
        lastEnrollBanner = text
        val color = when (ok) {
            true -> Color.parseColor("#15803D")
            false -> Color.parseColor("#DC2626")
            null -> Color.parseColor("#4B5563")
        }
        enrollResultView?.let {
            it.visibility = View.VISIBLE
            it.setTextColor(color)
            it.text = text
        }
        if (::uploadStatus.isInitialized) uploadStatus.text = text
    }

    private fun refreshStatus() {
        // 权限/保活状态只在二级页创建；首页对应引用为 null 时自动跳过。
        permissionStatus?.text = smsPermissionSummary()
        miuiNotifySmsRowStatus?.text = SmsDeliveryRestriction.summary(this)
        dbFallbackRowStatus?.text = dbObserverSummary()
        optionalPermissionStatus?.text = simMetadataPermissionSummary()
        voicePermRowStatus?.text = quickPermissionController.voiceSummary()
        accessibilityStatus?.text = accessibilityStatusSummary()
        batteryStatus?.text = batterySummaryText()
        notificationStatus?.text = notificationSummaryText()
        intakeModeStatus?.text = smsIntakeModeSummary()
        overlayStatus?.text = overlayPermissionSummary()
        notifListenerRowStatus?.text = notifAccessSummary()
        oneTapGuideStatus?.text = oneTapGuideSummary()
        deviceAdminRowStatus?.text = quickPermissionController.deviceAdminSummary()
        filterRowStatus?.text = ForwardingFilterSettings.summary(this)
        for ((view, provider) in rcsDynamicViews.toList()) {
            runCatching { view.text = provider() }
        }
        val configured = SmsRelayRuntime.config(this) != null
        val relayEnabled = RelaySwitch.isEnabled(this)
        relaySwitch?.let { toggle -> if (toggle.isChecked != relayEnabled) toggle.isChecked = relayEnabled }
        val voiceEnabled = voiceStore.isLocalEnabled()
        voiceSwitch?.let { toggle -> if (toggle.isChecked != voiceEnabled) toggle.isChecked = voiceEnabled }
        serviceSubtitleView?.text = when {
            !configured -> "尚未配置平台连接信息，请在下方保存"
            !relayEnabled -> "转发已暂停（点右侧开关恢复）"
            SmsIntakeMode.isNotificationMode(this) -> "后台服务运行中 · 免短信权限模式（通知直收）"
            else -> "后台服务运行中 · 短信实时转发"
        }
        val answerGranted = isGranted(Manifest.permission.ANSWER_PHONE_CALLS)
        val audioGranted = isGranted(audioReadPermission())
        val readCallLogGranted = isGranted(Manifest.permission.READ_CALL_LOG)
        val recordAudioGranted = isGranted(Manifest.permission.RECORD_AUDIO)
        if (::voiceStatusView.isInitialized) voiceStatusView.text = buildString {
            append("自动接听权限：").append(if (answerGranted) "已授予" else "未授予")
            append(" · 录音读取权限：").append(if (audioGranted) "已授予" else "未授予")
            append(" · 通话记录读取权限：").append(if (readCallLogGranted) "已授予" else "未授予")
            append(" · 麦克风录音权限：").append(if (recordAudioGranted) "已授予" else "未授予")
            append("\n语音状态：").append(voiceStore.lastVoiceStatus())
        }
        val lastResult = SmsRelayStatusStore(this).lastResult()
        if (::uploadStatus.isInitialized) uploadStatus.text = buildString {
            append(if (configured) "上报配置：已保存" else "上报配置：未完成")
            append("\n后台服务：")
                .append(
                    when {
                        !configured -> "保存配置后启动"
                        !relayEnabled -> "已暂停（点上方开关或通知栏磁贴恢复）"
                        else -> "已启动，通知栏常驻"
                    },
                )
            append("\n电池优化：")
                .append(if (BackgroundRuntime.isIgnoringBatteryOptimizations(this@MainActivity)) "已关闭" else "仍受系统优化限制（到「权限与设置」去关闭）")
            append("\n后台限制：")
                .append(if (BackgroundRuntime.isIgnoringBatteryOptimizations(this@MainActivity)) "已不受限" else "建议设为不受限制（到「权限与设置」设置）")
            if (BackgroundRuntime.needsNotificationPermission(Build.VERSION.SDK_INT)) {
                append("\n后台通知：")
                    .append(if (BackgroundRuntime.hasNotificationPermission(this@MainActivity)) "已允许" else "未允许")
            }
            if (SmsDeliveryRestriction.isMiuiRom(this@MainActivity)) {
                val miuiOk = SmsDeliveryRestriction.isMiuiNotificationSmsAllowed(this@MainActivity)
                if (!miuiOk) {
                    append("\n小米通知类短信：未允许（服务号短信被系统拦截，点「权限与设置」开启）")
                } else {
                    append("\n小米通知类短信：已允许")
                }
            }
            if (!SmsIntakeMode.isNotificationMode(this@MainActivity)) {
                val dbErr = SmsInboxObserverController.lastPollError(this@MainActivity)
                append("\n数据库补漏：")
                if (!isGranted(Manifest.permission.READ_SMS)) {
                    append("待授予读取短信权限")
                } else if (SmsInboxObserverController.isRegistered()) {
                    append(if (dbErr.isNullOrBlank()) "监听运行中" else "注意：$dbErr")
                } else {
                    append("未启动（前台服务启动后自动运行）")
                }
            }
            append("\n5G/RCS 兜底：").append(shortRcsHomeSummary())
            if (lastResult != null) append("\n最近上报：").append(lastResult)
            lastEnrollBanner?.let { banner ->
                if (banner.startsWith("配置导入失败")) append("\n").append(banner)
            }
        }
    }

    private fun registerRcsView(view: TextView?, provider: () -> String) {
        if (view != null) rcsDynamicViews.add(view to provider)
    }

    private fun switchSettingWithSubtitle(
        container: LinearLayout,
        title: String,
        initial: Boolean,
        subtitleProvider: () -> String,
        onChanged: (Boolean) -> Unit,
    ) {
        lateinit var toggle: PillSwitch
        val (row, sub) = settingRow(
            title,
            subtitleProvider(),
            PillSwitch(this).apply {
                styleSwitch(this)
                isChecked = initial
                setOnCheckedChangeListener { _, checked -> onChanged(checked) }
                toggle = this
            },
        ) { toggle.isChecked = !toggle.isChecked }
        registerRcsView(sub, subtitleProvider)
        container.addView(row)
    }

    private fun buildRcsSettingsSection(container: LinearLayout) {
        container.addView(sectionHeader("5G 消息 / RCS 与验证码保护"))
        container.addView(
        sectionHint(
            if (SmsIntakeMode.isNotificationMode(this)) {
                "当前处于「免短信权限模式」：仅由下方通知使用权监听系统短信 App 直收，短信广播与短信库监听已自动停用，绝不双发。"
            } else {
                "推荐极速模式：短信广播毫秒直发 + 缺卡槽自动读库补齐（卡槽与绑定手机号准确）。通知兜底默认关闭，避免双发与延迟；短信权限被锁死时可切换到「免短信权限模式」。"
            },
        ),
        )
        switchSettingWithSubtitle(
            container,
            "5G 消息 / RCS 通知兜底",
            RcsFallbackSettings.isNotifEnabled(this),
            ::notifFallbackSummary,
        ) { checked ->
            RcsFallbackSettings.setNotifEnabled(this, checked)
            if (checked && !RcsEnvironmentProbe.isNotificationAccessGranted(this)) {
                openQuickPermissionDialog(PermissionQuickSpec.PERM_NOTIF_ACCESS)
            }
            refreshStatus()
        }
        val (accessRow, accessSub) = settingRow(
            "通知使用权（系统授权）",
            notifAccessSummary(),
            chevronView(),
        ) {
            openQuickPermissionDialog(PermissionQuickSpec.PERM_NOTIF_ACCESS)
        }
        registerRcsView(accessSub, ::notifAccessSummary)
        container.addView(accessRow)

        switchSettingWithSubtitle(
            container,
            "转发后清除通知栏原通知",
            RcsFallbackSettings.isClearNotifAfterForward(this),
            { if (RcsFallbackSettings.isClearNotifAfterForward(this)) "已开启：短信通知直收上报后自动划掉原通知（需通知使用权）" else "已关闭（默认保留系统短信通知）" },
        ) { checked ->
            RcsFallbackSettings.setClearNotifAfterForward(this, checked)
            refreshStatus()
        }

        switchSettingWithSubtitle(
            container,
            "短信库新增监听兜底",
            RcsFallbackSettings.isDbObserverEnabled(this),
            ::dbObserverSummary,
        ) { checked ->
            RcsFallbackSettings.setDbObserverEnabled(this, checked)
            if (checked && !isGranted(Manifest.permission.READ_SMS)) {
                requestMissingPermissions(arrayOf(Manifest.permission.READ_SMS), READ_SMS_REQUEST)
            } else {
                SmsInboxObserverController.refresh(this)
            }
            refreshStatus()
        }

        val (romRow, romSub) = settingRow(
            "本机 5G 消息 / 验证码保护检测",
            romRcsDetectionSummary(),
            chevronView(),
        ) {
            RcsEnvironmentProbe.openRcsSettings(this)
        }
        registerRcsView(romSub, ::romRcsDetectionSummary)
        container.addView(romRow)

        val (sensitiveRow, sensitiveSub) = settingRow(
            "敏感通知正文读取（Android 15）",
            sensitiveNotifSummary(),
            chevronView(),
        ) { showSensitiveNotificationDialog() }
        registerRcsView(sensitiveSub, ::sensitiveNotifSummary)
        container.addView(sensitiveRow)

        val (statsRow, statsSub) = settingRow(
            "兜底捕获与去重统计",
            rcsStatsSummary(),
            chevronView(),
        ) { showRcsStatsDialog() }
        registerRcsView(statsSub, ::rcsStatsSummary)
        container.addView(statsRow)

        val (customRow, customSub) = settingRow(
            "自定义监听包名（可选）",
            customPkgSummary(),
            chevronView(),
        ) { showCustomPackagesDialog() }
        registerRcsView(customSub, ::customPkgSummary)
        container.addView(customRow)
        container.addView(
            sectionHint("微信/支付宝等普通应用即使声明短信权限也不会监听；只监听默认短信应用、短信编写应用及已识别的厂商 5G 消息包。"),
        )
    }

    private fun notifFallbackSummary(): String {
        if (SmsIntakeMode.isNotificationMode(this)) {
            return when {
                !RcsEnvironmentProbe.isNotificationAccessGranted(this) ->
                    "免短信权限模式运行中：待授予「通知使用权」后即可收信"
                RcsNotificationListenerService.listenerConnected ->
                    "免短信权限模式运行中：通知直收已连接（0 延迟立即上报，广播已停用）"
                else -> "免短信权限模式已授权：等待系统绑定监听服务（稍后自动连接）"
            }
        }
        if (!RcsFallbackSettings.isNotifEnabled(this)) {
            return "已关闭（推荐）：普通短信走极速广播 + 短信库补漏，卡槽与绑定手机号准确"
        }
        return when {
            !RcsEnvironmentProbe.isNotificationAccessGranted(this) ->
                "开关已开，待授予下方「通知使用权」（仅建议纯 RCS 不走广播场景使用）"
            RcsNotificationListenerService.listenerConnected ->
                "运行中：通知补漏已连接（比广播慢数秒；双卡未带 sub_id 时不猜卡槽）"
            else ->
                "已授权通知使用权，等待系统绑定监听服务（开关一次开关或稍等即可）"
        }
    }

    private fun notifAccessSummary(): String =
        when {
            !RcsEnvironmentProbe.isNotificationAccessGranted(this) ->
                "未授予 · 点按管理系统通知使用权"
            RcsNotificationListenerService.listenerConnected ->
                "已授予 · 通知监听服务已连接（运行正常）"
            SmsIntakeMode.isNotificationMode(this) || RcsFallbackSettings.isNotifEnabled(this) ->
                "已授予但监听服务未连接（点按快捷重连/检查）"
            else ->
                "已授予（当前通知直收未启用，开启模式三后生效）"
        }

    private fun dbObserverSummary(): String {
        if (SmsIntakeMode.isNotificationMode(this)) return "免短信权限模式下停用（由通知直收独立处理）"
        if (!RcsFallbackSettings.isDbObserverEnabled(this)) return "已手动关闭（点按开启）"
        if (!isGranted(Manifest.permission.READ_SMS)) return "未开启：缺少「读取短信 READ_SMS」权限，点按授予"
        return if (SmsInboxObserverController.isRegistered()) {
            val err = SmsInboxObserverController.lastPollError(this)
            if (!err.isNullOrBlank() && err.isNotBlank()) {
                "运行中 · 注意：$err"
            } else {
                "运行中：监听 content://sms 实时变更（广播被拦截时 0.35~5 秒补抓）"
            }
        } else {
            "已开启，服务启动或授权后自动注册"
        }
    }

    private fun showDbFallbackDialog() {
        val enabled = RcsFallbackSettings.isDbObserverEnabled(this)
        val readGranted = isGranted(Manifest.permission.READ_SMS)
        val err = SmsInboxObserverController.lastPollError(this)
        ModernDialog(this, "数据库补漏兜底", "防广播被 ROM 拦截的第二重保障").apply {
            addText(
                "原理：监听系统短信数据库 content://sms 父 URI 变更。部分机型（如小米未开「通知类短信」、Verizon 运营商通道、部分运营商定制机）会拦截新短信广播，但短信仍会写入短信库，此时由数据库补漏通道在毫秒~秒级补抓上报。\n\n" +
                    "防重：与广播通道共享跨通道去重 + 精确消息指纹去重，广播已发过的短信不会重复上报；已重启进程也不会补发历史短信（仅补近 10 分钟内漏掉的）。\n\n" +
                    "当前状态：${dbObserverSummary()}" +
                    (if (!err.isNullOrBlank()) "\n最近检查提示：$err" else ""),
                13.5f,
            )
            if (!readGranted) {
                addButton("授予「读取短信」权限", ModernDialog.Action.PRIMARY) {
                    quickPermissionController.open(PermissionQuickSpec.PERM_DB_FALLBACK)
                }
            }
            addButton(if (enabled) "关闭数据库补漏" else "开启数据库补漏", if (enabled) ModernDialog.Action.SECONDARY else ModernDialog.Action.PRIMARY) {
                RcsFallbackSettings.setDbObserverEnabled(this@MainActivity, !enabled)
                SmsInboxObserverController.refresh(this@MainActivity)
                refreshStatus()
            }
            if (SmsDeliveryRestriction.isMiuiRom(this@MainActivity)) {
                addButton("检查 MIUI「通知类短信」开关", ModernDialog.Action.SECONDARY) {
                    quickPermissionController.open(PermissionQuickSpec.PERM_MIUI_NOTIFY_SMS)
                }
            }
            addButton("关闭", ModernDialog.Action.SUBTLE) {}
        }.show()
    }

    private fun romRcsDetectionSummary(): String {
        val observations = RcsEnvironmentProbe.probeSettings(this)
        val warnings = RcsEnvironmentProbe.riskWarnings(observations)
        val defaultPkg = RcsEnvironmentProbe.defaultSmsPackage(this) ?: "未识别"
        return if (warnings.isNotEmpty()) {
            "注意：" + warnings.first() + "（默认信息应用：$defaultPkg；点按直达短信/5G消息设置）"
        } else {
            val rcsStates = observations.filter { it.rule.kind == RcsMessageCore.SettingKind.RCS_CHANNEL }
            val stateText = if (rcsStates.isEmpty()) {
                "本机未暴露可读 RCS 开关"
            } else {
                rcsStates.joinToString("，") { "${it.rule.label}已关闭" }
            }
            "$stateText · 默认信息应用：$defaultPkg（点按打开短信设置核对）"
        }
    }

    private fun shortRcsHomeSummary(): String {
        val warnings = RcsEnvironmentProbe.riskWarnings(RcsEnvironmentProbe.probeSettings(this))
        if (warnings.isNotEmpty()) return "发现 ${warnings.size} 项风险（到「权限与设置」查看）"
        if (!RcsFallbackSettings.isNotifEnabled(this)) return "通知兜底已关"
        if (!RcsEnvironmentProbe.isNotificationAccessGranted(this)) return "待授予通知使用权"
        val sensitive = RcsEnvironmentProbe.isSensitiveNotificationContentAllowed(this)
        return if (sensitive == false) "通知兜底已开，敏感通知未授权" else "通知兜底已就绪"
    }

    private fun sensitiveNotifSummary(): String {
        val allowed = RcsEnvironmentProbe.isSensitiveNotificationContentAllowed(this)
        return when (allowed) {
            null -> "当前 Android 版本无需此授权（仅 Android 15+ 需要）"
            true -> "已允许读取敏感通知正文（ADB appops 已生效）"
            false -> "未允许（系统默认拒绝，通知里的验证码可能被隐藏；点按查看一键授权方法）"
        }
    }

    private fun rcsStatsSummary(): String {
        val s = RcsFallbackSettings.stats(this)
        return "通知兜底 ${s.notifForwarded} · 库补漏 ${s.dbForwarded} · 去重 ${s.dedupSkipped} · 历史拦截 ${s.historySkipped} · 打码 ${s.redactedSkipped}"
    }

    private fun customPkgSummary(): String {
        val pkgs = RcsFallbackSettings.parsedCustomPackages(this)
        return if (pkgs.isEmpty()) {
            "未添加（默认已动态包含本机默认短信应用与常见厂商包，点按可补充小众 5G 消息应用）"
        } else {
            "已添加 ${pkgs.size} 个包名：${pkgs.joinToString(", ").take(80)}"
        }
    }

    private fun showSensitiveNotificationDialog() {
        val cmd = RcsEnvironmentProbe.sensitiveAdbCommand(this)
        val stateText = when (val allowed = RcsEnvironmentProbe.isSensitiveNotificationContentAllowed(this)) {
            null -> "当前系统无需此项（Android 15 以下不存在该 AppOps）"
            true -> "已允许（allow）"
            false -> "未允许（默认拒绝 / ignore）"
        }
        ModernDialog(this, "Android 15 敏感通知正文授权").apply {
            addText(
                "Android 15 默认对第三方通知监听隐藏敏感正文，只开「通知使用权」也可能拿到空内容或打码验证码。\n\n" +
                    "当前状态：$stateText\n\n方法一（推荐）：手机连电脑并开启 USB 调试，执行一次：\n$cmd\n\n方法二：关闭系统「增强型通知」。",
            )
            addButtons(
                listOf(
                    ModernDialog.Action("复制 ADB 命令", ModernDialog.Action.PRIMARY) {
                        copyTextToClipboard("ADB命令", cmd)
                        Toast.makeText(this@MainActivity, "ADB 命令已复制", Toast.LENGTH_SHORT).show()
                    },
                    ModernDialog.Action("打开系统通知设置", ModernDialog.Action.SECONDARY) {
                        RcsEnvironmentProbe.openSystemEnhancedNotificationSettings(this@MainActivity)
                    },
                ),
            )
            addButton("关闭", ModernDialog.Action.SUBTLE) {}
        }.show()
    }

    private fun showRcsStatsDialog() {
        val st = RcsFallbackSettings.stats(this)
        val lastText = if (st.lastCaptureAt > 0L) {
            val channelName = if (st.lastCaptureChannel == "db") "短信库监听" else "通知监听兜底"
            "最近一次兜底入队：$channelName（${java.text.SimpleDateFormat("MM-dd HH:mm:ss", java.util.Locale.getDefault()).format(java.util.Date(st.lastCaptureAt))}）"
        } else {
            "最近一次兜底入队：暂无"
        }
        ModernDialog(this, "5G / 兜底通道统计").apply {
            addText(
                "通知兜底入队：${st.notifForwarded}\n" +
                    "短信库监听补漏：${st.dbForwarded}\n" +
                    "跨通道去重跳过：${st.dedupSkipped}\n" +
                    "系统打码/隐藏拦截：${st.redactedSkipped}\n\n$lastText\n\n" +
                    "已拦截历史通知回放：${st.historySkipped}\n\n" +
                    "提示：打码拦截增长说明通知正文被系统打星或隐藏，请授权敏感通知正文或关闭验证码安全保护。",
            )
            addButtons(
                listOf(
                    ModernDialog.Action("关闭", ModernDialog.Action.SUBTLE) {},
                    ModernDialog.Action("重置计数", ModernDialog.Action.PRIMARY) {
                        RcsFallbackSettings.resetStats(this@MainActivity)
                        refreshStatus()
                    },
                ),
            )
        }.show()
    }

    private fun showCustomPackagesDialog() {
        ModernDialog(this, "自定义监听包名", "只建议添加确定属于短信/5G消息客户端的应用包名").apply {
            bodyHeightRatio(0.34f)
            addText("填错包名可能把该 App 的普通通知当短信上报；多个包名用逗号或换行分隔。", 13f)
            val edit = addMultilineInput(
                RcsFallbackSettings.customPackages(this@MainActivity),
                "例如 com.android.mms, com.miui.mms",
            )
            addButtons(
                listOf(
                    ModernDialog.Action("取消", ModernDialog.Action.SUBTLE) {},
                    ModernDialog.Action("保存", ModernDialog.Action.PRIMARY) {
                        RcsFallbackSettings.setCustomPackages(this@MainActivity, edit.text?.toString().orEmpty())
                        RcsEnvironmentProbe.invalidatePackageCache()
                        refreshStatus()
                        Toast.makeText(this@MainActivity, "已保存监听包名配置", Toast.LENGTH_SHORT).show()
                    },
                ),
            )
        }.show()
    }

    private fun copyTextToClipboard(label: String, text: String) {
        runCatching {
            val clipboard = getSystemService(android.content.ClipboardManager::class.java)
            clipboard?.setPrimaryClip(android.content.ClipData.newPlainText(label, text))
        }
    }

    /** 主界面"暂停/恢复转发"：与通知栏磁贴共用同一个持久开关。 */
    private fun toggleRelaySwitch() {
        val enable = !RelaySwitch.isEnabled(this)
        RelaySwitch.setEnabled(this, enable)
        if (enable) {
            BackgroundRuntime.start(this)
            KeepAliveWatchdog.enqueuePeriodicWorker(this)
            SmsRelayUploadRunner.trigger(this)
        } else {
            BackgroundRuntime.stop(this)
            KeepAliveWatchdog.cancel(this)
        }
        RelayTileService.requestSync(this)
        refreshStatus()
    }

    private fun optionalPhoneMetadataPermissions(): Array<String> = buildList {
        add(Manifest.permission.READ_PHONE_STATE)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            add(Manifest.permission.READ_PHONE_NUMBERS)
        }
    }.toTypedArray()

    /** Unified rationale dialog (same UX as SMSHelper): explain use case first, then go. */
    private fun showPermissionExplainDialog(
        title: String,
        message: String,
        confirmLabel: String = "去开启",
        negativeLabel: String = "取消",
        extraActionLabel: String? = null,
        onExtraAction: (() -> Unit)? = null,
        onConfirm: () -> Unit,
    ) {
        ModernDialog(this, title).apply {
            addText(message)
            val actions = ArrayList<ModernDialog.Action>()
            if (extraActionLabel != null && onExtraAction != null) {
                actions.add(ModernDialog.Action(extraActionLabel, ModernDialog.Action.SECONDARY) { onExtraAction() })
            }
            actions.add(ModernDialog.Action(negativeLabel, ModernDialog.Action.SUBTLE) {})
            actions.add(ModernDialog.Action(confirmLabel, ModernDialog.Action.PRIMARY) { onConfirm() })
            addButtons(actions)
        }.show()
    }

    /** Missing runtime permissions filtered to those declared & applicable on this OS version. */
    private fun missingAllRuntimePermissions(): Array<String> {
        val declared = runCatching {
            val info = packageManager.getPackageInfo(packageName, PackageManager.GET_PERMISSIONS)
            info.requestedPermissions?.toSet().orEmpty()
        }.getOrDefault(emptySet())
        return buildList {
            addAll(smsPermissions())
            addAll(optionalPhoneMetadataPermissions())
            add(Manifest.permission.READ_CALL_LOG)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                add(Manifest.permission.ANSWER_PHONE_CALLS)
            }
            add(Manifest.permission.RECORD_AUDIO)
            add(audioReadPermission())
            if (BackgroundRuntime.needsNotificationPermission(Build.VERSION.SDK_INT)) {
                add(Manifest.permission.POST_NOTIFICATIONS)
            }
        }.distinct().filter { it in declared && !isGranted(it) }.toTypedArray()
    }

    private fun missingCoreRuntimePermissions(): List<String> = listOfNotNull(
        Manifest.permission.RECEIVE_SMS.takeIf { !isGranted(it) }?.let { "短信权限" },
        Manifest.permission.READ_PHONE_STATE.takeIf { !isGranted(it) }?.let { "SIM 号码权限" },
        Manifest.permission.POST_NOTIFICATIONS.takeIf {
            BackgroundRuntime.needsNotificationPermission(Build.VERSION.SDK_INT) && !isGranted(it)
        }?.let { "后台通知" },
        Manifest.permission.ANSWER_PHONE_CALLS.takeIf {
            voiceStore.isLocalEnabled() && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !isGranted(it)
        }?.let { "语音接听权限" },
    )

    private fun oneTapGuideSummary(): String {
        val missing = missingCoreRuntimePermissions()
        val extras = buildList {
            if (!AccessibilityKeepAlive.isEnabled(this@MainActivity)) add("无障碍保活")
            if (!BackgroundRuntime.isIgnoringBatteryOptimizations(this@MainActivity)) add("电池白名单")
            if (SmsIntakeMode.isNotificationMode(this@MainActivity) && !RcsEnvironmentProbe.isNotificationAccessGranted(this@MainActivity)) {
                add("通知使用权")
            }
        }
        return when {
            missing.isEmpty() && extras.isEmpty() -> "运行权限与后台白名单均已就绪"
            missing.isNotEmpty() -> "待开启：" + (missing + extras).take(4).joinToString("、")
            else -> "权限已就绪，建议开启：" + extras.joinToString("、")
        }
    }

    private fun allRuntimePermissionsForBatch(): Array<String> = buildList {
        // Order matters on ColorOS/MIUI merged permission dialogs: core SMS/phone first,
        // then voice/call-log/media so non-core items don't crowd out SMS on small screens.
        addAll(smsPermissions())
        addAll(optionalPhoneMetadataPermissions())
        if (BackgroundRuntime.needsNotificationPermission(Build.VERSION.SDK_INT)) {
            add(Manifest.permission.POST_NOTIFICATIONS)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            add(Manifest.permission.ANSWER_PHONE_CALLS)
        }
        add(Manifest.permission.READ_CALL_LOG)
        add(Manifest.permission.RECORD_AUDIO)
        add(audioReadPermission())
    }.distinct().toTypedArray()

    private fun showOneTapPermissionGuideDialog() {
        val entries = buildQuickChecklistEntries()
        ModernDialog(this, "一键权限引导", "直接调系统授权框或直达开启页；仅在系统拦截/拒绝时弹处理方案").apply {
            addText(
                PermissionQuickSpec.checklistSummary(entries) + "\n\n" +
                    "· 一键批量申请：按权限组分批连续弹系统授权框（短信/电话/录音/通知/音频），点「允许」后自动弹下一项，最后直达后台运行确认页。\n" +
                    "· 逐项快捷弹窗：查看每一项真实启用状态，点哪项直接弹哪项的系统授权框或系统开启页。",
                13.5f,
            )
            addButtons(
                listOf(
                    ModernDialog.Action("一键批量申请（连续弹系统授权框）", ModernDialog.Action.PRIMARY) {
                        runOneTapPermissionFlow()
                    },
                    ModernDialog.Action("逐项快捷弹窗开启（核对真实状态）", ModernDialog.Action.SECONDARY) {
                        showPermissionChecklistDialog()
                    },
                    ModernDialog.Action("Root / ADB 受限授权", ModernDialog.Action.SECONDARY) {
                        showRestrictedPermissionDialog(missingAllRuntimePermissions().ifEmpty { smsPermissions() })
                    },
                    ModernDialog.Action("关闭", ModernDialog.Action.SUBTLE) {},
                ),
                singleColumn = true,
            )
        }.show()
    }

    private fun buildQuickChecklistEntries(): List<PermissionQuickSpec.ChecklistEntry> {
        val smsOk = isGranted(Manifest.permission.RECEIVE_SMS) && isGranted(Manifest.permission.READ_SMS)
        val miuiNotifyOk = SmsDeliveryRestriction.isMiuiNotificationSmsAllowed(this)
        val dbEnabled = RcsFallbackSettings.isDbObserverEnabled(this) &&
            isGranted(Manifest.permission.READ_SMS)
        val simPermsGranted = optionalPhoneMetadataPermissions().all { isGranted(it) }
        val simPrivacyBlocked = SmsDeliveryRestriction.isSimReadBlockedByPrivacy(this)
        val simOk = simPermsGranted && !simPrivacyBlocked
        val notifOk = !BackgroundRuntime.needsNotificationPermission(Build.VERSION.SDK_INT) ||
            BackgroundRuntime.hasNotificationPermission(this)
        val batteryOk = BackgroundRuntime.isIgnoringBatteryOptimizations(this)
        val nlGranted = RcsEnvironmentProbe.isNotificationAccessGranted(this)
        val a11yOk = AccessibilityKeepAlive.isEnabled(this)
        val overlayOk = Build.VERSION.SDK_INT < Build.VERSION_CODES.M || Settings.canDrawOverlays(this)
        val voiceOk = voiceCallPermissions().all { isGranted(it) }
        val imagePerm = if (Build.VERSION.SDK_INT >= 33) Manifest.permission.READ_MEDIA_IMAGES else Manifest.permission.READ_EXTERNAL_STORAGE
        val items = ArrayList<PermissionQuickSpec.ChecklistEntry>()
        items.add(
            PermissionQuickSpec.ChecklistEntry(
                PermissionQuickSpec.PERM_SMS, "短信权限", smsOk,
                if (smsOk) "已开启" else "未开启" + (if (SmsIntakeMode.isNotificationMode(this)) "（模式三可不依赖）" else ""),
                optional = SmsIntakeMode.isNotificationMode(this),
            ),
        )
        if (SmsDeliveryRestriction.isMiuiRom(this)) {
            items.add(
                PermissionQuickSpec.ChecklistEntry(
                    PermissionQuickSpec.PERM_MIUI_NOTIFY_SMS,
                    "MIUI 通知类短信权限",
                    miuiNotifyOk,
                    if (miuiNotifyOk) "已允许（服务号短信畅通）" else "未允许（小米漏信关键开关）",
                    optional = SmsIntakeMode.isNotificationMode(this),
                ),
            )
        }
        items.add(
            PermissionQuickSpec.ChecklistEntry(
                PermissionQuickSpec.PERM_DB_FALLBACK,
                "数据库补漏兜底",
                dbEnabled,
                when {
                    SmsIntakeMode.isNotificationMode(this) -> "免短信权限模式下不参与"
                    !isGranted(Manifest.permission.READ_SMS) -> "缺少「读取短信」权限"
                    SmsInboxObserverController.isRegistered() -> "已开启 · 监听运行中"
                    dbEnabled -> "已开启 · 待服务启动"
                    else -> "已关闭（点按开启）"
                },
                optional = true,
            ),
        )
        items.add(
            PermissionQuickSpec.ChecklistEntry(
                PermissionQuickSpec.PERM_NOTIF_ACCESS, "通知使用权（模式三）", nlGranted,
                when {
                    !nlGranted -> "未开启"
                    RcsNotificationListenerService.listenerConnected -> "已开启 · 已连接"
                    else -> "已授权 · 待连接"
                },
                optional = !SmsIntakeMode.isNotificationMode(this),
            ),
        )
        items.add(
            PermissionQuickSpec.ChecklistEntry(
                PermissionQuickSpec.PERM_BATTERY, "后台运行（忽略电池优化）", batteryOk,
                if (batteryOk) "已开启（不受限）" else "未开启",
            ),
        )
        items.add(
            PermissionQuickSpec.ChecklistEntry(
                PermissionQuickSpec.PERM_SIM, "电话 / SIM 号码权限", simOk,
                when {
                    simOk -> "已开启"
                    simPrivacyBlocked -> "被 MIUI 隐私保护拦截（点按开启）"
                    else -> "未开启（影响双卡自动识别）"
                },
            ),
        )
        items.add(
            PermissionQuickSpec.ChecklistEntry(
                PermissionQuickSpec.PERM_NOTIF_POST, "后台通知权限", notifOk,
                if (notifOk) "已允许" else "未允许",
            ),
        )
        items.add(
            PermissionQuickSpec.ChecklistEntry(
                PermissionQuickSpec.PERM_AUTOSTART, "省电策略 / 自启动", false, "点按按机型引导开启", optional = true,
            ),
        )
        items.add(
            PermissionQuickSpec.ChecklistEntry(
                PermissionQuickSpec.PERM_ACCESSIBILITY, "无障碍保活", a11yOk,
                if (a11yOk) "已开启（已生效）" else "未开启（可选保活）", optional = true,
            ),
        )
        items.add(
            PermissionQuickSpec.ChecklistEntry(
                PermissionQuickSpec.PERM_OVERLAY, "悬浮窗权限", overlayOk,
                if (overlayOk) "已允许" else "未允许（可选）", optional = true,
            ),
        )
        items.add(
            PermissionQuickSpec.ChecklistEntry(
                PermissionQuickSpec.PERM_VOICE_GROUP, "语音接听与录音权限", voiceOk,
                if (voiceOk) "已开启" else "未开全（语音验证码用）", optional = true,
            ),
        )
        items.add(
            PermissionQuickSpec.ChecklistEntry(
                PermissionQuickSpec.PERM_IMAGES, "相册图片读取权限", isGranted(imagePerm),
                if (isGranted(imagePerm)) "已允许" else "未允许（相册扫码用）", optional = true,
            ),
        )
        items.add(
            PermissionQuickSpec.ChecklistEntry(
                PermissionQuickSpec.PERM_DEVICE_ADMIN, "设备管理器保活", quickPermissionController.isDeviceAdminActive(),
                if (quickPermissionController.isDeviceAdminActive()) "已激活" else "未激活（可选增强保活）", optional = true,
            ),
        )
        return items
    }

    private fun showForwardingFilterDialog() {
        val onlyCode = ForwardingFilterSettings.isOnlyCodeSmsEnabled(this)
        val skipMarketing = ForwardingFilterSettings.isSkipMarketingEnabled(this)
        val initialIndex = when {
            onlyCode -> 2
            skipMarketing -> 1
            else -> 0
        }
        val m = ModernDialog(this, "可选短信过滤（默认关闭）", "默认全量转发最稳，避免脚本漏取码")
        m.addText(
            "风险说明：短信推送到平台后由脚本读取验证码。如果开启过滤，非验证码短信不会推送到中转平台，若平台业务下发的是非标准格式验证码或普通通知类取码短信，将会漏信！\n" +
                "只有明确只需要标准「验证码」短信时才建议开启。",
            13.5f,
            "#B45309",
        )
        val pick = m.addSelectableChoices(
            listOf(
                "全量转发（默认，过滤关闭）" to "所有短信 100% 实时推送到平台，绝不漏信。",
                "仅跳过营销短信（保留验证码）" to "拦截含「退订/TD」等营销词且不含「验证码/校验码/OTP/code」字样的短信。",
                "只转发验证码短信（最严）" to "只推送正文包含验证码/校验码/OTP/code 等关键词的短信，其余普通短信不上报。",
            ),
            initialIndex,
        )
        m.addButtons(
            listOf(
                ModernDialog.Action("取消", ModernDialog.Action.SUBTLE) {},
                ModernDialog.Action("保存设置", ModernDialog.Action.PRIMARY) {
                    when (pick()) {
                        1 -> {
                            ForwardingFilterSettings.setOnlyCodeSmsEnabled(this@MainActivity, false)
                            ForwardingFilterSettings.setSkipMarketingEnabled(this@MainActivity, true)
                        }
                        2 -> {
                            ForwardingFilterSettings.setOnlyCodeSmsEnabled(this@MainActivity, true)
                            ForwardingFilterSettings.setSkipMarketingEnabled(this@MainActivity, false)
                        }
                        else -> {
                            ForwardingFilterSettings.setOnlyCodeSmsEnabled(this@MainActivity, false)
                            ForwardingFilterSettings.setSkipMarketingEnabled(this@MainActivity, false)
                        }
                    }
                    Toast.makeText(
                        this@MainActivity,
                        ForwardingFilterSettings.summary(this@MainActivity),
                        Toast.LENGTH_SHORT,
                    ).show()
                    refreshStatus()
                },
            ),
        )
        m.show()
    }

    private fun showPermissionChecklistDialog() {
        val entries = buildQuickChecklistEntries()
        val dialog = ModernDialog(this, "逐项权限快捷开启", "点任意一项 → 直接弹系统授权框或直达系统开启页")
        for (entry in entries) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(12), dp(12), dp(12), dp(12))
                background = roundedBg(if (entry.granted) "#F2F8F3" else "#F8FAFF", if (entry.granted) "#C8E6CC" else "#DCE5F7", 14)
                val nameView = TextView(this@MainActivity).apply {
                    text = entry.label
                    textSize = 14.5f
                    setTypeface(null, Typeface.BOLD)
                    setTextColor(Color.parseColor("#111318"))
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                }
                val stateView = TextView(this@MainActivity).apply {
                    text = entry.stateText + "  ›"
                    textSize = 12.5f
                    setTextColor(Color.parseColor(if (entry.granted) "#15803D" else "#0B57D0"))
                }
                addView(nameView)
                addView(stateView)
                applyRipple(this)
                setOnClickListener {
                    dialog.dialog.dismiss()
                    openQuickPermissionDialog(entry.id)
                }
            }
            dialog.addView(row)
        }
        dialog.addButton("一键批量申请全部运行时权限", ModernDialog.Action.PRIMARY) {
            runOneTapPermissionFlow()
        }
        dialog.show()
    }

    private fun showSmsPermissionGuideDialog() {
        val receiveGranted = isGranted(Manifest.permission.RECEIVE_SMS)
        val readGranted = isGranted(Manifest.permission.READ_SMS)
        ModernDialog(this, "短信权限说明").apply {
            addText(
                "1. 接收短信（RECEIVE_SMS）：新短信毫秒级直发\n" +
                    "2. 读取短信（READ_SMS）：广播缺卡槽时自动补卡槽、远程查最近短信\n\n" +
                    "当前状态：接收 ${if (receiveGranted) "已授予" else "未授予"} · 读取 ${if (readGranted) "已授予" else "未授予"}\n\n" +
                    "若不想给短信权限（如小米澎湃锁死权限），可改用「免短信权限模式」。",
            )
            addButtons(
                listOf(
                    ModernDialog.Action("免短信权限模式", ModernDialog.Action.SECONDARY) { showSmsIntakeModeDialog() },
                    ModernDialog.Action("去开启", ModernDialog.Action.PRIMARY) {
                        requestMissingPermissions(smsPermissions(), RECEIVE_SMS_REQUEST)
                    },
                ),
            )
        }.show()
    }

    private fun smsIntakeModeSummary(): String {
        val mode = SmsIntakeMode.current(this)
        return when (mode) {
            SmsIntakeMode.MODE_NOTIFICATION -> buildString {
                append("当前：免短信权限模式（通知直收，无需短信权限）")
                append("\n通知使用权：")
                append(if (RcsEnvironmentProbe.isNotificationAccessGranted(this@MainActivity)) "已开启" else "未开启，点按设置")
            }
            else -> buildString {
                append("当前：极速模式（广播毫秒直发")
                if (isGranted(Manifest.permission.READ_SMS)) append("，缺卡槽自动读库补齐")
                append("）")
            }
        }
    }

    private fun showSmsIntakeModeDialog() {
        val current = SmsIntakeMode.current(this)
        val m = ModernDialog(this, "选择短信接收模式", "两种模式互斥，任意时刻只走一条通道，不会重复推送")
        m.addSelectableChoices(
            listOf(
                "极速模式（推荐）" to "广播直发毫秒级、卡槽手机号最准。需要「短信」权限；缺卡槽时自动读库补齐。",
                "免短信权限模式（模式三）" to "只靠「通知使用权」直收，无需短信权限，不受小米/OPPO 短信权限锁限制，收到立即上报。卡槽识别不出时平台自动按绑定该手机号的设备最新一条兜底匹配。",
            ),
            current,
            onPick = { which ->
                m.dialog.dismiss()
                if (which == SmsIntakeMode.MODE_NOTIFICATION) {
                    switchToNotificationOnlyMode()
                } else {
                    SmsIntakeMode.setMode(this@MainActivity, SmsIntakeMode.MODE_BROADCAST)
                    runCatching { SmsInboxObserverController.refresh(this@MainActivity) }
                    refreshStatus()
                    if (!isGranted(Manifest.permission.RECEIVE_SMS)) {
                        requestMissingPermissions(smsPermissions(), RECEIVE_SMS_REQUEST)
                    } else {
                        Toast.makeText(this@MainActivity, "已切换为极速模式", Toast.LENGTH_SHORT).show()
                    }
                }
            },
        )
        m.addButton("取消", ModernDialog.Action.SUBTLE) {}
        m.show()
    }

    private fun switchToNotificationOnlyMode() {
        SmsIntakeMode.setMode(this, SmsIntakeMode.MODE_NOTIFICATION)
        refreshStatus()
        if (!RcsEnvironmentProbe.isNotificationAccessGranted(this)) {
            openQuickPermissionDialog(PermissionQuickSpec.PERM_NOTIF_ACCESS)
        } else {
            Toast.makeText(this, "已切到免短信权限模式（通知使用权已开启）", Toast.LENGTH_SHORT).show()
        }
    }

    private fun overlayPermissionSummary(): String =
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M || android.provider.Settings.canDrawOverlays(this)) {
            "已允许（辅助后台保活）"
        } else {
            "未允许（可选，不影响短信接收主流程）"
        }

    private fun openOverlaySettings() {
        runCatching {
            startActivity(
                Intent(
                    Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:$packageName"),
                ),
            )
        }.onFailure {
            runCatching {
                startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
            }
        }
    }


    private fun smsPermissions(): Array<String> = buildList {
        add(Manifest.permission.RECEIVE_SMS)
        add(Manifest.permission.READ_SMS)
    }.toTypedArray()

    private fun audioReadPermission(): String =
        if (Build.VERSION.SDK_INT >= 33) {
            Manifest.permission.READ_MEDIA_AUDIO
        } else {
            Manifest.permission.READ_EXTERNAL_STORAGE
        }

    private fun isGranted(permission: String): Boolean =
        checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED

    /**
     * 只请求尚未授予的权限。已授予的权限再请求会被系统直接忽略，
     * 容易让用户误以为按钮没有生效。
     */
    private fun requestMissingPermissions(permissions: Array<String>, requestCode: Int) {
        val missing = permissions.filterNot { isGranted(it) }.toTypedArray()
        if (missing.isEmpty()) {
            Toast.makeText(this, "这些权限均已授予", Toast.LENGTH_SHORT).show()
            refreshStatus()
            return
        }
        pendingRequestedPermissions = missing
        try {
            requestPermissions(missing, requestCode)
        } catch (error: SecurityException) {
            pendingRequestedPermissions = emptyArray()
            showRestrictedPermissionDialog(missing)
        }
    }

    private fun notifyPermissionResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        val realDenied = permissions.filterNot { isGranted(it) }
        if (realDenied.isEmpty()) {
            Toast.makeText(this, "权限已授予并生效", Toast.LENGTH_SHORT).show()
            refreshStatus()
            return
        }
        Toast.makeText(
            this,
            "未授予：" + realDenied.joinToString("、") { permissionLabel(it) },
            Toast.LENGTH_LONG,
        ).show()
        // Distinguish a normal user denial (system dialog can still appear again) from a hard
        // block / restricted-permission lock (system refuses to show the dialog at all).
        val permanentlyBlocked = realDenied.filterNot { shouldShowRequestPermissionRationale(it) }
        if (permanentlyBlocked.any { it == Manifest.permission.RECEIVE_SMS || it == Manifest.permission.READ_SMS }) {
            firstRunWizardRequestInFlight = false
            mainHandler.postDelayed({
                if (!isFinishing) showRestrictedPermissionDialog(realDenied.toTypedArray())
            }, 350L)
        }
        refreshStatus()
    }

    /**
     * 小米 HyperOS / ColorOS 对非商店安装的 APK 会锁死「短信」等敏感权限，
     * 普通弹窗请求会被系统直接拒绝；这里给出直达设置、Root 授权与 ADB 三种出口。
     */
    private fun showRestrictedPermissionDialog(missing: Array<String>) {
        val targets = if (missing.isEmpty()) smsPermissions() else missing
        val labels = targets.joinToString("、") { permissionLabel(it) }
        ModernDialog(this, "权限被系统限制", "未授予：$labels").apply {
            addText(
                "系统未允许授予以上权限。请任选一种方式开启：\n\n" +
                    "1. 已 Root 机型：点「Root 一键授权」立即写入生效；\n" +
                    "2. 手机端手动开启：点「去应用详情开启」，若权限灰显或有「受限制的设置」，点右上角 ⋮ 开启「允许受限制的设置」后改为允许（部分机型入口在「权限管理」页右上角 ⋮）；\n" +
                    "3. 电脑 ADB 授权：点「复制 ADB 命令」连电脑执行一次；\n" +
                    "4. 不想开短信权限：点「免短信权限模式」，只用通知使用权收信。",
                14f,
            )
            addButtons(
                listOf(
                    ModernDialog.Action("Root 一键授权", ModernDialog.Action.PRIMARY) { tryRootGrantPermissions(targets) },
                    ModernDialog.Action("去应用详情开启", ModernDialog.Action.SECONDARY) {
                        runCatching {
                            startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
                        }
                    },
                    ModernDialog.Action("复制 ADB 授权命令", ModernDialog.Action.SECONDARY) { copyAdbGrantCommand(targets) },
                    ModernDialog.Action("免短信权限模式（模式三）", ModernDialog.Action.SECONDARY) { switchToNotificationOnlyMode() },
                    ModernDialog.Action("关闭", ModernDialog.Action.SUBTLE) {},
                ),
                singleColumn = true,
            )
        }.show()
    }

    private fun showMultiActionDialog(
        title: String,
        message: String,
        actions: List<Pair<Pair<String, Boolean>, () -> Unit>>,
    ) {
        ModernDialog(this, title).apply {
            addText(message)
            addButtons(
                actions.map { (meta, action) ->
                    val (label, primary) = meta
                    ModernDialog.Action(
                        label,
                        if (primary) ModernDialog.Action.PRIMARY else ModernDialog.Action.SECONDARY,
                    ) { action() }
                } + ModernDialog.Action("关闭", ModernDialog.Action.SUBTLE) {},
                singleColumn = true,
            )
        }.show()
    }

    private fun copyAdbGrantCommand(permissions: Array<String>) {
        val lines = ArrayList<String>()
        for (permission in permissions) {
            val opShort = permission.removePrefix("android.permission.").lowercase(java.util.Locale.ROOT)
            lines.add("adb shell pm grant $packageName $permission")
            lines.add("adb shell appops set $packageName $opShort allow")
            lines.add("adb shell appops set $packageName android:$opShort allow")
        }
        val command = lines.joinToString("\n")
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
        clipboard.setPrimaryClip(android.content.ClipData.newPlainText("adb-grant", command))
        Toast.makeText(this, "已复制 ${permissions.size} 条 ADB 授权命令", Toast.LENGTH_LONG).show()
    }

    private fun tryRootGrantPermissions(permissions: Array<String>) {
        Toast.makeText(this, "正在尝试 Root 授权…", Toast.LENGTH_SHORT).show()
        Thread {
            val script = buildString {
                for (permission in permissions) {
                    val opShort = permission.removePrefix("android.permission.").lowercase(java.util.Locale.ROOT)
                    appendLine("pm grant $packageName $permission")
                    appendLine("appops set $packageName $opShort allow 2>/dev/null")
                    appendLine("appops set $packageName android:$opShort allow 2>/dev/null")
                }
                appendLine("exit")
            }
            val ok = runCatching {
                val process = Runtime.getRuntime().exec(arrayOf("su", "-c", script))
                process.waitFor() == 0
            }.getOrDefault(false)
            runOnUiThread {
                refreshStatus()
                Toast.makeText(
                    this,
                    if (ok) "Root 授权命令已执行，请核对权限状态" else "本机无可用 Root（或拒绝授权），请用应用详情或 ADB 方式",
                    Toast.LENGTH_LONG,
                ).show()
            }
        }.start()
    }

    private fun permissionLabel(permission: String): String = when (permission) {
        Manifest.permission.RECEIVE_SMS -> "接收短信"
        Manifest.permission.READ_SMS -> "读取短信"
        Manifest.permission.READ_PHONE_STATE -> "读取手机状态"
        Manifest.permission.READ_PHONE_NUMBERS -> "读取本机号码"
        Manifest.permission.ANSWER_PHONE_CALLS -> "接听电话"
        Manifest.permission.READ_CALL_LOG -> "读取通话记录"
        Manifest.permission.READ_MEDIA_AUDIO -> "读取语音文件"
        Manifest.permission.READ_MEDIA_IMAGES -> "读取图片"
        Manifest.permission.READ_EXTERNAL_STORAGE -> "读取外部存储"
        Manifest.permission.RECORD_AUDIO -> "录音"
        Manifest.permission.CAMERA -> "相机"
        Manifest.permission.POST_NOTIFICATIONS -> "后台通知"
        else -> permission.substringAfterLast('.')
    }

    private fun smsPermissionSummary(): String {
        val receive = isGranted(Manifest.permission.RECEIVE_SMS)
        val read = isGranted(Manifest.permission.READ_SMS)
        if (SmsIntakeMode.isNotificationMode(this)) {
            return if (receive && read) {
                "短信权限：已授予（当前为免短信权限模式，收信走通知直收）"
            } else {
                "短信权限：未授予（不影响当前「免短信权限模式」收信）"
            }
        }
        return when {
            receive && read -> "短信权限：已授予（接收 + 读取）"
            receive -> "短信权限：已授予接收（READ_SMS 未授予，仅影响“查询最近短信”）"
            read -> "短信权限：已授予读取（RECEIVE_SMS 未授予，收不到新短信广播）"
            else -> "短信权限：未授予（接收新短信需要 RECEIVE_SMS）"
        }
    }

    @android.annotation.SuppressLint("MissingPermission")
    private fun simMetadataPermissionSummary(): String {
        val state = isGranted(Manifest.permission.READ_PHONE_STATE)
        val numbers = Build.VERSION.SDK_INT < Build.VERSION_CODES.O ||
            isGranted(Manifest.permission.READ_PHONE_NUMBERS)
        val head = when {
            state && numbers -> "SIM 号码权限已授予"
            state -> "电话权限已授予（READ_PHONE_NUMBERS 未授予，仍可读订阅表号码）"
            numbers -> "部分授予（READ_PHONE_STATE 未授予）"
            else -> "SIM 号码权限未授予（点按直接弹系统授权框）"
        }
        if (!state) return "$head\n授予后可读取卡槽、运营商与 SIM 绑定号码（免短信权限也能读）"
        if (SmsDeliveryRestriction.isSimReadBlockedByPrivacy(this)) {
            return "$head\n⚠ MIUI 隐私保护正在拦截 SIM 真实数据（10032 返回空数据），点按去开启"
        }
        val simLines = runCatching {
            val list = SubscriptionSnapshotProvider(this).captureActiveSimList()
            list.map { info ->
                val slotLabel = "卡${(info.slotIndex ?: 0) + 1}"
                val carrier = info.carrierName?.takeIf { it.isNotBlank() } ?: "未知运营商"
                val num = info.phoneNumber.orEmpty()
                if (num.isNotEmpty()) "$slotLabel：$carrier $num" else "$slotLabel：$carrier（SIM 未写入号码）"
            }
        }.getOrDefault(emptyList())
        val baseText = if (simLines.isNotEmpty()) "$head\n" + simLines.joinToString(" · ") else head
        val numberHidden = SmsDeliveryRestriction.isMiuiOperatorNumberAllowed(this) == false &&
            simLines.none { line -> line.matches(Regex(".*\\d{5,}.*")) }
        return if (numberHidden) {
            "$baseText\n提示：本机号码隐私开关（10039）未设为「允许」，点按可开启自动读取号码"
        } else {
            baseText
        }
    }

    private fun accessibilityStatusSummary(): String {
        val enabled = AccessibilityKeepAlive.isEnabled(this)
        if (enabled) {
            val overlayOk = Build.VERSION.SDK_INT < Build.VERSION_CODES.M ||
                android.provider.Settings.canDrawOverlays(this)
            return if (overlayOk) {
                "无障碍保活：已启用（不读取页面内容）"
            } else {
                "无障碍保活：已启用，但悬浮窗权限缺失（保活效果减弱）"
            }
        }
        return if (AccessibilityAutoToggle.canWriteSecureSettings(this)) {
            "无障碍保活：未启用（已获得 WRITE_SECURE_SETTINGS，可一键开启）"
        } else {
            "无障碍保活：未启用（受限时先在应用信息中允许“受限制的设置”）"
        }
    }

    private fun voiceCallPermissions(): Array<String> = buildList {
        add(Manifest.permission.READ_PHONE_STATE)
        add(Manifest.permission.READ_CALL_LOG)
        add(Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            add(Manifest.permission.ANSWER_PHONE_CALLS)
        }
        if (Build.VERSION.SDK_INT >= 33) {
            add(Manifest.permission.READ_MEDIA_AUDIO)
        } else {
            add(Manifest.permission.READ_EXTERNAL_STORAGE)
        }
    }.toTypedArray()

    private fun checkForUpdate() {
        val config = SmsRelayRuntime.config(this)
        if (config == null) {
            AppUpdateStore(this).recordStatus("请先保存平台地址，再检查更新")
            refreshUpdateStatus()
            return
        }
        updateStatus.text = "正在检查更新…"
        Thread {
            val result = runCatching {
                val currentVersionCode = currentVersionCode()
                AppUpdateClient().check(config.baseUrl, currentVersionCode)
            }
            runOnUiThread {
                result.onSuccess { check ->
                    val release = check.release
                    val currentVersionCode = currentVersionCode()
                    if (
                        check.updateAvailable &&
                        release != null &&
                        AppUpdatePolicy.canOffer(release, currentVersionCode, Build.VERSION.SDK_INT)
                    ) {
                        AppUpdateStore(this).apply {
                            saveAvailableRelease(release)
                            recordStatus("发现新版本 ${release.versionName}：${release.notes}")
                        }
                    } else {
                        AppUpdateStore(this).apply {
                            clearAvailableRelease()
                            recordStatus("当前已是最新版本")
                        }
                    }
                }.onFailure {
                    AppUpdateStore(this).recordStatus("更新检查失败，请检查平台地址和网络")
                }
                refreshUpdateStatus()
            }
        }.start()
    }

    private fun currentVersionCode(): Long {
        val info = packageManager.getPackageInfo(packageName, 0)
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            info.longVersionCode
        } else {
            @Suppress("DEPRECATION")
            info.versionCode.toLong()
        }
    }

    private fun downloadOrInstallUpdate() {
        val config = SmsRelayRuntime.config(this)
        val store = AppUpdateStore(this)
        val release = store.availableRelease()
        if (config == null || release == null) {
            store.recordStatus("没有可安装的更新")
            refreshUpdateStatus()
            return
        }
        val existing = store.downloadedFile()
        if (existing != null) {
            launchVerifiedUpdate(existing, release)
            return
        }
        installUpdateButton.isEnabled = false
        updateStatus.text = "正在下载并校验 ${release.versionName}…"
        Thread {
            val result = runCatching {
                AppUpdateClient().download(config.baseUrl, release, java.io.File(cacheDir, "updates")).also { file ->
                    AppUpdateVerifier(this).verify(file, release)
                    store.saveDownloadedFile(file)
                }
            }
            runOnUiThread {
                installUpdateButton.isEnabled = true
                result.onSuccess { file ->
                    store.recordStatus("更新包校验通过，正在打开系统安装器")
                    launchVerifiedUpdate(file, release)
                }.onFailure { error ->
                    store.clearDownloadedFile()
                    store.recordStatus("更新失败：${safeUpdateError(error)}")
                    refreshUpdateStatus()
                }
            }
        }.start()
    }

    private fun launchVerifiedUpdate(file: java.io.File, release: AppRelease) {
        val store = AppUpdateStore(this)
        runCatching {
            AppUpdateVerifier(this).verify(file, release)
            AppUpdateInstaller.launch(this, file)
        }.onSuccess { result ->
            store.recordStatus(
                when (result) {
                    AppUpdateInstaller.LaunchResult.PermissionRequired ->
                        "请允许 Relay短信转发安装未知应用，返回后再次点击安装"
                    AppUpdateInstaller.LaunchResult.InstallerOpened ->
                        "系统安装器已打开，请确认更新"
                },
            )
        }.onFailure { error ->
            file.delete()
            store.clearDownloadedFile()
            store.recordStatus("更新包已拒绝：${safeUpdateError(error)}")
        }
        refreshUpdateStatus()
    }

    private fun refreshUpdateStatus() {
        if (!::updateStatus.isInitialized || !::installUpdateButton.isInitialized) return
        val store = AppUpdateStore(this)
        val release = store.availableRelease()
        updateStatus.text = buildString {
            append("软件版本：").append(packageManager.getPackageInfo(packageName, 0).versionName)
            store.status()?.let { append("\n更新状态：").append(it) }
        }
        installUpdateButton.visibility = if (release == null) View.GONE else View.VISIBLE
        if (release != null) {
            installUpdateButton.text = if (store.downloadedFile() == null) {
                "下载并安装 ${release.versionName}"
            } else {
                "继续安装 ${release.versionName}"
            }
        }
    }

    private fun safeUpdateError(error: Throwable): String = when {
        error.message?.contains("signing certificate", ignoreCase = true) == true -> "签名证书不一致"
        error.message?.contains("hash", ignoreCase = true) == true -> "文件校验失败"
        error.message?.contains("version", ignoreCase = true) == true -> "版本信息不一致"
        error.message?.contains("package", ignoreCase = true) == true -> "安装包身份不一致"
        else -> "网络或文件错误"
    }

    /**
     * SMSHelper-style first-run onboarding: automatically show 「权限说明」 once,
     * tap 「去开启」 -> one batched permission dialog -> then system battery whitelist dialog.
     */
    private fun showInitialPermissionWizardOnce() {
        val prefs = getSharedPreferences(REMINDER_PREFERENCES, MODE_PRIVATE)
        if (prefs.getBoolean(KEY_INITIAL_WIZARD_1039_SHOWN, false)) {
            scheduleStartupPermissionCheck()
            return
        }
        prefs.edit().putBoolean(KEY_INITIAL_WIZARD_1039_SHOWN, true).apply()

        val coreMissing = listOf(Manifest.permission.RECEIVE_SMS, Manifest.permission.READ_SMS)
            .filterNot { isGranted(it) }
        if (coreMissing.isNotEmpty() && !SmsIntakeMode.isNotificationMode(this)) {
            showFirstRunPermissionExplainDialog()
        } else {
            promptBatteryOptimizationAfterPermissions()
        }
        startupCheckHandled = true
    }

    private fun showFirstRunPermissionExplainDialog() {
        val d = ModernDialog(this, "权限说明", "为让 Relay短信转发 稳定工作，首次使用请开启以下权限")
        d.dialog.setCanceledOnTouchOutside(false)
        d.addText(
            "1. 短信权限：接收新短信并毫秒级转发（极速模式核心权限）\n" +
                "2. 手机状态：双卡识别与自动读取 SIM 卡槽信息\n" +
                "3. 后台通知：保留常驻服务通知，保证息屏后台持续运行\n" +
                "4. 通话与录音权限（可选）：仅开启「语音验证码」时需要\n\n" +
                "如果系统不让给「短信」权限，也可以稍后选「免短信权限模式」。",
            14f,
        )
        d.addButtons(
            listOf(
                ModernDialog.Action("稍后再说", ModernDialog.Action.SUBTLE) {
                    promptBatteryOptimizationAfterPermissions()
                },
                ModernDialog.Action("允许", ModernDialog.Action.PRIMARY) {
                    runOneTapPermissionFlow(requestBatteryAfter = true)
                },
            ),
        )
        d.show()
    }

    private fun promptBatteryOptimizationAfterPermissions() {
        quickPermissionController.launchBatteryConfirmationPage()
    }

    private var firstRunWizardRequestInFlight = false

    private fun runOneTapPermissionFlow(requestBatteryAfter: Boolean = true) {
        firstRunWizardRequestInFlight = requestBatteryAfter
        quickPermissionController.startChain(
            PermissionQuickSpec.buildFullRuntimeBatches(Build.VERSION.SDK_INT),
            requestBatteryAfter,
        )
    }

    private fun isStartupPermissionCheckEnabled(): Boolean =
        getSharedPreferences(REMINDER_PREFERENCES, MODE_PRIVATE)
            .getBoolean(KEY_STARTUP_CHECK_ENABLED, true)

    private fun setStartupPermissionCheckEnabled(enabled: Boolean) {
        getSharedPreferences(REMINDER_PREFERENCES, MODE_PRIVATE)
            .edit().putBoolean(KEY_STARTUP_CHECK_ENABLED, enabled).apply()
    }

    /** 参考双卡助手「启动时检查权限 + 应用工作异常弹窗」：冷启动缺必要权限时先弹快捷确认再开启。 */
    private fun scheduleStartupPermissionCheck() {
        if (startupCheckHandled) return
        startupCheckHandled = true
        mainHandler.postDelayed({
            if (isFinishing || isDestroyed || !hasWindowFocus() || !isStartupPermissionCheckEnabled()) return@postDelayed
            if (activeQuickDialog?.isShowing == true) return@postDelayed
            val missingItems = ArrayList<Pair<String, String>>()
            if (SmsIntakeMode.isNotificationMode(this)) {
                if (!RcsEnvironmentProbe.isNotificationAccessGranted(this)) {
                    missingItems.add("通知使用权（当前免短信权限模式必需）" to PermissionQuickSpec.PERM_NOTIF_ACCESS)
                }
            } else if (!isGranted(Manifest.permission.RECEIVE_SMS) &&
                !RcsEnvironmentProbe.isNotificationAccessGranted(this)
            ) {
                missingItems.add("接收短信权限（极速模式核心）" to PermissionQuickSpec.PERM_SMS)
            }
            if (!SmsIntakeMode.isNotificationMode(this) &&
                SmsDeliveryRestriction.isMiuiRom(this) &&
                !SmsDeliveryRestriction.isMiuiNotificationSmsAllowed(this)
            ) {
                missingItems.add("MIUI 通知类短信权限（服务号短信读取）" to PermissionQuickSpec.PERM_MIUI_NOTIFY_SMS)
            }
            if (isGranted(Manifest.permission.READ_PHONE_STATE) &&
                SmsDeliveryRestriction.isSimReadBlockedByPrivacy(this)
            ) {
                missingItems.add("MIUI SIM 隐私保护拦截（开启后才能读出卡槽/手机号）" to PermissionQuickSpec.PERM_SIM)
            }
            if (BackgroundRuntime.needsNotificationPermission(Build.VERSION.SDK_INT) &&
                !BackgroundRuntime.hasNotificationPermission(this)
            ) {
                missingItems.add("后台通知权限（前台服务常驻显示）" to PermissionQuickSpec.PERM_NOTIF_POST)
            }
            if (missingItems.isEmpty()) return@postDelayed
            showQuickDialog(
                title = "应用工作异常",
                message = "应用缺少相应的权限将无法正常工作：\n\n· " +
                    missingItems.joinToString("\n· ") { it.first } +
                    "\n\n是否现在弹出授权窗口开启？",
                confirmLabel = "去开启",
                negativeLabel = "取消",
                onConfirm = {
                    if (missingItems.size == 1) {
                        openQuickPermissionDialog(missingItems.first().second)
                    } else {
                        showOneTapPermissionGuideDialog()
                    }
                },
            )
        }, 800L)
    }

    private fun showQuickDialog(
        title: String,
        message: String,
        confirmLabel: String,
        negativeLabel: String = "取消",
        subtitle: String? = null,
        extraLabel: String? = null,
        onExtra: (() -> Unit)? = null,
        onConfirm: () -> Unit,
    ) {
        activeQuickDialog?.dismiss()
        val d = ModernDialog(this, title, subtitle)
        d.addText(message, 14.5f)
        val actions = ArrayList<ModernDialog.Action>()
        if (extraLabel != null && onExtra != null) {
            actions.add(ModernDialog.Action(extraLabel, ModernDialog.Action.SECONDARY) { onExtra() })
        }
        actions.add(ModernDialog.Action(negativeLabel, ModernDialog.Action.SUBTLE) {})
        actions.add(ModernDialog.Action(confirmLabel, ModernDialog.Action.PRIMARY) { onConfirm() })
        d.addButtons(actions, singleColumn = actions.size > 2)
        activeQuickDialog = d.dialog
        d.show()
    }

    private fun openQuickPermissionDialog(kind: String) {
        quickPermissionController.open(kind)
    }

    private var notificationSettingsFallbackOnDeny = false

    private fun requestMissingPermissionsTracked(permissions: Array<String>, requestCode: Int) {
        val missing = permissions.filterNot { isGranted(it) }.toTypedArray()
        if (missing.isEmpty()) {
            Toast.makeText(this, "这些权限均已授予", Toast.LENGTH_SHORT).show()
            refreshStatus()
            return
        }
        pendingRequestedPermissions = missing
        try {
            requestPermissions(missing, requestCode)
        } catch (_: Exception) {
            pendingRequestedPermissions = emptyArray()
            if (requestCode == NOTIFICATION_REQUEST || requestCode == RECEIVE_SMS_REQUEST) {
                showRestrictedPermissionDialog(missing)
            } else {
                Toast.makeText(this, "系统拒绝弹出权限框，请前往应用详情手动开启", Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun openBatteryOptimizationListFallback(toastMessage: String? = null) {
        runCatching {
            startActivity(PermissionQuickLauncher.batteryListIntent())
            if (!toastMessage.isNullOrBlank()) {
                Toast.makeText(this, toastMessage, Toast.LENGTH_LONG).show()
            }
        }.onFailure {
            PermissionQuickLauncher.startFirst(this, listOf(PermissionQuickLauncher.appDetailsIntent(this)))
        }
    }

    // ---------------- 快捷磁贴 ----------------

    private fun performRequestAddQsTile() {
        ControlCenterTile.requestAdd(this) { guide ->
            activeQuickDialog?.dismiss()
            activeQuickDialog = guide.dialog
            guide.show()
        }
    }

    companion object {
        const val RECEIVE_SMS_REQUEST = 1001
        const val OPTIONAL_PHONE_METADATA_REQUEST = 1002
        const val NOTIFICATION_REQUEST = 1003
        const val CAMERA_REQUEST = 1004
        const val READ_SMS_REQUEST = 1005
        const val VOICE_CALL_REQUEST = 1006
        const val IMAGE_PICK_REQUEST = 1007
        const val ALL_PERMISSIONS_REQUEST = 1008
        const val MAX_QR_IMAGE_BYTES = 16 * 1024 * 1024
        const val MAX_QR_DECODE_SIDE = 1600
        const val REMINDER_PREFERENCES = "background_setup_reminder"
        const val KEY_STARTUP_CHECK_ENABLED = "startup_check_enabled"
        const val KEY_BACKGROUND_REMINDER_SHOWN = "shown_v1"
        const val KEEP_ALIVE_PREFS = "keep_alive_prefs"
        const val KEY_A11Y_WANTED = "a11y_wanted"
        const val KEY_INITIAL_WIZARD_1039_SHOWN = "shown_initial_wizard_1039"
    }
}
