# SMS Relay Hub 1.2.5：语音验证码识别全链路、取码状态修复与全端 UI 完善更新包

这是**完整服务器更新包**（`sms-relay-hub-update-1.2.5.zip`），不是只改某一个页面的补丁。包内包含当前后端、数据库迁移（含 `20261223_0012_voice_otp_recognition.py`）、前端、部署与更新脚本、模型下载脚本、发布目录索引，以及各端最新客户端安装包（`ReleaseHistory=1`：每个平台只带最新一版，不带历史旧安装包，也不内嵌语音模型权重；容器部署包自身也不嵌入包内，避免包体积膨胀到几十上百 MB）。

## 一、包内版本对应表

| 端 | 版本 | 包内发布路径（服务器在线更新与网页下载同源） |
| --- | --- | --- |
| 短信中转平台（后端 + 网页） | `1.2.5` | 更新脚本自动写入 `PLATFORM_VERSION=1.2.5` |
| 安卓采集端 App（Relay短信转发） | `1.0.34`（versionCode `35`） | `/assets/releases/android/35/Relay-SMS-Forwarder-1.0.34.apk` |
| 安卓软件管理端 App（Relay Hub Manager） | `1.0.17`（versionCode `18`） | `/assets/releases/manager/18/Relay-Hub-Manager-1.0.17.apk` |
| Root 模块（`sms-relay-root`） | `0.3.20`（versionCode `32`） | `/assets/releases/root/32/sms-relay-root-module-0.3.20.zip` |
| iOS WebMessage 伴生插件（iPhone 6 / iOS 12 rootful） | `0.2.2` | `/assets/downloads/com.smsrelay.webmessage_0.2.2_iphoneos-arm.deb` |

## 二、本次主要改动与修复

### 1. 语音验证码（本地识别为主 + 可选云端兜底，中文识别）
- **本地按需子进程识别：** 后端集成 `sherpa-onnx` + SenseVoiceSmall INT8（中文数字/播报场景专项优化），**按需拉起子进程识别，空闲时不常驻占内存（空闲约 0 MB 模型内存）**；识别完自动回收。默认模型目录 `/data/voice-models`，自动识别 `sensevoice-small-int8` 子目录。
- **模型体积与下载修复：** 之前内联脚本下载的是 999MB 非 INT8 包并先写容器 `/tmp` 再解压，导致服务器 `No space left on device`。现改为自带 `deploy/download-voice-model.sh`：默认官方 **155MB INT8 包**，流式 `r|bz2` 边下边解压，**只提取 `model.int8.onnx`（约 239MB）和 `tokens.txt` 两个文件**，不落压缩包、不写 `/tmp`（容器 `/tmp` tmpfs 已限 128MB），完成后严格核对文件大小和 SHA-256 再原子替换；文件权限 `0644`、目录 `0755`，非 root 的 `relay` 进程可读。已存在且校验通过时直接跳过、不重复下载。
- **本地为主、云端兜底：** 本地识别置信度为 `medium/high` 时直接返回，不再因“未播两遍”白等 25 秒云端超时；低置信度或本地不可用时按面板配置走云端兜底（或纯云端模式）。模型文件最小体积校验（模型 ≥10MB、词表 ≥10KB）防止半截文件误报就绪。
- **卡槽/双卡隔离与防误报：** `/api/v1/ingest/voice-call` 支持 `sim_slot`（JSON 或 `X-Sim-Slot` 头，兼容 `X-Voice-Sim-Slot`），严格校验整数 `0..7`，按绑定手机号推给对应订阅者；无验证码的音频不会硬塞假验证码。相同 `client_message_id` / `X-Idempotency-Key` 重传返回 `duplicate=true` 且不重复入库。
- **识别结果位置（三处一致）：**
  1. 平台后台「语音识别」→「最近语音来电识别记录」（含转写文字、验证码、时长/状态等）；
  2. 平台「取码」池（识别出的验证码进入取码池，**默认 10 分钟有效，WS 投递成功或 HTTP 领取一次立即消耗**）；
  3. 安卓管理端底部「语音」页（可看各设备最近语音识别记录与验证码，并跳转接听窗口/设备筛选）。

