# Android Collector

非 Root 原生 Kotlin 客户端。以本机新到达的 `SMS_RECEIVED` 广播为主通道（极速、带完整卡槽与号码信息），并可选叠加两条兜底通道：短信库 `ContentObserver` 新增行监听（需要 `READ_SMS` 权限，不回传历史、不补旧短信）和信息 App 通知监听（`NotificationListenerService`，用于 5G 消息 / RCS / 网络短信，**1.0.36 起默认关闭、按需手动开启**并需用户授予「通知使用权」）。`SMS_DELIVER` 主要面向系统默认短信应用，本应用不依赖该通道；也不修改或删除手机上的短信。

## 5G 消息 / RCS 多机型识别与三通道协同（1.0.35+）

- **三通道与去重**：短信广播先到先走原极速路径；通知监听收到通知后等待 **2.5 秒** 再处理，并先查最近 2 分钟 `sms/inbox` 交叉核对——已进短信库的普通 SMS 一律交给带准确 `sub_id` 与完整正文的短信广播/库监听上传，随后通过跨通道哈希去重表跳过重复项；`ContentObserver` 对写入 `mmssms.db` 但漏发广播的消息补漏（首次注册游标设为当前最大 `_id`，且忽略超过 10 分钟的旧行，绝不会倒灌历史短信）。去重表在 SharedPreferences 中**只存 SHA-256 哈希与时间戳**，90 秒窗口内支持空白归一化、号码格式归一化与通知截断前缀匹配。注意：通知通道默认关闭，上述 2.5 秒延迟核对仅在用户手动开启通知兜底时发生。
- **通知防历史回放**：`NotificationFreshnessGuard` 在服务绑定/重连时把通知栏现存旧通知建为基线（计「历史拦截」不上传），并按通知 key 记录已见指纹与时间戳，只放行会话 Bundle 中新追加的消息；避免刚开通知使用权或重连时把通知栏里堆积的旧验证码一次性灌进取码池。
- **摘要改写防重复（1.0.36 修复）**：部分机型开启 5G 消息后会同时发普通 SMS 广播并弹「摘要改写」通知（例如正文变成 `验证码: XXXX，请勿泄露…`、发件人变成品牌名，比广播晚 2～3 秒）。`1.0.36` 引入 `extractCodeTokens`（优先提取“验证码/code”旁的 3～8 位数字，忽略年份与 `106xx` 端口，兼容全角数字），45 秒窗口内跨通道共享相同验证码数字即判重，通知摘要版跳过上传，只保留完整正文与准确 SIM 的主记录与一条取码；短信库交叉核对同样使用语义匹配 `bodiesRepresentSameMessage`。
- **动态监听包集合**：内置各品牌短信/5G 消息包目录 + `Telephony.Sms.getDefaultSmsPackage` 默认短信应用 + 声明 `sms:` `SENDTO` 的短信编写应用（Manifest `<queries>` 仅声明 `sms` scheme，**不申请 `QUERY_ALL_PACKAGES`**）+ 用户在「自定义监听包名」中补充的包名。微信、支付宝、银行类 App 即使持有 `RECEIVE_SMS` 权限也不会被监听。
- **ROM 开关动态探测**：直接读取系统 `Settings.System/Secure/Global` 中真实存在的键值（无需权限），例如小米 `pref_rcs_maap_enable`（**MAAP 行业 5G 消息**——主开关关闭它也可能单独开着）、`pref_rcs_enable`，ColorOS `switch_key_rcs_message`、`pref_key_forbid_read_verification_code`（禁止读取验证码保护）等，并在「权限与设置」显示风险与跳转入口。跳转 Intent 全部 `.setPackage(默认短信App)` 限定包名（避免 `APP_SETTINGS` 跳到日历/主题等同 action 应用），ColorOS 优先直达 `sms_setting://netmsg_service` / `com.ted.sdk.intent.NETWORK_MESSAGE_SERVICE_SETTING`，MIUI 走 `miui.intent.action.APP_SETTINGS`。
- **Android 15 敏感通知正文**：API 35 起系统默认 `RECEIVE_SENSITIVE_NOTIFICATIONS` AppOps 为 `ignore`。用户只授予「通知使用权」时验证码类敏感通知正文可能被隐藏；用电脑 USB 调试执行一次以下命令即可只对本应用放行（覆盖安装保留）：
  ```sh
  adb shell appops set io.smsrelay.collector RECEIVE_SENSITIVE_NOTIFICATIONS allow
  ```
  App 内「权限与设置 → 敏感通知正文读取（Android 15）」显示实时 AppOps 状态并提供一键复制命令。
