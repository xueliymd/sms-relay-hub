# SMS Relay for WebMessage 0.2.5

## 0.2.5 新增：修复“自动接听挂断正常、但无录音识别上报”

- **根因修复（桥接目录属主）**：0.2.4 由 root 身份的 WebMessage 在 InCallService 沙箱容器里创建 `Library/Phone/SMSRelay`，目录属主为 `root:mobile 0755`。InCallService 以 `mobile` 运行，能读 `policy.plist`（所以照常自动接听、30 秒挂断），但**没有写权限**，导致 `voiceanswer.log` 和 `voice_*.wav` 全部写入失败。0.2.5 在安装脚本 `postinst`、守护进程启动和每次策略刷新时都会把 `Library/Phone` 与 `Library/Phone/SMSRelay`（以及残留录音/日志文件）`chown` 为 `mobile:mobile`，保证录音立即可写。
- **关闭窗口后录音不丢**：0.2.4 只有 `enabled=true` 时才扫描上传录音；若窗口在录音上传前过期或被管理员关闭（`enabled=false`），刚录好的文件会被卡住。0.2.5 对自家桥接目录的 `voice_*.wav` 一律允许上传（接听前已经过策略判断，平台入库也不卡窗口过期），新鲜期放宽到 30 分钟，拉取策略失败时也会照常补传。
- **防重传与可观测**：上传前防并发重复提交、失败 15 秒退避重试；上传成功后归档到 `uploaded/` 子目录并记录到 `voice_sync_status.log`（含 HTTP 状态、识别出的 `otp` 与置信度，不含 Token）；按 WAV 真实 `fmt/data` 头解析时长。
- 安装后状态报告新增 `bridge_ownership=chowned_mobile:501:501`，可直接核对目录属主已修好。


面向 **iPhone 6 / iOS 12 / Chimera rootful 越狱**的独立伴生插件（含两个部分：注入官方 WebMessage 守护进程的短信上报组件，以及注入 `InCallService` 的策略自动接听/录音组件）。短信通过 HTTPS 主动提交到 SMS Relay Hub，不需要电脑常开、同一 Wi-Fi、隧道或 WebSocket 客户端。

**验证边界：** 0.1.x 已在 iPhone 6 / iOS 12.5.8 / Chimera 核对安装、配置与新短信上报。0.2.0 起加入语音接听/上传；0.2.2 针对 0.2.1 在真机上暴露的“装完语音无反应 / 30 秒不挂断 / 重传产生重复记录”做了专项修复。原生编译、签名页哈希与安装脚本检查不等于所有机型通话内录效果已验收，请以本机一通真实来电验证。上游 WebMessage 注明支持 iOS 12–14，但作者说明 iOS 12 未充分测试。

## 0.2.5 新增：修复 iOS 12 沙箱导致的自动接听/录音不生效

