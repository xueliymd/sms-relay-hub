package io.smsrelay.manager.ui

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.text.Editable
import android.text.InputType
import android.text.TextUtils
import android.text.TextWatcher
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.AbsListView
import android.widget.AdapterView
import android.widget.BaseAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.Spinner
import android.widget.TextView
import io.smsrelay.manager.R
import io.smsrelay.manager.model.AdminDevice
import io.smsrelay.manager.model.AdminMessage
import io.smsrelay.manager.time.MessageTime

class MessageScreen(
    private val context: Context,
    onDevice: (String?) -> Unit,
    onSim: (Int?) -> Unit,
    onLoadMore: () -> Unit,
    onCopy: (String) -> Unit,
    onToggleRead: (AdminMessage) -> Unit,
    onDelete: (AdminMessage) -> Unit,
    onBulkDelete: () -> Unit,
    onRetention: () -> Unit,
    private val onClearDeviceSms: (AdminMessage) -> Unit = {},
    private val onSearch: (String) -> Unit = {},
) {
    private val deviceLabels = mutableListOf("全部设备")
    private val deviceAdapter = styledSpinnerAdapter(context, deviceLabels)
    private val simAdapter = styledSpinnerAdapter(context, listOf("全部 SIM", "SIM1", "SIM2"))
    private val countText = TextView(context).apply {
        textSize = 15f
        setTypeface(null, Typeface.BOLD)
        setTextColor(uiColor(UiColors.TEXT_PRIMARY))
        includeFontPadding = false
    }
    private val searchErrorText = TextView(context).apply {
        textSize = 12f
        setTextColor(uiColor(UiColors.DANGER))
        setLineSpacing(context.dp(1).toFloat(), 1.05f)
        maxLines = 3
        ellipsize = TextUtils.TruncateAt.END
    }
    private val searchErrorRetryButton = compactButton(context, "重试") {
        if (!loadingMore) {
            if (canLoadMore) onLoadMore() else if (activeKeyword.isNotEmpty()) onSearch(activeKeyword)
        }
    }.apply {
        contentDescription = "重试搜索请求"
    }
    private val searchErrorBar = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(context.dp(10), context.dp(6), context.dp(8), context.dp(6))
        background = roundedBg(context, UiColors.DANGER_SOFT, "#FECACA", 12)
        visibility = View.GONE
        addView(searchErrorText, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        addView(
            searchErrorRetryButton,
            LinearLayout.LayoutParams(context.dp(72), context.dp(40)).apply {
                marginStart = context.dp(8)
            },
        )
    }
    private val loadMoreButton = secondaryButton(context, "加载更早短信") {
        if (!loadingMore) onLoadMore()
    }
    private val searchInput = styleInput(
        EditText(context).apply {
            hint = "搜索正文关键词"
            inputType = InputType.TYPE_CLASS_TEXT
        },
    ).apply {
        imeOptions = EditorInfo.IME_ACTION_SEARCH
        contentDescription = "正文关键词搜索输入框"
        background = roundedBg(context, "#F8FAFC", UiColors.BORDER_STRONG, 12)
        addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = updateClearButtonState()
            override fun afterTextChanged(s: Editable?) = Unit
        })
        setOnEditorActionListener { _, actionId, event ->
            val enterDown = event?.keyCode == KeyEvent.KEYCODE_ENTER && event.action == KeyEvent.ACTION_DOWN
            if (actionId == EditorInfo.IME_ACTION_SEARCH || enterDown) {
                submitSearch()
                true
            } else {
                false
            }
        }
    }
    private val searchButton = actionButton(context, "搜索") { submitSearch() }
    private val clearSearchButton = secondaryButton(context, "清除") { clearSearch() }
    private val loadMoreFooter = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(context.dp(2), context.dp(4), context.dp(2), context.dp(12))
        addView(loadMoreButton, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, context.dp(42)))
    }
    private val emptyView = buildEmptyView()
    private val messageAdapter = MessageAdapter(onCopy, onToggleRead, onDelete)
    private lateinit var deviceSpinner: Spinner
    private lateinit var simSpinner: Spinner
    private lateinit var messageListView: ListView
    private lateinit var emptyTitleText: TextView
    private lateinit var emptySubtitleText: TextView
    private var devices: List<AdminDevice> = emptyList()
    private var selectedDeviceId: String? = null
    private var selectedSimSlot: Int? = null
    private var canLoadMore = false
    private var loadingMore = false
    private var suppressSpinnerCallbacks = false
    private var activeKeyword = ""

    val view: View = buildView(onDevice, onSim, onLoadMore, onBulkDelete, onRetention)

    fun update(
        devices: List<AdminDevice>,
        selectedDeviceId: String?,
        selectedSimSlot: Int?,
        messages: List<AdminMessage>,
        canLoadMore: Boolean,
        loadingMore: Boolean,
        keyword: String = "",
        searchError: String? = null,
    ) {
        this.devices = devices
        this.selectedDeviceId = selectedDeviceId
        this.selectedSimSlot = selectedSimSlot
        this.canLoadMore = canLoadMore
        this.loadingMore = loadingMore
        this.activeKeyword = keyword.trim()

        countText.text = if (activeKeyword.isNotEmpty()) "搜索结果（${messages.size}）" else "短信记录（${messages.size}）"
        messageAdapter.submit(messages)
        val hasMessages = messages.isNotEmpty()
        val showInlineSearchError = hasMessages && activeKeyword.isNotEmpty() && !searchError.isNullOrBlank()
        searchErrorBar.visibility = if (showInlineSearchError) View.VISIBLE else View.GONE
        if (showInlineSearchError) {
            searchErrorText.text = "加载搜索结果失败：$searchError"
        }
        val initialSearchLoading = activeKeyword.isNotEmpty() && loadingMore && !hasMessages
        messageListView.visibility = if (hasMessages) View.VISIBLE else View.GONE
        emptyView.visibility = if (hasMessages) View.GONE else View.VISIBLE
        loadMoreFooter.visibility = if (canLoadMore && hasMessages && !showInlineSearchError) View.VISIBLE else View.GONE
        loadMoreButton.text = when {
            loadingMore && activeKeyword.isNotEmpty() -> "正在加载搜索结果…"
            loadingMore -> "正在加载更早短信…"
            activeKeyword.isNotEmpty() -> "加载更多搜索结果"
            else -> "加载更早短信"
        }
        loadMoreButton.isEnabled = !loadingMore
        loadMoreButton.alpha = if (loadingMore) 0.6f else 1f
        if (activeKeyword.isNotEmpty()) {
            when {
                initialSearchLoading -> {
                    emptyTitleText.text = "正在搜索…"
                    emptySubtitleText.text = "正在按正文关键词「$activeKeyword」搜索全库短信"
                }
                searchError != null -> {
                    emptyTitleText.text = "搜索失败"
                    emptySubtitleText.text = searchError
                }
                else -> {
                    emptyTitleText.text = "未找到包含该关键词的短信"
                    emptySubtitleText.text = "关键词：$activeKeyword（仅匹配短信正文）"
                }
            }
        } else {
            emptyTitleText.text = "暂无短信记录"
            emptySubtitleText.text = "收到新短信后会实时显示，也可调整设备或 SIM 筛选条件"
        }
        refreshSpinners()
        updateClearButtonState()
    }

    private fun buildView(
        onDevice: (String?) -> Unit,
        onSim: (Int?) -> Unit,
        onLoadMore: () -> Unit,
        onBulkDelete: () -> Unit,
        onRetention: () -> Unit,
    ): View {
        val root = vertical(context, 0).apply {
            setPadding(context.dp(16), context.dp(2), context.dp(16), context.dp(4))
        }

        val filterCard = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(context.dp(12), context.dp(10), context.dp(12), context.dp(12))
            background = roundedBg(context, UiColors.SURFACE, UiColors.BORDER, 16)
        }
        val searchRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(searchInput, LinearLayout.LayoutParams(0, context.dp(44), 1f))
            addView(
                searchButton,
                LinearLayout.LayoutParams(context.dp(64), context.dp(42)).apply {
                    marginStart = context.dp(8)
                },
            )
            addView(
                clearSearchButton,
                LinearLayout.LayoutParams(context.dp(64), context.dp(42)).apply {
                    marginStart = context.dp(8)
                },
            )
        }
        filterCard.addView(searchRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        val filterRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.TOP
        }
        filterRow.addView(filterColumn("设备", deviceFilter(onDevice)), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        filterRow.addView(
            filterColumn("SIM 卡", simFilter(onSim)),
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = context.dp(8)
            },
        )
        filterCard.addView(
            filterRow,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = context.dp(8)
            },
        )
        root.addView(
            filterCard,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = context.dp(8)
            },
        )

        val bulkButton = dangerButton(context, "批量删除", onBulkDelete).apply {
            contentDescription = "批量删除当前列表"
        }
        val retentionButton = secondaryButton(context, "数据保留", onRetention).apply {
            contentDescription = "数据保留清理"
        }
        root.addView(
            buttonRow(context, bulkButton, retentionButton),
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, context.dp(42)).apply {
                bottomMargin = context.dp(10)
            },
        )

        root.addView(
            countText,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                marginStart = context.dp(2)
                bottomMargin = context.dp(2)
            },
        )
        root.addView(
            TextView(context).apply {
                text = "提示：长按任意短信卡片可复制、删除本条或清除该设备在平台上的全部记录（不删手机本地）"
                textSize = 11.5f
                setTextColor(uiColor(UiColors.TEXT_MUTED))
                setPadding(context.dp(2), 0, context.dp(2), context.dp(4))
            },
        )
        root.addView(
            searchErrorBar,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                marginStart = context.dp(2)
                marginEnd = context.dp(2)
                bottomMargin = context.dp(6)
            },
        )

        val listView = ListView(context).apply {
            divider = null
            dividerHeight = 0
            cacheColorHint = Color.TRANSPARENT
            clipToPadding = false
            setPadding(0, 0, 0, context.dp(4))
            overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
            addFooterView(loadMoreFooter, null, false)
            adapter = messageAdapter
            setOnScrollListener(object : AbsListView.OnScrollListener {
                override fun onScrollStateChanged(view: AbsListView?, scrollState: Int) = Unit

                override fun onScroll(
                    view: AbsListView?,
                    firstVisibleItem: Int,
                    visibleItemCount: Int,
                    totalItemCount: Int,
                ) {
                    if (canLoadMore && !loadingMore && totalItemCount > 0 &&
                        !(activeKeyword.isNotEmpty() && searchErrorBar.visibility == View.VISIBLE) &&
                        firstVisibleItem + visibleItemCount >= totalItemCount - 2
                    ) {
                        onLoadMore()
                    }
                }
            })
        }.also { messageListView = it }
        val listContainer = FrameLayout(context).apply {
            addView(listView, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            addView(
                emptyView,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    Gravity.CENTER,
                ).apply {
                    marginStart = context.dp(2)
                    marginEnd = context.dp(2)
                },
            )
        }
        root.addView(listContainer, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        return root
    }

    private fun filterColumn(labelText: String, spinner: Spinner): View = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        addView(fieldLabel(context, labelText))
        addView(
            spinnerBox(context, spinner),
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, context.dp(44)).apply {
                topMargin = context.dp(5)
            },
        )
    }

    private fun buildEmptyView(): View = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        gravity = Gravity.CENTER_HORIZONTAL
        setPadding(context.dp(20), context.dp(22), context.dp(20), context.dp(22))
        background = roundedBg(context, UiColors.SURFACE, UiColors.BORDER, 16)
        visibility = View.GONE
        addView(iconBadge(context, R.drawable.ic_message, boxDp = 48, iconDp = 24, radiusDp = 24))
        emptyTitleText = TextView(context).apply {
            text = "暂无短信记录"
            textSize = 15f
            setTypeface(null, Typeface.BOLD)
            setTextColor(uiColor(UiColors.TEXT_PRIMARY))
            gravity = Gravity.CENTER
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            setPadding(0, context.dp(10), 0, context.dp(4))
        }
        emptySubtitleText = TextView(context).apply {
            text = "收到新短信后会实时显示，也可调整设备或 SIM 筛选条件"
            textSize = 12f
            setTextColor(uiColor(UiColors.TEXT_MUTED))
            gravity = Gravity.CENTER
            maxLines = 3
            ellipsize = TextUtils.TruncateAt.END
        }
        addView(emptyTitleText)
        addView(emptySubtitleText)
    }

    private fun submitSearch() {
        val keyword = searchInput.text.toString().trim()
        hideSearchKeyboard()
        onSearch(keyword)
    }

    private fun clearSearch() {
        searchInput.setText("")
        searchInput.setSelection(searchInput.text.length)
        hideSearchKeyboard()
        onSearch("")
    }

    private fun hideSearchKeyboard() {
        searchInput.clearFocus()
        val inputMethod = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        inputMethod?.hideSoftInputFromWindow(searchInput.windowToken, 0)
    }

    private fun updateClearButtonState() {
        val canClear = searchInput.text.toString().isNotEmpty() || activeKeyword.isNotEmpty()
        clearSearchButton.isEnabled = canClear
        clearSearchButton.alpha = if (canClear) 1f else 0.45f
    }

    private fun deviceFilter(onDevice: (String?) -> Unit): Spinner =
        Spinner(context).apply {
            adapter = deviceAdapter
            onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                    if (suppressSpinnerCallbacks) return
                    if (position == 0) {
                        if (selectedDeviceId != null) onDevice(null)
                    } else {
                        val activeDevices = devices.filter { it.active }
                        activeDevices.getOrNull(position - 1)?.id?.takeIf { it != selectedDeviceId }?.let(onDevice)
                    }
                }

                override fun onNothingSelected(parent: AdapterView<*>?) = Unit
            }
        }.also { deviceSpinner = it }

    private fun simFilter(onSim: (Int?) -> Unit): Spinner =
        Spinner(context).apply {
            adapter = simAdapter
            onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                    if (suppressSpinnerCallbacks) return
                    val value = listOf<Int?>(null, 0, 1).getOrNull(position)
                    if (value != selectedSimSlot) onSim(value)
                }

                override fun onNothingSelected(parent: AdapterView<*>?) = Unit
            }
        }.also { simSpinner = it }

    private fun refreshSpinners() {
        suppressSpinnerCallbacks = true
        val activeDevices = devices.filter { it.active }
        val nextLabels = mutableListOf("全部设备")
        activeDevices.forEach { device -> nextLabels.add(device.name) }
        if (nextLabels != deviceLabels) {
            deviceLabels.clear()
            deviceLabels.addAll(nextLabels)
            deviceAdapter.notifyDataSetChanged()
        }
        deviceSpinner.setSelection(
            selectedDeviceId?.let { id -> activeDevices.indexOfFirst { it.id == id }.takeIf { it >= 0 }?.plus(1) } ?: 0,
            false,
        )
        simSpinner.setSelection(listOf<Int?>(null, 0, 1).indexOf(selectedSimSlot).coerceAtLeast(0), false)
        suppressSpinnerCallbacks = false
    }

    private class MessageRowHolder(
        val outer: LinearLayout,
        val sender: TextView,
        val subTitle: TextView,
        val status: TextView,
        val timeLine: TextView,
        val body: TextView,
        val otpRow: LinearLayout,
        val otpText: TextView,
        val otpCopyButton: Button,
        val copyBodyBtn: Button,
        val readBtn: Button,
        val deleteBtn: Button,
    ) {
        var message: AdminMessage? = null
        var deviceName: String = ""
    }

    private inner class MessageAdapter(
        private val onCopy: (String) -> Unit,
        private val onToggleRead: (AdminMessage) -> Unit,
        private val onDelete: (AdminMessage) -> Unit,
    ) : BaseAdapter() {
        private var messages: List<AdminMessage> = emptyList()

        fun submit(messages: List<AdminMessage>) {
            this.messages = messages
            notifyDataSetChanged()
        }

        override fun getCount(): Int = messages.size
        override fun getItem(position: Int): AdminMessage = messages[position]
        override fun getItemId(position: Int): Long = position.toLong()

        override fun getView(position: Int, convertView: View?, parent: ViewGroup?): View {
            val message = getItem(position)
            val deviceName = devices.firstOrNull { it.id == message.deviceId }?.name ?: message.deviceId
            val reused = convertView?.tag as? MessageRowHolder
            val holder = reused ?: createHolder()
            val rowView = reused?.outer ?: holder.outer
            rowView.tag = holder
            bind(holder, message, deviceName)
            return rowView
        }

        private fun createHolder(): MessageRowHolder {
            val card = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(context.dp(14), context.dp(12), context.dp(14), context.dp(12))
                background = roundedBg(context, UiColors.SURFACE, UiColors.BORDER, 16)
            }
            val header = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            header.addView(
                iconBadge(context, R.drawable.ic_message, boxDp = 40, iconDp = 24),
                LinearLayout.LayoutParams(context.dp(40), context.dp(40)).apply {
                    marginEnd = context.dp(11)
                },
            )
            val titleBox = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
            val sender = TextView(context).apply {
                textSize = 15.5f
                setTypeface(null, Typeface.BOLD)
                setTextColor(uiColor(UiColors.TEXT_PRIMARY))
                includeFontPadding = false
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }
            val subTitle = TextView(context).apply {
                textSize = 12f
                setTextColor(uiColor(UiColors.TEXT_MUTED))
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                setPadding(0, context.dp(4), 0, 0)
            }
            titleBox.addView(sender)
            titleBox.addView(subTitle)
            header.addView(titleBox, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            val status = statusPill(context, "未读", BadgeTone.BLUE)
            header.addView(
                status,
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    marginStart = context.dp(8)
                },
            )
            card.addView(header)

            val timeLine = TextView(context).apply {
                textSize = 12f
                setTextColor(uiColor(UiColors.TEXT_MUTED))
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }
            card.addMatch(timeLine, topMarginDp = 8)

            val body = TextView(context).apply {
                textSize = 14.5f
                setLineSpacing(context.dp(2).toFloat(), 1.1f)
                setTextIsSelectable(true)
            }
            card.addMatch(body, topMarginDp = 6)

            val otpText = TextView(context).apply {
                textSize = 15.5f
                setTypeface(null, Typeface.BOLD)
                setTextColor(uiColor(UiColors.PRIMARY_DARK))
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }
            val otpCopyButton = compactButton(context, "复制") {}
            val otpRow = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(context.dp(11), context.dp(8), context.dp(8), context.dp(8))
                background = roundedBg(context, UiColors.PRIMARY_SOFT, "#DBEAFE", 12)
            }
            otpRow.addView(
                ImageView(context).apply {
                    setImageResource(R.drawable.ic_key)
                    imageTintList = ColorStateList.valueOf(uiColor(UiColors.PRIMARY))
                },
                LinearLayout.LayoutParams(context.dp(20), context.dp(20)).apply {
                    marginEnd = context.dp(8)
                },
            )
            otpRow.addView(otpText, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            otpRow.addView(
                otpCopyButton,
                LinearLayout.LayoutParams(context.dp(64), context.dp(40)).apply {
                    marginStart = context.dp(8)
                },
            )
            card.addMatch(otpRow, topMarginDp = 8)

            val copyBodyBtn = compactButton(context, "复制短信") {}
            val readBtn = compactButton(context, "标为已读") {}
            val deleteBtn = compactDangerButton(context, "删除") {}
            val buttonsBox = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            listOf(copyBodyBtn, readBtn, deleteBtn).forEachIndexed { index, button ->
                buttonsBox.addView(
                    button,
                    LinearLayout.LayoutParams(0, context.dp(40), 1f).apply {
                        if (index > 0) marginStart = context.dp(8)
                    },
                )
            }
            card.addMatch(buttonsBox, topMarginDp = 6)

            val outer = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(0, 0, 0, context.dp(10))
                addView(card, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            }
            val holder = MessageRowHolder(
                outer, sender, subTitle, status, timeLine, body,
                otpRow, otpText, otpCopyButton, copyBodyBtn, readBtn, deleteBtn,
            )

            outer.setOnLongClickListener {
                holder.message?.let { m -> showMessageActionMenu(m, holder.deviceName) }
                true
            }
            otpRow.setOnClickListener {
                holder.message?.otpCode?.takeIf { it.isNotBlank() }?.let(onCopy)
            }
            otpCopyButton.setOnClickListener {
                holder.message?.otpCode?.takeIf { it.isNotBlank() }?.let(onCopy)
            }
            copyBodyBtn.setOnClickListener {
                holder.message?.body?.takeIf { b -> b.isNotBlank() }?.let(onCopy)
            }
            readBtn.setOnClickListener {
                holder.message?.let(onToggleRead)
            }
            deleteBtn.setOnClickListener {
                holder.message?.let(onDelete)
            }
            return holder
        }

        private fun bind(h: MessageRowHolder, message: AdminMessage, deviceName: String) {
            h.message = message
            h.deviceName = deviceName
            h.sender.text = message.sender
            val simLabel = message.simSlot?.let { "SIM${it + 1}" } ?: "未知 SIM"
            h.subTitle.text = "$deviceName · $simLabel"
            val unread = message.readAt == null
            updateStatusPillStyle(h.status, if (unread) "未读" else "已读", if (unread) BadgeTone.BLUE else BadgeTone.GRAY)
            val messageTime = MessageTime.format(message.messageDate ?: message.receivedAt)
            h.timeLine.text = "$messageTime · 接收 ${message.receivingPhoneMasked ?: "未识别号码"}"
            h.body.text = message.body ?: "短信正文已清理"
            h.body.setTextColor(uiColor(if (message.body.isNullOrBlank()) UiColors.TEXT_MUTED else UiColors.TEXT_PRIMARY))

            val otpCode = message.otpCode
            h.otpRow.visibility = if (!otpCode.isNullOrBlank()) View.VISIBLE else View.GONE
            if (!otpCode.isNullOrBlank()) {
                h.otpText.text = "验证码 $otpCode"
                h.otpCopyButton.contentDescription = "复制验证码 $otpCode"
            }

            val hasBody = !message.body.isNullOrBlank()
            h.copyBodyBtn.visibility = if (hasBody) View.VISIBLE else View.GONE
            (h.readBtn.layoutParams as LinearLayout.LayoutParams).let { lp ->
                lp.marginStart = if (hasBody) context.dp(8) else 0
                h.readBtn.layoutParams = lp
            }
            h.readBtn.text = if (unread) "标为已读" else "标为未读"
        }

        /** 参考双卡助手「云端信息」长按菜单：复制短信 / 删除本条 / 清除该设备云端全部记录。 */
        private fun showMessageActionMenu(message: AdminMessage, deviceName: String) {
            val unread = message.readAt == null
            val otp = message.otpCode?.takeIf { it.isNotBlank() }
            val items = buildList {
                add("复制短信正文" to { message.body?.takeIf { b -> b.isNotBlank() }?.let(onCopy) })
                if (otp != null) add("复制验证码 $otp" to { onCopy(otp) })
                add(if (unread) "标为已读" to { onToggleRead(message) } else "标为未读" to { onToggleRead(message) })
                add("删除本条云端记录（不删手机）" to { onDelete(message) })
                add("清除「$deviceName」全部平台记录" to { onClearDeviceSms(message) })
            }
            android.app.AlertDialog.Builder(context)
                .setTitle("${message.sender} · $deviceName")
                .setItems(items.map { it.first }.toTypedArray()) { _, which ->
                    items[which].second.invoke()
                }
                .setNegativeButton("取消", null)
                .show()
        }
    }
}