### 2. 取码记录“已领取还显示待领取”修复
- 后端 WS 订阅投递成功即原子登记并消耗，不再依赖第三方脚本回 ACK；与 HTTP `/otp/claim` 互斥，消耗后 HTTP 再领返回 `404`。
- 网页后台「取码记录」页每 2 秒自动同步状态，显示“已领取（已消耗）”。（注：安卓管理端 App 底部为「短信 / 语音 / 设备 / 平台 / 接口」五栏，**没有独立「取码记录」页**；核对取码消耗状态请在网页后台「取码记录」查看。已在本地真实 PostgreSQL/SQLite + 真实 TCP WebSocket 端到端验证：WS 收到码后 HTTP 列表立即为 `claimed` 且不再返回明文码，随后 HTTP Claim 返回 404。）

### 3. 安卓采集端 App `1.0.34`（35）
- **广播到响应与 HTTP 提速：** 共享 OkHttp 连接池（复用 TCP/TLS 握手）、收到短信广播立即异步预热连接、SIM 卡槽/号码快照 60 秒缓存、HMAC `Mac`/`SecretKeySpec` 与本地加密 `Cipher` 复用、本地加密入库与 HTTP 上传并发、内存队列与数据库队列去重合并后 4 路并发上传、短暂失败 2 秒起有限快速重试 + 网络恢复立即补传。
- **保活、开机自启、磁贴恢复、划掉后台：** `stopWithTask=false`；最近任务划掉不杀服务，异常销毁走「AlarmManager（精确失败自动降级非精确）+ WorkManager 10 秒兜底」双通道复活；开机/快速开机/覆盖安装自启；磁贴 `onTileAdded` 与展开通知栏自愈；转发开关同步落盘；用户主动暂停时不复活；新增「后台隐藏」持久开关（不在最近任务显示卡片但后台继续转发）。指令心跳 20 秒（初始 3 秒）。
- **UI 与权限判断：** 浅色 GKD 风格，底部「首页 / 权限与设置」文字+图标导航（齿轮入口移到二级页面「权限与设置」，不再挤顶部）；「权限与后台保活」「远程控制指令授权」移入二级页面；状态栏与窗口背景统一 `#F7F8FC` 防顶部白圈/白边；权限状态按**真实系统授权状态**判断（短信收发、SIM 号码读取、无障碍真实启用状态、通知读取、电池优化白名单、悬浮窗、电话/录音权限、相册/媒体音频读取）；扫码支持**相册读取二维码图片**。
- **语音接听与识别（安卓端）：** 新增 `VoicePolicyCore` 与接听代次状态机：窗口模式窗口外不穿透号段、超时窗口不自动接听、来电在接听前挂断或用户挂断后旧延迟回调全部失效、未接通（未 OFFHOOK）不空录不上传、IDLE 无条件停止释放 `MediaRecorder`/恢复扬声器/释放 WakeLock；自动挂断从接通时刻起算；权限补 `RECORD_AUDIO`。
- **语音上传不丢不重：** 优先通过 MediaStore `openInputStream` 读取系统通话录音（绕开 Android 10+ 直接读其他应用私有目录 `EACCES`），排除普通录音机“标准/会议/采访”目录和音乐；持久上传队列先把 `payload.json` 与幂等键落盘再上传，每次重试发逐字节相同请求体，首次 0/3/8/14/20 秒轮询等系统 MP3 落盘与索引，服务端慢识别超时覆盖到 100 秒以上，不可重试 4xx 标记永久失败不再死循环。

