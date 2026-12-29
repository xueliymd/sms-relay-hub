package io.smsrelay.manager

import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.text.TextUtils
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsControllerCompat
import io.smsrelay.manager.model.AdminDevice
import io.smsrelay.manager.model.AdminMessage
import io.smsrelay.manager.model.ConnectionState
import io.smsrelay.manager.model.DeviceCommand
import io.smsrelay.manager.model.DeviceVoicePolicyInfo
import io.smsrelay.manager.model.PlatformProfile
import io.smsrelay.manager.model.ReleaseEntry
import io.smsrelay.manager.model.RuntimeInfo
import io.smsrelay.manager.model.SimProfile
import io.smsrelay.manager.model.VoiceAsrSummary
import io.smsrelay.manager.model.commandTypeLabel
import io.smsrelay.manager.model.supportsVoicePolicy
import io.smsrelay.manager.net.AdminClientException
import io.smsrelay.manager.net.AdminMessageSocket
import io.smsrelay.manager.net.ApiClientInfo
import io.smsrelay.manager.net.BaseUrl
import io.smsrelay.manager.net.RelayAdminClient
import io.smsrelay.manager.net.defaultManagerHttpClient
import io.smsrelay.manager.profile.PlatformProfileStore
import io.smsrelay.manager.state.MessageKeywordFilter
import io.smsrelay.manager.state.MessageTimeline
import io.smsrelay.manager.state.ReleasePolicy
import io.smsrelay.manager.update.ManagerAppRelease
import io.smsrelay.manager.update.ManagerAppUpdateClient
import io.smsrelay.manager.update.ManagerAppUpdateInstaller
import io.smsrelay.manager.update.ManagerAppUpdateStore
import io.smsrelay.manager.update.ManagerAppUpdateVerifier
import io.smsrelay.manager.update.ManagerUpdateException
import io.smsrelay.manager.update.ManagerUpdatePolicy
import io.smsrelay.manager.ui.ApiScreen
import io.smsrelay.manager.ui.BadgeTone
import io.smsrelay.manager.ui.DashboardScreen
import io.smsrelay.manager.ui.DeviceScreen
import io.smsrelay.manager.ui.MessageScreen
import io.smsrelay.manager.ui.PlatformScreen
import io.smsrelay.manager.ui.UiColors
import io.smsrelay.manager.ui.VoiceScreen
import io.smsrelay.manager.ui.actionButton
import io.smsrelay.manager.ui.addCardTo
import io.smsrelay.manager.ui.addMatch
import io.smsrelay.manager.ui.bodyText
import io.smsrelay.manager.ui.buttonRow
import io.smsrelay.manager.ui.cardDivider
import io.smsrelay.manager.ui.compactButton
import io.smsrelay.manager.ui.dialogInput
import io.smsrelay.manager.ui.dp
import io.smsrelay.manager.ui.fieldLabel
import io.smsrelay.manager.ui.iconRow
import io.smsrelay.manager.ui.noticeBox
import io.smsrelay.manager.ui.pageContent
import io.smsrelay.manager.ui.pageScroll
import io.smsrelay.manager.ui.roundedBg
import io.smsrelay.manager.ui.secondaryButton
import io.smsrelay.manager.ui.sectionCard
import io.smsrelay.manager.ui.spinnerBox
import io.smsrelay.manager.ui.statusPill
import io.smsrelay.manager.ui.styleDialogButtons
import io.smsrelay.manager.ui.styledSpinnerAdapter
import io.smsrelay.manager.ui.uiColor
import java.io.File
import java.util.UUID
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

