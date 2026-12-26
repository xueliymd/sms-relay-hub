package io.smsrelay.manager.ui

import android.content.Context
import android.view.View
import android.widget.LinearLayout
import io.smsrelay.manager.R
import io.smsrelay.manager.net.ApiClientInfo
import io.smsrelay.manager.net.BaseUrl

class ApiScreen(private val context: Context) {
    fun render(
        baseUrl: BaseUrl,
        onCopy: (String) -> Unit,
        apiClients: List<ApiClientInfo>,
        onCreateToken: () -> Unit,
        onRefreshTokens: () -> Unit,
    ): View {
        val root = pageContent(context)

        val endpointsCard = sectionCard(
            context,
            "接口地址",
            iconRes = R.drawable.ic_api,
            subtitle = "点击条目或右侧“复制”按钮获取完整地址",
        )
        val endpoints = listOf(
            Endpoint("健康检查", baseUrl.http("/api/v1/health"), R.drawable.ic_info),
            Endpoint("短信上报（设备）", baseUrl.http("/api/v1/ingest/messages"), R.drawable.ic_message),
            Endpoint("快捷指令", baseUrl.http("/api/v1/ingest/shortcut"), R.drawable.ic_send),
            Endpoint("MQTT 短信上报", baseUrl.http("/api/v1/ingest/mqtt"), R.drawable.ic_message),
            Endpoint("设备指令轮询", baseUrl.http("/api/v1/devices/{device_id}/commands/pending"), R.drawable.ic_send),
            Endpoint("管理员消息", baseUrl.http("/api/v1/admin/messages"), R.drawable.ic_message),
            Endpoint("实时短信 WebSocket", baseUrl.webSocket("/api/v1/ws/admin/messages"), R.drawable.ic_api),
            Endpoint("OTP Claim（JSON 取码）", baseUrl.http("/api/v1/otp/claim"), R.drawable.ic_key),
            Endpoint("OTP Claim 纯文本", baseUrl.http("/api/v1/otp/claim.txt"), R.drawable.ic_key),
            Endpoint("OTP WebSocket", baseUrl.webSocket("/api/v1/ws/otp"), R.drawable.ic_key),
        )
        endpoints.forEachIndexed { index, endpoint ->
            if (index > 0) endpointsCard.addView(cardDivider(context))
            val copyButton = compactButton(context, "复制") { onCopy(endpoint.address) }.apply {
                contentDescription = "复制${endpoint.label}"
                layoutParams = LinearLayout.LayoutParams(context.dp(64), context.dp(40))
            }
            endpointsCard.addMatch(
                iconRow(
                    context,
                    endpoint.iconRes,
                    endpoint.label,
                    endpoint.address,
                    rightView = copyButton,
                    iconTintHex = if (index % 2 == 0) UiColors.PRIMARY else UiColors.TEXT_MUTED,
                    onClick = { onCopy(endpoint.address) },
                ),
                topMarginDp = 0,
            )
        }
        addCardTo(root, endpointsCard)

        val guideCard = sectionCard(
            context,
            "取码参数与模式三兜底说明",
            iconRes = R.drawable.ic_key,
            subtitle = "点击任意示例一键复制，把示例中的手机号/UUID/令牌换成你的即可",
        )
        val examples = ApiDocExamples.examples(baseUrl.http("/"))
        examples.forEachIndexed { index, item ->
            if (index > 0) guideCard.addView(cardDivider(context))
            val copyBtn = compactButton(context, "复制") { onCopy(item.copyText) }.apply {
                contentDescription = "复制${item.label}"
                layoutParams = LinearLayout.LayoutParams(context.dp(64), context.dp(40))
            }
            guideCard.addMatch(
                iconRow(
                    context,
                    R.drawable.ic_key,
                    item.label,
                    item.subtitle + "\n" + item.copyText,
                    rightView = copyBtn,
                    iconTintHex = UiColors.PRIMARY,
                    onClick = { onCopy(item.copyText) },
                ),
                topMarginDp = 0,
            )
        }
        guideCard.addMatch(
            noticeBox(context, ApiDocExamples.RULES_SUMMARY, BadgeTone.BLUE),
            topMarginDp = 10,
        )
        addCardTo(root, guideCard)

        val tokenCard = sectionCard(
            context,
            "脚本 API 令牌",
            iconRes = R.drawable.ic_key,
            subtitle = "用于外部脚本调用 OTP 等接口",
            rightView = statusPill(context, "${apiClients.size} 个", BadgeTone.BLUE),
        )
        if (apiClients.isEmpty()) {
            tokenCard.addMatch(
                noticeBox(context, "暂无脚本令牌。点击下方“新建令牌”创建，创建后请立即复制保存。", BadgeTone.GRAY),
                topMarginDp = 10,
            )
        } else {
            apiClients.forEachIndexed { index, client ->
                if (index > 0) tokenCard.addView(cardDivider(context))
                val token = client.token
                val trailing = if (token != null) {
                    compactButton(context, "复制令牌") { onCopy(token) }.apply {
                        layoutParams = LinearLayout.LayoutParams(context.dp(80), context.dp(40))
                    }
                } else {
                    statusPill(context, "明文不可用", BadgeTone.GRAY)
                }
                val tokenNote = if (token != null) "明文可复制" else "旧令牌未加密，需重建"
                tokenCard.addMatch(
                    iconRow(
                        context,
                        R.drawable.ic_key,
                        "脚本令牌 ${index + 1}",
                        "${client.createdAt}\n${if (client.active) "已启用" else "已停用"} · $tokenNote",
                        rightView = trailing,
                        iconTintHex = if (client.active) UiColors.PRIMARY else UiColors.TEXT_MUTED,
                    ),
                    topMarginDp = if (index == 0) 6 else 0,
                )
            }
        }
        tokenCard.addMatch(
            buttonRow(
                context,
                actionButton(context, "新建令牌", onCreateToken).apply {
                    contentDescription = "新建脚本令牌"
                },
                secondaryButton(context, "刷新列表", onRefreshTokens).apply {
                    contentDescription = "刷新令牌列表"
                },
            ),
            topMarginDp = 10,
        )
        addCardTo(root, tokenCard)

        root.addMatch(
            noticeBox(context, "管理员会话和设备密钥不会在此页面显示。", BadgeTone.GRAY),
            topMarginDp = 0,
        )
        return pageScroll(context, root)
    }

    private data class Endpoint(val label: String, val address: String, val iconRes: Int)
}