### 4. 安卓软件管理端 App `1.0.17`（18）
- **`1.0.17` 状态栏与页头修复（真机实测修复）：** 修复 AppCompat 在 Android 15 边到边模式下提前消费 `systemBars` 导致顶栏收不到状态栏高度（160px 变 0）的问题，所有页面（短信 / 语音 / 设备 / 平台 / 接口和登录页）统一改读未消费的 `rootWindowInsets` 并关闭 `action_bar_root` 的 `fitsSystemWindows`，标题不再与状态栏时间/网速重叠穿透。右上角光秃秃的「刷新 / 退出」图标改为**带图标和明确文字**的胶囊按钮，放在标题与副标题下方一整行、靠右贴边对齐（离状态栏更远、位置居下）。
- **短信关键词搜索修复：** 搜索服务端 `/admin/messages?keyword=` 全库正文关键词（后端改为 256 行 keyset 流式扫描，不再全库解密 `.all()`），`searchServerOffset` 只按 HTTP 返回条数累加，WS 实时合并/本地删除不再把 offset 推乱导致漏页；序号防乱序覆盖；满页即使与本地重复仍可继续加载；删除后按当前搜索词重查；非空结果也有错误提示和「重试」按钮。
- **App 内自更新（新增）：** 底部「平台」页有「检查更新 / 下载并安装更新」与常驻状态提示。请求 `/api/v1/releases/manager/latest?channel=stable&current_version_code=...`，流式下载 `.part` 核对 `size_bytes` 和 `sha256` 后原子改名；安装前核对包名、`versionCode` 与 APK 签名证书 SHA-256 == 本机已安装证书 == 发布目录 `signer_sha256`；带 FileProvider 和 `REQUEST_INSTALL_PACKAGES`；未授权“安装未知应用”时跳系统设置，授权返回后自动续装。
  - **重要：** 手机上若是 `1.0.15` 或更早（如 `1.0.13`），旧版没有这套自更新代码，**第一次必须手动安装一次 `1.0.17` APK**，以后才能直接在 App 内自更新；已经是 `1.0.16` 的手机在服务器更新到 1.2.5 后可直接在 App 内自更新到 `1.0.17`。
- **远程控制指令结果可见可清理：** 「设备」页下发 `query_recent_sms`（读取最近短信）后，把回传的每条短信（发件人已脱敏、时间、正文）直接渲染在指令卡片下方；每条有「删除」、整组有「清空记录」（删除的是**平台中转平台上的指令与回传记录**，不会删手机本地短信），文案明确“约 20 秒领取”。
- 浅色 GKD 统一 UI，状态栏/导航栏/键盘安全区防遮挡，底部五栏「短信 / 语音 / 设备 / 平台 / 接口」。

### 5. Root 模块 `0.3.20`（32）
- **在线更新修复、多管理器与免重启热切换：** 覆盖 APatch（`/data/adb/apd`、`/data/adb/ap/bin/apd`）、KernelSU（`/data/adb/ksud` 等）`module install <zip>` 与 Magisk（含 `/data/adb/magisk/magisk` 等显式路径）`--install-module <zip>`；一个候选失败自动继续下一个候选；下载核对 `size_bytes`；全部失败时接口返回 `502` 并显示真实原因。刷入成功后自动把管理器的 `/data/adb/modules_update/<id>` 暂存目录**原子热切换**到正式模块目录并重启 worker（保留 `updateJson`/`disable` 标记，失败自动回滚旧目录），**不需要重启手机**；同时保留配置与游标、不重新全量上传历史短信。若热切换条件不满足，明确返回 `reboot_required=true` 和原因，绝不假装已生效。支持管理器原生 `updateJson` 检查更新。本地控制台 UI 与安卓 App 统一浅色卡片 + 底部四栏。
- **语音同步：** 内容哈希幂等键 `root-voice-<32hex>`、超时 100 秒；`WindowExpiresEpoch` 防止窗口过期穿透号段，宽限期区间避免窗口末尾挂断的录音被 10 分钟 cutoff 漏掉；上传状态原子写入。
- **短信读取与游标：** 过滤 `maxID=0` 的空 DE 数据库（存在非空库时），避免从空库读到脏数据；SQLite 路径经 `EvalSymlinks` 规范化后再算游标哈希并自动迁移旧游标（**不会重置游标重新全量上传历史短信**）。
- **配置与轮询：** `command_poll_interval_seconds` 可在 `config.json` 配置（默认 20 秒，范围 5–300，非法值回退 20），shell、上传器白名单、Go 配置结构与控制台保存全链路兼容；`service.sh` 仅用 `rmdir` 清理空的 `claim.*` 目录（绝不 `rm -rf`，非空保留）。