class MainActivity : AppCompatActivity() {
    private val worker: ExecutorService = Executors.newCachedThreadPool()
    private val httpClient = defaultManagerHttpClient()
    private val timeline = MessageTimeline(capacity = 5000)
    private lateinit var profileStore: PlatformProfileStore
    private lateinit var managerUpdateClient: ManagerAppUpdateClient
    private lateinit var managerUpdateStore: ManagerAppUpdateStore
    private var platformScreen: PlatformScreen? = null
    private var dashboard: DashboardScreen? = null
    private var currentProfileId: String? = null
    private var currentBaseUrl: BaseUrl? = null
    private var currentClient: RelayAdminClient? = null
    private var currentToken: String? = null
    private var runtime: RuntimeInfo? = null
    private var devices: List<AdminDevice> = emptyList()
    private var simProfiles: Map<String, List<SimProfile>> = emptyMap()
    private var releases: Map<String, List<ReleaseEntry>> = emptyMap()
    private var deviceCommands: Map<String, List<DeviceCommand>> = emptyMap()
    private val uiHandler = Handler(Looper.getMainLooper())
    private var releasesLoading = false
    private var releasesRequested = false
    private var voiceOverviewLoading = false
    private var voiceRequestedOnce = false
    private var apiClientsRequested = false
    private val simInflight = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    private val commandsInflight = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    private val simLoadedAt = java.util.concurrent.ConcurrentHashMap<String, Long>()
    private var deviceDetailDialog: AlertDialog? = null
    private var deviceDetailRoot: LinearLayout? = null
    private var deviceDetailDeviceId: String? = null
    private var messageRenderRunnable: Runnable? = null
    private var voiceAsrSummary: VoiceAsrSummary? = null
    private var voicePolicies: Map<String, DeviceVoicePolicyInfo> = emptyMap()
    private var voiceMessages: List<AdminMessage> = emptyList()
    private var selectedDeviceId: String? = null
    private var selectedSimSlot: Int? = null
    private var messageScreen: MessageScreen? = null
    private var messageSocket: AdminMessageSocket? = null
    private var messageSocketSession: UUID? = null
    private var messageHistoryOffset = 500
    private var messageHistoryHasMore = true
    private var messageHistoryLoading = false
    private var messageKeyword = ""
    private var searchResults: List<AdminMessage> = emptyList()
    private var searchServerOffset = 0
    private var searchHasMore = false
    private var searchLoading = false
    private var searchError: String? = null
    private var searchGeneration = 0L
    private var searchRequestSequence = 0L
    private var platformUpdateStatus = "当前版本 ${BuildConfig.VERSION_NAME}（${BuildConfig.VERSION_CODE}），可从服务器下载并安装更新"
    private var platformUpdateStatusView: TextView? = null
    private var platformUpdateButton: Button? = null
    private var platformUpdateRunning = false
    private var awaitingUnknownSourcesReturn = false
    private var connectionState = ConnectionState.DISCONNECTED
    private var messageDiagnostics = ""
    private var selectedTab = Tab.MESSAGES
    private var apiClients: List<ApiClientInfo> = emptyList()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setupWindowChrome()
        profileStore = PlatformProfileStore(this)
        managerUpdateClient = ManagerAppUpdateClient(httpClient)
        managerUpdateStore = ManagerAppUpdateStore(this)
        showLogin()
    }

    override fun onResume() {
        super.onResume()
        disableSubDecorFitsSystemWindows()
        if (!awaitingUnknownSourcesReturn) return
        awaitingUnknownSourcesReturn = false
        if (platformUpdateRunning) return
        if (!ManagerAppUpdateInstaller.canRequestPackageInstalls(this)) {
            setPlatformUpdateStatus("尚未授予“安装未知应用”权限，可再次点击「下载并安装更新」继续", toast = true)
            return
        }
        tryInstallStoredManagerUpdate(fallbackToDownload = false)
    }

    @Suppress("DEPRECATION")
    private fun setupWindowChrome() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        @Suppress("DEPRECATION")
        window.statusBarColor = Color.TRANSPARENT
        @Suppress("DEPRECATION")
        window.navigationBarColor = Color.TRANSPARENT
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
        val controller: WindowInsetsControllerCompat = WindowCompat.getInsetsController(window, window.decorView)
        controller.isAppearanceLightStatusBars = true
        controller.isAppearanceLightNavigationBars = true
    }

    private fun disableSubDecorFitsSystemWindows() {
        val actionBarRoot = window.decorView.findViewById<View>(androidx.appcompat.R.id.action_bar_root)
        if (actionBarRoot != null) {
            ViewCompat.setFitsSystemWindows(actionBarRoot, false)
            actionBarRoot.setFitsSystemWindows(false)
        }
        window.decorView.findViewById<View>(android.R.id.content)?.let {
            ViewCompat.setFitsSystemWindows(it, false)
        }
    }

    override fun onDestroy() {
        dismissDeviceDetailDialog()
        uiHandler.removeCallbacksAndMessages(null)
        Log.i(LOG_TAG, "main activity destroyed")
        stopMessageSocket()
        worker.shutdownNow()
        httpClient.dispatcher.executorService.shutdown()
        httpClient.connectionPool.evictAll()
        super.onDestroy()
    }

    private fun showLogin(status: String? = null) {
        dismissDeviceDetailDialog()
        uiHandler.removeCallbacksAndMessages(null)
        releasesRequested = false
        voiceRequestedOnce = false
        apiClientsRequested = false
        simInflight.clear()
        commandsInflight.clear()
        simLoadedAt.clear()
        stopMessageSocket()
        selectedTab = Tab.PLATFORM
        dashboard = null
        messageScreen = null
        clearSearchState()
        val screen = PlatformScreen(
            context = this,
            onProfileSelected = ::selectProfile,
            onSave = ::saveProfile,
            onDelete = ::deleteProfile,
            onTest = ::testConnection,
            onLogin = ::login,
        )
        platformScreen = screen
        setContentView(screen.view)
        disableSubDecorFitsSystemWindows()
        refreshProfiles()
        status?.let { screen.statusText.text = it }
    }

    private fun refreshProfiles(preferredId: String? = currentProfileId) {
        val profiles = profileStore.list()
        val selected = profiles.firstOrNull { it.id == preferredId } ?: profileStore.selected() ?: profiles.firstOrNull()
        currentProfileId = selected?.id
        platformScreen?.setProfiles(profiles, selected?.id)
        if (selected != null) {
            showProfile(selected)
        }
    }

    private fun selectProfile(profile: PlatformProfile) {
        currentProfileId = profile.id
        runCatching { profileStore.select(profile.id) }
        showProfile(profile)
    }

    private fun showProfile(profile: PlatformProfile) {
        platformScreen?.showProfile(profile, profileStore.password(profile.id))
    }

    private fun profileFromInputs(): Pair<PlatformProfile, BaseUrl> {
        val screen = requireNotNull(platformScreen)
        val baseUrl = BaseUrl.parse(screen.addressInput.text.toString())
        val profile = PlatformProfile(
            id = currentProfileId ?: UUID.randomUUID().toString(),
            label = screen.labelInput.text.toString().trim().ifEmpty { baseUrl.value },
            baseUrl = baseUrl.value,
            username = screen.usernameInput.text.toString().trim(),
            rememberPassword = screen.rememberPassword.isChecked,
        )
        require(profile.username.isNotEmpty()) { "管理员用户名不能为空" }
        return profile to baseUrl
    }

    private fun saveProfile() {
        val screen = platformScreen ?: return
        runCatching {
            val (profile, _) = profileFromInputs()
            profileStore.save(profile, screen.passwordInput.text.toString(), null)
            profileStore.select(profile.id)
            currentProfileId = profile.id
        }.onSuccess {
            refreshProfiles()
            screen.statusText.text = "平台配置已保存"
        }.onFailure { screen.statusText.text = errorText(it) }
    }

    private fun deleteProfile() {
        val profileId = currentProfileId ?: run {
            platformScreen?.statusText?.text = "当前没有可删除的平台"
            return
        }
        profileStore.delete(profileId)
        currentProfileId = null
        currentBaseUrl = null
        currentClient = null
        currentToken = null
        val screen = platformScreen ?: return
        screen.labelInput.text.clear()
        screen.addressInput.text.clear()
        screen.usernameInput.text.clear()
        screen.passwordInput.text.clear()
        screen.rememberPassword.isChecked = false
        refreshProfiles(null)
        screen.statusText.text = "平台配置已删除"
    }

    private fun testConnection() {
        val screen = platformScreen ?: return
        val baseUrl = runCatching { profileFromInputs().second }.getOrElse {
            screen.statusText.text = errorText(it)
            return
        }
        screen.statusText.text = "正在测试连接…"
        worker.execute {
            val result = runCatching { RelayAdminClient(baseUrl, httpClient).health() }
            runOnUiThread {
                screen.statusText.text = result.fold(
                    onSuccess = { if (it) "平台连接正常" else "平台健康检查未通过" },
                    onFailure = ::errorText,
                )
            }
        }
    }

    private fun login() {
        val screen = platformScreen ?: return
        val input = runCatching { profileFromInputs() }.getOrElse {
            screen.statusText.text = errorText(it)
            return
        }
        val profile = input.first
        val baseUrl = input.second
        val password = screen.passwordInput.text.toString()
        val storedToken = profileStore.sessionToken(profile.id)
        if (password.isBlank() && storedToken.isNullOrBlank()) {
            screen.statusText.text = "请输入管理员密码"
            return
        }
        screen.statusText.text = "正在登录并读取平台状态…"
        worker.execute {
            val result = runCatching {
                val client = RelayAdminClient(baseUrl, httpClient)
                val token = if (password.isNotBlank()) client.login(profile.username, password).token else requireNotNull(storedToken)
                val snapshot = loadSnapshot(client, token)
                LoginResult(client, token, snapshot)
            }
            runOnUiThread {
                result.onSuccess { loginResult ->
                    profileStore.save(profile, password.takeIf { it.isNotBlank() }, loginResult.token)
                    profileStore.select(profile.id)
                    currentProfileId = profile.id
                    currentBaseUrl = baseUrl
                    currentClient = loginResult.client
                    currentToken = loginResult.token
                    applySnapshot(loginResult.snapshot)
                    showDashboard()
                }.onFailure { error ->
                    if (error is AdminClientException.Unauthorized) profileStore.clearSession(profile.id)
                    screen.statusText.text = errorText(error)
                }
            }
        }
    }

    private fun loadSnapshot(client: RelayAdminClient, token: String): Snapshot {
        // Fetch runtime and devices concurrently; release histories load lazily on Platform tab.
        val runtimeFuture = worker.submit<RuntimeInfo> { client.runtime(token) }
        val devicesFuture = worker.submit<List<AdminDevice>> { client.devices(token) }
        val runtimeInfo = runtimeFuture.get(15, java.util.concurrent.TimeUnit.SECONDS)
        val deviceList = devicesFuture.get(15, java.util.concurrent.TimeUnit.SECONDS)
        return Snapshot(runtimeInfo, deviceList, releases)
    }

    private fun applySnapshot(snapshot: Snapshot) {
        runtime = snapshot.runtime
        devices = snapshot.devices
        releases = snapshot.releases
        deviceCommands = emptyMap()
        selectedDeviceId = null
        selectedSimSlot = null
        resetMessageHistory()
        clearSearchState()
        connectionState = ConnectionState.DISCONNECTED
    }

    private fun showDashboard() {
        val baseUrl = currentBaseUrl ?: return
        val screen = DashboardScreen(
            context = this,
            onPlatform = { showTab(Tab.PLATFORM, preserveStatus = true, resetScroll = false) },
            onMessages = { showTab(Tab.MESSAGES, preserveStatus = true, resetScroll = false) },
            onVoice = {
                showTab(Tab.VOICE, preserveStatus = true, resetScroll = false)
                loadVoiceOverview()
            },
            onDevices = { showTab(Tab.DEVICES, preserveStatus = true, resetScroll = false) },
            onApi = { showTab(Tab.API, preserveStatus = true, resetScroll = false); loadApiClients() },
            onLogout = ::logout,
            onRefresh = ::refreshCurrentTab,
        )
        dashboard = screen
        messageScreen = MessageScreen(
            context = this,
            onDevice = ::selectDevice,
            onSim = ::selectSim,
            onLoadMore = ::loadMoreMessages,
            onCopy = ::copyText,
            onToggleRead = ::toggleMessageRead,
            onDelete = ::deleteMessage,
            onBulkDelete = ::bulkDeleteMessages,
            onRetention = ::runRetentionCleanup,
            onSearch = ::searchMessages,
            onClearDeviceSms = ::confirmClearDevicePlatformSmsFromMessage,
        )
        screen.warningText.text = if (baseUrl.secure) "" else "警告：当前使用 HTTP，账号密码和短信内容未被传输加密"
        screen.warningText.visibility = if (baseUrl.secure) View.GONE else View.VISIBLE
        screen.connectionText.text = connectionLabel()
        setContentView(screen.view)
        disableSubDecorFitsSystemWindows()
        showTab(Tab.MESSAGES, preserveStatus = false)
        startMessageSocket()
        // SIM profiles, device commands, voice policies and release histories load on demand.
    }

    private fun showTab(tab: Tab, preserveStatus: Boolean = true, resetScroll: Boolean = false) {
        // Preserve each tab's last scroll position by default. Only explicit user-driven
        // filter resets pass resetScroll = true (handled in selectDevice/selectSim).
        val effectiveReset = resetScroll
        selectedTab = tab
        when (tab) {
            Tab.PLATFORM -> {
                if (!releasesRequested) loadReleases()
                if (!voiceRequestedOnce) loadVoiceOverview()
            }
            Tab.API -> if (!apiClientsRequested) loadApiClients()
            else -> Unit
        }
        dashboard?.highlightTab(tab.navLabel)
        dashboard?.configureHeader(tab.headerTitle, tab.headerSubtitle)
        val content = when (tab) {
            Tab.PLATFORM -> platformOverview()
            Tab.MESSAGES -> requireNotNull(messageScreen).apply {
                val searching = messageKeyword.isNotBlank()
                update(
                    devices = devices,
                    selectedDeviceId = selectedDeviceId,
                    selectedSimSlot = selectedSimSlot,
                    messages = if (searching) searchResults else timeline.items(),
                    canLoadMore = if (searching) searchHasMore else messageHistoryHasMore,
                    loadingMore = if (searching) searchLoading else messageHistoryLoading,
                    keyword = messageKeyword,
                    searchError = if (searching) searchError else null,
                )
            }.view
            Tab.VOICE -> VoiceScreen(
                context = this,
                onRefresh = ::loadVoiceOverview,
                onOpenWindow = ::openDeviceVoiceWindow,
                onSetMode = ::setDeviceVoiceMode,
                onCopy = ::copyText,
            ).render(
                asr = voiceAsrSummary,
                devices = devices,
                policies = voicePolicies,
                voiceMessages = voiceMessages,
                deviceNames = devices.associate { it.id to it.name },
            )
            Tab.DEVICES -> buildDeviceScreen().render(devices, simProfiles)
            Tab.API -> ApiScreen(this).render(
                requireNotNull(currentBaseUrl),
                ::copyText,
                apiClients,
                onCreateToken = ::createApiToken,
                onRefreshTokens = ::loadApiClients,
            )
        }
        dashboard?.show(content, pageKey = tab.name, resetScroll = effectiveReset)
        if (!preserveStatus) dashboard?.connectionText?.text = connectionLabel()
    }

    private fun buildDeviceScreen(): DeviceScreen = DeviceScreen(
        context = this,
        onCreateDevice = ::showCreateDeviceDialog,
        onRotate = ::rotateDevice,
        onRevoke = ::revokeDevice,
        onRestore = ::restoreDevice,
        onPurge = ::purgeDevice,
        onSimEdit = ::showSimEditDialog,
        onSimDelete = ::deleteSimMapping,
        onEnrollmentQr = ::showEnrollmentQrDialog,
        commands = deviceCommands,
        onSendCommand = ::sendDeviceCommand,
        onRefreshCommands = { device -> loadDeviceCommands(listOf(device.id)) },
        onDeleteCommand = ::deleteDeviceCommand,
        onClearCommands = ::clearDeviceCommands,
        onClearPlatformSms = ::clearDevicePlatformSms,
        onOpenDevicePlatformSms = { device ->
            dismissDeviceDetailDialog()
            openDevicePlatformSms(device)
        },
        onOpenDeviceDetail = ::showDeviceDetailDialog,
    )

    private fun showDeviceDetailDialog(device: AdminDevice) {
        if (isFinishing || isDestroyed) return
        dismissDeviceDetailDialog()
        val bodyBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(2), dp(16), dp(4))
        }
        renderDeviceDetailInto(bodyBox, device)
        val dialog = AlertDialog.Builder(this)
            .setTitle(device.name)
            .setView(bodyBox)
            .setNegativeButton("关闭", null)
            .setPositiveButton("刷新详情", null)
            .showStyled()
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            loadSimProfiles(listOf(device.id), force = true)
            loadDeviceCommands(listOf(device.id))
        }
        dialog.setOnDismissListener {
            if (deviceDetailDialog === dialog) {
                deviceDetailDialog = null
                deviceDetailRoot = null
                deviceDetailDeviceId = null
            }
        }
        deviceDetailDialog = dialog
        deviceDetailRoot = bodyBox
        deviceDetailDeviceId = device.id
        loadSimProfiles(listOf(device.id), force = false)
        loadDeviceCommands(listOf(device.id))
    }

    private fun renderDeviceDetailInto(rootBox: LinearLayout, device: AdminDevice) {
        rootBox.removeAllViews()
        rootBox.addView(
            buildDeviceScreen().buildDetailBody(device, simProfiles[device.id].orEmpty()),
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT),
        )
    }

    /** Refresh open detail dialog in place (preserves scroll inside dialog and underlying list). */
    private fun refreshOpenDeviceDetail() {
        val dialog = deviceDetailDialog ?: return
        if (!dialog.isShowing) return
        val id = deviceDetailDeviceId ?: return
        val fresh = devices.firstOrNull { it.id == id } ?: run {
            dismissDeviceDetailDialog()
            return
        }
        dialog.setTitle(fresh.name)
        deviceDetailRoot?.let { renderDeviceDetailInto(it, fresh) }
    }

    private fun dismissDeviceDetailDialog() {
        deviceDetailDialog?.setOnDismissListener(null)
        deviceDetailDialog?.dismiss()
        deviceDetailDialog = null
        deviceDetailRoot = null
        deviceDetailDeviceId = null
    }

    private fun loadReleases() {
        if (releasesLoading) return
        val client = currentClient ?: return
        val token = currentToken ?: return
        releasesLoading = true
        releasesRequested = true
        val platforms = listOf("android", "manager", "root")
        val tasks = platforms.associateWith { p ->
            worker.submit<List<ReleaseEntry>> {
                runCatching { client.releaseHistory(p) }.getOrDefault(emptyList())
            }
        }
        worker.execute {
            val loaded = platforms.associateWith { p ->
                runCatching { tasks.getValue(p).get(15, java.util.concurrent.TimeUnit.SECONDS) }.getOrDefault(emptyList())
            }
            runOnUiThread {
                releasesLoading = false
                if (client !== currentClient || token != currentToken) return@runOnUiThread
                releases = loaded
                if (selectedTab == Tab.PLATFORM) {
                    showTab(Tab.PLATFORM, preserveStatus = true, resetScroll = false)
                }
            }
        }
    }

    private fun scheduleMessageListRender(session: UUID?, deviceId: String?, simSlot: Int?) {
        if (selectedTab != Tab.MESSAGES) return
        messageRenderRunnable?.let { uiHandler.removeCallbacks(it) }
        val r = Runnable {
            if (socketIsCurrent(session, deviceId, simSlot) && selectedTab == Tab.MESSAGES) {
                showTab(Tab.MESSAGES, preserveStatus = true, resetScroll = false)
            }
        }
        messageRenderRunnable = r
        uiHandler.postDelayed(r, 100)
    }
    private fun platformOverview(): View {
        val root = pageContent(this)
        val runtimeInfo = runtime
        val runtimeCard = sectionCard(
            this,
            "平台运行状态",
            iconRes = R.drawable.ic_platform,
            subtitle = "服务健康、端口与数据库运行概况",
            rightView = statusPill(
                this,
                if (runtimeInfo?.httpsEnabled == true) "HTTPS" else "HTTP",
                if (runtimeInfo?.httpsEnabled == true) BadgeTone.GREEN else BadgeTone.AMBER,
            ),
        )
        if (runtimeInfo == null) {
            runtimeCard.addMatch(noticeBox(this, "平台状态尚未加载", BadgeTone.GRAY), topMarginDp = 10)
        } else {
            runtimeCard.addMatch(
                iconRow(
                    this,
                    R.drawable.ic_info,
                    "平台版本 ${runtimeInfo.platformVersion}",
                    runtimeInfo.relaySite.takeIf { it.isNotBlank() }?.let { "站点标识 $it" },
                ),
                topMarginDp = 6,
            )
            val publicAddress = runtimeInfo.publicBaseUrl.ifBlank { currentBaseUrl?.value ?: "未配置" }
            runtimeCard.addView(cardDivider(this))
            runtimeCard.addMatch(
                iconRow(
                    this,
                    R.drawable.ic_link,
                    "公开地址",
                    publicAddress,
                    rightView = compactCopyButton(publicAddress, "复制公开地址"),
                    onClick = { copyText(publicAddress) },
                ),
                topMarginDp = 0,
            )
            runtimeCard.addView(cardDivider(this))
            runtimeCard.addMatch(
                iconRow(
                    this,
                    R.drawable.ic_platform,
                    "数据库 · ${runtimeInfo.databaseBackend}",
                    runtimeInfo.databaseFingerprint,
                ),
                topMarginDp = 0,
            )
            runtimeCard.addView(cardDivider(this))
            runtimeCard.addMatch(
                iconRow(
                    this,
                    R.drawable.ic_api,
                    "服务端口",
                    "HTTP ${runtimeInfo.httpPort} · HTTPS ${runtimeInfo.httpsPort} · App ${runtimeInfo.appPort}",
                ),
                topMarginDp = 0,
            )
            if (runtimeInfo.services.isNotEmpty()) runtimeCard.addView(cardDivider(this))
            runtimeInfo.services.entries.forEachIndexed { index, (name, state) ->
                if (index > 0) runtimeCard.addView(cardDivider(this))
                runtimeCard.addMatch(
                    iconRow(
                        this,
                        R.drawable.ic_settings,
                        "服务 $name",
                        null,
                        rightView = statusPill(this, state, BadgeTone.BLUE),
                        iconTintHex = UiColors.TEXT_MUTED,
                    ),
                    topMarginDp = 0,
                )
            }
            runtimeCard.addView(cardDivider(this))
            runtimeCard.addMatch(
                iconRow(
                    this,
                    R.drawable.ic_info,
                    "服务器时间",
                    runtimeInfo.serverTime,
                    iconTintHex = UiColors.TEXT_MUTED,
                ),
                topMarginDp = 0,
            )
        }
        addCardTo(root, runtimeCard)

        val managerHistory = releases["manager"].orEmpty()
        val updateAvailable = ReleasePolicy.updateAvailable(managerHistory, BuildConfig.VERSION_CODE)
        val latestManager = ReleasePolicy.latest(managerHistory)
        val updateCard = sectionCard(
            this,
            "更新与管理员账号",
            iconRes = R.drawable.ic_download,
            subtitle = "同步平台状态、检查版本与账号设置",
        )
        updateCard.addMatch(
            iconRow(
                this,
                R.drawable.ic_info,
                if (updateAvailable && latestManager != null) "管理端有新版本：${latestManager.versionName}" else "管理端当前已是最新版 ${BuildConfig.VERSION_NAME}",
                "当前管理端版本 ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})",
                rightView = statusPill(this, if (updateAvailable) "可更新" else "最新", if (updateAvailable) BadgeTone.AMBER else BadgeTone.GREEN),
            ),
            topMarginDp = 6,
        )
        updateCard.addMatch(
            buttonRow(
                this,
                actionButton(this, "下载并安装更新") { startManagerUpdate() }.apply {
                    contentDescription = "从服务器下载并安装管理端更新"
                    isEnabled = !platformUpdateRunning
                    alpha = if (platformUpdateRunning) 0.6f else 1f
                    if (platformUpdateRunning) text = "正在处理更新…"
                    platformUpdateButton = this
                },
                secondaryButton(this, "账号设置") { showAdminAccountDialog() }.apply {
                    contentDescription = "修改管理员账号"
                },
            ),
            topMarginDp = 8,
        )
        updateCard.addMatch(
            buttonRow(
                this,
                secondaryButton(this, "查看发布页") { openManagerReleasePage() }.apply {
                    contentDescription = "在浏览器中查看平台发布历史"
                },
                secondaryButton(this, "刷新版本记录") { refreshDashboardData(); loadReleases() }.apply {
                    contentDescription = "刷新平台状态与版本历史"
                },
            ),
            topMarginDp = 8,
        )
        updateCard.addMatch(
            TextView(this).apply {
                text = platformUpdateStatus
                textSize = 12.5f
                setTextColor(uiColor(UiColors.TEXT_SECONDARY))
                setLineSpacing(dp(2).toFloat(), 1.08f)
                setTextIsSelectable(true)
                setPadding(dp(10), dp(8), dp(10), dp(8))
                background = roundedBg(this@MainActivity, "#F8FAFC", UiColors.BORDER_STRONG, 12)
                contentDescription = "管理端更新状态"
                platformUpdateStatusView = this
            },
            topMarginDp = 8,
        )
        addCardTo(root, updateCard)

        val releasesCard = sectionCard(
            this,
            "版本与下载",
            iconRes = R.drawable.ic_download,
            subtitle = "采集端、管理端与 Root 模块最新发布版本",
        )
        listOf(
            "android" to "采集端",
            "manager" to "管理端",
            "root" to "Root 模块",
        ).forEachIndexed { index, (platform, label) ->
            if (index > 0) releasesCard.addView(cardDivider(this))
            val history = releases[platform].orEmpty()
            if (history.isEmpty()) {
                releasesCard.addMatch(
                    iconRow(this, R.drawable.ic_download, label, "暂无版本记录", iconTintHex = UiColors.TEXT_MUTED),
                    topMarginDp = if (index == 0) 6 else 0,
                )
            } else {
                val latest = ReleasePolicy.latest(history) ?: history.first()
                releasesCard.addMatch(
                    iconRow(
                        this,
                        R.drawable.ic_download,
                        "$label ${latest.versionName}",
                        latest.publishedAt,
                        rightView = compactButton(this, "下载") { openRelease(latest) }.apply {
                            contentDescription = "下载 $label ${latest.versionName}"
                            layoutParams = LinearLayout.LayoutParams(dp(64), dp(40))
                        },
                    ),
                    topMarginDp = if (index == 0) 6 else 0,
                )
                releasesCard.addView(
                    TextView(this).apply {
                        text = "SHA256  ${latest.sha256}"
                        textSize = 11f
                        setTextColor(uiColor(UiColors.TEXT_MUTED))
                        maxLines = 1
                        ellipsize = TextUtils.TruncateAt.END
                        contentDescription = "$label SHA256，点击复制"
                        tooltipText = "点击复制 SHA256"
                        setOnClickListener { copyText(latest.sha256) }
                    },
                    LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                        marginStart = dp(52)
                        bottomMargin = dp(8)
                    },
                )
            }
        }
        addCardTo(root, releasesCard)

        // 参考双卡助手首页底部「配置信息」+「复制」：生成不含密码/Token 的排障摘要，一键复制发给管理员核对。
        val configSnapshot = buildConfigSnapshotText()
        val configCard = sectionCard(
            this,
            "配置信息（排障摘要）",
            iconRes = R.drawable.ic_info,
            subtitle = "汇总当前平台连接、设备与语音引擎状态，不含密码或密钥",
            rightView = compactButton(this, "复制") { copyText(configSnapshot) }.apply {
                contentDescription = "复制平台配置摘要"
                layoutParams = LinearLayout.LayoutParams(dp(64), dp(40))
            },
        )
        configCard.addMatch(
            TextView(this).apply {
                text = configSnapshot
                textSize = 12f
                setTextColor(uiColor(UiColors.TEXT_PRIMARY))
                typeface = android.graphics.Typeface.MONOSPACE
                setLineSpacing(dp(2).toFloat(), 1.08f)
                setTextIsSelectable(true)
                setPadding(dp(12), dp(10), dp(12), dp(10))
                background = roundedBg(this@MainActivity, "#F8FAFC", UiColors.BORDER_STRONG, 12)
            },
            topMarginDp = 10,
        )
        addCardTo(root, configCard)
        return pageScroll(this, root)
    }

    private fun buildConfigSnapshotText(): String {
        val json = org.json.JSONObject()
        json.put("platform_url", currentBaseUrl?.value ?: "未连接")
        json.put("platform_version", runtime?.platformVersion ?: "未知")
        json.put("https_enabled", runtime?.httpsEnabled == true)
        json.put("database_backend", runtime?.databaseBackend ?: "未知")
        json.put("realtime_status", connectionLabel())
        json.put("device_total", devices.size)
        json.put("device_active", devices.count { it.active })
        json.put("device_online", devices.count { it.online })
        val types = devices.filter { it.active }.groupingBy { it.clientType }.eachCount()
        val typeObj = org.json.JSONObject()
        types.forEach { (k, v) -> typeObj.put(k, v) }
        json.put("device_by_type", typeObj)
        json.put("voice_local_ready", voiceAsrSummary?.localReady == true)
        json.put("voice_primary_engine", voiceAsrSummary?.primaryEngine ?: "未知")
        val latestAndroid = ReleasePolicy.latest(releases["android"].orEmpty())
        json.put("collector_latest_release", latestAndroid?.versionName ?: "未发布")
        json.put("manager_version", "${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})")
        json.put("server_time", runtime?.serverTime ?: "未知")
        return runCatching { json.toString(2) }.getOrDefault(json.toString())
    }

    private fun compactCopyButton(value: String, description: String): Button =
        compactButton(this, "复制") { copyText(value) }.apply {
            contentDescription = description
            layoutParams = LinearLayout.LayoutParams(dp(64), dp(40))
        }

    private fun loadSimProfiles(deviceIds: List<String>, force: Boolean = false) {
        val client = currentClient ?: return
        val token = currentToken ?: return
        val nowMs = System.currentTimeMillis()
        val toLoad = deviceIds.distinct().filter { id ->
            val fresh = simProfiles.containsKey(id) && (nowMs - (simLoadedAt[id] ?: 0L) < 15_000L)
            if (!force && fresh) return@filter false
            simInflight.add(id)
        }
        for (id in toLoad) {
            worker.execute {
                val result = runCatching { client.simProfiles(token, id) }
                runOnUiThread {
                    simInflight.remove(id)
                    if (client !== currentClient || token != currentToken) return@runOnUiThread
                    result.onSuccess { list ->
                        simProfiles = simProfiles + (id to list)
                        simLoadedAt[id] = System.currentTimeMillis()
                    }
                    refreshOpenDeviceDetail()
                }
            }
        }
    }

    private fun refreshDashboardData() {
        val client = currentClient ?: return
        val token = currentToken ?: return
        dashboard?.connectionText?.text = "正在刷新平台状态和版本历史…"
        worker.execute {
            val result = runCatching { loadSnapshot(client, token) }
            runOnUiThread {
                if (client !== currentClient || token != currentToken) return@runOnUiThread
                result.onSuccess { snapshot ->
                    val previousDeviceId = selectedDeviceId
                    runtime = snapshot.runtime
                    devices = snapshot.devices
                    releases = snapshot.releases
                    selectedDeviceId = previousDeviceId?.takeIf { id ->
                        devices.any { it.id == id && it.active }
                    }
                    if (selectedDeviceId != previousDeviceId) {
                        selectedSimSlot = null
                        resetMessageHistory()
                        restartMessageSocket()
                    }
                    if (selectedDeviceId != previousDeviceId && messageKeyword.isNotBlank()) {
                        searchMessages(messageKeyword)
                        return@onSuccess
                    }
                    dashboard?.connectionText?.text = connectionLabel()
                    showTab(selectedTab)
                }.onFailure { error ->
                    if (error is AdminClientException.Unauthorized) {
                        handleExpiredSession()
                    } else {
                        dashboard?.connectionText?.text = errorText(error)
                    }
                }
            }
        }
    }

    private fun refreshCurrentTab() {
        refreshDashboardData()
        when (selectedTab) {
            Tab.VOICE -> loadVoiceOverview()
            Tab.API -> loadApiClients()
            Tab.DEVICES -> deviceDetailDeviceId?.let { id ->
                loadSimProfiles(listOf(id), force = true)
                loadDeviceCommands(listOf(id))
            }
            Tab.MESSAGES -> {
                restartMessageSocket()
                if (messageKeyword.isNotBlank()) searchMessages(messageKeyword)
            }
            Tab.PLATFORM -> loadReleases()
        }
    }

    private fun openRelease(release: ReleaseEntry) {
        val baseUrl = currentBaseUrl ?: return
        runCatching {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(baseUrl.http(release.downloadUrl))))
        }.onFailure { dashboard?.connectionText?.text = "无法打开下载地址" }
    }

    private fun openManagerReleasePage() {
        val baseUrl = resolveUpdateBaseUrl()
        if (baseUrl == null) {
            setPlatformUpdateStatus("未配置平台地址，请先填写或连接平台", toast = true)
            return
        }
        runCatching {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("$baseUrl/")))
        }.onFailure {
            setPlatformUpdateStatus("无法打开发布页：${it.message ?: "未找到浏览器"}", toast = true)
        }
    }

    private fun startManagerUpdate() {
        if (platformUpdateRunning) return
        val stored = managerUpdateStore.downloaded()
        if (stored != null && stored.file.isFile && stored.release.versionCode > BuildConfig.VERSION_CODE) {
            tryInstallStoredManagerUpdate(fallbackToDownload = true)
        } else {
            if (stored != null) managerUpdateStore.clearDownloaded(deleteFile = true)
            startFreshManagerUpdate()
        }
    }

    private fun startFreshManagerUpdate() {
        if (platformUpdateRunning) return
        val baseUrl = resolveUpdateBaseUrl()
        if (baseUrl == null) {
            setPlatformUpdateStatus("未配置平台地址，请先填写或连接平台后再检查更新", toast = true)
            return
        }
        platformUpdateRunning = true
        setPlatformUpdateStatus("正在检查更新…（$baseUrl）")
        worker.execute {
            try {
                val checkResult = managerUpdateClient.check(
                    baseUrl = baseUrl,
                    currentVersionCode = BuildConfig.VERSION_CODE,
                    channel = "stable",
                )
                val release = checkResult.release
                if (!checkResult.updateAvailable || release == null) {
                    managerUpdateStore.clearDownloaded(deleteFile = true)
                    runOnUiThread {
                        if (isFinishing || isDestroyed) return@runOnUiThread
                        platformUpdateRunning = false
                        setPlatformUpdateStatus("当前已是最新版本（${BuildConfig.VERSION_NAME}）", toast = true)
                    }
                    return@execute
                }
                if (release.minSdk > Build.VERSION.SDK_INT) {
                    throw ManagerUpdateException(
                        "新版本 v${release.versionName} 要求 Android API ${release.minSdk} 及以上，当前设备系统不支持",
                    )
                }

                runOnUiThread {
                    if (!isFinishing && !isDestroyed && platformUpdateRunning) {
                        setPlatformUpdateStatus("发现新版本 v${release.versionName}，开始下载…")
                    }
                }
                val updateDir = File(filesDir, "updates")
                var lastPercent = -1
                val apkFile = managerUpdateClient.download(baseUrl, release, updateDir) { copied, total ->
                    val percent = if (total > 0L) ((copied * 100L) / total).toInt().coerceIn(0, 100) else -1
                    if (percent != lastPercent || (total > 0L && copied == total)) {
                        lastPercent = percent
                        runOnUiThread {
                            if (!isFinishing && !isDestroyed && platformUpdateRunning) {
                                val progressText = if (total > 0L) {
                                    "$percent%（${formatMegabytes(copied)} / ${formatMegabytes(total)} MB）"
                                } else {
                                    "${formatMegabytes(copied)} MB"
                                }
                                setPlatformUpdateStatus("正在下载 v${release.versionName}：$progressText")
                            }
                        }
                    }
                }
                runOnUiThread {
                    if (!isFinishing && !isDestroyed && platformUpdateRunning) {
                        setPlatformUpdateStatus("下载完成，正在校验 SHA-256 与签名…")
                    }
                }
                try {
                    ManagerAppUpdateVerifier(this@MainActivity).verify(apkFile, release)
                } catch (error: Exception) {
                    apkFile.delete()
                    throw error
                }
                managerUpdateStore.saveDownloaded(apkFile, release)
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    platformUpdateRunning = false
                    setPlatformUpdateStatus("已下载并通过校验：v${release.versionName}")
                    launchVerifiedManagerUpdate(apkFile, release)
                }
            } catch (error: Exception) {
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    platformUpdateRunning = false
                    setPlatformUpdateStatus("更新失败：${readableUpdateError(error)}", toast = true)
                }
            }
        }
    }

    private fun tryInstallStoredManagerUpdate(fallbackToDownload: Boolean) {
        val stored = managerUpdateStore.downloaded()
        if (stored == null || !stored.file.isFile || stored.release.versionCode <= BuildConfig.VERSION_CODE) {
            managerUpdateStore.clearDownloaded(deleteFile = true)
            if (fallbackToDownload) {
                startFreshManagerUpdate()
            } else {
                setPlatformUpdateStatus("已下载的安装包已不存在或已安装，请重新检查更新", toast = true)
            }
            return
        }
        platformUpdateRunning = true
        setPlatformUpdateStatus("正在确认已下载的 v${stored.release.versionName} 安装包…")
        worker.execute {
            val verified = runCatching {
                ManagerAppUpdateVerifier(this@MainActivity).verify(stored.file, stored.release)
            }
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                platformUpdateRunning = false
                verified.onSuccess {
                    setPlatformUpdateStatus("已下载 v${stored.release.versionName}，正在调起安装…")
                    launchVerifiedManagerUpdate(stored.file, stored.release)
                }.onFailure { error ->
                    stored.file.delete()
                    managerUpdateStore.clearDownloaded(deleteFile = true)
                    if (fallbackToDownload) {
                        startFreshManagerUpdate()
                    } else {
                        setPlatformUpdateStatus("安装包校验失败：${readableUpdateError(error)}", toast = true)
                    }
                }
            }
        }
    }

    private fun launchVerifiedManagerUpdate(file: File, release: ManagerAppRelease) {
        if (!file.isFile) {
            managerUpdateStore.clearDownloaded(deleteFile = true)
            setPlatformUpdateStatus("已下载的安装包不存在，请重新下载", toast = true)
            return
        }
        managerUpdateStore.saveDownloaded(file, release)
        if (!ManagerAppUpdateInstaller.canRequestPackageInstalls(this)) {
            awaitingUnknownSourcesReturn = true
            setPlatformUpdateStatus("已下载 v${release.versionName}，请允许本应用安装未知应用后返回继续", toast = true)
            runCatching { ManagerAppUpdateInstaller.openUnknownAppSourcesSettings(this) }
                .onFailure { error ->
                    awaitingUnknownSourcesReturn = false
                    setPlatformUpdateStatus("无法打开安装权限设置页：${readableUpdateError(error)}", toast = true)
                }
            return
        }

        awaitingUnknownSourcesReturn = false
        runCatching { ManagerAppUpdateInstaller.openInstaller(this, file) }
            .onSuccess {
                setPlatformUpdateStatus(
                    "已调起系统安装器（v${release.versionName}）；若取消安装，可再次点击按钮继续安装",
                    toast = true,
                )
            }
            .onFailure { error ->
                setPlatformUpdateStatus("调起系统安装器失败：${readableUpdateError(error)}", toast = true)
            }
    }

    private fun setPlatformUpdateStatus(status: String, toast: Boolean = false) {
        platformUpdateStatus = status
        platformUpdateStatusView?.text = status
        platformUpdateButton?.let { button ->
            button.isEnabled = !platformUpdateRunning
            button.alpha = if (platformUpdateRunning) 0.6f else 1f
            button.text = if (platformUpdateRunning) "正在处理更新…" else "下载并安装更新"
        }
        if (toast) Toast.makeText(this, status, Toast.LENGTH_LONG).show()
    }

    private fun resolveUpdateBaseUrl(): String? {
        currentBaseUrl?.value?.let { return it }
        val inputUrl = platformScreen?.addressInput?.text?.toString()?.trim()
        if (!inputUrl.isNullOrEmpty()) {
            runCatching { BaseUrl.parse(inputUrl).value }.getOrNull()?.let { return it }
        }
        profileStore.selected()?.baseUrl?.let { saved ->
            runCatching { BaseUrl.parse(saved).value }.getOrNull()?.let { return it }
        }
        return runCatching { ManagerUpdatePolicy.normalizeBaseUrl(DEFAULT_UPDATE_BASE_URL) }.getOrNull()
    }

    private fun formatMegabytes(bytes: Long): String =
        String.format(java.util.Locale.US, "%.1f", bytes.toDouble() / (1024.0 * 1024.0))

    private fun readableUpdateError(error: Throwable): String =
        error.message?.takeIf { it.isNotBlank() } ?: error.javaClass.simpleName

    private fun selectDevice(deviceId: String?) {
        if (deviceId == selectedDeviceId) return
        selectedDeviceId = deviceId
        selectedSimSlot = null
        resetMessageHistory()
        restartMessageSocket()
        if (messageKeyword.isNotBlank()) {
            searchMessages(messageKeyword)
        } else {
            showTab(Tab.MESSAGES, preserveStatus = true, resetScroll = true)
        }
    }

    private fun selectSim(simSlot: Int?) {
        if (simSlot == selectedSimSlot) return
        selectedSimSlot = simSlot
        resetMessageHistory()
        restartMessageSocket()
        if (messageKeyword.isNotBlank()) {
            searchMessages(messageKeyword)
        } else {
            showTab(Tab.MESSAGES, preserveStatus = true, resetScroll = true)
        }
    }

    private fun loadMoreMessages() {
        if (messageKeyword.isNotBlank()) {
            loadMoreSearchResults()
            return
        }
        if (messageHistoryLoading) return
        val client = currentClient ?: return
        val token = currentToken ?: return
        val deviceId = selectedDeviceId
        val simSlot = selectedSimSlot
        val offset = messageHistoryOffset
        messageHistoryLoading = true
        showTab(Tab.MESSAGES)
        worker.execute {
            val result = runCatching {
                client.messages(token, deviceId, simSlot, cursor = null, offset = offset)
            }
            runOnUiThread {
                if (client !== currentClient || token != currentToken ||
                    deviceId != selectedDeviceId || simSlot != selectedSimSlot
                ) {
                    messageHistoryLoading = false
                    return@runOnUiThread
                }
                messageHistoryLoading = false
                result.onSuccess { messages ->
                    if (messages.isEmpty()) {
                        messageHistoryHasMore = false
                    } else {
                        timeline.merge(messages)
                        messageHistoryOffset += messages.size
                        if (messages.size < 500) messageHistoryHasMore = false
                    }
                }.onFailure { dashboard?.connectionText?.text = errorText(it) }
                showTab(Tab.MESSAGES)
            }
        }
    }

    private fun searchMessages(keyword: String) {
        val normalized = keyword.trim()
        messageKeyword = normalized
        searchGeneration += 1
        searchRequestSequence += 1
        val generation = searchGeneration
        val requestSequence = searchRequestSequence

        if (normalized.isEmpty()) {
            searchResults = emptyList()
            searchServerOffset = 0
            searchHasMore = false
            searchLoading = false
            searchError = null
            showTab(Tab.MESSAGES)
            return
        }

        val client = currentClient
        val token = currentToken
        if (client == null || token == null) {
            searchResults = emptyList()
            searchServerOffset = 0
            searchHasMore = false
            searchLoading = false
            searchError = "当前未连接平台"
            if (selectedTab == Tab.MESSAGES) showTab(Tab.MESSAGES)
            return
        }
        val deviceId = selectedDeviceId
        val simSlot = selectedSimSlot
        val requestedOffset = 0
        searchResults = emptyList()
        searchServerOffset = 0
        searchHasMore = false
        searchLoading = true
        searchError = null
        dashboard?.connectionText?.text = "正在搜索正文关键词「$normalized」…"
        if (selectedTab == Tab.MESSAGES) showTab(Tab.MESSAGES)

        worker.execute {
            val result = runCatching {
                client.messages(
                    token,
                    deviceId,
                    simSlot,
                    cursor = null,
                    limit = SEARCH_PAGE_SIZE,
                    offset = requestedOffset,
                    keyword = normalized,
                )
            }
            runOnUiThread {
                if (!isSearchRequestCurrent(client, token, generation, requestSequence, normalized, deviceId, simSlot)) {
                    return@runOnUiThread
                }
                searchLoading = false
                result.onSuccess { page ->
                    val merged = MessageKeywordFilter.mergeSearchPage(
                        existing = searchResults,
                        page = page,
                        pageSize = SEARCH_PAGE_SIZE,
                    )
                    searchResults = merged.items
                    searchServerOffset = requestedOffset + page.size
                    searchHasMore = merged.hasMore
                    searchError = null
                    dashboard?.connectionText?.text = "正文关键词「$normalized」匹配 ${searchResults.size} 条"
                }.onFailure { error ->
                    if (error is AdminClientException.Unauthorized) {
                        handleExpiredSession()
                        return@runOnUiThread
                    }
                    searchError = errorText(error)
                    dashboard?.connectionText?.text = searchError
                }
                if (selectedTab == Tab.MESSAGES) showTab(Tab.MESSAGES)
            }
        }
    }

    private fun loadMoreSearchResults() {
        if (searchLoading || !searchHasMore) return
        val client = currentClient
        val token = currentToken
        if (client == null || token == null) {
            searchError = "当前未连接平台，无法加载更多搜索结果"
            if (selectedTab == Tab.MESSAGES) showTab(Tab.MESSAGES)
            return
        }
        val keyword = messageKeyword.trim()
        if (keyword.isEmpty()) return
        val deviceId = selectedDeviceId
        val simSlot = selectedSimSlot
        val generation = searchGeneration
        searchRequestSequence += 1
        val requestSequence = searchRequestSequence
        val requestedOffset = searchServerOffset
        searchLoading = true
        searchError = null
        if (selectedTab == Tab.MESSAGES) showTab(Tab.MESSAGES)

        worker.execute {
            val result = runCatching {
                client.messages(
                    token,
                    deviceId,
                    simSlot,
                    cursor = null,
                    limit = SEARCH_PAGE_SIZE,
                    offset = requestedOffset,
                    keyword = keyword,
                )
            }
            runOnUiThread {
                if (!isSearchRequestCurrent(client, token, generation, requestSequence, keyword, deviceId, simSlot)) {
                    return@runOnUiThread
                }
                searchLoading = false
                result.onSuccess { page ->
                    val merged = MessageKeywordFilter.mergeSearchPage(
                        existing = searchResults,
                        page = page,
                        pageSize = SEARCH_PAGE_SIZE,
                    )
                    searchResults = merged.items
                    searchServerOffset = requestedOffset + page.size
                    searchHasMore = merged.hasMore
                    searchError = null
                }.onFailure { error ->
                    if (error is AdminClientException.Unauthorized) {
                        handleExpiredSession()
                        return@runOnUiThread
                    }
                    searchError = errorText(error)
                    dashboard?.connectionText?.text = searchError
                }
                if (selectedTab == Tab.MESSAGES) showTab(Tab.MESSAGES)
            }
        }
    }

    private fun isSearchRequestCurrent(
        client: RelayAdminClient,
        token: String,
        generation: Long,
        requestSequence: Long,
        keyword: String,
        deviceId: String?,
        simSlot: Int?,
    ): Boolean =
        client === currentClient &&
            token == currentToken &&
            generation == searchGeneration &&
            requestSequence == searchRequestSequence &&
            keyword == messageKeyword &&
            deviceId == selectedDeviceId &&
            simSlot == selectedSimSlot

    private fun clearSearchState() {
        searchGeneration += 1
        searchRequestSequence += 1
        messageKeyword = ""
        searchResults = emptyList()
        searchServerOffset = 0
        searchHasMore = false
        searchLoading = false
        searchError = null
    }

    private fun startMessageSocket() {
        val client = currentClient ?: return
        val baseUrl = currentBaseUrl ?: return
        val token = currentToken ?: return
        val deviceId = selectedDeviceId
        val simSlot = selectedSimSlot
        val socketSession = UUID.randomUUID()
        messageDiagnostics = ""
        Log.i(LOG_TAG, "start message socket: session=$socketSession, device=${deviceId ?: "all"}, sim=${simSlot ?: "all"}")
        val socket = AdminMessageSocket(
            httpClient = httpClient,
            baseUrl = baseUrl,
            token = token,
            deviceId = deviceId,
            simSlot = simSlot,
            cursorProvider = timeline::cursor,
            recover = { cursor ->
                runCatching { client.messages(token, deviceId, simSlot, cursor) }
                    .onSuccess { messageDiagnostics = "初始补拉 ${it.size} 条" }
                    .onFailure { messageDiagnostics = "补拉失败：" + it.javaClass.simpleName + ": " + it.message }
                    .getOrThrow()
            },
            listener = object : AdminMessageSocket.Listener {
                override fun onState(state: ConnectionState) {
                    runOnUiThread {
                        Log.i(LOG_TAG, "message socket state: state=$state, session=$socketSession, current=$messageSocketSession")
                        if (socketIsCurrent(socketSession, deviceId, simSlot)) {
                            connectionState = state
                            dashboard?.connectionText?.text = connectionLabel()
                            if (state == ConnectionState.AUTHENTICATION_FAILED) handleExpiredSession()
                        }
                    }
                }

                override fun onMessages(messages: List<io.smsrelay.manager.model.AdminMessage>) {
                    timeline.merge(messages)
                    runOnUiThread {
                        if (!socketIsCurrent(socketSession, deviceId, simSlot)) return@runOnUiThread
                        if (messageKeyword.isNotBlank()) {
                            val merged = MessageKeywordFilter.mergeIncoming(
                                current = searchResults,
                                incoming = messages,
                                keyword = messageKeyword,
                                deviceId = selectedDeviceId,
                                simSlot = selectedSimSlot,
                            )
                            if (merged !== searchResults) {
                                searchResults = merged
                            }
                        }
                        scheduleMessageListRender(socketSession, deviceId, simSlot)
                    }
                }
            },
        )
        messageSocket = socket
        messageSocketSession = socketSession
        socket.start()
    }

    private fun socketIsCurrent(session: UUID?, deviceId: String?, simSlot: Int?): Boolean =
        session != null && session == messageSocketSession && selectedDeviceId == deviceId && selectedSimSlot == simSlot

    private fun restartMessageSocket() {
        Log.i(LOG_TAG, "restart message socket")
        stopMessageSocket()
        startMessageSocket()
    }

    private fun stopMessageSocket() {
        Log.i(LOG_TAG, "stop message socket: session=$messageSocketSession")
        messageSocket?.stop()
        messageSocket = null
        messageSocketSession = null
        connectionState = ConnectionState.DISCONNECTED
        dashboard?.connectionText?.text = connectionLabel()
    }

    private fun resetMessageHistory() {
        timeline.clear()
        messageHistoryOffset = 500
        messageHistoryHasMore = true
        messageHistoryLoading = false
    }

    // ---------- 写操作：统一经二次确认 + 后台线程执行 + 结果提示 ----------

    private fun confirm(title: String, message: String, destructive: Boolean = false, onConfirm: () -> Unit) {
        AlertDialog.Builder(this)
            .setTitle(title)
            .setMessage(message)
            .setNegativeButton("取消", null)
            .setPositiveButton("确认执行") { _, _ -> onConfirm() }
            .showStyled(destructive)
    }

    /** 后台线程执行管理端写操作，回到主线程交付结果。 */
    private fun <T> runAdminOp(action: (RelayAdminClient, String) -> T, onSuccess: (T) -> Unit) {
        val client = currentClient ?: return
        val token = currentToken ?: return
        dashboard?.connectionText?.text = "正在执行…"
        worker.execute {
            val result = runCatching { action(client, token) }
            runOnUiThread {
                if (client !== currentClient || token != currentToken) return@runOnUiThread
                result.onSuccess { value ->
                    dashboard?.connectionText?.text = "操作已完成"
                    onSuccess(value)
                }.onFailure { error ->
                    if (error is AdminClientException.Unauthorized) {
                        handleExpiredSession()
                    } else {
                        dashboard?.connectionText?.text = errorText(error)
                    }
                }
            }
        }
    }

    /** 操作成功后刷新设备与 SIM 数据并留在设备页。 */
    private fun refreshDevicesAfterOp(notice: String) {
        val client = currentClient ?: return
        val token = currentToken ?: return
        worker.execute {
            val newDevices = runCatching { client.devices(token) }.getOrDefault(devices)
            runOnUiThread {
                if (client !== currentClient || token != currentToken) return@runOnUiThread
                devices = newDevices
                dashboard?.connectionText?.text = notice
                if (selectedTab == Tab.DEVICES) {
                    showTab(Tab.DEVICES, preserveStatus = true, resetScroll = false)
                }
                refreshOpenDeviceDetail()
                deviceDetailDeviceId?.let { id -> loadSimProfiles(listOf(id), force = true) }
            }
        }
    }

    /** 一次性凭据展示对话框（创建/轮换/恢复后只显示一次）。 */
    private fun showCredentialDialog(title: String, credential: String) {
        AlertDialog.Builder(this)
            .setTitle(title)
            .setMessage("请立即复制保存，此凭据只显示一次：\n\n$credential")
            .setPositiveButton("复制凭据") { _, _ -> copyText(credential) }
            .setNegativeButton("关闭", null)
            .showStyled()
    }

    private fun showCreateDeviceDialog() {
        val types = listOf(
            "android_app" to "Android 应用",
            "root_module" to "Android Root",
            "ios_shortcut" to "iPhone 快捷指令",
            "ve_tweak" to "iOS Ve",
            "air724_mqtt" to "合宙 724 MQTT 短信上报",
            "air724" to "合宙 724 取码",
        )
        val nameInput = dialogInput(this, "设备名称，例如：客厅备用机")
        val typeSpinner = Spinner(this).apply {
            adapter = styledSpinnerAdapter(this@MainActivity, types.map { it.second })
        }
        val container = dialogContainer().apply {
            addView(nameInput, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(44)))
            addView(fieldLabel(this@MainActivity, "设备类型"), LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(12)
                bottomMargin = dp(6)
            })
            addView(spinnerBox(this@MainActivity, typeSpinner), LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(44)))
        }
        AlertDialog.Builder(this)
            .setTitle("创建设备")
            .setView(container)
            .setNegativeButton("取消", null)
            .setPositiveButton("创建") { _, _ ->
                val name = nameInput.text.toString().trim().ifEmpty { "未命名设备" }
                val clientType = types[typeSpinner.selectedItemPosition].first
                runAdminOp({ client, token -> client.createDevice(token, name, clientType) }) { created ->
                    refreshDevicesAfterOp("设备已创建")
                    showCredentialDialog("设备凭据（仅显示一次）", created.credential)
                    loadDeviceCommands(listOf(created.deviceId))
                }
            }
            .showStyled()
    }

    private fun rotateDevice(device: AdminDevice) {
        confirm("轮换凭据", "设备「${device.name}」的旧凭据将立即失效，需要重新配置采集端。确认轮换？", destructive = true) {
            runAdminOp({ client, token -> client.rotateDeviceCredential(token, device.id) }) { secret ->
                refreshDevicesAfterOp("凭据已轮换")
                showCredentialDialog("新凭据（仅显示一次）", secret)
            }
        }
    }

    private fun revokeDevice(device: AdminDevice) {
        confirm("撤销设备", "设备「${device.name}」将被停用（可恢复），停止接收其上报。确认撤销？", destructive = true) {
            runAdminOp({ client, token -> client.revokeDevice(token, device.id) }) {
                refreshDevicesAfterOp("设备已撤销")
            }
        }
    }

    private fun restoreDevice(device: AdminDevice) {
        confirm("恢复设备", "恢复设备「${device.name}」并生成新凭据。确认恢复？") {
            runAdminOp({ client, token -> client.restoreDevice(token, device.id) }) { secret ->
                refreshDevicesAfterOp("设备已恢复")
                showCredentialDialog("新凭据（仅显示一次）", secret)
            }
        }
    }

    private fun purgeDevice(device: AdminDevice) {
        confirm("永久删除", "设备「${device.name}」及其全部消息数据将被永久删除，不可恢复！确认永久删除？", destructive = true) {
            runAdminOp({ client, token -> client.purgeDevice(token, device.id) }) {
                refreshDevicesAfterOp("设备已永久删除")
            }
        }
    }

    private fun showSimEditDialog(device: AdminDevice, sim: SimProfile) {
        // 不预填脱敏号码（含 * 掩码），否则原样提交会把掩码写进平台
        val input = dialogInput(this, "输入完整手机号（支持 + 号）", InputType.TYPE_CLASS_PHONE)
        val container = dialogContainer().apply {
            addView(input, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(44)))
        }
        val dialog = AlertDialog.Builder(this)
            .setTitle("修改 SIM${sim.slotIndex + 1} 号码映射")
            .setMessage("设备「${device.name}」当前映射：${sim.phoneNumberMasked ?: "未识别"}。输入新的完整号码。")
            .setView(container)
            .setNegativeButton("取消", null)
            .setPositiveButton("保存", null)
            .showStyled()
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val phone = input.text.toString().trim()
            if (!phone.matches(Regex("^\\+?[0-9\\s().-]{5,20}$"))) {
                input.error = "手机号格式无效，请输入完整号码"
                return@setOnClickListener
            }
            dialog.dismiss()
            runAdminOp({ client, token -> client.upsertSimProfile(token, device.id, sim.slotIndex, phone) }) {
                refreshDevicesAfterOp("SIM 号码映射已保存")
            }
        }
    }

    private fun deleteSimMapping(device: AdminDevice, sim: SimProfile) {
        confirm("删除映射", "删除设备「${device.name}」SIM${sim.slotIndex + 1} 的手机号映射，之后该卡槽号码将显示为未识别。确认删除？", destructive = true) {
            runAdminOp({ client, token -> client.deleteSimProfile(token, device.id, sim.slotIndex) }) {
                refreshDevicesAfterOp("SIM 号码映射已删除")
            }
        }
    }

    private fun showEnrollmentQrDialog(device: AdminDevice) {
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(6), dp(20), 0)
        }
        val loading = bodyText(this, "正在向平台请求一次性配置二维码…").apply {
            gravity = Gravity.CENTER
            setPadding(dp(20), dp(24), dp(20), dp(24))
        }
        container.addView(loading)
        val dialog = AlertDialog.Builder(this)
            .setTitle("扫码配置 · ${device.name}")
            .setView(container)
            .setNegativeButton("关闭", null)
            .setPositiveButton("复制扫码内容", null)
            .showStyled()
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).isEnabled = false
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener { }
        runAdminOp({ client, token -> client.createEnrollmentQr(token, device.id) }) { qr ->
            if (!dialog.isShowing) return@runAdminOp
            val bitmap = runCatching { renderQrBitmap(qr.qrText, dp(240)) }.getOrNull()
            if (bitmap == null) {
                loading.text = "本地绘制二维码失败，请关闭后重试。"
                return@runAdminOp
            }
            container.removeAllViews()
            val qrImage = android.widget.ImageView(this).apply {
                setImageBitmap(bitmap)
                adjustViewBounds = true
            }
            container.addView(qrImage, LinearLayout.LayoutParams(dp(250), dp(250)).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                topMargin = dp(8)
            })
            val targetHint = when (device.clientType) {
                "android_app" -> "适用端：安卓采集端 App（请用采集端「扫码自动配置」扫；Root 模块请勿扫此码）"
                "root_module" -> "适用端：Root 模块控制台（请粘贴到 Root 模块导入；安卓采集端 App 请勿扫此码）"
                else -> "适用端类型：${device.clientType}"
            }
            val expiry = bodyText(
                this,
                "设备：${qr.deviceName} · 5 分钟内有效且只能成功使用一次。\n" +
                    "$targetHint\n" +
                    "注意：对同一设备重新生成二维码，会使上一张未使用的旧二维码立即失效；请直接扫最新这一张。\n" +
                    "Android 采集端：点“扫描后台二维码自动配置”（另一台手机直接扫屏幕，或截屏后从相册识别）。\n" +
                    "Root 模块：在模块控制台扫码或粘贴扫码内容导入。\n\n${qr.qrText}",
            ).apply { setTextIsSelectable(true) }
            container.addView(expiry, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(10)
            })
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).apply {
                isEnabled = true
                setOnClickListener {
                    copyText(qr.qrText)
                    Toast.makeText(this@MainActivity, "扫码内容已复制", Toast.LENGTH_SHORT).show()
                }
            }
        }
    }
    private fun renderQrBitmap(text: String, sizePx: Int): android.graphics.Bitmap {
        val matrix = com.google.zxing.qrcode.QRCodeWriter().encode(
            text,
            com.google.zxing.BarcodeFormat.QR_CODE,
            sizePx,
            sizePx,
        )
        val w = matrix.width
        val h = matrix.height
        val pixels = IntArray(w * h)
        for (y in 0 until h) {
            for (x in 0 until w) {
                pixels[y * w + x] = if (matrix.get(x, y)) Color.rgb(15, 23, 42) else Color.WHITE
            }
        }
        return android.graphics.Bitmap.createBitmap(pixels, w, h, android.graphics.Bitmap.Config.ARGB_8888)
    }

    private fun toggleMessageRead(message: AdminMessage) {
        val markRead = message.readAt == null
        runAdminOp({ client, token -> client.setMessageRead(token, message.id, markRead) }) { readAt ->
            timeline.merge(listOf(message.copy(readAt = readAt)))
            if (searchResults.any { it.id == message.id }) {
                searchResults = searchResults.map { if (it.id == message.id) it.copy(readAt = readAt) else it }
            }
            dashboard?.connectionText?.text = if (markRead) "已标为已读" else "已标为未读"
            showTab(Tab.MESSAGES)
        }
    }

    private fun deleteMessage(message: AdminMessage) {
        confirm("删除云端短信", "删除平台服务器上这条来自 ${message.sender} 的云端记录？不会删除手机本地短信，此操作不可恢复。", destructive = true) {
            runAdminOp({ client, token -> client.deleteMessage(token, message.id) }) {
                timeline.remove(message.id)
                if (messageKeyword.isNotBlank()) {
                    searchMessages(messageKeyword)
                    dashboard?.connectionText?.text = "短信已删除，正在同步最新搜索结果"
                } else {
                    dashboard?.connectionText?.text = "短信已删除"
                    if (selectedTab == Tab.MESSAGES) showTab(Tab.MESSAGES, resetScroll = false)
                }
                Toast.makeText(this, "已删除该条云端短信记录", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun bulkDeleteMessages() {
        val searching = messageKeyword.isNotBlank()
        val loaded = (if (searching) searchResults else timeline.items()).distinctBy { it.id }
        if (loaded.isEmpty()) {
            dashboard?.connectionText?.text = if (searching) "当前搜索结果没有可删除的短信" else "当前列表没有可删除的短信"
            return
        }
        val confirmTitle = if (searching) "批量删除搜索结果" else "批量删除"
        val confirmMessage = if (searching) {
            "将仅删除当前正文关键词「$messageKeyword」搜索结果中已展示并加载的 ${loaded.size} 条短信，不会影响未展示或未匹配的其他短信。此操作不可恢复，确认批量删除？"
        } else {
            "将删除当前列表已加载的全部 ${loaded.size} 条短信，此操作不可恢复！确认批量删除？"
        }
        confirm(confirmTitle, confirmMessage, destructive = true) {
            runAdminOp({ client, token ->
                // 后端单次批量删除上限 500 条（RelayAdminClient.bulkDeleteMessages 内 require 校验）。
                // 时间线最多可累积 5000 条，此前直接把整个列表发过去会在 >500 时抛异常、
                // 整次操作一条都删不掉。这里按 500 分片串行提交并累加实际删除条数。
                val ids = loaded.map { it.id }
                ids.chunked(BULK_DELETE_CHUNK).sumOf { chunk ->
                    client.bulkDeleteMessages(token, chunk)
                }
            }) { deleted ->
                val deletedIds = loaded.map { it.id }
                timeline.removeAll(deletedIds)
                if (messageKeyword.isNotBlank()) {
                    val currentKeyword = messageKeyword
                    searchMessages(currentKeyword)
                    dashboard?.connectionText?.text = "已删除 $deleted 条短信，正在同步最新搜索结果"
                } else {
                    dashboard?.connectionText?.text = "已批量删除 $deleted 条短信"
                    if (selectedTab == Tab.MESSAGES) showTab(Tab.MESSAGES, resetScroll = false)
                }
                Toast.makeText(this, "已批量删除 $deleted 条云端短信记录", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun runRetentionCleanup() {
        confirm("数据保留清理", "按平台保留策略清理过期短信（正文脱敏），此操作不可恢复。确认执行？", destructive = true) {
            runAdminOp({ client, token -> client.runRetention(token) }) { redacted ->
                dashboard?.connectionText?.text = "数据保留清理完成，处理 $redacted 条消息"
            }
        }
    }

    /**
     * 下发远程控制指令。结果不在同一次请求里返回 —— Android 应用 / Root 模块通过约 20 秒
     * 周期领取并执行，所以这里只确认"已下发"，再由 loadDeviceCommands 刷新回传结果。
     */
    private fun sendDeviceCommand(device: AdminDevice, commandType: String) {
        val label = commandTypeLabel(commandType)
        confirm("下发指令", "向设备「${device.name}」下发「$label」？设备需在线运行采集端，并在采集端内开启了该指令授权。") {
            runAdminOp({ client, token -> client.createDeviceCommand(token, device.id, commandType) }) { command ->
                deviceCommands = deviceCommands + (device.id to (listOf(command) + deviceCommands[device.id].orEmpty()))
                dashboard?.connectionText?.text = "「$label」已下发，等待设备领取执行：约 20 秒一次（最长不超过约 1 分钟）"
                if (selectedTab == Tab.DEVICES) showTab(Tab.DEVICES, preserveStatus = true, resetScroll = false)
                refreshOpenDeviceDetail()
                loadDeviceCommands(listOf(device.id))
            }
        }
    }

    private fun deleteDeviceCommand(device: AdminDevice, command: DeviceCommand) {
        confirm(
            "删除指令记录",
            "确认删除「${device.name}」的这条指令记录（含该指令的回传结果）？不影响平台「短信记录」和手机本地短信。",
            destructive = true,
        ) {
            runAdminOp({ client, token -> client.deleteDeviceCommand(token, device.id, command.id) }) {
                deviceCommands = deviceCommands + (device.id to deviceCommands[device.id].orEmpty().filterNot { it.id == command.id })
                if (selectedTab == Tab.DEVICES) showTab(Tab.DEVICES, resetScroll = false)
                dashboard?.connectionText?.text = "已删除该指令记录"
                Toast.makeText(this, "已删除该指令记录", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun clearDeviceCommands(device: AdminDevice) {
        confirm(
            "清空远程指令记录",
            "确认清空「${device.name}」的全部远程指令记录（含「查最近短信」指令回传明细）？\n\n" +
                "注意：这里只删除指令记录，不删除已上报到中转平台的短信记录（清平台短信请点旁边的「清除平台短信」），也不删手机本地短信。",
            destructive = true,
        ) {
            runAdminOp({ client, token -> client.clearDeviceCommands(token, device.id) }) { count ->
                deviceCommands = deviceCommands + (device.id to emptyList())
                if (selectedTab == Tab.DEVICES) {
                    showTab(Tab.DEVICES, preserveStatus = true, resetScroll = false)
                }
                dashboard?.connectionText?.text = "已清空 $count 条远程指令记录（已保持当前位置）"
                Toast.makeText(this, "已清空 $count 条指令记录", Toast.LENGTH_SHORT).show()
            }
        }
    }

    /** 清除平台服务器上该设备的短信记录（非手机本地、非指令记录）。 */
    private fun clearDevicePlatformSms(device: AdminDevice) {
        confirm(
            "清除平台云端短信记录",
            "将删除短信中转平台服务器上「${device.name}」的全部短信记录（含未加载出的历史旧记录和对应取码池条目），不可恢复！\n\n" +
                "• 不会删除手机本地的短信；\n" +
                "• 不会删除远程控制指令记录；\n" +
                "• 其他设备的短信不受影响。\n\n确认清除该设备在平台上的全部短信？",
            destructive = true,
        ) {
            runAdminOp({ client, token -> client.deleteDeviceMessages(token, device.id) }) { deleted ->
                timeline.removeForDevice(device.id)
                if (messageKeyword.isNotBlank()) {
                    searchResults = searchResults.filterNot { it.deviceId == device.id }
                }
                if (selectedTab == Tab.DEVICES) {
                    showTab(Tab.DEVICES, preserveStatus = true, resetScroll = false)
                }
                dashboard?.connectionText?.text = "已清除平台云端「${device.name}」的 $deleted 条短信记录（未删手机本地）"
                Toast.makeText(this, "已清除平台云端 $deleted 条短信记录", Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun openDevicePlatformSms(device: AdminDevice) {
        if (messageKeyword.isNotBlank()) clearSearchState()
        selectedDeviceId = device.id
        selectedSimSlot = null
        resetMessageHistory()
        restartMessageSocket()
        // Load full first page immediately so the SMS tab shows server records (not empty timeline).
        val client = currentClient ?: return
        val token = currentToken ?: return
        worker.execute {
            val page = runCatching { client.messages(token, device.id, null, cursor = null, limit = 500) }.getOrDefault(emptyList())
            runOnUiThread {
                if (client !== currentClient || token != currentToken) return@runOnUiThread
                timeline.merge(page)
                messageHistoryOffset = page.size
                messageHistoryHasMore = page.size >= 500
                showTab(Tab.MESSAGES, preserveStatus = true, resetScroll = true)
            }
        }
    }

    private fun confirmClearDevicePlatformSmsFromMessage(message: AdminMessage) {
        val device = devices.firstOrNull { it.id == message.deviceId }
        if (device != null) {
            clearDevicePlatformSms(device)
        } else {
            confirm(
                "清除该平台设备记录",
                "将删除平台服务器上设备 ${message.deviceId} 的全部云端短信记录（不删手机本地），确认清除？",
                destructive = true,
            ) {
                val deviceId = message.deviceId
                runAdminOp({ client, token -> client.deleteDeviceMessages(token, deviceId) }) { deleted ->
                    timeline.removeForDevice(deviceId)
                    dashboard?.connectionText?.text = "已清除平台云端 $deleted 条短信记录（未删手机本地）"
                    if (selectedTab == Tab.MESSAGES) showTab(Tab.MESSAGES, resetScroll = false)
                }
            }
        }
    }

    private fun loadVoiceOverview() {
        if (voiceOverviewLoading) return
        val client = currentClient ?: return
        val token = currentToken ?: return
        voiceOverviewLoading = true
        voiceRequestedOnce = true
        val targets = devices.filter { it.active && supportsVoicePolicy(it.clientType) }
        worker.execute {
            val asr = runCatching { client.voiceAsrSettings(token) }.getOrNull()
            val policies = targets.associate { dev ->
                dev.id to runCatching { client.deviceVoicePolicy(token, dev.id) }.getOrNull()
            }.filterValues { it != null }.mapValues { it.value!! }
            val msgs = runCatching { client.voiceMessages(token, 30) }.getOrDefault(emptyList())
            runOnUiThread {
                voiceOverviewLoading = false
                if (client !== currentClient || token != currentToken) return@runOnUiThread
                if (asr != null) voiceAsrSummary = asr
                voicePolicies = voicePolicies + policies
                voiceMessages = msgs
                if (selectedTab == Tab.VOICE) showTab(Tab.VOICE)
            }
        }
    }

    private fun openDeviceVoiceWindow(device: AdminDevice, ttlSeconds: Int) {
        runAdminOp({ client, token -> client.openDeviceVoiceWindow(token, device.id, ttlSeconds) }) { updated ->
            voicePolicies = voicePolicies + (device.id to updated)
            dashboard?.connectionText?.text = "已为「${device.name}」开启 ${updated.windowRemainingSeconds} 秒接听窗口"
            if (selectedTab == Tab.VOICE) showTab(Tab.VOICE)
        }
    }

    private fun setDeviceVoiceMode(device: AdminDevice, enabled: Boolean, mode: String) {
        val current = voicePolicies[device.id]
        runAdminOp({ client, token ->
            client.updateDeviceVoicePolicy(
                token = token,
                deviceId = device.id,
                enabled = enabled,
                mode = mode,
                answerDelaySeconds = current?.answerDelaySeconds ?: 2,
                maxRecordSeconds = current?.maxRecordSeconds ?: 30,
                autoHangup = current?.autoHangup ?: true,
                callerPrefixes = current?.callerPrefixes ?: listOf("95", "400", "106", "0"),
                allowUnknownCallers = current?.allowUnknownCallers ?: true,
            )
        }) { updated ->
            voicePolicies = voicePolicies + (device.id to updated)
            dashboard?.connectionText?.text = "已更新「${device.name}」语音接听策略"
            if (selectedTab == Tab.VOICE) showTab(Tab.VOICE)
        }
    }

    /** 拉取指定设备的指令记录（含已回传结果）；失败静默保留旧数据，不打断页面。 */
    private fun loadDeviceCommands(deviceIds: List<String>) {
        if (deviceIds.isEmpty()) return
        val client = currentClient ?: return
        val token = currentToken ?: return
        val toLoad = deviceIds.distinct().filter { id -> commandsInflight.add(id) }
        for (id in toLoad) {
            worker.execute {
                val result = runCatching { client.deviceCommands(token, id) }
                runOnUiThread {
                    commandsInflight.remove(id)
                    if (client !== currentClient || token != currentToken) return@runOnUiThread
                    result.onSuccess { list ->
                        deviceCommands = deviceCommands + (id to list)
                    }
                    refreshOpenDeviceDetail()
                }
            }
        }
    }

    private fun loadApiClients() {
        apiClientsRequested = true
        val client = currentClient ?: return
        val token = currentToken ?: return
        worker.execute {
            val result = runCatching { client.listApiClients(token) }
            runOnUiThread {
                if (client !== currentClient || token != currentToken) return@runOnUiThread
                result.onSuccess { clients ->
                    apiClients = clients
                    if (selectedTab == Tab.API) showTab(Tab.API)
                }.onFailure { error ->
                    if (error is AdminClientException.Unauthorized) handleExpiredSession()
                }
            }
        }
    }

    private fun createApiToken() {
        confirm("新建脚本令牌", "将创建一个新的脚本 API 令牌（srh_api_ 开头），用于外部脚本取码。确认创建？") {
            runAdminOp({ client, token -> client.createApiClient(token) }) { newToken ->
                loadApiClients()
                showCredentialDialog("脚本 API 令牌（仅显示一次）", newToken)
            }
        }
    }

    private fun showAdminAccountDialog() {
        val passwordInputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        val currentInput = dialogInput(this, "当前密码（必填）", passwordInputType)
        val usernameInput = dialogInput(this, "新用户名（留空则不修改）")
        val passwordInput = dialogInput(this, "新密码（留空则不修改）", passwordInputType)
        val container = dialogContainer().apply {
            addView(currentInput, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(44)))
            addView(usernameInput, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(44)).apply {
                topMargin = dp(10)
            })
            addView(passwordInput, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(44)).apply {
                topMargin = dp(10)
            })
        }
        val dialog = AlertDialog.Builder(this)
            .setTitle("修改管理员账号")
            .setMessage("修改成功后需要重新登录。")
            .setView(container)
            .setNegativeButton("取消", null)
            .setPositiveButton("确认修改", null)
            .showStyled()
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val currentPassword = currentInput.text.toString()
            val newUsername = usernameInput.text.toString().trim().takeIf { it.isNotEmpty() }
            val newPassword = passwordInput.text.toString().takeIf { it.isNotEmpty() }
            when {
                currentPassword.isBlank() -> currentInput.error = "请输入当前密码"
                newUsername == null && newPassword == null -> passwordInput.error = "新用户名和新密码至少填写一项"
                else -> {
                    currentInput.error = null
                    usernameInput.error = null
                    passwordInput.error = null
                    dialog.dismiss()
                    runAdminOp({ client, token ->
                        client.updateAdminAccount(token, currentPassword, newUsername, newPassword)
                    }) {
                        logout()
                        platformScreen?.statusText?.text = "管理员账号已修改，请用新凭据重新登录"
                    }
                }
            }
        }
    }

    private fun dialogContainer(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(20), dp(6), dp(20), 0)
    }

    private fun AlertDialog.Builder.showStyled(destructive: Boolean = false): AlertDialog {
        val dialog = show()
        styleDialogButtons(dialog, destructive)
        return dialog
    }

    private fun handleExpiredSession() {
        currentProfileId?.let(profileStore::clearSession)
        currentToken = null
        currentClient = null
        showLogin("登录会话已失效，请重新输入管理员密码")
    }

    private fun logout() {
        stopMessageSocket()
        currentProfileId?.let(profileStore::clearSession)
        currentToken = null
        currentClient = null
        runtime = null
        devices = emptyList()
        simProfiles = emptyMap()
        releases = emptyMap()
        timeline.clear()
        showLogin("已退出登录")
    }

    private fun connectionLabel(): String = when (connectionState) {
        ConnectionState.DISCONNECTED -> "实时连接未启动"
        ConnectionState.CONNECTING -> "实时连接中…"
        ConnectionState.CONNECTED -> if (selectedDeviceId == null) "实时短信已连接（全部设备）" else "实时短信已连接"
        ConnectionState.RECOVERING -> "正在同步最近短信…"
        ConnectionState.AUTHENTICATION_FAILED -> "管理员会话失效"
        ConnectionState.ERROR -> "实时连接异常，正在重连"
    }.let { status ->
        val diagnostics = messageDiagnostics.takeIf { it.isNotBlank() }
        if (diagnostics == null) status else status + "\n" + diagnostics
    }

    private fun copyText(value: String) {
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText("Relay Hub", value))
        Toast.makeText(this, "已复制到剪贴板", Toast.LENGTH_SHORT).show()
    }

    private fun errorText(error: Throwable): String = when (error) {
        is AdminClientException.Unauthorized -> "管理员用户名、密码或会话无效\n请求地址：" + error.url
        is AdminClientException.NetworkFailure -> "无法连接平台，请检查地址、端口、网络和 HTTPS 证书\n请求地址：" + error.url + (error.reason?.let { "\n系统原因：$it" }.orEmpty())
        is AdminClientException.HttpFailure -> buildString {
            append("平台请求失败，HTTP ").append(error.statusCode)
            val detail = when {
                !error.serverMessage.isNullOrBlank() -> error.serverMessage
                !error.serverCode.isNullOrBlank() -> error.serverCode
                else -> null
            }
            if (!detail.isNullOrBlank()) append("\n原因：").append(detail)
            append("\n请求地址：").append(error.url)
        }
        is AdminClientException.InvalidResponse -> "平台返回了无法识别的数据\n请求地址：" + error.url
        is IllegalArgumentException -> error.message ?: "输入内容无效"
        else -> "操作失败：" + (error.message ?: error.javaClass.simpleName)
    }

    private companion object {
        const val LOG_TAG = "RelayManager"

        /** 后端 /admin/messages/bulk-delete 单次上限，必须与 RelayAdminClient 的 require 保持一致。 */
        const val BULK_DELETE_CHUNK = 500
        const val SEARCH_PAGE_SIZE = 500

        /** 自托管服务无统一公网域名；仅在完全未填写/保存/连接任何服务器时回退到模拟器宿主机默认端口。 */
        const val DEFAULT_UPDATE_BASE_URL = "http://10.0.2.2:39300"
    }

    private enum class Tab(val navLabel: String, val headerTitle: String, val headerSubtitle: String) {
        PLATFORM("平台", "平台状态", "运行概况、服务健康与版本更新"),
        MESSAGES("短信", "短信", "实时短信与验证码管理"),
        VOICE("语音", "语音验证码", "识别引擎、接听窗口与来电记录"),
        DEVICES("设备", "设备与 SIM", "设备接入、号码映射与远程指令"),
        API("接口", "接口与令牌", "接口地址与脚本 API 令牌管理"),
    }

    private data class Snapshot(
        val runtime: RuntimeInfo,
        val devices: List<AdminDevice>,
        val releases: Map<String, List<ReleaseEntry>>,
    )

    private data class LoginResult(
        val client: RelayAdminClient,
        val token: String,
        val snapshot: Snapshot,
    )
}
