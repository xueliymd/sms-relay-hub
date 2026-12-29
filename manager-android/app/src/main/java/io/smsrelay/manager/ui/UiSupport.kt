package io.smsrelay.manager.ui

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.text.InputType
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import androidx.appcompat.widget.SwitchCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import io.smsrelay.manager.R

internal object UiColors {
    const val BACKGROUND = "#F7F8FC"
    const val SURFACE = "#FFFFFF"
    const val BORDER = "#ECEEF4"
    const val BORDER_STRONG = "#DDE3F0"
    const val TEXT_PRIMARY = "#111827"
    const val TEXT_SECONDARY = "#4B5563"
    const val TEXT_MUTED = "#6B7280"
    const val PRIMARY = "#2563EB"
    const val PRIMARY_DARK = "#1D4ED8"
    const val PRIMARY_SOFT = "#EFF6FF"
    const val DANGER = "#DC2626"
    const val DANGER_SOFT = "#FEF2F2"
}

internal enum class BadgeTone {
    BLUE,
    GREEN,
    AMBER,
    RED,
    GRAY,
}

internal fun uiColor(hex: String): Int = Color.parseColor(hex)

internal fun Context.dp(value: Int): Int = (value * resources.displayMetrics.density + 0.5f).toInt()

private fun View.edges(): InsetEdges = InsetEdges(paddingLeft, paddingTop, paddingRight, paddingBottom)

internal fun applyPageInsets(
    root: View,
    topBar: View,
    bottomBar: View? = null,
    contentView: View? = null,
) {
    val topBase = topBar.edges()
    val bottomBase = bottomBar?.edges()
    val contentBase = contentView?.edges()
    ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
        // On Android 15 edge-to-edge with AppCompat NoActionBar, action_bar_root
        // (FitWindowsLinearLayout) consumes systemBars before they reach our child
        // root. Reading unconsumed root window insets guarantees status/cutout
        // top inset and navigation bar bottom inset are never zeroed by a parent.
        val effectiveInsets = ViewCompat.getRootWindowInsets(v) ?: insets
        val barsCompat = effectiveInsets.getInsets(
            WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout(),
        )
        val bars = InsetEdges(barsCompat.left, barsCompat.top, barsCompat.right, barsCompat.bottom)
        val imeBottom = maxOf(
            insets.getInsets(WindowInsetsCompat.Type.ime()).bottom,
            effectiveInsets.getInsets(WindowInsetsCompat.Type.ime()).bottom,
        )

        val topEdges = PageInsetResolver.topBar(topBase, bars)
        topBar.setPadding(topEdges.left, topEdges.top, topEdges.right, topEdges.bottom)

        if (bottomBar != null && bottomBase != null) {
            val bottomEdges = PageInsetResolver.bottomBar(bottomBase, bars, imeBottom)
            bottomBar.setPadding(bottomEdges.left, bottomEdges.top, bottomEdges.right, bottomEdges.bottom)
        }

        if (contentView != null && contentBase != null) {
            val contentEdges = if (bottomBar == null) {
                PageInsetResolver.contentWithoutBottomBar(contentBase, bars, imeBottom)
            } else {
                PageInsetResolver.contentWithBottomBar(contentBase, bars)
            }
            contentView.setPadding(contentEdges.left, contentEdges.top, contentEdges.right, contentEdges.bottom)
        }
        insets
    }
    root.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
        override fun onViewAttachedToWindow(v: View) {
            ViewCompat.requestApplyInsets(v)
        }

        override fun onViewDetachedFromWindow(v: View) = Unit
    })
    ViewCompat.requestApplyInsets(root)
}

internal fun roundedBg(
    context: Context,
    fillHex: String,
    strokeHex: String? = null,
    radiusDp: Int = 16,
): GradientDrawable = GradientDrawable().apply {
    shape = GradientDrawable.RECTANGLE
    cornerRadius = context.dp(radiusDp).toFloat()
    setColor(uiColor(fillHex))
    if (strokeHex != null) setStroke(context.dp(1), uiColor(strokeHex))
}

internal fun rippleBackground(
    context: Context,
    fillHex: String,
    strokeHex: String? = null,
    radiusDp: Int = 12,
): RippleDrawable = RippleDrawable(
    ColorStateList.valueOf(uiColor("#1F2563EB")),
    roundedBg(context, fillHex, strokeHex, radiusDp),
    null,
)

