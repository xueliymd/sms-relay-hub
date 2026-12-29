package io.smsrelay.manager.ui

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import io.smsrelay.manager.R
import io.smsrelay.manager.model.AdminDevice
import io.smsrelay.manager.model.DeviceCommand
import io.smsrelay.manager.model.SimProfile
import io.smsrelay.manager.model.commandTypeLabel
import io.smsrelay.manager.model.supportsDeviceCommands
import io.smsrelay.manager.state.CommandResultDetails
import io.smsrelay.manager.state.DeviceCommandResultParser
import io.smsrelay.manager.time.MessageTime

class DeviceScreen(
    private val context: Context,
    private val onCreateDevice: () -> Unit,
    private val onRotate: (AdminDevice) -> Unit,
    private val onRevoke: (AdminDevice) -> Unit,
    private val onRestore: (AdminDevice) -> Unit,
    private val onPurge: (AdminDevice) -> Unit,
    private val onSimEdit: (AdminDevice, SimProfile) -> Unit,
    private val onSimDelete: (AdminDevice, SimProfile) -> Unit,
    private val onEnrollmentQr: (AdminDevice) -> Unit = {},
    private val commands: Map<String, List<DeviceCommand>> = emptyMap(),
    private val onSendCommand: (AdminDevice, String) -> Unit = { _, _ -> },
    private val onRefreshCommands: (AdminDevice) -> Unit = {},
    private val onDeleteCommand: (AdminDevice, DeviceCommand) -> Unit = { _, _ -> },
    private val onClearCommands: (AdminDevice) -> Unit = {},
    private val onClearPlatformSms: (AdminDevice) -> Unit = {},
    private val onOpenDevicePlatformSms: (AdminDevice) -> Unit = {},
    private val onOpenDeviceDetail: (AdminDevice) -> Unit = {},
) {
    fun render(devices: List<AdminDevice>, profiles: Map<String, List<SimProfile>>): View {
        val root = pageContent(context)
        val activeCount = devices.count { it.active }
        val onlineCount = devices.count { it.online }
        val warningCount = devices.count { it.credentialReuseWarning || it.duplicateCollectionWarning }

        val summaryCard = sectionCard(
            context,
            "设备概览",
            iconRes = R.drawable.ic_devices,
            subtitle = "设备接入、SIM 映射与远程指令",
            rightView = statusPill(
                context,
                "在线 $onlineCount",
                if (onlineCount > 0) BadgeTone.GREEN else BadgeTone.GRAY,
            ),
        )
        val stats = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        listOf(
            StatCell("总数", devices.size.toString(), UiColors.TEXT_PRIMARY),
            StatCell("启用", activeCount.toString(), UiColors.PRIMARY_DARK),
            StatCell("在线", onlineCount.toString(), "#059669"),
            StatCell("告警", warningCount.toString(), if (warningCount > 0) "#D97706" else UiColors.TEXT_MUTED),
        ).forEachIndexed { index, cell ->
            stats.addView(
                buildStatCell(cell),
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    if (index > 0) marginStart = context.dp(6)
                },
            )
        }
        summaryCard.addMatch(stats, topMarginDp = 12)
        summaryCard.addMatch(actionButton(context, "创建设备", onCreateDevice), topMarginDp = 10)
        addCardTo(root, summaryCard)

        if (devices.isEmpty()) {
            val emptyCard = sectionCard(context, "暂无设备", iconRes = R.drawable.ic_info)
            emptyCard.addMatch(
                bodyText(context, "平台还没有接入设备。可点击上方“创建设备”，或在网页管理端创建后完成扫码与凭据配置。"),
                topMarginDp = 8,
            )
            addCardTo(root, emptyCard)
        }

        if (devices.isNotEmpty()) {
            TextView(context).apply {
                text = "设备列表（点击设备进入详情、SIM 映射与远程控制）"
                textSize = 12.5f
                setTextColor(uiColor(UiColors.TEXT_MUTED))
                setPadding(context.dp(4), 0, 0, context.dp(6))
            }.let { root.addView(it) }

            val listCard = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(0, context.dp(4), 0, context.dp(4))
                background = roundedBg(context, UiColors.SURFACE, UiColors.BORDER, 16)
                elevation = 0f
            }
            devices.forEachIndexed { index, device ->
                if (index > 0) {
                    listCard.addView(
                        View(context).apply { setBackgroundColor(uiColor("#EEF2F7")) },
                        LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, context.dp(1)).apply {
                            marginStart = context.dp(38)
                            marginEnd = context.dp(14)
                        },
                    )
                }
                listCard.addView(compactDeviceRow(device))
            }
            addCardTo(root, listCard)
        }

        return pageScroll(context, root)
    }

    /** Compact iOS-style row: status dot, bold name, blue type + version, right status & short time. */
    private fun compactDeviceRow(device: AdminDevice): View {
        val dotColor = when {
            !device.active -> UiColors.DANGER
            device.online -> "#16A34A"
            else -> "#9CA3AF"
        }
        val statusColor = when {
            !device.active -> UiColors.DANGER
            device.online -> "#059669"
            else -> UiColors.TEXT_MUTED
        }
        val statusLabel = when {
            !device.active -> "已撤销"
            device.online -> "在线"
            else -> "离线"
        }
        return LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = context.dp(64)
            setPadding(context.dp(16), context.dp(11), context.dp(14), context.dp(11))
            background = rippleBackground(context, "#00000000", null, 12)
            isClickable = true
            isFocusable = true
            contentDescription = "设备 ${device.name}，点击查看详情"
            setOnClickListener { onOpenDeviceDetail(device) }

            addView(
                View(context).apply {
                    background = GradientDrawable().apply {
                        shape = GradientDrawable.OVAL
                        setColor(uiColor(dotColor))
                    }
                },
                LinearLayout.LayoutParams(context.dp(10), context.dp(10)).apply {
                    marginEnd = context.dp(12)
                },
            )

            val textColumn = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
            }
            val nameRow = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                addView(
                    TextView(context).apply {
                        text = device.name
                        textSize = 15.5f
                        setTypeface(null, Typeface.BOLD)
                        setTextColor(uiColor(UiColors.TEXT_PRIMARY))
                        includeFontPadding = false
                        maxLines = 1
                        ellipsize = TextUtils.TruncateAt.END
                    },
                    LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
                )
                if (device.credentialReuseWarning || device.duplicateCollectionWarning) {
                    addView(
                        TextView(context).apply {
                            text = "告警"
                            textSize = 10.5f
                            setTextColor(uiColor("#B45309"))
                            setPadding(context.dp(6), context.dp(2), context.dp(6), context.dp(2))
                            background = roundedBg(context, "#FFFBEB", "#FDE68A", 8)
                        },
                        LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                            marginStart = context.dp(6)
                        },
                    )
                }
            }
            textColumn.addView(nameRow)

            val metaRow = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, context.dp(4), 0, 0)
                addView(TextView(context).apply {
                    text = clientTypeLabel(device.clientType)
                    textSize = 12.5f
                    setTextColor(uiColor(UiColors.PRIMARY))
                    includeFontPadding = false
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                })
                addView(TextView(context).apply {
                    text = "v" + (device.clientVersion?.takeIf { it.isNotBlank() } ?: "未上报")
                    textSize = 11.5f
                    setTextColor(uiColor(UiColors.TEXT_MUTED))
                    includeFontPadding = false
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    marginStart = context.dp(8)
                })
            }
            textColumn.addView(metaRow)
            addView(textColumn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

            val rightColumn = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.END
            }
            rightColumn.addView(TextView(context).apply {
                text = statusLabel
                textSize = 13f
                setTypeface(null, Typeface.BOLD)
                setTextColor(uiColor(statusColor))
                gravity = Gravity.END
                includeFontPadding = false
            })
            rightColumn.addView(TextView(context).apply {
                text = MessageTime.formatShort(device.lastSeenAt)
                textSize = 11.5f
                setTextColor(uiColor(UiColors.TEXT_MUTED))
                gravity = Gravity.END
                includeFontPadding = false
            }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = context.dp(4)
            })
            addView(rightColumn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                marginStart = context.dp(10)
            })
        }
    }

    /** Full device management body rendered inside the detail dialog when a compact row is tapped. */
    fun buildDetailBody(device: AdminDevice, deviceSims: List<SimProfile>): LinearLayout {
        val card = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
        }
        card.addMatch(
            iconRow(
                context,
                R.drawable.ic_devices,
                "客户端版本 ${device.clientVersion ?: "未上报"}",
                "类型：${clientTypeLabel(device.clientType)} · 状态：${if (device.active) "已启用" else "已停用"}",
            ),
            topMarginDp = 0,
        )
        card.addView(cardDivider(context))
        card.addMatch(
            iconRow(
                context,
                R.drawable.ic_info,
                "最近在线：${MessageTime.format(device.lastSeenAt)}",
                "实例 ${device.clientInstanceId ?: "未上报"}",
                iconTintHex = UiColors.TEXT_MUTED,
            ),
            topMarginDp = 0,
        )

        val warnings = buildList {
            if (device.credentialReuseWarning) add("凭据多实例")
            if (device.duplicateCollectionWarning) add("重复采集")
        }
        if (warnings.isNotEmpty()) {
            card.addMatch(
                noticeBox(context, "告警：" + warnings.joinToString("、"), BadgeTone.AMBER),
                topMarginDp = 6,
            )
        }

        card.addMatch(sectionTitle(context, "SIM 卡与号码映射"), topMarginDp = 8)
        if (deviceSims.isEmpty()) {
            card.addMatch(bodyText(context, "暂未上报 SIM 信息（或正在读取）").apply { textSize = 12.5f }, topMarginDp = 2)
        }
        deviceSims.forEach { sim ->
            val simBox = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(context.dp(10), context.dp(4), context.dp(10), context.dp(10))
                background = roundedBg(context, "#F8FAFC", "#EEF2F7", 12)
            }
            simBox.addView(
                iconRow(
                    context,
                    R.drawable.ic_sim,
                    "SIM${sim.slotIndex + 1} · ${sim.phoneNumberMasked ?: "号码未识别"}",
                    "${sim.carrierName ?: "运营商未知"} · ${simSourceLabel(sim.source)} · subId ${sim.subscriptionId ?: "未知"}",
                ),
            )
            simBox.addMatch(
                buttonRow(
                    context,
                    secondaryButton(context, "修改号码") { onSimEdit(device, sim) },
                    dangerButton(context, "删除映射") { onSimDelete(device, sim) },
                ),
                topMarginDp = 4,
            )
            card.addMatch(simBox, topMarginDp = 4)
        }

        if (device.active) {
            card.addMatch(
                actionButton(context, "生成配置二维码（5分钟有效）") { onEnrollmentQr(device) },
                topMarginDp = 12,
            )
            card.addMatch(
                buttonRow(
                    context,
                    secondaryButton(context, "轮换凭据") { onRotate(device) }.apply {
                        contentDescription = "轮换凭据（旧凭据立即失效）"
                    },
                    dangerButton(context, "撤销设备") { onRevoke(device) }.apply {
                        contentDescription = "撤销设备（可恢复）"
                    },
                ),
                topMarginDp = 8,
            )
            card.addMatch(
                bodyText(context, "轮换后旧凭据立即失效；撤销后设备停用但可恢复。").apply { textSize = 12f },
                topMarginDp = 4,
            )
            addRemoteControl(context, card, device)
        } else {
            card.addMatch(
                buttonRow(
                    context,
                    actionButton(context, "恢复设备") { onRestore(device) }.apply {
                        contentDescription = "恢复设备（生成新凭据）"
                    },
                    dangerButton(context, "永久删除") { onPurge(device) }.apply {
                        contentDescription = "永久删除设备（不可恢复）"
                    },
                ),
                topMarginDp = 10,
            )
            card.addMatch(
                noticeBox(context, "设备已撤销，恢复后方可下发远程指令。", BadgeTone.GRAY),
                topMarginDp = 10,
            )
        }
        return card
    }
    private fun buildStatCell(cell: StatCell): LinearLayout = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        gravity = Gravity.CENTER_HORIZONTAL
        setPadding(context.dp(4), context.dp(9), context.dp(4), context.dp(9))
        background = roundedBg(context, "#F8FAFC", "#EEF2F7", 12)
        addView(TextView(context).apply {
            text = cell.value
            textSize = 18f
            setTypeface(null, Typeface.BOLD)
            setTextColor(uiColor(cell.colorHex))
            gravity = Gravity.CENTER
            includeFontPadding = false
        })
        addView(TextView(context).apply {
            text = cell.label
            textSize = 11.5f
            setTextColor(uiColor(UiColors.TEXT_MUTED))
            gravity = Gravity.CENTER
            includeFontPadding = false
            setPadding(0, context.dp(5), 0, 0)
        })
    }

    private fun addRemoteControl(context: Context, card: LinearLayout, device: AdminDevice) {
        val header = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(sectionTitle(context, "远程控制"), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            addView(TextView(context).apply {
                text = "约 20 秒领取"
                textSize = 11.5f
                setTextColor(uiColor(UiColors.TEXT_MUTED))
            })
        }
        card.addMatch(header, topMarginDp = 10)

        if (!supportsDeviceCommands(device.clientType)) {
            card.addMatch(
                noticeBox(
                    context,
                    "当前类型「${clientTypeLabel(device.clientType)}」没有常驻指令轮询器，仅 Android 应用 / Android Root 支持下行指令。",
                    BadgeTone.GRAY,
                ),
                topMarginDp = 4,
            )
            return
        }

        card.addMatch(
            noticeBox(
                context,
                "指令回传只保存在指令记录里，不会写入平台「短信记录」。\n" +
                    "• 清空记录：只删指令回传明细；\n" +
                    "• 清除平台短信：删中转平台服务器上这台设备的短信记录（含历史旧记录），不删手机本地短信。",
                BadgeTone.GRAY,
            ),
            topMarginDp = 4,
        )
        card.addMatch(
            buttonRow(
                context,
                secondaryButton(context, "查询电量") { onSendCommand(device, "query_battery") },
                secondaryButton(context, "查最近短信") { onSendCommand(device, "query_recent_sms") },
                secondaryButton(context, "触发上报") { onSendCommand(device, "trigger_upload") },
            ),
            topMarginDp = 8,
        )

        when (val history = commands[device.id]) {
            null -> card.addMatch(loadingRow(context, "指令记录加载中…"), topMarginDp = 8)
            else -> {
                if (history.isEmpty()) {
                    card.addMatch(bodyText(context, "暂无指令记录，可点击上方按钮下发。").apply { textSize = 12.5f }, topMarginDp = 8)
                } else {
                    val shownCount = minOf(history.size, COMPACT_HISTORY_LIMIT)
                    card.addMatch(
                        sectionTitle(
                            context,
                            if (history.size > shownCount) "最近指令（显示 $shownCount / ${history.size} 条）" else "最近指令（共 $shownCount 条）",
                        ),
                        topMarginDp = 8,
                    )
                    history.take(COMPACT_HISTORY_LIMIT).forEachIndexed { index, command ->
                        card.addMatch(commandRow(device, command), topMarginDp = 2)
                        if (index < shownCount - 1) card.addView(cardDivider(context))
                    }
                }
            }
        }

        val refreshButton = secondaryButton(context, "刷新状态") { onRefreshCommands(device) }.apply {
            contentDescription = "刷新指令状态"
        }
        if (commands[device.id].isNullOrEmpty()) {
            card.addMatch(refreshButton, topMarginDp = 8)
        } else {
            card.addMatch(
                buttonRow(
                    context,
                    refreshButton,
                    compactDangerButton(context, "清空记录") { onClearCommands(device) },
                ),
                topMarginDp = 8,
            )
        }
        card.addMatch(
            buttonRow(
                context,
                secondaryButton(context, "查看平台短信") { onOpenDevicePlatformSms(device) },
                dangerButton(context, "清除平台短信") { onClearPlatformSms(device) },
            ),
            topMarginDp = 8,
        )
    }


    private fun commandRow(device: AdminDevice, command: DeviceCommand): LinearLayout {
        val (statusTone, statusText) = when (command.status) {
            "pending" -> "#D97706" to "等待领取"
            "sent" -> "#2563EB" to "等待回传"
            "completed" -> "#059669" to "已完成"
            "expired" -> "#DC2626" to "已过期"
            else -> UiColors.TEXT_MUTED to command.status
        }
        return LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, context.dp(6), 0, context.dp(6))

            val topRow = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL

                val iconBox = LinearLayout(context).apply {
                    gravity = Gravity.CENTER
                    background = roundedBg(context, "#F8FAFC", null, 10)
                    addView(
                        android.widget.ImageView(context).apply {
                            setImageResource(R.drawable.ic_send)
                            imageTintList = ColorStateList.valueOf(uiColor(statusTone))
                        },
                        LinearLayout.LayoutParams(context.dp(20), context.dp(20)),
                    )
                }
                addView(iconBox, LinearLayout.LayoutParams(context.dp(40), context.dp(40)).apply { marginEnd = context.dp(12) })

                val textColumn = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
                textColumn.addView(TextView(context).apply {
                    text = "${commandTypeLabel(command.commandType)} · $statusText"
                    textSize = 13.5f
                    setTypeface(null, Typeface.BOLD)
                    setTextColor(uiColor(UiColors.TEXT_PRIMARY))
                    includeFontPadding = false
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                })
                val time = MessageTime.format(command.completedAt ?: command.sentAt ?: command.createdAt)
                val summary = command.resultSummary?.takeIf { it.isNotBlank() }
                textColumn.addView(TextView(context).apply {
                    text = if (summary == null) time else "$time · $summary"
                    textSize = 12f
                    setTextColor(uiColor(UiColors.TEXT_MUTED))
                    setPadding(0, context.dp(4), 0, 0)
                    maxLines = 2
                    ellipsize = TextUtils.TruncateAt.END
                })
                addView(textColumn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

                addView(
                    compactDangerButton(context, "删除") { onDeleteCommand(device, command) },
                    LinearLayout.LayoutParams(context.dp(64), context.dp(40)).apply {
                        marginStart = context.dp(10)
                    },
                )
            }
            addView(topRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

            if (command.commandType == "query_recent_sms" && command.resultJson != null) {
                val details = DeviceCommandResultParser.parseRecentSms(command.resultJson)
                addView(
                    commandSmsDetailsView(details),
                    LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                        topMargin = context.dp(6)
                    },
                )
            }
        }
    }

    private fun commandSmsDetailsView(details: CommandResultDetails): LinearLayout = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        details.errorText?.let { errorText ->
            addView(noticeBox(context, errorText, BadgeTone.RED))
        }
        details.messages.forEachIndexed { index, sms ->
            addView(
                LinearLayout(context).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(context.dp(10), context.dp(7), context.dp(10), context.dp(8))
                    background = roundedBg(context, "#F8FAFC", "#EEF2F7", 10)
                    addView(
                        TextView(context).apply {
                            text = "${sms.sender} · ${sms.timeText}"
                            textSize = 12f
                            setTypeface(null, Typeface.BOLD)
                            setTextColor(uiColor(UiColors.TEXT_SECONDARY))
                            maxLines = 1
                            ellipsize = TextUtils.TruncateAt.END
                        },
                        LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT),
                    )
                    addView(
                        bodyText(context, sms.body).apply {
                            textSize = 12.5f
                            setTextColor(uiColor(UiColors.TEXT_PRIMARY))
                            setLineSpacing(context.dp(1).toFloat(), 1.08f)
                        },
                        LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                            topMargin = context.dp(3)
                        },
                    )
                },
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    if (index > 0 || details.errorText != null) topMargin = context.dp(6)
                },
            )
        }
        if (details.errorText == null && details.messages.isEmpty()) {
            addView(
                bodyText(context, "本次查询未返回短信明细（0 条）").apply {
                    textSize = 12f
                    setTextColor(uiColor(UiColors.TEXT_MUTED))
                    setPadding(context.dp(10), context.dp(7), context.dp(10), context.dp(7))
                    background = roundedBg(context, "#F8FAFC", "#EEF2F7", 10)
                },
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT),
            )
        }
    }

    private fun clientTypeLabel(value: String): String = when (value) {
        "android_app" -> "Android 应用"
        "root_module" -> "Android Root"
        "ios_shortcut" -> "iPhone 快捷指令"
        "ve_tweak" -> "iOS Ve"
        "air724" -> "合宙 724 取码"
        "air724_mqtt" -> "合宙 724 MQTT 短信上报"
        else -> value
    }

    private fun simSourceLabel(value: String): String = when (value) {
        "auto" -> "自动识别"
        "manual" -> "手动绑定"
        "vendor" -> "厂商通道"
        else -> value
    }

    private data class StatCell(val label: String, val value: String, val colorHex: String)

    private companion object {
        const val COMPACT_HISTORY_LIMIT = 5
    }
}