- **根因（真机核实）**：`InCallService` 以 `mobile` 身份运行在苹果应用沙箱内（`com.apple.private.security.container-required=true`），它的系统 entitlements 明确允许读写的只有容器内 `/Library/Phone/` 等少数路径；旧版在容器外的 `/var/mobile/Library/Caches` 读策略/写日志、在 `/var/mobile/Documents/Recordings` 存录音都会被沙箱拒绝（静默失败、日志文件都建不出来）。
- **容器内桥接目录**：0.2.5 改为在 `InCallService` 沙箱容器内的 `Library/Phone/SMSRelay/` 读写 `policy.plist`、`voiceanswer.log` 与 `voice_*.wav`；由无沙箱的 `WebMessage`（root）负责每 5 秒拉取平台最新语音策略写入该目录（显式 `0644` 权限），并扫描上传里面的录音。
- **来电触发点补全**：不再只挂 `viewDidLoad`（iOS 12 `InCallService` 常驻挂起、控制器复用时不会重走 `viewDidLoad`），改挂 `PHAudioInterruptionController._callStatusChanged:`、`ICSApplicationDelegate.audioCallStatusChanged:`、`PHInCallRootViewController.updateCallControllerForCurrentState` / `callStateChangedNotification:` 等多入口，外加 1 秒心跳轮询兜底；同一通话按 UUID 幂等，不会重复接听。
- **原生接听与挂断**：按本机 iOS 12.5 `InCallService` 二进制反汇编核对，接听走 `TUCallCenter answerCall:`，超时挂断走 `disconnectCall:withReason:`（reason=2），不再依赖 UI 按钮 action 数字。
- **切免提与防回声消除**：通过 `TUCallCenter.routeController` 的 `routeForSpeakerEnable` / `pickRoute:` 切免提；录音音频会话**不使用** `VoiceChat` 模式（避免系统回声消除 AEC 把外放的对方播报声抹掉导致识别成“。”），优先 `Default`/`Measurement` + 本机麦克风。
- **语音归属手机号**：上传录音时自动附带本机 SIM `phone_number` 与 `sim_slot=0`，平台自动把识别出的语音验证码归到本机绑定手机号下，脚本按手机号即可领取。
- **诊断日志**：`InCallService` 每次加载 Hook 都会写一条 `hook_loaded`；策略不接听会写明原因（`policy_not_active` 等），方便直接判断是窗口没开还是权限/注入问题。

## 0.2.3 新增：SIM 手机号与运营商上报

- **上报本机手机号与运营商：** 通过系统 CoreTelephony 读取当前 SIM 运营商（带 MCC/MNC 兜底映射），并从 `commcenter.plist` 读取本机号码，随新短信 payload 的 `metadata.phone_number`、`metadata.carrier_name` 与顶层 `sim_slot=0`（iPhone 6 单卡）上报。
- **平台自动绑定卡槽 0：** 平台收到后会自动把该手机号与「中国移动/联通/电信」运营商写入本设备卡槽 0（管理员手动改过的号码不会被覆盖），双手机号脚本按手机号取码可直接命中，不再显示「未设置」。
- **零额外权限与配置：** 兼容 iOS 12，无需开放更多权限；可在本插件 Preferences plist 里手动加 `PhoneNumber` 字符串键覆盖。

## 0.2.1 → 0.2.2 修复了什么

- **修复装完语音不生效：** 0.2.1 的 `SMSRelayVoiceAnswer.dylib` 注入目标是 `com.apple.InCallService`，但 `postinst` 只重载了 WebMessage 守护进程，正在运行的 `InCallService` 不会加载新 dylib。0.2.2 安装后会向 `InCallService` 发送 `SIGTERM` 让系统在下次通话时重新拉起并注入（**不注销 SpringBoard、不重启整机**）。
- **修复偶发 Hook 未装上：** `InCallService` 启动早期 `PHAudioCallViewController` 所属私有框架 `PhoneUI` 可能尚未加载。0.2.2 先 `dlopen` `PhoneUI.framework` / `TelephonyUI.framework` 再取类，并兼容 Substrate / Substitute 的 `MSHookMessageEx`。
- **30 秒挂断与通话安全：** 只挂断本次自动接听的那一路通话（按对象 / `callUUID` 匹配），不再遍历挂断全部通话；延迟接听前检查对方是否已挂断，录音启动与自动挂断前检查当前是否仍有活动通话；来电在接听前挂断不会空录或误挂别的电话。挂断时长从 `viewDidLoad` 调度点起算 `max_record_seconds`（默认 30 秒，范围 10–90 秒），接听延迟 `answer_delay_seconds`（0–15 秒）另计。
- **重传幂等、不再重复入库：** 语音上传 `client_message_id` / `X-Idempotency-Key` 改为音频字节 SHA-256 前 32 位十六进制（`ios-voice-<32hex>`），JSON 用 `NSJSONWritingSortedKeys` 序列化，重传请求体逐字节一致。服务端识别较慢（本地 ASR 预算 45 秒 + 可选云端兜底 25 秒）时，超时已从 40/45 秒提高到 **115/125 秒**，避免服务端快识别完时客户端主动断开再重传。
- **主叫号码解析修复：** 自家生成的 `voice_<号码>_<10位epoch>.wav` 正确取中间号码，不再把末尾 epoch 时间戳当作主叫；第三方录音文件名也跳过 8/10/14 位日期与秒级时间戳 token。
- **不再误传私人录音：** 0.2.1 只要策略 `enabled=true`（窗口模式窗口结束后仍为 true），每 15 秒就会把 6 个目录里最近 10 分钟的所有音频（含语音备忘录、非窗口通话录音）传上平台。0.2.2 只上传：① 本插件自己生成的 `voice_*.wav`（接听时已判过策略）；② mtime 落在接听窗口内（窗口结束前 15 分钟至窗口结束）的第三方录音；③ `always` / `hybrid` 模式下主叫号段匹配的第三方录音。文件年龄限制在 2–600 秒内，大小 1 KB–10 MB。

