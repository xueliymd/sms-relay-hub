package io.smsrelay.manager.ui

import android.content.Context
import android.graphics.Typeface
import android.text.InputType
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.AdapterView
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import io.smsrelay.manager.R
import io.smsrelay.manager.model.PlatformProfile

class PlatformScreen(
    private val context: Context,
    onProfileSelected: (PlatformProfile) -> Unit,
    onSave: () -> Unit,
    onDelete: () -> Unit,
    onTest: () -> Unit,
    onLogin: () -> Unit,
) {
    val profileSpinner = Spinner(context)
    val labelInput = EditText(context)
    val addressInput = EditText(context)
    val usernameInput = EditText(context)
    val passwordInput = EditText(context)
    val rememberPassword = CheckBox(context)
    val statusText = TextView(context)
    val view: View

    private var profiles: List<PlatformProfile> = emptyList()
    private var suppressSelection = false

    init {
        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(uiColor(UiColors.BACKGROUND))
        }
        val topBar = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(context.dp(20), context.dp(12), context.dp(20), context.dp(10))
            setBackgroundColor(uiColor(UiColors.BACKGROUND))
        }
        topBar.addView(
            iconBadge(
                context,
                R.drawable.ic_message,
                boxDp = 44,
                iconDp = 24,
                bgHex = UiColors.PRIMARY,
                tintHex = "#FFFFFF",
                radiusDp = 14,
            ),
            LinearLayout.LayoutParams(context.dp(44), context.dp(44)).apply {
                marginEnd = context.dp(12)
            },
        )
        val titleColumn = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        titleColumn.addView(TextView(context).apply {
            text = "Relay Hub 管理端"
            textSize = 23f
            setTypeface(null, Typeface.BOLD)
            setTextColor(uiColor(UiColors.TEXT_PRIMARY))
            includeFontPadding = false
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        })
        titleColumn.addView(TextView(context).apply {
            text = "连接平台，管理设备、短信、语音与接口"
            textSize = 12.5f
            setTextColor(uiColor(UiColors.TEXT_MUTED))
            includeFontPadding = false
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setPadding(0, context.dp(4), 0, 0)
        })
        topBar.addView(titleColumn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

        val formContent = pageContent(context, topDp = 2, bottomDp = 24)
        val formCard = sectionCard(
            context,
            "平台连接配置",
            iconRes = R.drawable.ic_link,
            subtitle = "选择已保存的平台，或填写新的连接信息",
        )

        formCard.addView(fieldLabel(context, "已保存平台"), labelLayoutParams(topDp = 10))
        formCard.addView(
            spinnerBox(context, profileSpinner),
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, context.dp(44)).apply {
                topMargin = context.dp(6)
            },
        )

        labelInput.hint = "例如：主服务器"
        styleInput(labelInput)
        addInputField(formCard, "平台名称", labelInput)

        addressInput.hint = "https://域名 或 http://IP:端口"
        addressInput.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
        styleInput(addressInput)
        addInputField(formCard, "平台地址", addressInput)

        formCard.addMatch(
            noticeBox(
                context,
                "模拟器请勿填 127.0.0.1 或 10.0.2.2，请填电脑局域网 IP（如 http://电脑IP:39400）。",
                BadgeTone.GRAY,
            ),
            topMarginDp = 8,
        )

        usernameInput.inputType = InputType.TYPE_CLASS_TEXT
        usernameInput.hint = "管理员用户名"
        styleInput(usernameInput)
        addInputField(formCard, "管理员用户名", usernameInput)

        passwordInput.hint = "管理员密码"
        passwordInput.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        styleInput(passwordInput)
        rememberPassword.text = "记住密码"
        styleCheckBox(rememberPassword)

        val passwordLabelRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(fieldLabel(context, "管理员密码"), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            addView(rememberPassword)
        }
        formCard.addView(passwordLabelRow, labelLayoutParams(topDp = 4, bottomDp = 4))
        formCard.addView(
            passwordInput,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, context.dp(44)),
        )

        formCard.addMatch(
            buttonRow(
                context,
                actionButton(context, "登录平台", onLogin),
                secondaryButton(context, "测试连接", onTest),
            ),
            topMarginDp = 12,
        )
        formCard.addMatch(
            buttonRow(
                context,
                secondaryButton(context, "保存平台", onSave),
                dangerButton(context, "删除平台", onDelete),
            ),
            topMarginDp = 8,
        )
        addCardTo(formContent, formCard)

        statusText.apply {
            text = "请输入平台地址和管理员账号"
            textSize = 12.5f
            setTextColor(uiColor(UiColors.TEXT_SECONDARY))
            setLineSpacing(context.dp(2).toFloat(), 1.06f)
            setTextIsSelectable(true)
            maxLines = 4
            ellipsize = TextUtils.TruncateAt.END
            setPadding(context.dp(12), context.dp(10), context.dp(12), context.dp(10))
            background = roundedBg(context, "#F8FAFC", UiColors.BORDER_STRONG, 12)
        }
        formContent.addMatch(statusText, topMarginDp = 0)

        val scroll = ScrollView(context).apply {
            setBackgroundColor(uiColor(UiColors.BACKGROUND))
            isFillViewport = true
            clipToPadding = false
            overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
            addView(formContent, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        root.addView(topBar)
        root.addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        applyPageInsets(root, topBar, bottomBar = null, contentView = scroll)
        view = root

        profileSpinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                if (!suppressSelection) profiles.getOrNull(position)?.let(onProfileSelected)
            }

            override fun onNothingSelected(parent: AdapterView<*>?) = Unit
        }
    }

    fun setProfiles(next: List<PlatformProfile>, selectedId: String?) {
        profiles = next
        suppressSelection = true
        profileSpinner.adapter = styledSpinnerAdapter(
            context,
            next.map { it.label + " · " + it.baseUrl },
        )
        val selectedIndex = next.indexOfFirst { it.id == selectedId }.takeIf { it >= 0 } ?: 0
        if (next.isNotEmpty()) profileSpinner.setSelection(selectedIndex, false)
        suppressSelection = false
    }

    fun showProfile(profile: PlatformProfile, password: String?) {
        labelInput.setText(profile.label)
        addressInput.setText(profile.baseUrl)
        usernameInput.setText(profile.username)
        rememberPassword.isChecked = profile.rememberPassword
        passwordInput.setText(password.orEmpty())
    }

    private fun addInputField(card: LinearLayout, labelText: String, input: EditText) {
        card.addView(fieldLabel(context, labelText), labelLayoutParams(topDp = 10, bottomDp = 6))
        card.addView(
            input,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, context.dp(44)),
        )
    }

    private fun labelLayoutParams(topDp: Int, bottomDp: Int = 0): LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = context.dp(topDp)
            bottomMargin = context.dp(bottomDp)
        }
}
