package io.smsrelay.manager.ui

/** Copy-ready API request examples shown on the Manager "API / 接口" page (phone_number required). */
object ApiDocExamples {
    data class Example(val label: String, val subtitle: String, val copyText: String)

    fun examples(baseHttpUrl: String): List<Example> {
        val root = baseHttpUrl.trimEnd('/')
        return listOf(
            Example(
                "纯文本取码（按手机号）",
                "GET 直接返回验证码数字；phone_number 必填，平台自动定位绑定设备",
                "$root/api/v1/otp/claim.txt?phone_number=+15550100005",
            ),
            Example(
                "纯文本取码（带发件人筛选）",
                "在手机号基础上附加 sender 筛选，减少多任务串号概率",
                "$root/api/v1/otp/claim.txt?phone_number=+15550100005&sender=1069",
            ),
            Example(
                "POST 请求体（按手机号）",
                "POST /api/v1/otp/claim 的 JSON Body（手机号必填，其余可选）",
                "{\"phone_number\":\"+15550100005\"}",
            ),
            Example(
                "POST 请求体（手机号 + 过滤）",
                "可附加 sender、keyword、sim_slot 或 device_id 进一步过滤",
                "{\"phone_number\":\"+15550100005\",\"sender\":\"阿里巴巴\",\"keyword\":\"验证码\"}",
            ),
            Example(
                "WS 第 1 帧 · 鉴权",
                "连接 /ws/otp 后 10 秒内发送",
                "{\"type\":\"auth\",\"token\":\"srh_api_你的令牌\"}",
            ),
            Example(
                "WS 第 2 帧 · 订阅手机号",
                "phone_number 必填；精确匹配优先 + 绑定设备「未设置」兜底",
                "{\"type\":\"subscribe\",\"phone_number\":\"+15550100005\"}",
            ),
            Example(
                "WS 保活帧",
                "每 25 秒发一次（3 分钟无活动会被关闭）",
                "{\"type\":\"ping\"}",
            ),
            Example(
                "通用请求头",
                "POST 与 GET 都带上 Bearer 脚本令牌；POST 另加 Content-Type: application/json",
                "Authorization: Bearer srh_api_你的令牌",
            ),
        )
    }

    const val RULES_SUMMARY: String =
        "匹配规则（脚本只传手机号 phone_number，手机号必填）：\n" +
            "1. 脚本用号码 A 提交上游 → 上游给 A 下发短信 → 手机连同设备 device_id 上报平台。\n" +
            "2. 脚本向平台传 phone_number=A 取码（不用传 device_id）：平台用手机号 A 反查「设备 SIM 绑定手机号」表，找到绑定了 A 的设备。\n" +
            "3. 先精确匹配已识别号码=A 的短信；精确池为空时（如模式三「未设置」），取绑定 A 的这台设备最新一条「未设置」验证码推给脚本。\n" +
            "4. 领走即消耗：自动标记「已领取」和「已读」，无需 ACK。其他设备上的「未设置」不会被误领。\n" +
            "5. 注意：必须先在后台「设备 → SIM 绑定」保存手机号；一台模式三手机建议同时只跑一个号码任务；可加 sender/keyword 过滤防串；语音转写(voice_call)严格按卡槽隔离。"
}