internal fun vertical(context: Context, padding: Int = 16): LinearLayout = LinearLayout(context).apply {
    orientation = LinearLayout.VERTICAL
    setBackgroundColor(uiColor(UiColors.BACKGROUND))
    setPadding(context.dp(padding), context.dp(padding), context.dp(padding), context.dp(padding))
    layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
}

internal fun pageContent(context: Context, topDp: Int = 4, bottomDp: Int = 20): LinearLayout =
    vertical(context, 0).apply {
        setPadding(context.dp(16), context.dp(topDp), context.dp(16), context.dp(bottomDp))
    }

internal fun pageScroll(context: Context, content: View): ScrollView = ScrollView(context).apply {
    setBackgroundColor(uiColor(UiColors.BACKGROUND))
    isFillViewport = true
    clipToPadding = false
    overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
    addView(content, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
}

internal fun sectionTitle(context: Context, textValue: String): TextView = TextView(context).apply {
    text = textValue
    textSize = 14f
    setTypeface(typeface, Typeface.BOLD)
    setTextColor(uiColor(UiColors.PRIMARY_DARK))
    includeFontPadding = false
    gravity = Gravity.CENTER_VERTICAL
    setPadding(0, context.dp(4), 0, context.dp(4))
}

internal fun bodyText(context: Context, textValue: String): TextView = TextView(context).apply {
    text = textValue
    textSize = 13.5f
    setTextColor(uiColor(UiColors.TEXT_SECONDARY))
    setLineSpacing(context.dp(2).toFloat(), 1.08f)
    setPadding(0, context.dp(2), 0, context.dp(2))
    setTextIsSelectable(true)
}

internal fun fieldLabel(context: Context, textValue: String): TextView = TextView(context).apply {
    text = textValue
    textSize = 12.5f
    setTextColor(uiColor(UiColors.TEXT_SECONDARY))
    includeFontPadding = false
    gravity = Gravity.CENTER_VERTICAL
}

internal fun iconBadge(
    context: Context,
    iconRes: Int,
    boxDp: Int = 40,
    iconDp: Int = 24,
    bgHex: String = UiColors.PRIMARY_SOFT,
    tintHex: String = UiColors.PRIMARY,
    radiusDp: Int = 12,
): FrameLayout = FrameLayout(context).apply {
    background = roundedBg(context, bgHex, null, radiusDp)
    addView(
        ImageView(context).apply {
            setImageResource(iconRes)
            imageTintList = ColorStateList.valueOf(uiColor(tintHex))
            scaleType = ImageView.ScaleType.CENTER_INSIDE
        },
        FrameLayout.LayoutParams(context.dp(iconDp), context.dp(iconDp), Gravity.CENTER),
    )
}

internal fun sectionCard(
    context: Context,
    titleText: String,
    iconRes: Int? = null,
    subtitle: String? = null,
    rightView: View? = null,
): LinearLayout = LinearLayout(context).apply {
    orientation = LinearLayout.VERTICAL
    setPadding(context.dp(16), context.dp(14), context.dp(16), context.dp(14))
    background = roundedBg(context, UiColors.SURFACE, UiColors.BORDER, 16)
    elevation = 0f

    val header = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
    }
    if (iconRes != null) {
        header.addView(
            iconBadge(context, iconRes),
            LinearLayout.LayoutParams(context.dp(40), context.dp(40)).apply {
                marginEnd = context.dp(12)
            },
        )
    }
    val titleColumn = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
    }
    titleColumn.addView(TextView(context).apply {
        text = titleText
        textSize = 16f
        setTypeface(null, Typeface.BOLD)
        setTextColor(uiColor(UiColors.TEXT_PRIMARY))
        includeFontPadding = false
        maxLines = 2
        ellipsize = TextUtils.TruncateAt.END
    })
    if (!subtitle.isNullOrBlank()) {
        titleColumn.addView(TextView(context).apply {
            text = subtitle
            textSize = 12f
            setTextColor(uiColor(UiColors.TEXT_MUTED))
            setPadding(0, context.dp(4), 0, 0)
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        })
    }
    header.addView(titleColumn)
    if (rightView != null) {
        val params = (rightView.layoutParams as? LinearLayout.LayoutParams)
            ?: LinearLayout.LayoutParams(
                rightView.layoutParams?.width ?: ViewGroup.LayoutParams.WRAP_CONTENT,
                rightView.layoutParams?.height ?: ViewGroup.LayoutParams.WRAP_CONTENT,
            )
        params.marginStart = context.dp(10)
        header.addView(rightView, params)
    }
    addView(header, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
}