### 6. iOS WebMessage 伴生插件 `0.2.2`（iPhone 6 / iOS 12.5.x / Chimera）
- **修复 0.2.1“装了语音没反应 / 不自动挂”：** `postinst` 在安装/升级后除了重载 WebMessage，还会对 `InCallService` 发送 `SIGTERM` 请求重拉（不注销、不重启整机），让 `SMSRelayVoiceAnswer.dylib` 真正注入通话界面进程；Hook 安装前主动 `dlopen` `PhoneUI.framework` / `TelephonyUI.framework` 解决类未加载导致 Hook 永久跳过的问题，兼容 Substrate / Substitute。
- **挂断安全：** 只挂断本次目标通话（按对象或 `callUUID` 匹配），不再遍历挂断全部通话；延迟接听前确认仍有未接来电（对方已挂则不接），启动录音与到点挂断前确认有活动通话（对方早挂则只停录不误挂其他电话）。
- **上传修复：** 幂等键改为音频 SHA-256 前 32 hex（`ios-voice-<32hex>`）+ `SortedKeys` 序列化，重传 body 一致；超时提至 115/125 秒覆盖服务端 ASR 预算；正确解析 `voice_<号码>_<epoch>.wav` 主叫（不再把 epoch 当号码）；只上传自家 `voice_*.wav`、窗口时间内录音或 `always`/`hybrid` 号段匹配录音，不再把窗口外的私人语音/通话录音全传上去。
- **短信逻辑不变：** 仍只转发启用后实时收到的新入站文本（所有普通短信都会转发，不是只转验证码），`RetryWindowSeconds`（默认 90，1–180）只管短信上传重试；平台取码仍默认 10 分钟、领取/WS 成功即消耗。
- **录音方式说明：** 采用免提外放 + 本机麦克风录制（不注入 `mediaserverd`，避免 Chimera 白苹果风险），录音清晰度受免提音量与环境噪声影响，请在真实来电后看「语音识别」记录里的音频与转写结果。

## 三、服务器正式更新步骤（固定路径，没有 `XXXXXX`）

