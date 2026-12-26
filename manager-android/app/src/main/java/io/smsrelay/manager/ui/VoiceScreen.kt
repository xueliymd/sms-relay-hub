package io.smsrelay.manager.ui

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.widget.SwitchCompat
import io.smsrelay.manager.R
import io.smsrelay.manager.model.AdminDevice
import io.smsrelay.manager.model.AdminMessage
import io.smsrelay.manager.model.DeviceVoicePolicyInfo
import io.smsrelay.manager.model.VoiceAsrSummary
import io.smsrelay.manager.model.supportsVoicePolicy
import io.smsrelay.manager.time.MessageTime

class VoiceScreen(
    private val context: Context,
    private val onRefresh: () -> Unit,
    private val onOpenWindow: (AdminDevice, Int) -> Unit,
    private val onSetMode: (AdminDevice, Boolean, String) -> Unit,
    private val onCopy: (String) -> Unit,
) {
    fun render(
        asr: VoiceAsrSummary?,
        devices: List<AdminDevice>,
        policies: Map<String, DeviceVoicePolicyInfo>,
        voiceMessages: List<AdminMessage>,
        deviceNames: Map<String, String>,
    ): View {
        val root = pageContent(context)

        val asrCard = sectionCard(
            context,
            "服务端识别引擎",
            iconRes = R.drawable.ic_mic,
            subtitle = "本地模型、依赖组件与识别引擎状态",
            rightView = compactButton(context, "刷新", onRefresh).apply {
                contentDescription = "刷新语音引擎与策略状态"
                layoutParams = LinearLayout.LayoutParams(context.dp(64), context.dp(40))
            },
        )
        if (asr == null) {
            asrCard.addMatch(loadingRow(context, "识别引擎状态加载中…"), topMarginDp = 10)
        } else {
            asrCard.addMatch(
                iconRow(
                    context,
                    R.drawable.ic_info,
                    if (asr.localReady) "本地 SenseVoice 已就绪" else "本地模型未就绪",
                    "主引擎 ${asr.primaryEngine} · 备选 ${asr.fallbackEngine}",
                    statusPill(
                        context,
                        if (asr.localReady) "已就绪" else "未就绪",
                        if (asr.localReady) BadgeTone.GREEN else BadgeTone.AMBER,
                    ),
                ),
                topMarginDp = 6,
            )
            asrCard.addView(cardDivider(context))
            asrCard.addMatch(
                iconRow(
                    context,
                    R.drawable.ic_settings,
                    "运行依赖",
                    "sherpa-onnx ${if (asr.sherpaInstalled) "已安装" else "未安装"} · ffmpeg ${if (asr.ffmpegAvailable) "可用" else "未安装"}",
                    iconTintHex = UiColors.TEXT_MUTED,
                ),
                topMarginDp = 0,
            )
            asrCard.addView(cardDivider(context))
            asrCard.addMatch(
                iconRow(
                    context,
                    R.drawable.ic_api,
                    "模型文件",
                    asr.modelFile ?: "未找到",
                    iconTintHex = UiColors.TEXT_MUTED,
                ),
                topMarginDp = 0,
            )
        }
        addCardTo(root, asrCard)

        val voiceDevices = devices.filter { it.active && supportsVoicePolicy(it.clientType) }
        if (voiceDevices.isEmpty()) {
            val emptyCard = sectionCard(context, "设备接听窗口", iconRes = R.drawable.ic_devices)
            emptyCard.addMatch(
                bodyText(context, "暂无支持语音来电自动接听的启用设备（支持 Android 应用 / Root 模块 / iOS WebMessage）。"),
                topMarginDp = 8,
            )
            addCardTo(root, emptyCard)
        } else {
            voiceDevices.forEach { device ->
                val policy = policies[device.id]
                val card = sectionCard(
                    context,
                    device.name,
                    iconRes = R.drawable.ic_mic,
                    subtitle = "接听模式：${modeLabel(policy?.mode)}",
                    rightView = when {
                        policy == null -> statusPill(context, "加载中", BadgeTone.GRAY)
                        policy.windowActive && policy.windowRemainingSeconds > 0 -> statusPill(context, "窗口中", BadgeTone.GREEN)
                        policy.enabled -> statusPill(context, "已开启", BadgeTone.BLUE)
                        else -> statusPill(context, "已关闭", BadgeTone.GRAY)
                    },
                )
                if (policy == null) {
                    card.addMatch(loadingRow(context, "接听策略加载中…"), topMarginDp = 10)
                } else {
                    val windowLabel = if (policy.windowActive && policy.windowRemainingSeconds > 0) {
                        "窗口已开启（剩余约 ${policy.windowRemainingSeconds} 秒）"
                    } else {
                        "当前接听窗口未开启"
                    }
                    val toggle = SwitchCompat(context).apply {
                        styleSwitch(this)
                        isChecked = policy.enabled
                        contentDescription = "${device.name} 自动接听"
                        setOnCheckedChangeListener { _, checked ->
                            onSetMode(device, checked, if (checked) "window" else "off")
                        }
                    }
                    card.addMatch(
                        iconRow(
                            context,
                            R.drawable.ic_settings,
                            "窗口状态与自动接听",
                            "$windowLabel · 最长录音 ${policy.maxRecordSeconds} 秒",
                            rightView = toggle,
                        ),
                        topMarginDp = 6,
                    )
                    card.addMatch(
                        actionButton(context, "开启 180 秒窗口") { onOpenWindow(device, 180) },
                        topMarginDp = 8,
                    )
                }
                addCardTo(root, card)
            }
        }

        val historyCard = sectionCard(
            context,
            "语音识别记录",
            iconRes = R.drawable.ic_message,
            subtitle = "最近 ${voiceMessages.size} 条 · 挂断后约 5-25 秒上传识别",
        )
        if (voiceMessages.isEmpty()) {
            historyCard.addMatch(
                noticeBox(context, "暂无语音识别记录。通话挂断后约 5-25 秒自动上传识别并显示在这里。", BadgeTone.GRAY),
                topMarginDp = 10,
            )
        } else {
            voiceMessages.forEachIndexed { index, msg ->
                if (index > 0) historyCard.addView(cardDivider(context))
                historyCard.addMatch(voiceMessageItem(msg, deviceNames), topMarginDp = 4)
            }
        }
        addCardTo(root, historyCard)
        return pageScroll(context, root)
    }

    private fun voiceMessageItem(msg: AdminMessage, deviceNames: Map<String, String>): LinearLayout {
        val devName = deviceNames[msg.deviceId] ?: msg.deviceId.take(8)
        return LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, context.dp(6), 0, context.dp(6))

            val header = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            header.addView(
                iconBadge(context, R.drawable.ic_mic, boxDp = 40, iconDp = 24),
                LinearLayout.LayoutParams(context.dp(40), context.dp(40)).apply {
                    marginEnd = context.dp(12)
                },
            )
            val titleColumn = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
            titleColumn.addView(TextView(context).apply {
                text = "来电 ${msg.sender}"
                textSize = 14.5f
                setTypeface(null, Typeface.BOLD)
                setTextColor(uiColor(UiColors.TEXT_PRIMARY))
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            })
            titleColumn.addView(TextView(context).apply {
                text = "$devName · ${MessageTime.format(msg.receivedAt)}"
                textSize = 12f
                setTextColor(uiColor(UiColors.TEXT_MUTED))
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                setPadding(0, context.dp(4), 0, 0)
            })
            header.addView(titleColumn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            addView(header)

            val otp = msg.otpCode
            if (!otp.isNullOrBlank()) {
                val otpRow = LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(context.dp(11), context.dp(7), context.dp(8), context.dp(7))
                    background = roundedBg(context, UiColors.PRIMARY_SOFT, "#DBEAFE", 12)
                    setOnClickListener { onCopy(otp) }
                }
                otpRow.addView(TextView(context).apply {
                    text = "验证码 $otp"
                    textSize = 15.5f
                    setTypeface(null, Typeface.BOLD)
                    setTextColor(uiColor(UiColors.PRIMARY_DARK))
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                otpRow.addView(
                    compactButton(context, "复制验证码") { onCopy(otp) },
                    LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, context.dp(40)).apply {
                        marginStart = context.dp(8)
                    },
                )
                addMatch(otpRow, topMarginDp = 8)
            }

            addMatch(
                bodyText(context, "识别文本：${msg.body ?: "（空）"}").apply {
                    textSize = 13f
                    setTextColor(uiColor(UiColors.TEXT_SECONDARY))
                },
                topMarginDp = 4,
            )
        }
    }

    private fun modeLabel(mode: String?): String = when (mode) {
        "window" -> "按窗口接听"
        "always" -> "常驻号段接听"
        "hybrid" -> "窗口+号段混合"
        "off" -> "已关闭"
        null -> "加载中"
        else -> "已关闭"
    }
}