internal fun cardDivider(context: Context): View = View(context).apply {
    setBackgroundColor(uiColor("#EEF2F7"))
    layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, context.dp(1)).apply {
        marginStart = context.dp(52)
    }
}

internal fun iconRow(
    context: Context,
    iconRes: Int,
    title: String,
    subtitle: String? = null,
    rightView: View? = null,
    iconTintHex: String = UiColors.PRIMARY,
    onClick: (() -> Unit)? = null,
): LinearLayout = LinearLayout(context).apply {
    orientation = LinearLayout.HORIZONTAL
    gravity = Gravity.CENTER_VERTICAL
    minimumHeight = context.dp(52)
    setPadding(0, context.dp(7), 0, context.dp(7))

    addView(
        iconBadge(context, iconRes, boxDp = 40, iconDp = 24, bgHex = "#F4F7FE", tintHex = iconTintHex),
        LinearLayout.LayoutParams(context.dp(40), context.dp(40)).apply {
            marginEnd = context.dp(12)
        },
    )

    val textColumn = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
    }
    textColumn.addView(TextView(context).apply {
        text = title
        textSize = 14.5f
        setTextColor(uiColor(UiColors.TEXT_PRIMARY))
        includeFontPadding = false
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
    })
    if (!subtitle.isNullOrBlank()) {
        textColumn.addView(TextView(context).apply {
            text = subtitle
            textSize = 12.5f
            setTextColor(uiColor(UiColors.TEXT_MUTED))
            setLineSpacing(context.dp(1).toFloat(), 1.05f)
            setPadding(0, context.dp(4), 0, 0)
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        })
    }
    addView(textColumn)

    val trailing = rightView ?: if (onClick != null) {
        ImageView(context).apply {
            setImageResource(R.drawable.ic_chevron_right)
            imageTintList = ColorStateList.valueOf(uiColor("#9CA3AF"))
        }
    } else {
        null
    }
    if (trailing != null) {
        val isChevron = rightView == null && trailing is ImageView
        val params = (trailing.layoutParams as? LinearLayout.LayoutParams)
            ?: LinearLayout.LayoutParams(
                if (isChevron) context.dp(20) else (trailing.layoutParams?.width ?: ViewGroup.LayoutParams.WRAP_CONTENT),
                if (isChevron) context.dp(20) else (trailing.layoutParams?.height ?: ViewGroup.LayoutParams.WRAP_CONTENT),
            )
        if (isChevron) {
            params.width = context.dp(20)
            params.height = context.dp(20)
        }
        params.marginStart = context.dp(10)
        addView(trailing, params)
    }

    if (onClick != null) {
        isClickable = true
        isFocusable = true
        background = rippleBackground(context, "#00000000", null, 12)
        setOnClickListener { onClick() }
    }
}

private fun toneColors(tone: BadgeTone): Triple<String, String, String> = when (tone) {
    BadgeTone.BLUE -> Triple("#EFF6FF", "#1D4ED8", "#DBEAFE")
    BadgeTone.GREEN -> Triple("#ECFDF5", "#059669", "#D1FAE5")
    BadgeTone.AMBER -> Triple("#FFFBEB", "#B45309", "#FDE68A")
    BadgeTone.RED -> Triple("#FEF2F2", "#DC2626", "#FECACA")
    BadgeTone.GRAY -> Triple("#F3F4F6", "#6B7280", "#E5E7EB")
}

internal fun statusPill(context: Context, textValue: String, tone: BadgeTone = BadgeTone.BLUE): TextView =
    TextView(context).also { updateStatusPillStyle(it, textValue, tone) }