### 第 0 步：上传两个文件
用宝塔文件管理（或 WinSCP）把本机 `C:\Users\12071\Downloads\` 里的这两个文件上传到服务器 `/root/`：
- `sms-relay-hub-update-1.2.5.zip`
- `sms-relay-hub-update-1.2.5.zip.sha256`

### 第 1 步：清理 Docker 构建缓存与磁盘（必须先做）
你上次模型下载报过 `No space left on device`，先确认磁盘并清理构建缓存（只删构建缓存和悬空镜像，**不删数据卷、不删数据库、不删运行中的容器**）：

```sh
df -h /
docker builder prune -af
docker image prune -f
journalctl --vacuum-size=200M 2>/dev/null || true
df -h /
```

确保 `/` 剩余可用空间 ≥ 3GB（Docker 镜像构建 + 模型解压需要空间）。

### 第 2 步：校验并执行完整更新
下面整段复制到宝塔终端执行（安装目录 `/root/relay`、Compose 项目 `deploy`；`apply-update.sh` 会自动识别正在运行的 Compose 项目，不是 `/root/relay` 时只需把最后命令最后的 `/root/relay` 改成实际目录）：

```sh
cd /root && \
sha256sum -c sms-relay-hub-update-1.2.5.zip.sha256 && \
rm -rf /root/relay-update-1.2.5 && \
mkdir -p /root/relay-update-1.2.5 && \
unzip -q /root/sms-relay-hub-update-1.2.5.zip -d /root/relay-update-1.2.5 && \
sh /root/relay-update-1.2.5/deploy/apply-update.sh /root/relay
```

更新脚本会自动：识别 Compose 项目 → 备份源码、`.env`、发布目录并 `pg_dump` 备份数据库到 `/root/relay-update-history/` → 保留原 `.env` 和数据库卷 → 写入 `PLATFORM_VERSION=1.2.5` 等默认值 → 构建新 `app` 镜像并 `alembic upgrade head` → 等待容器健康检查；任何一步失败自动恢复旧源码和更新前数据库 dump 并回滚容器。

### 第 3 步：核对更新结果

```sh
docker compose -p deploy --env-file /root/relay/deploy/.env -f /root/relay/deploy/compose.yml ps
PORT=$(grep '^HTTP_PORT=' /root/relay/deploy/.env | tail -n1 | cut -d= -f2); PORT=${PORT:-39300}
echo "Host port: $PORT"
curl -fsS "http://127.0.0.1:$PORT/api/v1/health"; echo
curl -fsS "http://127.0.0.1:$PORT/api/v1/releases/android/latest"; echo
curl -fsS "http://127.0.0.1:$PORT/api/v1/releases/manager/latest"; echo
curl -fsS "http://127.0.0.1:$PORT/api/v1/releases/root/latest"; echo
```

正常应看到：`android` 的 `version_code=35`、`manager` 的 `version_code=18`、`root` 的 `version_code=32`。网页后台刷新后底部/运行信息版本显示 `1.2.5`，出现「语音识别」页，教程「iOS 12 WebMessage」下载按钮指向 `0.2.2` deb。

### 第 4 步：下载本地语音识别模型（155MB INT8 流式，解决上次磁盘满）
服务器更新成功后执行（模型直接写入 Docker `voice_models` 卷，不经 `/tmp`）：

```sh
docker compose -p deploy --env-file /root/relay/deploy/.env -f /root/relay/deploy/compose.yml exec -T app sh < /root/relay/deploy/download-voice-model.sh
```

- 正常会看到 `Streaming https://github.com/.../sherpa-onnx-sense-voice-zh-en-ja-ko-yue-int8-2024-07-17.tar.bz2 -> /data/voice-models/sensevoice-small-int8`，随后两行 `Verified model.int8.onnx` / `Verified tokens.txt`，最后 `Installed voice ASR model files into ...`。
- 如果提示权限不足（个别旧卷属主是 root），改用 root 执行一次即可（文件仍会设为 `0644`/`0755`，`relay` 可读）：

```sh
docker compose -p deploy --env-file /root/relay/deploy/.env -f /root/relay/deploy/compose.yml exec -T --user root app sh < /root/relay/deploy/download-voice-model.sh
```

- 如果服务器直连 GitHub 下载太慢或超时，可在前面加 `-e SMS_RELAY_MODEL_URL="你的镜像或加速链接"`（必须仍是包含 `model.int8.onnx` 和 `tokens.txt` 的官方同名 tar.bz2 包，脚本会核对大小与 SHA-256，镜像文件不对会拒绝安装）。
- 下载完成后打开网页后台 **「语音识别」**：确认「本地识别运行时」显示就绪（ready）；内存较紧（如 2GB 内存机器）把「本地识别线程数」保持默认 `2` 或调为 `1`，识别模式建议「本地优先 + 云端兜底」（未配云端 Key 时纯本地也能用）。

## 四、服务器更新后，各端怎么更新与使用