## 先分清：deb 安装插件，plist 连接平台

| 文件 | 从哪里取得 | 在 Filza 中怎么做 | 是否私密 |
| --- | --- | --- | --- |
| `com.smsrelay.webmessage_0.2.5_iphoneos-arm.deb` | 教程的“下载 WebMessage 伴生插件 .deb”或公开下载二维码 | 打开，点击“安装”；已有旧版时直接覆盖升级 | 包内没有你的 Token |
| `com.smsrelay.webmessage.plist` | **后台添加 iOS WebMessage 设备后，点击“下载 WebMessage 配置”** | 复制到指定 Preferences 目录，设置权限，**不是点击安装** | 含该设备 Token，不能公开分享 |

**手动 Filza 导入的就是第二行的 plist。** 它不是 deb，不是 IPA，也不是 mobileconfig。首次安装 deb 不会自动知道你的平台地址和 Token；先装插件，再导入自己的配置。已连接平台的旧版手机只升级 deb，不覆盖现有配置。

## 先更新后台

平台 **1.2.5** 包含语音验证码本地 ASR（sherpa-onnx SenseVoiceSmall INT8）、云端 ASR 兜底、`/api/v1/devices/self/voice-policy`、`/api/v1/ingest/voice-call`、WS 发送成功自动消耗取码，以及 `ios_webmessage` 设备类型。短信接收接口在 1.1.x 已有，但**语音验证码功能必须先把服务器更新到 1.2.5 并在「语音识别」页确认本地模型就绪（或配好云端 ASR）**。

平台创建或轮换设备凭据后点击 **下载 WebMessage 配置**。文件名是 `com.smsrelay.webmessage.plist`，包含 `Enabled`、`BaseURL`、`Token`、`RetryWindowSeconds` 四个字段。配置在浏览器本机生成，不上传第三方，不放进公开二维码。

### 配置会自动填好什么？

**会自动填写，准确时机是点击“下载 WebMessage 配置”时，而不是安装 deb 时。** 页面读取平台提供的公网地址和刚生成的设备凭据生成 plist；不扫描服务器 IP，也不需要服务器 SSH 账号。

| 字段 | 自动填写的内容 |
| --- | --- |
| `Enabled` | `true`，启用上报（语音同步也要求该值为 `true`） |
| `BaseURL` | 优先使用服务器的 `PUBLIC_BASE_URL`；没有配置时使用当前浏览器打开后台的协议、域名及端口，不带页面路径 |
| `Token` | 本次新建或轮换的 **iOS WebMessage 设备上报凭据**（Bearer），不是脚本取码令牌，也不是官方 WebMessage 的访问密码 |
| `RetryWindowSeconds` | 整数 `90`，**仅控制短信上传失败的重试窗口**（1–180 秒），与语音录音无关 |

语音相关的可选键（可在 Filza 手动加到同一个 plist，不加则使用默认值）：

