# SMS Relay Hub 1.2.6：5G 消息 / RCS 多通道兜底、多机型动态识别与教程勘误更新包

这是**完整服务器更新包**（`sms-relay-hub-update-1.2.6.zip`），默认 `ReleaseHistory=1`：每个平台只打包最新一版客户端二进制（**不带历史旧 APK/ZIP，不内嵌 155MB 语音模型权重，也不把更新包自身嵌进去**），整包约 20 MB 量级，不是几十上百 MB 的膨胀包。

> **为什么服务端也要更新这一次：** 平台后端识别与取码逻辑与 `1.2.5` 相同（无新增数据库迁移），但服务器的 `release-catalog.json` 和三端 APK/ZIP、网页「演示教程」都在 Docker 镜像构建时打包进 `app/static`，且 `app` 容器为只读根文件系统（不能靠 `docker cp` 覆盖）。要让手机 App 内「检查更新」能拉到 `1.0.36`、网页教程同步勘误后的 RCS/Root 说明，需要在服务器执行一次本更新包重建 `app` 镜像。

## 一、包内版本对应表

| 端 | 版本 | 说明 |
| --- | --- | --- |
| 短信中转平台（后端 + 网页） | `1.2.6` | `PLATFORM_VERSION=1.2.6`，含勘误后的教程与最新发布目录 |
| 安卓采集端 App（Relay短信转发） | `1.0.36`（versionCode `37`） | **本次核心更新**：5G 消息 / RCS 三通道协同 + 多机型动态识别 + 修复通知摘要改写导致的重复推送 |
| 安卓软件管理端 App（Relay Hub Manager） | `1.0.17`（versionCode `18`） | 与 1.2.5 相同，无需重装（已是 1.0.17 即可） |
| Root 模块（`sms-relay-root`） | `0.3.21`（versionCode `33`） | **新增多机型 5G/RCS/MAAP/验证码保护只读动态检测**（Web 控制台「高级」卡片 + `rcs-probe` 命令行）；已是 `0.3.20` 的可在线更新免重启热切换 |
| iOS WebMessage 伴生插件 | `0.2.2` | 与 1.2.5 相同，无需重装 |

## 二、本次重点：5G 消息 / RCS 问题到底能不能在安卓端解决

参考 GitHub 上已逐一核实的开源项目方案与上游作者原话结论（非凭空推断），结合一加 13（ColorOS 15 / Android 15）和小米 11（MIUI / Android 12）真机实测，结论如下：