internal fun updateStatusPillStyle(view: TextView, textValue: String, tone: BadgeTone) {
    val (fillHex, textHex, strokeHex) = toneColors(tone)
    with(view) {
        text = textValue
        textSize = 11.5f
        setTypeface(null, Typeface.BOLD)
        setTextColor(uiColor(textHex))
        gravity = Gravity.CENTER
        textAlignment = View.TEXT_ALIGNMENT_CENTER
        includeFontPadding = false
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
        maxWidth = context.dp(116)
        minHeight = context.dp(26)
        setPadding(context.dp(10), context.dp(5), context.dp(10), context.dp(5))
        background = roundedBg(context, fillHex, strokeHex, 13)
    }
}

internal fun noticeBox(
    context: Context,
    textValue: String,
    tone: BadgeTone = BadgeTone.BLUE,
    iconRes: Int = R.drawable.ic_info,
): LinearLayout {
    val (fillHex, textHex, strokeHex) = when (tone) {
        BadgeTone.BLUE -> Triple("#F5F8FF", "#4B5563", "#E3ECFF")
        BadgeTone.GRAY -> Triple("#F8FAFC", UiColors.TEXT_MUTED, "#EEF2F7")
        else -> toneColors(tone).let { Triple(it.first, it.second, it.third) }
    }
    val iconTint = when (tone) {
        BadgeTone.AMBER -> "#D97706"
        BadgeTone.RED -> UiColors.DANGER
        BadgeTone.GRAY -> UiColors.TEXT_MUTED
        else -> UiColors.PRIMARY
    }
    return LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(context.dp(11), context.dp(9), context.dp(11), context.dp(9))
        background = roundedBg(context, fillHex, strokeHex, 12)
        addView(
            ImageView(context).apply {
                setImageResource(iconRes)
                imageTintList = ColorStateList.valueOf(uiColor(iconTint))
            },
            LinearLayout.LayoutParams(context.dp(18), context.dp(18)).apply {
                marginEnd = context.dp(8)
            },
        )
        addView(
            TextView(context).apply {
                text = textValue
                textSize = 12f
                setTextColor(uiColor(textHex))
                setLineSpacing(context.dp(1).toFloat(), 1.06f)
            },
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
        )
    }
}

internal fun loadingRow(context: Context, textValue: String): LinearLayout = LinearLayout(context).apply {
    orientation = LinearLayout.HORIZONTAL
    gravity = Gravity.CENTER_VERTICAL
    minimumHeight = context.dp(44)
    addView(
        ProgressBar(context).apply {
            isIndeterminate = true
            indeterminateTintList = ColorStateList.valueOf(uiColor(UiColors.PRIMARY))
        },
        LinearLayout.LayoutParams(context.dp(20), context.dp(20)).apply {
            marginEnd = context.dp(10)
        },
    )
    addView(
        TextView(context).apply {
            text = textValue
            textSize = 12.5f
            setTextColor(uiColor(UiColors.TEXT_MUTED))
        },
        LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
    )
}

private fun styledButton(
    context: Context,
    textValue: String,
    fillHex: String,
    textHex: String,
    strokeHex: String?,
    textSp: Float,
    heightDp: Int,
    bold: Boolean,
    action: () -> Unit,
): Button = Button(context).apply {
    text = textValue
    isAllCaps = false
    textSize = textSp
    gravity = Gravity.CENTER
    textAlignment = View.TEXT_ALIGNMENT_CENTER
    includeFontPadding = false
    maxLines = 1
    setSingleLine(true)
    ellipsize = TextUtils.TruncateAt.END
    setTypeface(null, if (bold) Typeface.BOLD else Typeface.NORMAL)
    setTextColor(uiColor(textHex))
    stateListAnimator = null
    backgroundTintList = null
    background = rippleBackground(context, fillHex, strokeHex, 12)
    minWidth = 0
    minimumWidth = 0
    minHeight = context.dp(heightDp)
    minimumHeight = context.dp(heightDp)
    setPadding(context.dp(6), 0, context.dp(6), 0)
    isFocusable = true
    setOnClickListener { action() }
}

internal fun actionButton(context: Context, textValue: String, action: () -> Unit): Button =
    styledButton(context, textValue, UiColors.PRIMARY, "#FFFFFF", null, 13.5f, 42, true, action)