| 可选键 | 类型与默认 | 作用 |
| --- | --- | --- |
| `VoiceEnabled` | 布尔，默认 `true` | 设为 `false` 可只关闭语音策略拉取与录音上传，不影响短信转发 |
| `VoiceRecordDirs` | 字符串数组，默认空 | 额外扫描的第三方通话录音目录；默认已扫 `AudioRecorder`、`CallRecorder`、`SuperRecorder`、`Documents/Recordings` 等常见目录 |

注意：`SMSRelayVoiceLoadConfig` 会严格检查配置属主必须是 `root`（uid=0）、普通文件非软链接、权限无组/其他位（`0600`），权限不对语音同步会直接跳过。

- 地址必须是手机可访问的平台地址（推荐 HTTPS 域名）；不要把 `localhost`、`127.0.0.1` 或 Docker 内部地址导入手机。私网 IP 可用 HTTP 测试。
- 配置是静态快照：更换域名或轮换 Token 后需重新导入；只改域名且原 Token 有效时只改 `BaseURL` 即可。
- 正常升级平台版本而域名、设备凭据未变，不需要重新导入 plist。

## 手机安装顺序

1. 手机保持 Chimera 越狱状态。在 Sileo 添加官方源 <https://sgtaziz.github.io/repo>，安装 **WebMessage 0.6.2**，由 Sileo 处理 libmryipc、Substrate-compatible（Substitute）、OpenSSL、PreferenceLoader 等依赖。**不要用爱思助手安装 deb**（deb 不是 ipa）。
2. 在“设置 → WebMessage”设一个独立、非空的访问密码（不是平台 Token），不要把官方 8180 端口映射到公网。
3. 下载 `com.smsrelay.webmessage_0.2.5_iphoneos-arm.deb`，用 Filza 打开后点“安装”；或用 root OpenSSH 上传后执行 `dpkg -i /var/mobile/Documents/com.smsrelay.webmessage_0.2.5_iphoneos-arm.deb`。本包是 **rootful / arm64 / 最低 iOS 12.0**，不适用于 rootless / RootHide。旧版直接覆盖升级，不要先卸载。
4. 首次安装默认 `Enabled=false`、不上传历史短信。把后台下载的 `com.smsrelay.webmessage.plist` 导入 `/var/mobile/Library/Preferences/com.smsrelay.webmessage.plist`，属主/组 `root:wheel`、权限 `0600`（导入后配置每次新事件读取，语音同步每 15 秒读取，无需再重装 deb）。
5. 从 Chimera 的“注销（respring）”或 Sileo 的注销做一次桌面注销（**千万不要点“重启手机 / Reboot”——Chimera 半越狱整机重启会掉越狱，需要重新打开 Chimera 激活越狱**）。`postinst` 已经自动刷新 WebMessage 守护进程并给 `InCallService` 发了重载信号；做一次注销可确保 `InCallService` 与私有框架在干净状态下加载新 Hook。
6. 验证：发一条新短信看平台“消息”页；再在平台“语音识别”页开启接听窗口（或配置号段策略），用另一部手机拨打本机号码测试自动接听、录音、30 秒自动挂断与识别结果。

**没有桌面图标正常：官方 WebMessage、`SMSRelay` 伴生 dylib、`SMSRelayVoiceAnswer` 通话接听 dylib 都是后台/进程内越狱组件，全都不会产生桌面图标。** 官方设置入口在“设置 → WebMessage”；不需要、也不要去启动之前装过的 SMServer12 或 smsrelay3。判断安装是否成功请看包管理器版本和 `/var/mobile/Documents/sms-relay-webmessage-status.txt`，而不是看桌面。

## 语音验证码怎么用、在哪里看结果