### 1. 安卓采集端 App（`1.0.34`）
- **从旧版在线更新：** App 首页/版本更新处点「检查更新 → 下载并安装更新」，会从服务器 `/api/v1/releases/android/latest` 拉 `1.0.34`，自动核对大小、SHA-256 和签名证书后调起安装。
- **手动安装（最稳）：** 直接用 `adb install -r Relay-SMS-Forwarder-1.0.34.apk` 或在手机浏览器打开 `https://你的域名/assets/releases/android/35/Relay-SMS-Forwarder-1.0.34.apk` 下载覆盖安装（签名与旧版一致，平台地址、Token、设备绑定与开关全部保留）。
- **权限与保活设置：** 打开 App → 底部「权限与设置」→ 逐项把显示“未授权/未开启”的项点开授权：短信接收/读取、电话与 SIM 号码（用来绑定卡槽手机号）、通知权限、**关闭电池优化**、厂商「自启动/后台运行」白名单；需要使用「后台隐藏」就在设置里打开。
- **语音验证码：** 确保已授予「接听电话（ANSWER_PHONE_CALLS）」「录音（RECORD_AUDIO）」「电话状态/通话记录」「所有文件访问或媒体音频读取（用于读系统通话录音）」；在「权限与设置」开启语音接听开关；非 Root 国行 ROM（如一加 ColorOS）请在系统「电话 → 设置 → 通话录音 → 所有通话自动录音」里开启自动录音（Root 模块有自己的录音/系统录音扫描逻辑）。
- **结果位置：** 平台「语音识别」页 + 「取码」池（10 分钟有效、取一次即消耗）+ 管理端「语音」页。

### 2. 安卓软件管理端 App（`1.0.17`）
- **第一次从 `1.0.15` 或更早升级：** 旧版没有 App 内自更新功能，**必须先手动装一次 `1.0.17` APK**（`adb install -r Relay-Hub-Manager-1.0.17.apk` 或网页发布目录下载），覆盖安装不丢服务器配置。已是 `1.0.16` 的可在服务器更新后直接 App 内自更新。
- **以后升级：** 打开管理端底部「平台」→ 点「下载并安装更新」，会读取服务器 `/api/v1/releases/manager/latest` 自动下载、校验签名并安装。
- **常用功能位置：**
  - 「短信」页：顶部搜索框输入正文关键词做服务端全库搜索，翻页不再漏；支持单条删除、批量删除。
  - 「语音」页：查看每台设备/卡槽的语音来电识别记录和识别出的验证码。
  - 「设备」页：选择设备下发指令（如读取最近短信 `query_recent_sms`），约 20 秒内指令被领取执行，回传结果直接显示在下方，可逐条「删除」或「清空记录」（只清平台上的记录，不动手机本地短信）。

### 3. Root 模块（`0.3.20`）
- **从 `0.3.17` / `0.3.19` 等旧版升级到 `0.3.20` 这次怎么刷（重要更正）：** 在旧版 Root 控制台点「在线更新」执行的是**旧版二进制自带的刷入代码**，不会执行 `0.3.20` 才新增的 `module_hot_swap.go` 免重启热切换逻辑；部分旧版还可能报管理器 CLI 路径错误或要求重启才切换。因此从 `0.3.19` 或更早第一次升级到 `0.3.20`：
  - **最稳（推荐）：** 下载 `sms-relay-root-module-0.3.20.zip` 传到手机，在 APatch / KernelSU / Magisk 的模块页选择「从本地安装」刷入，再重启手机一次。
  - **手动免重启热切换（需 root shell）：** 管理器刷入后文件位于 `/data/adb/modules_update/sms-relay-root`，在 root 终端先停旧 worker、备份 `/data/adb/modules/sms-relay-root` 后把暂存目录换入正式目录，再执行 `/data/adb/modules/sms-relay-root/action.sh start` 启动新 worker 并核对 `module.prop` 为 `versionCode=32`。
