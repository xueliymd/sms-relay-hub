package io.smsrelay.manager.ui

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import io.smsrelay.manager.R

class DashboardScreen(
    context: Context,
    onPlatform: () -> Unit,
    onMessages: () -> Unit,
    onVoice: () -> Unit,
    onDevices: () -> Unit,
    onApi: () -> Unit,
    onLogout: () -> Unit,
    onRefresh: () -> Unit = {},
) {
    val warningText = TextView(context)
    val connectionText = TextView(context)
    val content = FrameLayout(context)
    val view: View

    private val pageTitle = TextView(context)
    private val pageSubtitle = TextView(context)
    private val navItems = LinkedHashMap<String, NavItemViews>()
    private val tabScrollPositions = HashMap<String, Int>()
    private var shownKey: String? = null
    private var pendingScrollKey: String? = null

    init {
        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(uiColor(UiColors.BACKGROUND))
        }

        val topBar = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.START
            setPadding(context.dp(16), context.dp(10), context.dp(16), context.dp(6))
            setBackgroundColor(uiColor(UiColors.BACKGROUND))
        }
        val titleColumn = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
        }
        pageTitle.apply {
            textSize = 22f
            setTypeface(null, Typeface.BOLD)
            setTextColor(uiColor(UiColors.TEXT_PRIMARY))
            includeFontPadding = false
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        pageSubtitle.apply {
            textSize = 12.5f
            setTextColor(uiColor(UiColors.TEXT_MUTED))
            includeFontPadding = false
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setPadding(0, context.dp(4), 0, 0)
        }
        titleColumn.addView(pageTitle)
        titleColumn.addView(pageSubtitle)
        topBar.addView(
            titleColumn,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT),
        )

        // Right-aligned, below the title/subtitle row so neither button sits at
        // the very top beside the clock/battery. Icon + explicit text labels
        // match normal Android button affordances.
        val headerActions = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END or Gravity.CENTER_VERTICAL
        }
        headerActions.addView(
            headerTextActionButton(
                context,
                iconRes = R.drawable.ic_refresh,
                label = "刷新",
                description = "刷新当前页",
                fillHex = "#EEF4FF",
                strokeHex = "#DCE8FF",
                tintHex = UiColors.PRIMARY_DARK,
                action = onRefresh,
            ),
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, context.dp(34)).apply {
                marginEnd = context.dp(8)
            },
        )
        headerActions.addView(
            headerTextActionButton(
                context,
                iconRes = R.drawable.ic_logout,
                label = "退出",
                description = "退出登录",
                fillHex = "#F3F4F6",
                strokeHex = "#E5E7EB",
                tintHex = "#374151",
                action = onLogout,
            ),
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, context.dp(34)),
        )
        topBar.addView(
            headerActions,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = context.dp(8)
            },
        )

        connectionText.apply {
            textSize = 12f
            setTextColor(uiColor("#1E40AF"))
            gravity = Gravity.CENTER_VERTICAL
            includeFontPadding = false
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            minHeight = context.dp(28)
            setPadding(context.dp(11), context.dp(6), context.dp(11), context.dp(6))
            background = roundedBg(context, "#EEF4FF", "#DBEAFE", 10)
            contentDescription = "当前状态，点击展开或收起完整信息"
            setOnClickListener {
                maxLines = if (maxLines == 1) 3 else 1
            }
        }
        root.addView(topBar)
        root.addView(
            connectionText,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                marginStart = context.dp(16)
                marginEnd = context.dp(16)
                bottomMargin = context.dp(6)
            },
        )

        warningText.apply {
            textSize = 12f
            setTextColor(uiColor("#B45309"))
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            setPadding(context.dp(11), context.dp(8), context.dp(11), context.dp(8))
            background = roundedBg(context, "#FFFBEB", "#FDE68A", 10)
            visibility = View.GONE
        }
        root.addView(
            warningText,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                marginStart = context.dp(16)
                marginEnd = context.dp(16)
                bottomMargin = context.dp(6)
            },
        )

        content.setBackgroundColor(uiColor(UiColors.BACKGROUND))
        root.addView(
            content,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f),
        )

        val bottomBar = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.WHITE)
            setPadding(0, 0, 0, 0)
        }
        bottomBar.addView(
            View(context).apply { setBackgroundColor(uiColor(UiColors.BORDER)) },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, context.dp(1)),
        )
        val tabsRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(context.dp(8), 0, context.dp(8), 0)
        }
        listOf(
            Triple("短信", R.drawable.ic_message, onMessages),
            Triple("语音", R.drawable.ic_mic, onVoice),
            Triple("设备", R.drawable.ic_devices, onDevices),
            Triple("平台", R.drawable.ic_platform, onPlatform),
            Triple("接口", R.drawable.ic_api, onApi),
        ).forEach { (label, iconRes, action) ->
            val item = buildNavItem(context, label, iconRes, action)
            navItems[label] = item
            tabsRow.addView(
                item.slot,
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f).apply {
                    marginStart = context.dp(2)
                    marginEnd = context.dp(2)
                },
            )
        }
        bottomBar.addView(
            tabsRow,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, context.dp(60)),
        )
        root.addView(bottomBar)

        applyPageInsets(root, topBar, bottomBar, content)
        view = root
    }

    fun configureHeader(titleValue: String, subtitleValue: String) {
        pageTitle.text = titleValue
        pageSubtitle.text = subtitleValue
    }

    fun highlightTab(activeLabel: String) {
        navItems.forEach { (label, item) ->
            val selected = label == activeLabel
            item.pill.background = if (selected) {
                roundedBg(item.pill.context, "#E8F0FE", null, 14)
            } else {
                null
            }
            val tint = if (selected) UiColors.PRIMARY else UiColors.TEXT_MUTED
            item.icon.imageTintList = ColorStateList.valueOf(uiColor(tint))
            item.label.setTextColor(uiColor(tint))
            item.label.setTypeface(null, if (selected) Typeface.BOLD else Typeface.NORMAL)
            item.slot.isSelected = selected
        }
    }

    fun show(view: View, pageKey: String = "", resetScroll: Boolean = false) {
        if (content.childCount == 1 && content.getChildAt(0) === view) return
        val currentKey = shownKey
        // Always remember the current tab's scroll position before detaching its view — both when
        // switching to a different tab AND when re-rendering the same tab after a button click.
        if (currentKey != null && currentKey.isNotEmpty()) {
            captureScrollPosition(content.getChildAt(0))?.let { tabScrollPositions[currentKey] = it }
        }
        content.removeAllViews()
        content.addView(view, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        shownKey = pageKey
        pendingScrollKey = pageKey
        val saved = if (!resetScroll && pageKey.isNotEmpty()) tabScrollPositions[pageKey] ?: 0 else 0
        if (saved <= 0) return
        // Restore BEFORE first draw, after child views have been measured/laid out.
        // Plain view.post{} ran before ScrollView child height was known, so scrollTo(0, saved)
        // got clamped to 0 and every action appeared to jump to the top.
        val treeObserver = view.viewTreeObserver
        val listener = object : android.view.ViewTreeObserver.OnPreDrawListener {
            override fun onPreDraw(): Boolean {
                if (view.viewTreeObserver.isAlive) view.viewTreeObserver.removeOnPreDrawListener(this)
                if (pendingScrollKey == pageKey) {
                    restoreScrollPosition(view, saved)
                }
                return true
            }
        }
        treeObserver.addOnPreDrawListener(listener)
    }

    private fun captureScrollPosition(root: View?): Int? {
        if (root is android.widget.ScrollView) return root.scrollY
        if (root is android.widget.AbsListView) {
            val child = root.getChildAt(0)
            val first = root.firstVisiblePosition
            return if (child == null) first * 10000 else first * 10000 + (-child.top).coerceAtLeast(0)
        }
        if (root is ViewGroup) {
            for (i in 0 until root.childCount) {
                captureScrollPosition(root.getChildAt(i))?.let { return it }
            }
        }
        return null
    }

    private fun restoreScrollPosition(root: View?, saved: Int) {
        if (root == null) return
        if (root is android.widget.ScrollView) {
            root.scrollTo(0, saved)
            return
        }
        if (root is android.widget.AbsListView) {
            val pos = (saved / 10000).coerceAtLeast(0)
            val topOffset = (saved % 10000).coerceAtLeast(0)
            if (root.count > 0) root.setSelectionFromTop(pos.coerceAtMost(root.count - 1), -topOffset)
            return
        }
        if (root is ViewGroup) {
            for (i in 0 until root.childCount) {
                if (containsScroller(root.getChildAt(i))) {
                    restoreScrollPosition(root.getChildAt(i), saved)
                    return
                }
            }
        }
    }

    private fun containsScroller(root: View?): Boolean {
        if (root is android.widget.ScrollView || root is android.widget.AbsListView) return true
        if (root is ViewGroup) {
            for (i in 0 until root.childCount) {
                if (containsScroller(root.getChildAt(i))) return true
            }
        }
        return false
    }

    private fun buildNavItem(context: Context, label: String, iconRes: Int, action: () -> Unit): NavItemViews {
        val pill = FrameLayout(context)
        val icon = ImageView(context).apply {
            setImageResource(iconRes)
            scaleType = ImageView.ScaleType.CENTER_INSIDE
        }
        pill.addView(icon, FrameLayout.LayoutParams(context.dp(22), context.dp(22), Gravity.CENTER))

        val textView = TextView(context).apply {
            text = label
            textSize = 11f
            gravity = Gravity.CENTER
            textAlignment = View.TEXT_ALIGNMENT_CENTER
            includeFontPadding = false
            maxLines = 1
            setSingleLine(true)
        }
        val slot = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            isClickable = true
            isFocusable = true
            contentDescription = "$label 标签"
            background = rippleBackground(context, "#00000000", null, 14)
            setOnClickListener { action() }
            addView(pill, LinearLayout.LayoutParams(context.dp(54), context.dp(28)))
            addView(
                textView,
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    topMargin = context.dp(3)
                },
            )
        }
        return NavItemViews(slot, pill, icon, textView)
    }

    private data class NavItemViews(
        val slot: LinearLayout,
        val pill: FrameLayout,
        val icon: ImageView,
        val label: TextView,
    )

    private fun headerTextActionButton(
        context: Context,
        iconRes: Int,
        label: String,
        description: String,
        fillHex: String,
        strokeHex: String,
        tintHex: String,
        action: () -> Unit,
    ): LinearLayout = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER
        minimumHeight = context.dp(34)
        setPadding(context.dp(12), 0, context.dp(12), 0)
        background = rippleBackground(context, fillHex, strokeHex, 17)
        contentDescription = description
        tooltipText = description
        isClickable = true
        isFocusable = true
        setOnClickListener { action() }
        addView(
            ImageView(context).apply {
                setImageResource(iconRes)
                imageTintList = ColorStateList.valueOf(uiColor(tintHex))
                scaleType = ImageView.ScaleType.CENTER_INSIDE
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            },
            LinearLayout.LayoutParams(context.dp(16), context.dp(16)).apply {
                marginEnd = context.dp(5)
            },
        )
        addView(
            TextView(context).apply {
                text = label
                textSize = 12.5f
                setTypeface(null, Typeface.BOLD)
                setTextColor(uiColor(tintHex))
                includeFontPadding = false
                maxLines = 1
                setSingleLine(true)
            },
        )
    }
}
