package io.smsrelay.collector

import android.app.Activity
import android.app.Dialog
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast

/**
 * Self-drawn rounded dialog so MIUI/HyperOS/Pigeon native AlertDialog themes never
 * override colors (green buttons), clip single-choice rows, or mis-measure text when
 * the user enables system font/display size enlargement.
 */
internal class ModernDialog(
    private val activity: Activity,
    private val title: String,
    private val subtitle: String? = null,
) {
    private val context = activity
    private val density = context.resources.displayMetrics.density
    val dialog: Dialog = Dialog(context, android.R.style.Theme_Material_Light_NoActionBar)
    private val bodyColumn = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
    private val footerColumn = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
    private var bodyMaxHeightRatio = 0.50f

    data class Action(
        val label: String,
        val style: Int,
        val onClick: (ModernDialog) -> Unit,
    ) {
        companion object {
            const val PRIMARY = 0
            const val SECONDARY = 1
            const val SUBTLE = 2
            const val DANGER = 3
        }
    }

    private fun dp(value: Int): Int = (value * density + 0.5f).toInt()

    private fun bg(fillHex: String, strokeHex: String? = null, radiusDp: Int = 16): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(radiusDp).toFloat()
            setColor(Color.parseColor(fillHex))
            if (strokeHex != null) setStroke(dp(1), Color.parseColor(strokeHex))
        }

    private fun applyRipple(view: View) {
        val attrs = context.obtainStyledAttributes(intArrayOf(android.R.attr.selectableItemBackground))
        view.foreground = attrs.getDrawable(0)
        attrs.recycle()
    }

    init {
        dialog.window?.apply {
            requestFeature(Window.FEATURE_NO_TITLE)
            setBackgroundDrawableResource(android.R.color.transparent)
            addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            attributes = attributes.apply { dimAmount = 0.42f }
        }
    }

    fun addText(message: String, sizeSp: Float = 14.5f, colorHex: String = "#374151") {
        bodyColumn.addView(TextView(context).apply {
            text = message
            textSize = sizeSp
            setTextColor(Color.parseColor(colorHex))
            setLineSpacing(dp(3).toFloat(), 1.08f)
            setTextIsSelectable(true)
            setPadding(0, 0, 0, dp(6))
        })
    }

    fun addView(view: View) {
        bodyColumn.addView(
            view,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT),
        )
    }

    /** Lower ratio (e.g. 0.38f) keeps dialogs with EditText comfortable when the soft keyboard opens. */
    fun bodyHeightRatio(ratio: Float) {
        bodyMaxHeightRatio = ratio.coerceIn(0.25f, 0.62f)
    }

    /**
     * Interactive single-choice cards (title + description + custom radio dot).
     * Tapping updates visual selection immediately; returns a getter for the selected index
     * so a bottom "确认切换" button can apply it explicitly.
     */
    fun addSelectableChoices(
        options: List<Pair<String, String>>,
        initialSelected: Int,
        onPick: ((Int) -> Unit)? = null,
    ): () -> Int {
        var selectedIndex = initialSelected.coerceIn(0, options.lastIndex)
        val rows = ArrayList<LinearLayout>()
        val titles = ArrayList<TextView>()
        val rings = ArrayList<TextView>()

        fun refreshStyles() {
            for (i in rows.indices) {
                val active = i == selectedIndex
                rows[i].background = bg(if (active) "#EEF4FF" else "#FFFFFF", if (active) "#0B57D0" else "#DCE3F2", 16)
                titles[i].setTextColor(Color.parseColor(if (active) "#0B57D0" else "#111318"))
                rings[i].text = if (active) "●" else "○"
                rings[i].setTextColor(Color.parseColor(if (active) "#0B57D0" else "#B4BCD0"))
            }
        }

        for ((index, opt) in options.withIndex()) {
            val (titleText, descText) = opt
            val ring = TextView(context).apply {
                gravity = Gravity.CENTER
                textSize = 18f
                includeFontPadding = false
            }
            rings.add(ring)
            val textCol = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginStart = dp(8)
                }
            }
            val titleView = TextView(context).apply {
                text = titleText
                textSize = 15.5f
                setTypeface(null, Typeface.BOLD)
                includeFontPadding = false
            }
            titles.add(titleView)
            textCol.addView(titleView)
            textCol.addView(TextView(context).apply {
                text = descText
                textSize = 12.5f
                setTextColor(Color.parseColor("#5F6368"))
                setLineSpacing(dp(2).toFloat(), 1.06f)
                includeFontPadding = false
                setPadding(0, dp(6), 0, 0)
            })
            val row = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.TOP
                setPadding(dp(14), dp(14), dp(14), dp(14))
                applyRipple(this)
                addView(ring, LinearLayout.LayoutParams(dp(24), dp(24)))
                addView(textCol)
            }
            rows.add(row)
            bodyColumn.addView(
                row,
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    if (index > 0) topMargin = dp(10)
                },
            )
            row.setOnClickListener {
                selectedIndex = index
                refreshStyles()
                onPick?.invoke(index)
            }
        }
        refreshStyles()
        return { selectedIndex }
    }

    /** Adds an editable multiline field inside the dialog body (styled to match ModernDialog). */
    fun addMultilineInput(initialText: String, hintText: String, minLinesCount: Int = 3): TextView {
        val edit = android.widget.EditText(context).apply {
            inputType = android.text.InputType.TYPE_CLASS_TEXT or
                android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE or
                android.text.InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            minLines = minLinesCount
            gravity = Gravity.TOP or Gravity.START
            hint = hintText
            setText(initialText)
            setTextSize(14f)
            setTextColor(Color.parseColor("#111318"))
            setHintTextColor(Color.parseColor("#9CA3AF"))
            background = bg("#F8FAFD", "#DDE2F0", 12)
            setPadding(dp(12), dp(10), dp(12), dp(10))
        }
        bodyColumn.addView(
            edit,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(6)
            },
        )
        return edit
    }

    fun addButton(label: String, style: Int = Action.PRIMARY, dismissFirst: Boolean = true, onClick: () -> Unit) {
        addButtons(listOf(Action(label, style) { _ -> onClick() }), dismissFirst)
    }

    fun addButtons(actions: List<Action>, dismissFirst: Boolean = true, singleColumn: Boolean = false) {
        if (actions.isEmpty()) return
        val container = if (singleColumn || actions.size > 2) {
            LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        } else {
            LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER }
        }
        actions.forEachIndexed { index, action ->
            val btn = buttonView(action)
            btn.setOnClickListener {
                if (dismissFirst) dialog.dismiss()
                action.onClick(this)
            }
            val lp = LinearLayout.LayoutParams(
                if (container.orientation == LinearLayout.VERTICAL) ViewGroup.LayoutParams.MATCH_PARENT else 0,
                dp(46),
                if (container.orientation == LinearLayout.HORIZONTAL) 1f else 0f,
            ).apply {
                if (index > 0) {
                    if (container.orientation == LinearLayout.VERTICAL) topMargin = dp(8) else marginStart = dp(10)
                }
            }
            container.addView(btn, lp)
        }
        val wrap = if (container.orientation == LinearLayout.VERTICAL && container.childCount > 1) {
            LinearLayout(context).apply { orientation = LinearLayout.VERTICAL; addView(container) }
        } else container
        val params = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = if (footerColumn.childCount > 0) dp(8) else 0
        }
        footerColumn.addView(wrap, params)
    }

    private fun buttonView(action: Action): TextView = TextView(context).apply {
        text = action.label
        textSize = 14f
        gravity = Gravity.CENTER
        setTypeface(null, Typeface.BOLD)
        includeFontPadding = false
        maxLines = 2
        setLineSpacing(0f, 1.0f)
        setPadding(dp(10), dp(4), dp(10), dp(4))
        when (action.style) {
            Action.PRIMARY -> {
                setTextColor(Color.WHITE)
                background = bg("#0B57D0", null, 23)
            }
            Action.SECONDARY -> {
                setTextColor(Color.parseColor("#0B57D0"))
                background = bg("#FFFFFF", "#D5DBEF", 23)
            }
            Action.DANGER -> {
                setTextColor(Color.parseColor("#DC2626"))
                background = bg("#FEF2F2", "#FECACA", 23)
            }
            else -> {
                setTextColor(Color.parseColor("#5F6368"))
                background = bg("#F3F5FA", null, 23)
            }
        }
        applyRipple(this)
    }

    fun show(): Dialog {
        val rootCard = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = bg("#FFFFFF", null, 24)
            setPadding(dp(22), dp(20), dp(22), dp(18))
        }
        rootCard.addView(TextView(context).apply {
            text = title
            textSize = 19f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#111318"))
            includeFontPadding = false
            setLineSpacing(0f, 1.15f)
        })
        if (!subtitle.isNullOrBlank()) {
            rootCard.addView(TextView(context).apply {
                text = subtitle
                textSize = 12.5f
                setTextColor(Color.parseColor("#6B7280"))
                includeFontPadding = false
                setPadding(0, dp(5), 0, 0)
            })
        }

        val divider = View(context).apply { setBackgroundColor(Color.parseColor("#EEF1F7")) }
        rootCard.addView(divider, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1)).apply {
            topMargin = dp(14)
        })

        val maxBodyPx = (context.resources.displayMetrics.heightPixels * bodyMaxHeightRatio).toInt()
        val scroll = CappedHeightScrollView(context, maxBodyPx).apply {
            isFillViewport = false
            overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
            clipToPadding = false
            isVerticalScrollBarEnabled = true
            addView(bodyColumn, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        rootCard.addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        if (footerColumn.childCount > 0) {
            val footerDivider = View(context).apply { setBackgroundColor(Color.parseColor("#F1F3F9")) }
            rootCard.addView(footerDivider, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1)).apply {
                topMargin = dp(10)
            })
            rootCard.addView(
                footerColumn,
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    topMargin = dp(12)
                },
            )
        }

        val outer = FrameLayout(context)
        outer.addView(
            rootCard,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER),
        )
        dialog.setContentView(outer)
        dialog.setCancelable(true)
        dialog.setCanceledOnTouchOutside(true)
        dialog.show()
        // Set exact dialog width to ~86% of screen (max 460dp) while rootCard keeps wrap_content
        // height: CappedHeightScrollView already bounds the body, so title/footer never get squeezed.
        dialog.window?.let { w ->
            val screenWidth = context.resources.displayMetrics.widthPixels
            val desiredWidth = minOf((screenWidth * 0.86f).toInt(), dp(460))
            w.setLayout(desiredWidth, WindowManager.LayoutParams.WRAP_CONTENT)
            w.attributes = w.attributes.apply { gravity = Gravity.CENTER }
            w.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
            w.setBackgroundDrawableResource(android.R.color.transparent)
        }
        return dialog
    }

    private class CappedHeightScrollView(
        context: android.content.Context,
        private val maxHeightPx: Int,
    ) : ScrollView(context) {
        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val cappedSpec = MeasureSpec.makeMeasureSpec(maxHeightPx, MeasureSpec.AT_MOST)
            super.onMeasure(widthMeasureSpec, cappedSpec)
        }
    }
}