- **已经是 `0.3.20` 之后升级后续版本：** 直接在 Root 控制台「高级 → 检查更新 → 下载并安装」，此时执行的才是 `0.3.20` 的新代码（多管理器候选回退 + 刷入后 `modules_update` 原子热切换 + 失败回滚 + 保留配置/游标/暂停标记），**免重启手机**。
- **配置与游标安全：** 配置与游标保存在 `/data/adb/sms-relay/`（模块目录之外），刷入与热切换都不会覆盖你的平台地址、Token、游标和开关，不会重新全量上传历史短信。
- **APatch 原生更新按钮：** 在 Root 控制台保存一次配置后会自动把 `updateJson`（指向服务器 `/api/v1/releases/root/update.json`）写进 `module.prop`，APatch 模块页也能直接检查更新。

### 4. iPhone 6 苹果插件（`0.2.2` deb）
- **怎么更新：** 手机用 Filza 打开 `com.smsrelay.webmessage_0.2.2_iphoneos-arm.deb` → 点「安装」；或用 root OpenSSH 执行 `dpkg -i /var/mobile/Documents/com.smsrelay.webmessage_0.2.2_iphoneos-arm.deb`。
  - 也可以先更新完服务器，在后台「演示教程 → iOS 12 WebMessage」里用手机扫码或点按钮下载 `0.2.2` deb（二维码只含公开 deb 下载链接，不含 Token）。
- **配置不用重填：** 已正常上报的手机，原 `/var/mobile/Library/Preferences/com.smsrelay.webmessage.plist` 会保留。新手机才需要从后台「设备 → 添加 iOS WebMessage → 下载 WebMessage 配置」拿到 `.plist` 用 Filza 放到该路径并设 `root:wheel`、`0600`。
- **装完后关键一步（Chimera 半越狱）：**
  - `0.2.2` 安装脚本会自动重载 WebMessage 并给 `InCallService` 发重载信号。
  - 为稳妥起见，在 Sileo 或 Filza 里点一次 **「注销 / respring」** 即可。
  - **千万不要点「重启整机 / Reboot」**：Chimera 半越狱整机重启会掉越狱，重启后必须重新打开 Chimera 重新越狱。
  - 安装后没有桌面图标是**正常的**（它不是 App），不要去打开 SMServer12 或 smsrelay3。可用 Filza 看 `/var/mobile/Documents/sms-relay-webmessage-status.txt`，应显示 `companion_version=0.2.2`。
- **开启语音：** 服务器更新到 1.2.5 且模型就绪后，在后台「语音识别」开启接听窗口或配置号段策略，等 15–20 秒让手机拉到策略，再打一通电话测试；识别出的验证码在「语音识别」记录、「取码」池和安卓管理端「语音」页查看。短信转发不受语音开关影响，**所有新收到的普通短信都会正常转发**，不是只转验证码。

## 五、本次验证范围说明

- **已完成真实零 Mock 端到端验证（本机临时实例）：** 真实数据库迁移、真实 HTTP keep-alive、真实 WebSocket 连接与“WS 收到即消耗”、600 条交错关键词分页跨 256 批次边界无丢无重、远程 `query_recent_sms` 下发→领取→加密回传→解密展示→删除/清空全链路、真实 `sherpa-onnx` + INT8 模型识别中文数字音频（识别出正确数字验证码、按 `sim_slot` 隔离推送、重传 `duplicate=true` 不重复入库）。
- **已完成自动化测试与编译校验：** 后端 pytest、前端 Vitest 与 Vite 构建、采集端与管理端 Gradle 单测/Lint/正式签名 Release 构建（签名证书 SHA-256 固定一致）、Root Go 单测（含 `sqlite_fallback` tag）与 Shell 契约测试、iOS 原生编译/签名页哈希/安装脚本测试。
- **线上联调前提说明：** 本节是更新包发布时的验证范围记录。只有服务器执行完第三节更新、`/api/v1/releases/{android,manager,root}/latest` 返回新版本后，线上各端在线自更新、真实来电录音上传识别和远程指令查短信回显才会读取到新客户端与新接口；仅更新手机端而服务器仍是旧版时，新功能不会完整生效。