internal fun secondaryButton(context: Context, textValue: String, action: () -> Unit): Button =
    styledButton(context, textValue, "#EEF4FF", UiColors.PRIMARY_DARK, "#DCE8FF", 13f, 42, false, action)

internal fun dangerButton(context: Context, textValue: String, action: () -> Unit): Button =
    styledButton(context, textValue, UiColors.DANGER_SOFT, UiColors.DANGER, "#FECACA", 13f, 42, false, action)

internal fun compactButton(context: Context, textValue: String, action: () -> Unit): Button =
    styledButton(context, textValue, "#F1F5F9", UiColors.PRIMARY_DARK, "#E2E8F0", 12.5f, 40, false, action)

internal fun compactDangerButton(context: Context, textValue: String, action: () -> Unit): Button =
    styledButton(context, textValue, UiColors.DANGER_SOFT, UiColors.DANGER, "#FECACA", 12.5f, 40, false, action)

internal fun buttonRow(context: Context, vararg buttons: Button): LinearLayout = LinearLayout(context).apply {
    orientation = LinearLayout.HORIZONTAL
    gravity = Gravity.CENTER_VERTICAL
    buttons.forEachIndexed { index, button ->
        addView(
            button,
            LinearLayout.LayoutParams(0, context.dp(42), 1f).apply {
                if (index > 0) marginStart = context.dp(8)
            },
        )
    }
}

internal fun iconActionButton(context: Context, iconRes: Int, description: String, action: () -> Unit): FrameLayout =
    FrameLayout(context).apply {
        background = rippleBackground(context, UiColors.SURFACE, UiColors.BORDER, 12)
        contentDescription = description
        tooltipText = description
        isClickable = true
        isFocusable = true
        setOnClickListener { action() }
        addView(
            ImageView(context).apply {
                setImageResource(iconRes)
                imageTintList = ColorStateList.valueOf(uiColor(UiColors.PRIMARY))
                scaleType = ImageView.ScaleType.CENTER_INSIDE
            },
            FrameLayout.LayoutParams(context.dp(20), context.dp(20), Gravity.CENTER),
        )
    }

internal fun styleSwitch(toggle: SwitchCompat) {
    toggle.thumbTintList = ColorStateList.valueOf(Color.WHITE)
    toggle.trackTintList = ColorStateList(
        arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf(-android.R.attr.state_checked)),
        intArrayOf(uiColor(UiColors.PRIMARY), uiColor("#CBD5E1")),
    )
}

internal fun styleInput(input: EditText): EditText = input.apply {
    setSingleLine(true)
    textSize = 14f
    gravity = Gravity.CENTER_VERTICAL
    includeFontPadding = false
    minHeight = context.dp(44)
    minimumHeight = context.dp(44)
    minWidth = 0
    minimumWidth = 0
    setTextColor(uiColor(UiColors.TEXT_PRIMARY))
    setHintTextColor(uiColor("#9CA3AF"))
    backgroundTintList = null
    background = roundedBg(context, UiColors.SURFACE, UiColors.BORDER_STRONG, 12)
    setPadding(context.dp(12), 0, context.dp(12), 0)
}

internal fun dialogInput(context: Context, hintText: String, type: Int = InputType.TYPE_CLASS_TEXT): EditText =
    styleInput(
        EditText(context).apply {
            hint = hintText
            inputType = type
        },
    )

internal fun styleCheckBox(checkBox: CheckBox) {
    checkBox.textSize = 13f
    checkBox.setTextColor(uiColor(UiColors.TEXT_SECONDARY))
    checkBox.buttonTintList = ColorStateList.valueOf(uiColor(UiColors.PRIMARY))
    checkBox.minHeight = checkBox.context.dp(36)
    checkBox.setPadding(0, 0, 0, 0)
}