1. **前提：** 服务器已更新到 **1.2.5**；后台「语音识别」页显示**本地识别运行时就绪**（模型未就绪时可在服务器执行 `deploy/download-voice-model.sh` 下载 155MB INT8 模型，或配置云端 ASR 兜底）；iOS 设备已绑定接收手机号（见下节）。
2. **开启接听策略：** 后台「语音识别」页开启窗口（设置接听窗口分钟数）或配置 `always` / `hybrid` 与主叫号段、未知来电开关、自动接听延迟（默认 2 秒）、自动挂断/录音秒数（默认 30 秒）。手机每 15 秒拉取一次策略并缓存到 `/var/mobile/Library/Caches/com.smsrelay.voicepolicy.plist`（只缓存非敏感号段/窗口字段，不缓存 Token）。**刚改完策略建议等 15–20 秒再打测试电话。**
3. **通话过程：** 来电匹配策略 → 延迟后自动接听 → 切免提并尝试用 `AVAudioRecorder` 录 16 kHz 单声道 WAV 到 `/var/mobile/Documents/Recordings/` → 到设定秒数自动挂断并保存。
4. **上传与识别：** 语音同步每 15 秒扫描一次，把符合策略的新录音 POST 到 `/api/v1/ingest/voice-call`；上传失败会在该文件 10 分钟有效期内继续重试，服务端按内容哈希幂等去重（重传不会重复入库）。
5. **识别结果在哪里看（三处互通）：**
   - 平台后台 **「语音识别」→「最近语音来电识别记录」**：显示设备、卡槽/号码归属、识别文本与提取出的验证码，可回放/查看详情（以页面实际按钮为准）。
   - 平台 **「取码」池**：识别出符合规则的验证码后进入取码池，**默认 10 分钟有效，被 WS 投递成功或 HTTP 领取一次立即消耗**，与短信验证码规则完全一致。
   - **安卓管理端底部「语音」页**：可查看各设备最近语音来电识别记录和验证码。
6. **重要边界（如实说明）：** iOS 12 通话期间音频会话由系统电话服务管控。本方案采用“免提外放 + 本机麦克风录制”的轻量方式，**不注入 `mediaserverd` 底层音频守护进程**（避免 Chimera 半越狱白苹果风险）。对方播报声能否清晰录到取决于听筒/免提音量与环境噪声；请打一通真实电话后在「语音识别」记录里看波形时长、识别文本与置信度。如果本机免提录音音量过小，可在「语音识别」配置云端 ASR 兜底，或配合第三方通话录音插件录好后由 `VoiceRecordDirs` 扫描上传（识别效果以实际音频质量为准）。

### 语音排障

- 通话没自动接听：确认平台「语音识别」策略已开启且窗口未过期；等 15–20 秒策略同步后再拨号；确认做了注销/respring（不是整机 reboot）；查看 `/var/mobile/Library/Caches/com.smsrelay.voicepolicy.plist` 是否存在、`window_expires_epoch` 是否大于当前时间。
- 有通话录音文件但没上传：确认 plist `Enabled=true`（`VoiceEnabled` 未设为 false）、属主 `root:wheel` 权限 `0600`、文件修改时间在 10 分钟内且大小 >1 KB、平台地址是手机可访问的 HTTPS。
- 平台收到语音但识别为空：到「语音识别」记录看上传音频时长/文件大小，确认不是未接通录音或纯彩铃/静音；确认本地模型 `model.int8.onnx`（约 239 MB）与 `tokens.txt` 完整就绪。
- 诊断文件：`/var/mobile/Library/Caches/com.smsrelay.voiceanswer.log`（只记录事件名、时长和文件字节数，不记录 Token 或通话内容）与 `/var/mobile/Documents/sms-relay-webmessage-status.txt`。

## 导入平台配置（两种方式选一种）

### 方式 A：Filza，不需要 SSH 登录