- [`pppscn/SmsForwarder` #756](https://github.com/pppscn/SmsForwarder/issues/756)：作者 `pppscn` 明确解释——RCS（5G 消息）走 Google Jibe 或运营商 RCS 服务器、通过数据网络以 IP 传输，系统不会为它发 SMS 广播；Android 没有公开的 RCS 接收 API，即使抢到默认短信应用身份也拿不到 RCS 原始内容；**唯一能尝试的是用 `NotificationListenerService` 监听「信息」App 的通知并按包名匹配**（如 `com.google.android.apps.messaging`、`com.android.mms`/`com.miui.smsextra`、`com.samsung.android.messaging`）。
- [`pppscn/SmsForwarder` #687](https://github.com/pppscn/SmsForwarder/issues/687)：针对「无法转发 5G 消息」，作者给出的首选方案是**关闭 5G 消息 / 关闭免费网络短信（各系统叫法不同）**，评论补充 OPPO 的「服务信息」也要关闭。
- [`pppscn/SmsForwarder` #627](https://github.com/pppscn/SmsForwarder/issues/627)：Pixel 9a / Android 15 收 Google RCS 验证码（`G-xxxxxx`）纯走 RCS 时广播完全收不到的典型案例。
- [`pppscn/SmsForwarder` #651](https://github.com/pppscn/SmsForwarder/issues/651)：小米/澎湃「免费网络短信」「短信智能识别」「通知类短信」权限对验证码转发的影响，以及 Android 15 隐藏敏感通知正文时用 `adb shell appops set <包名> RECEIVE_SENSITIVE_NOTIFICATIONS allow` 放行的方案。
- [`capcom6/android-sms-gateway` #450](https://github.com/capcom6/android-sms-gateway/issues/450)（RCS message type handling）与 [`DhilipBinny/Sms-Forward`](https://github.com/DhilipBinny/Sms-Forward)（Kotlin `NotificationListenerService` + Room + WorkManager 转发 SMS/RCS）：验证了「短信通道为主、通知监听补 RCS」是开源社区共同路线。

**我们参考后做了哪些取舍（不是照抄）：**
1. 采纳 #756 的 `NotificationListenerService` 通知监听作为**纯 RCS 兜底**，但加上 30+ 品牌包名 + 默认短信 App + `sms:` intent 动态包集合（不监听微信/支付宝）、防历史回放、防会话 Bundle 重发、跨通道去重；
2. 采纳 #687/#651 的「关闭免费网络短信 / 5G / 厂商增值服务让验证码回归普通 SMS」思路，并做成**多机型开关键动态识别**（自动读 `System/Secure/Global` 里真实存在的 MAAP、RCS、免费网络短信、验证码保护开关，一键直达对应短信设置页），不用用户自己猜菜单；
3. **关键改进：通知兜底默认关闭**。SmsForwarder 的通知转发默认开启，但我们实测一加 13 开启 5G 消息后运营商仍发普通 SMS 广播并写库，通知只是慢 3 秒的「摘要改写卡」；默认关掉通知兜底可保住完整原文、准确 `sub_id`/手机号与毫秒级速度，只有纯 RCS 完全不写库时才手动开。

1. **运营商 RCS 走数据网络，不发 `SMS_RECEIVED` 广播，Android 也没有公开 RCS 接收 API。** 这就是为什么单靠短信广播读不到。但「任何第三方都无法转发」的说法过于绝对——**信息 App 发出的通知**可以由获得「通知使用权」的第三方监听读取，这是 SmsForwarder 作者和多款开源 RCS 转发器共同采用的方案。
2. **「5G 消息主开关已关」不代表没有 5G 消息下发：**
   - 小米/Redmi 真机实测：`pref_rcs_enable=0`（主开关关）时 **`pref_rcs_maap_enable=1`（MAAP 行业 5G 消息 / Chatbot 商户消息）仍可能开着**，运营商/电商验证码走 MAAP 就不进短信库；此外还有 MIUI「免费网络短信」（`com.xiaomi.mircs` / `com.miui.smsextra` 相关）。
   - ColorOS（OPPO/一加/realme）：`switch_key_rcs_message` 为 RCS 开关；另有 `pref_key_forbid_read_verification_code=1`（禁止读取验证码保护）会直接限制第三方读取验证码。
   - 很多机型还有「验证码安全保护」把验证码打星号（如 `验证码：****`）或放进隔离区。
3. **Android 15 的“敏感通知内容”默认对第三方隐藏：** 一加 13（SDK 35）实测 `RECEIVE_SENSITIVE_NOTIFICATIONS` AppOps **默认模式为 `ignore`（拒绝）**。也就是说只授予「通知使用权」，普通消息可能能读，但**带验证码的敏感通知正文可能被系统清空/隐藏**。必须通过一次 ADB 命令（或 Root）给本应用单独放行，命令如下（只对本应用生效，不影响其他 App）：
   ```sh
   adb shell appops set io.smsrelay.collector RECEIVE_SENSITIVE_NOTIFICATIONS allow
   ```
   本更新包已在连电脑的一加 13 上提前执行并确认返回 `allow`；App 内「权限与设置 → 敏感通知正文读取」也提供一键复制该命令与实时状态查询。覆盖安装 APK 后该 AppOps 保留。

### 采集端 `1.0.35` → `1.0.36` 的多机型动态识别与三通道协同

- **通道 1（最快最准）：`SMS_RECEIVED` 广播**，保持原有极速路径（预热连接 + 内存直传 + 本地加密落库并发）。
- **通道 2（可选纯 RCS/网络短信兜底，1.0.36 起默认关闭）：`NotificationListenerService`**（以下机制仅在用户手动开启「通知兜底」并授予通知使用权后生效）
  - **动态监听包集合** = 内置各品牌短信/5G 消息包目录（小米/红米、OPPO/一加/realme、vivo/iQOO、华为/荣耀、三星、Google、魅族、Motorola、中兴/努比亚、索尼、联想等 30+ 包）+ **系统默认短信应用**（`Telephony.Sms.getDefaultSmsPackage`）+ **声明处理 `sms:` `SENDTO` 的短信编写应用**（通过 Manifest `<queries>` 合规查询，无需 `QUERY_ALL_PACKAGES`）+ **用户自定义补充包名**。
  - **不误听普通 App**：微信、支付宝、银行 App 即使声明了 `RECEIVE_SMS` 也不会被纳入监听白名单（只有它们发了短信不会进这里；自定义包名也提醒用户不要填非短信 App）。
  - **过滤非消息通知**：跳过常驻/进行中通知（如「RCS 已连接」「正在同步」）、分组汇总通知、前台服务通知、`status/service/progress/error/call/alarm` 等类别、分身用户（非 user 0）通知、本应用自己的通知。
  - **正文与发件人解析**：优先 `NotificationCompat.MessagingStyle`（兼容 `Person.uri` 的 `tel:` 号码、`sip:` 地址、会话标题；显式识别本人发送的消息并排除）；不支持标准 `MessagingStyle` 时回退 `EXTRA_MESSAGES` Bundle 与 `EXTRA_BIG_TEXT` / `EXTRA_TEXT` / `EXTRA_TEXT_LINES` / `tickerText`。
  - **防历史回放保护（绝不把通知栏旧验证码倒进取码池）**：
    - 监听服务绑定/重连瞬间，Android 会把通知栏当前未清除的旧通知全部回调一遍；守卫按连接时间+指纹建基线，旧通知直接计入「历史拦截」不上传（只放行基线之后追加的新消息）。
    - `MessagingStyle` 通知常带整段会话最近 N 条历史消息；守卫按通知 key 记录已见指纹和时间戳，只发本次新追加的消息（无时间戳时首见也只取最新 1 条），不会把历史聊天/旧验证码倒灌进平台。
  - **先让短信广播跑，2.5 秒后兜底 + 短信库交叉核对**：普通 SMS 的通知通常会随后弹出，通知监听先等 2.5 秒再处理，并查询最近 2 分钟短信库：若该正文已写入 `sms/inbox`，说明是普通 SMS，交给短信广播/库监听以准确 `sub_id`、号码发件人、完整正文上传，通知通道直接跳过；**只有广播和短信库都没拿到的消息（真正的 RCS 等）才走通知兜底**。
  - **打码正文不上传**：识别到系统「内容已隐藏 / Sensitive notification」或「验证码：****」类打码时**不把假码塞进取码池**，计入「打码拦截」统计并在「权限与设置」提示授权敏感通知或关闭验证码保护。
- **通道 3（广播丢失但写入短信库兜底）：`ContentObserver` 监听 `content://sms/inbox`（新增）**
  - 需要 `READ_SMS` 权限（未授予时提示可一键授予；不影响原有广播通道）。
  - **绝不清零倒灌历史**：首次注册把游标设为当前最大 `_id`；只查 `_id > last_row_id` 的新行；短信时间超过 10 分钟或异常未来的行直接跳过；每批先提交游标再上传，单条解析失败不会卡死循环。
  - 同时有 700ms 合并防抖和 15 秒轻量补偿轮询，兼容部分国产 ROM 不回调 `ContentObserver` 的情况。
- **跨通道去重（本地内存 + 哈希持久化）**：
  - 比较时忽略空白/换行差异、发件人去空格/短横线/`tel:`；支持长短信通知预览截断前缀匹配（前 96 字一致且长度 ≥40 字即判重，不受发件人别名差异影响）；90 秒去重窗口，短文本（<10 字如「OK」）必须发件人也一致才去重。
  - SharedPreferences 中**只存 SHA-256 哈希与时间戳**（不存明文号码或正文），进程被杀后重启仍能识别重复。
  - 上传 payload 仍保持 `source="android_app"`（严格符合后端设备契约），通知兜底 `client_message_id` 前缀为 `android-app-rcs-v1:`，按 10 分钟桶生成哈希——重试/通知重复刷新不会重复入库，超过 10 分钟的真新短信仍能正常上报。

### Root 模块 `0.3.21` 多机型动态识别补充

- **Root 也补上动态机型识别了**：`0.3.21` 在原生 Go 运行时里内置 `rcs-probe` 引擎，自动识别 MIUI/HyperOS、ColorOS/OxygenOS、EMUI/HarmonyOS/MagicOS、OriginOS/FuntouchOS、Samsung OneUI 与默认短信 App，跨 `System/Secure/Global` 只读探测 MAAP、5G 消息、免费网络短信、移动 RCS 及验证码保护开关键（不存在的键不误报关闭），严格只读不改系统设置。
- **入口有两个**：① Web 控制台「高级」页「多机型 5G / RCS 与验证码保护检测」卡片（自动检测一次 + 手动重测 + 一键复制关闭命令，诊断导出自动附带结果）；② Root 终端命令行 `sms-relay-runtime rcs-probe` 输出 JSON 报告。
- **Root 监控原理澄清**：Root 模块读取的是短信库（`content://sms/inbox` + `mmssms.db`），不是监听 `SMS_RECEIVED` 广播；5G 消息开启后若仍写短信库 Root 就能正常监控，纯 RCS/MAAP 不进短信库时关闭对应开关即可让验证码落库。
- **已在小米 11 真机实测**：MIUI SDK 31 准确识别出 `pref_rcs_maap_enable=1`（MAAP 行业 5G 消息仍开启），给出精确关闭命令 `settings put system pref_rcs_maap_enable 0`。
- **升级方式**：
  - 当前 Root 模块已是 `0.3.20`：**服务器更新完成后**，直接在 Root 控制台「模块在线更新 → 检查模块更新 → 下载并安装更新」升级到 `0.3.21`，免重启热切换、保留配置与游标。
  - 当前版本 `<0.3.20`：用本更新包/Release 中的 `sms-relay-root-module-0.3.21.zip` 在 Magisk / KernelSU / APatch 里「从存储安装」本地刷入并重启一次。

## 三、服务器更新步骤（固定路径，无占位符）

### 第 1 步：上传两个文件
把本机 `C:\Users\12071\Downloads\` 中的：
- `sms-relay-hub-update-1.2.6.zip`
- `sms-relay-hub-update-1.2.6.zip.sha256`
上传到服务器 `/root/`。

### 第 2 步：执行更新（在宝塔终端整段粘贴）

```sh
cd /root && \
df -h / && \
sha256sum -c sms-relay-hub-update-1.2.6.zip.sha256 && \
rm -rf /root/relay-update-1.2.6 && \
mkdir -p /root/relay-update-1.2.6 && \
unzip -q /root/sms-relay-hub-update-1.2.6.zip -d /root/relay-update-1.2.6 && \
sh /root/relay-update-1.2.6/deploy/apply-update.sh /root/relay
```

- 磁盘确认：执行前 `df -h /` 剩余空间保持 ≥ 3GB 即可（你上次清理后已有约 13G，足够）。
- 数据库无新迁移，原数据库卷、`.env`、Token 全部保留；`apply-update.sh` 仍会先备份并在失败时自动回滚。

### 第 3 步：核对版本与模型

```sh
docker compose -p deploy --env-file /root/relay/deploy/.env -f /root/relay/deploy/compose.yml ps
PORT=$(grep '^HTTP_PORT=' /root/relay/deploy/.env | tail -n1 | cut -d= -f2); PORT=${PORT:-39300}
curl -fsS "http://127.0.0.1:$PORT/api/v1/health"; echo
curl -fsS "http://127.0.0.1:$PORT/api/v1/releases/android/latest?current_version_code=36"; echo
docker compose -p deploy --env-file /root/relay/deploy/.env -f /root/relay/deploy/compose.yml exec -T app sh < /root/relay/deploy/download-voice-model.sh
```

预期：
- `health` 返回 `{"status":"ok"}`；网页底部/运行信息版本显示 `1.2.6`。
- `android/latest?current_version_code=36` 返回 `update_available=true`、`version_code=37`、`version_name="1.0.36"`。
- 模型脚本输出 `Voice ASR model already ready ... (size and SHA-256 verified)` 表示之前下载的模型直接复用、**不会重新下载**。

### 真机联调追加修复（`1.0.36`，vc `37`）
在一加 13（ColorOS 15）开启 5G 消息后实测发现：部分运营商/5G 消息到达时会**同时**发普通 SMS 广播并弹「摘要改写」通知卡片——短信广播正文是完整原文（`【品牌】验证码XXXX…`、发件人为 `1069…` 长端口、带准确卡槽与绑定号码），而通知正文被改写成 `验证码: XXXX，请勿泄露，点击查看详情。`、发件人变成品牌名，晚约 2~3 秒到达。旧版按整段正文/前缀去重识别不出二者同源，导致后台出现两条短信、两条待领取验证码。
`1.0.36` 修复：
- 新增**验证码数字令牌提取与去重**（`extractCodeTokens`，自动排除年份 `19xx/20xx`、`106xx` 端口与有效期分钟等干扰数字，兼容全角数字），45 秒窗口内广播/库监听与通知通道任一命中相同验证码数字即判重，通知摘要版直接跳过（计入「去重跳过」），**只保留带完整正文与准确 SIM 的短信主记录、只生成一条取码**；
- 短信库交叉核对同步改用语义匹配 `bodiesRepresentSameMessage`；
- 通知端 SIM 信息保护：优先读取通知 extras 中的 `sub_id`/`slot`；无 hint 时**仅在本机只插一张 SIM 卡**才回填该卡订阅 ID，双卡无 hint 时返回空而**不猜默认卡**（避免把 SIM2 的验证码挂到 SIM1 绑定的手机号上导致脚本错领）；
- 修复「权限与设置」分区说明仍写「1.2 秒」的旧文案，改为清晰的推荐分工说明（默认走短信广播 + 短信库补漏，通知兜底仅按需开启）。
- **真机界面验证顺手修掉两个真实 Bug**（装到一加 13 实机看截图才发现，单测测不出来）：
  1. **Android 15「敏感通知正文读取」一直误报为“当前 Android 版本无需此授权”**：原因是 AppOpsManager API 只认带 `android:` 前缀的标准 OPSTR（`android:receive_sensitive_notifications`），之前传了 ADB 短名 `RECEIVE_SENSITIVE_NOTIFICATIONS` 触发 `IllegalArgumentException("Unknown operation string")` 被捕获成 `null`，把 Android 15 误判成旧版本。现已改为标准 OPSTR 检测、ADB 命令仍用短名；在已执行 `appops set ... allow` 的一加 13 上实测显示「已允许读取敏感通知正文（ADB appops 已生效）」。
  2. **开关（Switch）圆钮与轨道错位/圆钮悬空**：ColorOS 15 自带主题给 Switch 的轨道/滑块几何尺寸不匹配，导致关闭态圆钮跑到文字列外。已改为显式 52×32dp 轨道 + 显式尺寸圆钮绘制并清空主题 tint，跨 ROM 对齐。
### 真机结论追加（`1.0.36` 重要调整：通知兜底改为**默认关闭**）
一加 13 开启 5G 消息实测验证：
- 两条阿里巴巴验证码**都正常触发了普通短信广播**，主记录带完整 `【阿里巴巴】` 原文、`1069…` 端口发件人、准确 `sub_id` 与平台已绑定的接收手机号，广播到响应仅 **89ms**。
- 打开「通知兜底」后出现的第二条推送来自通知摘要卡片：发件人变成品牌名、正文被改写、SIM/卡槽无法从通知 extras 可靠识别（显示「未设置」），比广播晚 3 秒左右，还会多生成一条「待领取」干扰脚本领取消耗。关闭「5G 消息 / RCS 通知兜底」后重复立即消失（用户实测确认）。
- 因此 `1.0.36` 起将**「5G 消息 / RCS 通知兜底」默认改为关闭**（手动打开过的用户保留自己的选择，本机已经关掉的升级后仍保持关闭）：
  - 日常推荐配置：保持**通知兜底关闭**、**短信库新增监听兜底开启**（读取 `sms/inbox` 的 `sub_id`，卡槽与绑定手机号准确，仅广播丢失时补漏），用「本机 5G 消息 / 验证码保护检测」关闭 MAAP 行业消息 / 5G 消息 / 验证码保护开关，让验证码走极速 SMS 广播。
  - 仅在确认某台设备的消息**完全不触发短信广播、也不写入系统短信库**（纯 RCS 场景）时，才手动开启通知兜底。手动开启后已内置 45 秒验证码数字令牌去重 + 短信库语义核对，不会再出现“同一验证码广播+通知推两条”；SIM 归属上双卡且通知无 `sub_id` 时不猜测默认卡，避免错标手机号导致按号取码脚本误读。
## 四、安卓手机怎么更新与开启 5G/RCS 兜底

### 1. 采集端 App 更新到 `1.0.36`
- **在线更新（已是 `1.0.33`/`1.0.34`/`1.0.35` 可直接用）**：服务器更新完成后，在采集端首页「检查更新 → 下载并安装更新」，会自动从 `/api/v1/releases/android/latest` 下载 `1.0.36`，核对大小、SHA-256 和签名后安装，配置保留。
- **手动覆盖安装**：电脑执行 `adb install -r Relay-SMS-Forwarder-1.0.36.apk`（或手机浏览器打开服务器 `/assets/releases/android/37/Relay-SMS-Forwarder-1.0.36.apk` 下载安装）。

### 2. 推荐设置（「权限与设置」页底部新增「5G 消息 / RCS 与验证码保护」分区）
1. **日常推荐配置（不用通知兜底，最省事也最快）：**
   - 保持「5G 消息 / RCS 通知兜底」**关闭**——此时**不需要**授予「通知使用权」，Android 15 也**不需要**执行敏感通知 AppOps 的 ADB 命令（短信广播和短信库读取不受通知打码影响）；
   - 「短信库新增监听兜底」保持开启，如提示缺少 `READ_SMS` 点一下授权；
   - 用下方第 3 步「本机 5G 消息 / 验证码保护检测」把检测到的 MAAP / 免费网络短信 / 5G 消息开关关掉，让验证码走普通 SMS 广播与短信库。
2. **仅当确认是纯 RCS（不发广播也不写短信库）才手动开启通知兜底：**
   - 打开「5G 消息 / RCS 通知兜底」开关 → 点「通知使用权（系统授权）」在系统列表打开 **Relay短信转发**；
   - 若手机是 **Android 15**（如一加 13、部分 HyperOS 2 机型），再在电脑执行一次 `adb shell appops set io.smsrelay.collector RECEIVE_SENSITIVE_NOTIFICATIONS allow`（App 内对应条目点一下即可复制命令），回到 App 确认该项显示「已允许读取敏感通知正文」。
3. **看「本机 5G 消息 / 验证码保护检测」：**
   - 若提示 `MAAP 行业 5G 消息仍开启`（小米/红米常见），点该行会**直达本机短信设置页**（已用 `setPackage` 限定默认短信 App，不会跳到日历/主题等无关设置；ColorOS 会直达网络消息设置），在设置里把 **MAAP / 行业消息 / 5G消息** 以及 **免费网络短信 / 验证码安全保护（或禁止读取验证码）** 按需关闭。
   - 开了通知兜底并授权敏感通知后，**即使不想关 5G 消息也能尽量从通知侧转发**；边界是：图片/视频等纯媒体 RCS 没有文字正文时通知里没有可转的文字，或你把信息 App 的通知权限整个关掉时不发通知也就无从读取。
4. **小众 5G 消息 App**：如果手机用的是独立运营商 5G 消息客户端而不在默认包集合里，在「自定义监听包名（可选）」里填入它的包名即可加入监听。
5. **核对是否工作**：发一条测试短信/验证码后，在「权限与设置 → 兜底捕获与去重统计」可看到 `通知兜底 / 库补漏 / 去重 / 历史拦截 / 打码` 的具体计数；网页后台「消息」页查看实际上报记录，「取码记录」页核对取码消耗状态。

## 五、本次顺带修正的更新日志/教程错误

- `UPDATE-1.2.5.md` 原写「管理端 App 取码记录每 2 秒同步」：安卓管理端 App 实际只有「短信/语音/设备/平台/接口」五个 Tab，没有取码记录页；已更正为**网页后台「取码记录」页每 2 秒同步**。
- `UPDATE-1.2.5.md` 原写「从 `0.3.17` / `0.3.19` 点 Root 控制台在线更新即可免重启热切换到 `0.3.20`」：**错误**。旧版点在线更新执行的是旧二进制的刷入代码，不含 `0.3.20` 的 `module_hot_swap.go`。已更正为：从 `<0.3.20` 首次升 `0.3.20` 用 APatch/KernelSU/Magisk 本地刷入 zip 后重启一次（或手动热切换）；**已装 `0.3.20` 之后**在线更新才免重启热切换。
- `UPDATE-1.2.5.md` 末尾「线上服务器目前仍是旧版」的发布时点表述已改为通用前提说明。
- Root 网页教程原先写「打开模块应用」且示例配置漏了 `command_poll_interval_seconds`：已更正为 Root 管理器模块页「执行 / action」（运行 `action.sh` 拉起 `127.0.0.1:35000` Web 控制台并调起浏览器，附终端闪退时的手动命令与带令牌链接文件位置），示例 JSON 补齐 `"command_poll_interval_seconds": 20`，并修正 RCS“Root 权限也不例外”处补充 MAAP/免费网络短信盲区。
- 安卓采集端网页教程原先没有写扫码/相册识别二维码配置、权限页位置过时、RCS 文案绝对化：已全部补齐更新。
- 安卓源码契约测试 `fast_path_contract.ps1` 与 `subscription_snapshot_contract.ps1` 因前几轮重构未同步正则而在基线失败：已更新为匹配当前真实架构的严格断言，并接入 `android.yml` CI 防止再次腐化。