internal fun styledSpinnerAdapter(context: Context, labels: List<String>): ArrayAdapter<String> =
    object : ArrayAdapter<String>(context, android.R.layout.simple_spinner_item, labels) {
        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View =
            formatItem(super.getView(position, convertView, parent), false)

        override fun getDropDownView(position: Int, convertView: View?, parent: ViewGroup): View =
            formatItem(super.getDropDownView(position, convertView, parent), true)

        private fun formatItem(view: View, dropdown: Boolean): View =
            (view as TextView).apply {
                textSize = if (dropdown) 14f else 13.5f
                setTextColor(uiColor(UiColors.TEXT_PRIMARY))
                gravity = Gravity.CENTER_VERTICAL
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                setBackgroundColor(if (dropdown) Color.WHITE else Color.TRANSPARENT)
                if (dropdown) {
                    minHeight = context.dp(44)
                    setPadding(context.dp(14), context.dp(10), context.dp(14), context.dp(10))
                } else {
                    minHeight = 0
                    minimumHeight = 0
                    setPadding(context.dp(12), 0, context.dp(32), 0)
                }
            }
    }

internal fun spinnerBox(context: Context, spinner: Spinner): FrameLayout = FrameLayout(context).apply {
    background = roundedBg(context, UiColors.SURFACE, UiColors.BORDER_STRONG, 12)
    minimumHeight = context.dp(44)
    spinner.background = null
    spinner.backgroundTintList = null
    spinner.minimumHeight = 0
    spinner.setPopupBackgroundDrawable(roundedBg(context, UiColors.SURFACE, UiColors.BORDER_STRONG, 12))
    addView(
        spinner,
        FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT),
    )
    addView(
        ImageView(context).apply {
            setImageResource(R.drawable.ic_chevron_right)
            rotation = 90f
            imageTintList = ColorStateList.valueOf(uiColor(UiColors.TEXT_MUTED))
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        },
        FrameLayout.LayoutParams(context.dp(18), context.dp(18), Gravity.END or Gravity.CENTER_VERTICAL).apply {
            marginEnd = context.dp(10)
        },
    )
    setOnClickListener { spinner.performClick() }
}

internal fun styleDialogButtons(dialog: android.app.AlertDialog, destructive: Boolean = false) {
    dialog.findViewById<TextView>(android.R.id.title)?.setTextColor(uiColor(UiColors.TEXT_PRIMARY))
    dialog.findViewById<TextView>(android.R.id.message)?.apply {
        setTextColor(uiColor(UiColors.TEXT_SECONDARY))
        textSize = 14f
        setLineSpacing(dialog.context.dp(3).toFloat(), 1.05f)
        setTextIsSelectable(true)
    }
    dialog.getButton(android.app.AlertDialog.BUTTON_POSITIVE)?.let { button ->
        val fill = if (destructive) UiColors.DANGER_SOFT else UiColors.PRIMARY
        val text = if (destructive) UiColors.DANGER else "#FFFFFF"
        val stroke = if (destructive) "#FECACA" else null
        button.backgroundTintList = null
        button.background = rippleBackground(dialog.context, fill, stroke, 12)
        button.setTextColor(uiColor(text))
        button.textSize = 13.5f
        button.minHeight = dialog.context.dp(40)
        button.minimumHeight = dialog.context.dp(40)
        button.setPadding(dialog.context.dp(12), 0, dialog.context.dp(12), 0)
        spaceDialogButton(button)
    }
    dialog.getButton(android.app.AlertDialog.BUTTON_NEGATIVE)?.let { button ->
        button.backgroundTintList = null
        button.background = rippleBackground(dialog.context, "#F1F5F9", "#E2E8F0", 12)
        button.setTextColor(uiColor(UiColors.TEXT_SECONDARY))
        button.textSize = 13.5f
        button.minHeight = dialog.context.dp(40)
        button.minimumHeight = dialog.context.dp(40)
        button.setPadding(dialog.context.dp(12), 0, dialog.context.dp(12), 0)
        spaceDialogButton(button)
    }
}

private fun spaceDialogButton(button: Button) {
    (button.layoutParams as? ViewGroup.MarginLayoutParams)?.let { params ->
        params.topMargin = button.context.dp(3)
        params.bottomMargin = button.context.dp(3)
        params.marginStart = button.context.dp(3)
        params.marginEnd = button.context.dp(3)
        button.layoutParams = params
    }
}

internal fun addCardTo(parent: LinearLayout, card: LinearLayout) {
    parent.addView(
        card,
        LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = parent.context.dp(12)
        },
    )
}

internal fun LinearLayout.addMatch(view: View, topMarginDp: Int = 4) {
    addView(
        view,
        LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = context.dp(topMarginDp)
        },
    )
}