1. 首次接入时，在后台“设备 → 添加设备”选择 **iOS WebMessage**，创建后在一次性凭据区点击 **下载 WebMessage 配置**。
2. 私下传到手机 Documents（例如通过 Filza Web 服务在可信局域网上传；用完关闭，不映射公网）。
3. 在 Filza 复制该 plist 到 `/var/mobile/Library/Preferences/com.smsrelay.webmessage.plist`（注意不是同名子目录；若文件名带 `(1)` 或 `.txt` 先改回准确名字）。
4. 属性设置：所有者 **root**、组 **wheel**、权限 **0600**，拒绝符号链接。不要动官方 `com.sgtaziz.webmessage.plist`。
5. 核对 `Enabled` 为 `true`、`BaseURL` 为平台 HTTPS 根地址（不带 `/api/v1/...`）、`Token` 为 iOS WebMessage 设备凭据、`RetryWindowSeconds` 为整数 90。已正常上报的手机升级 deb 无需重做本节。

### 方式 B：已有 root OpenSSH 登录

在**手机的 root OpenSSH 会话**执行（假定 deb 和 plist 已上传到 `/var/mobile/Documents`）：

    dpkg -i /var/mobile/Documents/com.smsrelay.webmessage_0.2.5_iphoneos-arm.deb

    CONFIG=/var/mobile/Library/Preferences/com.smsrelay.webmessage.plist
    if [ -L "$CONFIG" ]; then
      printf '%s\n' '拒绝覆盖符号链接，请检查配置路径' >&2
    else
      cp /var/mobile/Documents/com.smsrelay.webmessage.plist "$CONFIG" &&
      chown root:wheel "$CONFIG" &&
      chmod 600 "$CONFIG"
    fi

安装脚本只重载 WebMessage 守护进程并请求 `InCallService` 退出重拉，**不自动 respring、不重启整机**。

### 扫码下载能做什么

平台“演示教程 → iOS 12 WebMessage”的二维码只指向公开 deb，可用能访问服务器的手机远程扫码下载；打开的是 `localhost` / `127.0.0.1` 时要先换成手机可访问的服务器地址。**扫码只下载，不会自动安装，也不会自动导入配置**。含 Token 的 plist 绝不放进公开下载库或二维码。

## 接收手机号：在平台手动绑定

已核对的 WebMessage 0.6.2 和 Ve 2.3.4 没有现成的本机 SIM 手机号查询实现；当前在平台手动绑定即可：

1. “设备” → 找到这台 iOS WebMessage → “设备手机号”（或“消息”对应行“设置手机号”）。
2. iPhone 6 单卡选择 **SIM 1**，填接收短信/语音的本机号码并保存。
3. 绑定后，该设备上报的短信与语音验证码都归属到这个手机号，脚本按手机号订阅或管理员在取码池查看。

不要为读取号码切换到 Ve：Ve 2.3.4 面向 iOS 14+ rootless / RootHide，官方只给源码，不适合 iPhone 6 / iOS 12。iOS 12 也没有快捷指令“信息”自动化。

## 默认 90 秒的手机短信上传窗口

- 只接受官方实时回调的 GUID，只读查询 `WHERE message.guid = ? LIMIT 1`；不扫描历史短信、不发出站或附件。
- 失败只在内存保留 GUID（最多 32 条），不写磁盘队列；从首次回调计默认 90 秒，退避 1、2、5、10、15、30 秒并裁剪到剩余时间，进程重启不恢复。
- 成功后立即移出；截止前已被服务器接收的请求由后台去重。
- **语音录音不走这 90 秒窗口**，走上面“语音验证码怎么用”的 15 秒扫描 + 10 分钟文件有效期重试 + 内容哈希幂等规则。
- **平台取码有效期默认 10 分钟**；WS 投递成功或 HTTP Claim 成功立即消耗，不需要脚本 ACK。

### 以后自己在 Filza 改时间

前提：Sileo / Filza 显示 **SMS Relay for WebMessage 0.1.1 或更高版本**（当前推荐 0.2.5）。旧 0.1.0 固定 180 秒写死在程序内。