- **打码正文不上传**：遇到「内容已隐藏 / Sensitive notification」或「验证码：****」类打码正文时计入「打码拦截」统计并跳过，不污染平台「取码」池。上传 JSON 仍保持 `source="android_app"` 与后端契约一致；通知兜底 `client_message_id` 为 `android-app-rcs-v1:<sha256>`（按 10 分钟桶生成），重传幂等。
- **参考的上游 GitHub 方案**：`pppscn/SmsForwarder` [#756](https://github.com/pppscn/SmsForwarder/issues/756)（作者明确纯 RCS 不走广播、无公开 API，只能监听信息 App 通知）、[#687](https://github.com/pppscn/SmsForwarder/issues/687)（关闭 5G 消息/免费网络短信/OPPO 服务信息）、[#651](https://github.com/pppscn/SmsForwarder/issues/651)（澎湃免费网络短信与 Android 15 敏感通知 AppOps）、`DhilipBinny/Sms-Forward`（`NotificationListenerService` + Room + WorkManager）。我们在此基础上增加了多机型开关键只读探测与「通知兜底默认关闭」策略。
- **固有边界**：纯图片/视频且无文字摘要的 RCS 通知、信息 App 自身关闭了系统通知、或第三方拿到的通知正文仍被 ROM 打星时，无法靠文本通知还原原文；此时仍需关闭对应 RCS/MAAP/免费网络短信或验证码安全保护开关走普通 SMS 通道。

## 数据流

1. Receiver 在广播回调入口记录 `received_at`，再根据发送方、设备消息时间和正文计算稳定 `client_message_id`。
2. 发送方与正文用 Android Keystore AES-GCM 加密后写入 Room 队列。
3. 新短信先走进程内即时上传路径；Room 加密队列负责断网、进程中断和失败重试，WorkManager 只承担可靠性兜底。每次请求使用新生成的 timestamp、nonce 和 HMAC 签名。
4. `2xx` 标记成功，`409` 标记幂等冲突，`401/403` 暂停等待凭据更新，`429/5xx/I/O` 使用指数退避重试。
5. 成功、冲突或永久拒绝后，本地队列立即清空发送方和正文密文，只保留时间、ID、SIM、状态和错误代号。应用状态中的“广播到响应”使用单调时钟统计广播回调入口到服务器提交并返回响应的总耗时。

队列容量按已完结记录控制，最多保留 500 条上传成功、幂等冲突或永久拒绝记录；超过容量时只清理最旧的已完结记录，不会挤掉仍在等待网络或凭据的短信。应用不会在日志或状态栏中显示设备密钥、完整发送方、正文或访问码。

## 构建

- JDK 17
- Android SDK Platform 35
- Gradle 8.9（CI 会安装；本目录未提交 Wrapper）
- 最低 API 26，目标 API 35

```powershell
gradle -p android clean testDebugUnitTest lintDebug assembleDebug --no-daemon
```

The source contract can run without a JDK or Android SDK:

```powershell
pwsh -NoProfile -File android/tests/subscription_snapshot_contract.ps1
```

当前工作机若没有 JDK/Gradle，只能做源码和契约检查，不能把 APK 构建标记为通过。GitHub Actions 配置位于 `.github/workflows/android.yml`。

## 注册与配置

1. 管理端创建 `client_type=android_app`、`auth_kind=hmac` 的设备。
2. 推荐在设备操作栏点击“生成扫码配置”，二维码有效 5 分钟且只能使用一次；二维码不包含长期 HMAC 密钥。
3. 安装签名 Release APK，打开应用点击“扫描后台二维码自动配置”（首次使用允许相机权限），或选择“从相册识别二维码”读取已保存到相册的二维码图片。采集端会通过 HTTPS/HTTP 单次兑换配置，并使用 Android Keystore 保存密钥。
4. 也可以继续手工填写服务器 HTTP/HTTPS 地址、设备 ID 和 HMAC 密钥；设备 ID 与 `credential.secret` 只显示一次，不要写入 Git、聊天、截图或日志。
5. 保存后密钥输入框会清空。进入底部「权限与设置」点击“短信权限”（含 `RECEIVE_SMS` 与远程查短信/库监听所需的 `READ_SMS`）；Android 13 及以上再允许“后台通知权限”。需要 5G/RCS 通知兜底时在下方「5G 消息 / RCS 与验证码保护」授予「通知使用权」。
5. 应用使用前台服务保持运行，通知栏会显示“Relay短信转发”；切到后台后仍会继续接收新短信并上传。
6. 在系统设置中允许应用自启动、后台活动，并将电池策略设为“不限制”；需要时把应用锁定在最近任务中。小米/Redmi、华为/Honor、OPPO/OnePlus/realme、vivo、Samsung 等品牌的菜单名称可能不同。
7. 凭据轮换后重新保存配置；应用会把 `AUTH_BLOCKED` 队列恢复为待同步并重新调度 WorkManager。

## 后台运行与开机恢复

- 应用配置保存后会启动前台服务，服务返回 `START_STICKY`，系统重建进程后会继续启动。
- 手机重启或应用升级后，已保存配置会由开机接收器恢复前台服务和上传任务。
- Android 13 及更高版本必须允许后台通知，否则前台服务通知无法正常显示。
- 电池优化、自启动、后台活动和“不受限制”属于系统设置，请按一次性告示手动开启。应用内的按钮只做**跳转**：电池优化按钮打开系统“电池优化”列表页（由你手动把本应用设为“不优化/不受限制”），后台限制按钮打开“应用电池用量”页，自启动按钮只打开应用详情页（不硬拼厂商组件，避免黑屏）；真正的白名单/自启动开关仍需你在系统里确认。
- 通知栏磁贴是开/关开关：点击暂停或恢复转发，长按打开应用（由 manifest 的 `QS_TILE_PREFERENCES` 承接）。暂停后短信仍写入本地队列但不再外发，恢复后自动补传。
- Android 13/14 侧载安装时，系统可能对无障碍服务显示“受限制的设置”。点击应用内的无障碍按钮，先打开“应用信息”，进入右上角“⋮”并选择“允许受限制的设置”，再返回无障碍设置手动开启；应用不能绕过这项系统安全限制。
- 前台服务降低切后台后被系统回收的概率，但不能绕过厂商的强制清理策略；完成上述设置后再做后台短信验证。

## Optional SIM metadata

`READ_PHONE_STATE` and `READ_PHONE_NUMBERS` are requested separately from `RECEIVE_SMS`.
Rejecting these optional permissions does not affect SMS capture or queueing. When Android
provides the values, the collector includes the slot, subscription ID, carrier name, and
phone number in the relay payload. Missing values are omitted.

When phone-state access is available, active subscription records are authoritative. A
stale subscription hint is discarded, and the receiver falls back to a valid slot hint.
If the subscription hint resolves successfully but conflicts with the slot hint, the
resolved subscription record supplies the slot, subscription ID, and carrier.

If the subscription ID lookup fails and the slot lookup merely returns no record, the
collector keeps the broadcast subscription ID as an unverified best-effort hint. It does
not use that unverified ID for a phone-number lookup. The hint is removed only when the
subscription ID and every available fallback explicitly report no active record.

Android and the mobile carrier may omit the MSISDN even when optional permissions are
granted. In that case, an administrator can manually map the phone number to the device
and slot through the SIM profile UI.

Non-fatal receiver pipeline failures are contained inside the `goAsync` worker. The app
records only a constant failure status; exception messages and SMS/SIM values are never
placed in status text or logs. Fatal VM errors are not swallowed.

## 协议

请求头为 `X-Device-Id`、`X-Timestamp`、`X-Nonce`、`X-Signature`、`X-Idempotency-Key`。签名内容为：

```text
base64url(HMAC-SHA256(secret, timestamp + "\n" + nonce + "\n" + sha256(raw_json_body)))
```

`X-Idempotency-Key` 必须与 JSON 的 `client_message_id` 相同。服务端只接受 `android_app + hmac + source=android_app` 的绑定组合。

## 验收

协议脚本：

```powershell
$env:SMS_RELAY_BASE_URL='http://服务器IP:端口'
$env:SMS_RELAY_DEVICE_ID='<local-device-id>'
$env:SMS_RELAY_HMAC_SECRET='<local-secret>'
pwsh -NoProfile -File tests/android_ingest_e2e.ps1
```

脚本应输出 `first=201` 和 `second=200 duplicate=true`，不会打印环境变量或消息正文。真机矩阵见 `android/docs/real-device-validation.md`。