1. Filza 打开 `/var/mobile/Library/Preferences/com.smsrelay.webmessage.plist`，在原 `<dict>` 内添加/修改：
   ```xml
   <key>RetryWindowSeconds</key>
   <integer>90</integer>
   ```
   类型选**整数 / Integer**，允许 1–180（90 秒填 `90`，1 分钟填 `60`，3 分钟填 `180`）。缺字段或非法值回退 90 秒；要停短信转发把 `Enabled` 改为 `false`。
2. 保持 `root:wheel`、`0600`，下条新短信起生效，不用重装、注销或重启，也不用更新服务器。已在重试中的短信不续期。

安装后可看 `/var/mobile/Documents/sms-relay-webmessage-status.txt` 中的 `companion_version=0.2.5`、`daemon_reload=kickstart_ok` / `reload_ok`、`incall_service_refresh`（`term_sent` 表示已给正在运行的通话进程发重载信号，`not_running` 表示当前没有驻留、下次来电自然加载新版）。

## 取码状态怎么判断

- “待领取”：仍可交付；没有匹配的在线订阅、未领取或发送失败。
- “投递中”：服务器已原子预占，正在发送；此时其他 WS / HTTP 不能重复领取。
- “已领取（已消耗）”：WS 发送完成或 HTTP Claim 已成功，记录保留供核对但不再返回该验证码。
- **不需要脚本 ACK 或再次 Claim 确认，也不等待第三方提交结果。** 短信已读、第三方奖励到账与平台取码消耗是独立概念。

## 排障与回退

- 401：设备 Token 无效/轮换/停用，重新下载该设备配置。422：请求字段或客户端类型不匹配。
- 后台没有 iOS WebMessage 或接口 404：先更新服务器完整包。
- 无短信上报：检查 `dpkg -s com.smsrelay.webmessage` 版本是否为 `0.2.5`、`launchctl list com.sgtaziz.webmessage`、配置权限与 `Enabled`。本插件不发心跳，“离线”只表示近期无上报。
- 暂停：后台停用设备；或 Filza/Sileo 卸载 `com.smsrelay.webmessage`（只重载 WebMessage 与请求 InCallService 重载，不动其他插件）。配置会保留，不再使用应手动删除并在后台撤销 Token。
- **再次提醒 Chimera 用户：注销/respring 不会掉越狱；重启整机（reboot）会掉半越狱，重启后必须重新打开 Chimera 重新越狱。**

## 可重复构建（开发者）

用户安装预编译 deb 即可，不需要自己编译。维护者运行 `build_package.py --help`，传入 LLVM bin、iPhoneOS SDK、ldid 和输出路径。仅需 Python 标准库。

本次工具来源：

| 组件 | 上游 | SHA-256 |
| --- | --- | --- |
| Windows LLVM | CacheW/TheosWin toolchain-v1 / theos-windows-toolchain-pinned.tar.gz | 478392ba62fd8687aef2447ac87ae7e8ec329d7c3721fd5f6b542621a69a72d6 |
| SDK | CacheW/TheosWin sdks-v1 / iPhoneOS16.5-windows.sdk.tar.gz | c6eb983aec355aed327d6f2ad97d2093176fe80b70a357cd9f46c5310ab9df72 |
| ldid | ProcursusTeam/ldid v2.1.5-procursus8 / ldid_w64_x86_64.exe | 731054927436b05090e59ea58dd369eb11fcc4aab460c0ba1ae0c3a86b7ca475 |

SDK 仅为编译输入，部署目标固定 iOS 12.0，安装包不含 SDK、编译器、手机配置、Token、短信库或第三方注入框架。`build_package.py --verify` 检查 Debian 结构、权限、arm64、最低 iOS 12.0、链接库白名单及 ad-hoc 签名页哈希；不能代替越狱真机验收。

官方源码参考：<https://github.com/sgtaziz/WebMessage-Tweak>。本包独立调用官方回调，未内嵌或修改官方二进制。
