# SMS Relay Hub

自托管的授权设备消息中转平台。Android 与 Root 客户端通过 HMAC 上报；iPhone 可使用受系统版本限制的“信息”个人自动化/快捷指令（Bearer）、iOS 12 WebMessage 伴生插件（Bearer），也可通过 Ve 通知 Hook 客户端（HMAC）上报。服务端把敏感字段用 AES-256-GCM 加密后保存到 PostgreSQL，并提供 WS 实时取码及 HTTP Claim 一次性领取接口。

## 1.2.17 开发版 · 安卓权限与控制中心磁贴

- 本地源码版本为平台 `1.2.17`、安卓采集端 `1.0.44 (45)`、安卓管理端 `1.0.21 (22)`、Root 模块 `0.4.1 (39)` 和 iOS WebMessage 伴生插件 `0.2.5`。
- **权限与设置**提供逐项检查和分组申请。应用从系统设置返回后复查授权状态。通知使用权的授权状态和服务连接状态分别显示。
- **控制中心磁贴**在 Android 13（API 33）及以上向系统请求添加确认框。Android 12、12L 及以下仅提供「查看手动添加步骤」，不会自动添加。磁贴卡片只显示系统上次确认的添加或移除状态，不以服务是否开启来判断。小米 MIUI 13 引导已按「未添加开关 → 点右上角 ＋ → 点完成」的真实交互修正（卸载 App 会移除已添加的磁贴，重装后需重新添加一次）。
- **模式三补齐**：通知使用权列表中的服务名统一显示为「Relay短信转发」方便查找；新增可选「转发后清除通知栏原通知」（需通知使用权），参考双卡助手同名选项。
- 完整说明见 [`deploy/UPDATE-1.2.17.md`](deploy/UPDATE-1.2.17.md)。

## 1.2.6：多机型 5G / RCS 动态识别、Root 风险检测与语音验证码

- 当前平台版本 `1.2.6`；安卓采集端 `1.0.36`（vc 37）、安卓管理端 `1.0.17`（vc 18）、Root 模块 `0.3.21`（vc 33）、iOS WebMessage 伴生插件 `0.2.2`。
- **GitHub 参考方案与实测取舍**：参考 `pppscn/SmsForwarder` [#756](https://github.com/pppscn/SmsForwarder/issues/756)（作者确认纯 RCS 走 IP 不发广播、无公开 API，只能监听信息 App 通知）、[#687](https://github.com/pppscn/SmsForwarder/issues/687)（关闭 5G/免费网络短信/OPPO 服务信息）、[#651](https://github.com/pppscn/SmsForwarder/issues/651)（免费网络短信与 Android 15 敏感通知 AppOps）等已核实结论；在通知兜底之上额外做了多机型开关键动态识别，并将通知兜底改为默认关闭以保留准确卡槽与毫秒级主通道。
- **安卓采集端多机型 RCS 协同**：短信广播极速主通道 + 短信库新增监听补漏（默认开启，SIM/`sub_id` 准确）+ 5G/RCS 通知兜底（**默认关闭**，仅纯 RCS 不走广播不进短信库时手动开启；手动开启时支持 45 秒验证码数字令牌跨通道去重、短信库语义核对、防历史通知回放保护，不会重复推两条或干扰按手机号领码脚本）。内置 MIUI MAAP（`pref_rcs_maap_enable`）、ColorOS 5G 消息与禁止读取验证码保护等开关键动态探测与直达跳转；Android 15 敏感通知正文 AppOps 状态检测与一键复制 ADB 授权命令（使用标准 `android:receive_sensitive_notifications` OPSTR）。
- **Root 模块 `0.3.21` 多机型动态识别**：原生 Go `rcs-probe` 只读引擎（Web 控制台「高级」卡片 + CLI JSON 输出），自动识别 ROM 家族、SDK、默认短信 App 与真实存在的 RCS/MAAP/免费网络短信/验证码保护开关，一键复制 Root 关闭命令，严格只读不改系统设置。支持 `0.3.20+` 在线更新免重启热切换。
- **语音验证码识别**：服务端 SenseVoiceSmall（本地离线模型为主 + OpenAI 兼容 ASR API 备用）识别来电语音并提取验证码，Root / 安卓 App / iOS 0.2.2 伴生插件协同。
- 完整服务器更新说明见 [`deploy/UPDATE-1.2.6.md`](deploy/UPDATE-1.2.6.md)，GitHub Releases 附件与恢复说明见 [`docs/GITHUB_UPLOAD.md`](docs/GITHUB_UPLOAD.md) 和 [Releases](https://github.com/xueliymd/sms-relay-hub/releases)。

## 从 GitHub 拉取到本地编译更新

> **Windows 换行符注意：** 签名测试向量（`clients/*/tests/fixtures/*.json`）和 Shell/脚本文件已在 `.gitattributes` 中锁定 `eol=lf`；若本机曾用 `core.autocrlf=true` 克隆过旧版本，执行 `git add --renormalize .` 或重新克隆后再跑 Root / 向量测试。

下面命令都在仓库根目录执行。注意：Git 源码快照不包含你的私有签名库、`.env`、数据库或语音识别模型权重。

1. **拉取最新代码**（首次用 `git clone https://github.com/xueliymd/sms-relay-hub.git`，已有本地仓库用 `git pull --ff-only origin main` 或 `git switch --detach v1.2.6`）。

2. **只更新服务器容器（本地源码直接重建，保留原数据库与 `.env`）**：
   - 先备份：备份整个 `deploy/.env` 与 PostgreSQL（`docker compose -p deploy exec -T postgres pg_dump -U "$POSTGRES_USER" "$POSTGRES_DB" > backup.sql`，或在服务器上用更新包自带的 `deploy/apply-update.sh` 自动备份+回滚）。
   - 把原服务器的 `deploy/.env` 拷回仓库 `deploy/.env`（不要覆盖已有密钥）。
   - 本地源码直接构建启动：`docker compose -p deploy --env-file deploy/.env -f deploy/compose.yml up -d --build app caddy`（**不要加 `down -v`**，`-p deploy` 必须与线上原 Compose 项目名一致，否则会用空数据库卷！）。
   - 语音模型首次需要下载到容器卷：`docker compose -p deploy --env-file deploy/.env -f deploy/compose.yml exec -T app sh < deploy/download-voice-model.sh`（已下载会自动跳过）。
   - 若在 Windows 本地打包给服务器上传，顺序为：先执行下面的客户端 `publish-update.ps1`（更新 `release-catalog.json` 和 `web/public/assets`）→ 执行 `deploy/package-update.ps1 -Output deploy/dist/sms-relay-hub-update.zip -ReleaseHistory 1`（只打包各端最新一版，约 20MB）→ 服务器按 `UPDATE-1.2.6.md` 执行 `apply-update.sh`（自动先备份再重建镜像，失败自动回滚）。

3. **网页后台本地测试/编译**：
   ```powershell
   cd web
   npm ci
   npm test -- --run
   npm run build
   cd ..
   ```
   正式部署时 `deploy/Dockerfile` 已在镜像内自动执行 `npm ci` 和 `npm run build`，无需手工把 `web/dist` 传服务器。

4. **安卓采集端 App 编译与签名发布**（需 JDK 17+ 与 Android SDK 34/35，签名私钥自备）：
   - 签名配置默认放在 `%USERPROFILE%\.sms-relay\signing\release-signing.properties`（键名为 `RELAY_SIGNING_STORE_FILE` / `RELAY_SIGNING_STORE_PASSWORD` / `RELAY_SIGNING_KEY_ALIAS` / `RELAY_SIGNING_KEY_PASSWORD`；也可直接设置同名环境变量，`manager-android/build-release.ps1` 会自动映射为 `RELAY_MANAGER_SIGNING_*`）。**没有这个私有签名库编出的包，签名不一致无法覆盖安装线上已装 App！**
   - 修改代码后先在 `android/app/build.gradle.kts` 递增 `versionCode` / `versionName`，然后执行：
     ```powershell
     $env:ANDROID_HOME = $env:ANDROID_SDK_ROOT = "C:\你的路径\Android\Sdk"
     $env:JAVA_HOME = "C:\你的路径\jdk-17"
     .\android\build-release.ps1
     .\android\publish-update.ps1 -ApkPath android/app/build/outputs/apk/release/app-release.apk -Notes "更新说明"
     ```
     两个工程均已提交 Gradle 8.9 Wrapper（`gradlew.bat` / `gradlew`），未安装全局 `gradle` 时给脚本传 `-GradleCommand .\gradlew.bat`（在各自工程目录下）或直接运行 `gradlew.bat -p android assembleRelease`（需先配置签名环境变量）。
     `publish-update.ps1` 会校验包名、版本和签名证书 SHA-256（必须与上一版一致，否则旧用户无法覆盖安装），再写入 `web/public/assets/releases/android/<vc>/` 与 `release-catalog.json`。手机端「检查软件更新」读的就是服务器里的这份目录。

5. **安卓管理端 App 编译**：同采集端签名规则，`manager-android/build-release.ps1` → `manager-android/publish-update.ps1 -ApkPath manager-android/app/build/outputs/apk/release/app-release.apk -Notes "更新说明"`。

6. **Root 模块编译与打包**（Go 1.25+，无需 Android SDK / NDK，`modernc.org/sqlite` 纯 Go 实现支持交叉编译）：
   ```powershell
   $env:CGO_ENABLED = "0"
   Push-Location clients/root-module/native/runtime
   go test ./...
   $env:GOOS = "linux"; $env:GOARCH = "arm64"
   go build -tags sqlite_fallback -trimpath -ldflags="-s -w" -o ../../bin/runtime-linux-arm64 .
   $env:GOARCH = "arm"; $env:GOARM = "7"
   go build -tags sqlite_fallback -trimpath -ldflags="-s -w" -o ../../bin/runtime-linux-arm .
   Pop-Location
   # 修改 clients/root-module/module.prop 的 version / versionCode 后：
   .\clients\root-module\pack.ps1
   .\clients\root-module\publish-update.ps1 -ArchivePath clients/root-module/dist/sms-relay-root-module.zip -Notes "更新说明"
   ```
   `pack.ps1` 的 `-Output` 相对路径是按 `clients/root-module` 目录解析的，因此上面保持默认路径最稳妥。

7. **iOS WebMessage 伴生插件打包**（预编译/交叉编译环境按 `clients/webmessage-relay/README.md`；纯 Python 打包校验脚本：`python clients/webmessage-relay/build_package.py --help`）。普通用户无需编译，Release / 平台「演示教程」已提供预编译 deb。

8. **推送 GitHub 前自检**（与仓库 CI 一致）：
   - `powershell -ExecutionPolicy Bypass -File clients/tests/verify_vectors.ps1`（签名向量、Root 行为与文本契约）
   - `powershell -ExecutionPolicy Bypass -File android/tests/ci_workflow_contract.ps1`（以及 `fast_path_contract.ps1`、`subscription_snapshot_contract.ps1`、`rcs_fallback_contract.ps1`）
   - `backend` 下 `.venv\Scripts\python.exe -m pytest -q -p no:cacheprovider`；`web` 下 `npm test -- --run && npm run build`

## 1.1.3：WebMessage 默认 90 秒与两款苹果插件教程（历史备份记录）

**GitHub 备份修订：v1.1.3-r1。** 原 v1.1.3 标签保留，不覆盖历史；r1 修正 Android CI 的 SDK 包名参数、补齐更新包链接到的备份教程，并加入干净环境的后端、前端、客户端与容器构建检查。平台及手机功能版本仍分别为 1.1.3 / WebMessage 0.1.1，已部署用户不必仅为 CI 修复重装。恢复时选 main 或 v1.1.3-r1；发布附件和核验结果以 [Releases](https://github.com/xueliymd/sms-relay-hub/releases) 为准。

- WebMessage 伴生插件 0.1.1：默认上传失败窗口改为 90 秒，RetryWindowSeconds 可在 Filza 中手动设置为 1–180 的整数；旧配置无需改写，成功移除任务、过期不补发、重试不续期，不删除原短信。
- 平台下载按钮、二维码、生成的 plist 和安装文档同步到新版。手机 deb 升级和服务器更新是两件事，升级平台不会自动升级已安装的插件。
- WingCH/Ve 教程补齐官方 **2.3.4 Pre-release** 的 rootless / RootHide deb 直链、二维码、安装流程及新功能；不再漏看预发布 Assets。官方包不含本平台通道，需区分官方 deb 与本平台源码集成构建，后者尚未完成兼容真机验收。
- 保留 1.1.2 的 WS 自动消耗、默认 10 分钟取码及之前的所有本地修复。完整更新包说明见 deploy/UPDATE-1.1.3.md；服务器由用户更新。源码备份、重新克隆与私密配置边界见 [GitHub 备份与恢复](docs/GITHUB_UPLOAD.md)。
- 已通过 USB 核对 iPhone 6 安装 0.1.1、动态库哈希、WebMessage 重载与原配置保持不变；断网 90 秒截止边界和本版生产服务器更新尚未验收。

## 1.1.2：WS 自动消耗与苹果安装教程（历史更新）

- WS 不再只广播：同一码只向一个匹配领取端交付，服务器发送成功自动 claimed，无需脚本 ACK/回调，不依赖第三方提交结果。HTTP 与 WS 原子竞争，避免重复取码；失败不消耗、不续期。
- 取码页每 2 秒同步领取状态，标明“投递中 / 已领取（已消耗）”；与短信已读状态独立。
- 手机插件和既有脚本不需升级；iPhone 6 的安装、配置、新短信上报已核对，手机号采用平台手动绑定。教程补齐 Filza 配置、无桌面图标、下载二维码及 Ve 源码/系统限制。
- 这是保留前面所有本地修复的完整更新。服务器由用户更新，GitHub 尚未推送；详见 `deploy/UPDATE-1.1.2.md` 和 `docs/WS-OTP-CONSUMPTION-2026-11-17.md`。
- “已领取”只表示服务器交付完成；无 ACK 时不能确认对端业务代码处理成功，异常断网/崩溃不承诺端到端 exactly-once。

## 1.1.1：iOS 12 WebMessage 接入（历史更新）

- 已提供 arm64 / rootful 的预编译 deb，不再要求用户自行编译。官方 WebMessage 由 Sileo 安装，本插件作为独立伴生组件。
- 手机只需平台根地址和设备 Token，HTTPS 主动上报，不依赖电脑常开、同一 Wi-Fi 或 WebSocket 客户端。
- 只处理启用后的新入站事件，旧伴生包 0.1.0 的失败内存重试固定最长 180 秒；0.1.1 起默认 90 秒且可配置，均不续期。平台取码仍默认 10 分钟，平台 1.1.2 起 WS 成功投递和 HTTP Claim 成功都会消耗。
- 后台新增设备类型、安装步骤、deb 下载二维码，以及只在本机生成的配置下载。
- 已核对 iPhone 6 / iOS 12.5.8 / Chimera 安装与配置，用户确认新短信入库；尚未覆盖其他机型和 180 秒断网真机边界，上游对 iOS 12 未充分测试。
- 当前安装说明在 clients/webmessage-relay/README.md；旧版记录保留于 deploy/UPDATE-1.1.1.md 和 deploy/UPDATE-1.1.2.md，本次以 1.1.3 说明为准。

## 一键部署

**Linux 服务器（一条命令）**

```sh
git clone https://github.com/xueliymd/sms-relay-hub.git && cd sms-relay-hub && sh deploy/install.sh
```

`deploy/install.sh` 依次做四件事：

1. 初始化 `deploy/.env`——自动生成缺失的安全密钥（`ADMIN_PASSWORD` / `ADMIN_TOKEN` / `DATA_ENCRYPTION_KEY` / `POSTGRES_PASSWORD`），**已有的非空值不会被覆盖**；
2. 跑 `deploy/preflight.sh` 做配置闸门（缺键、端口非法就停下让你先改）；
3. `docker compose -p deploy --env-file deploy/.env -f deploy/compose.yml up --build -d`；
4. 打印容器状态、管理台入口和健康检查命令。

可加 `--skip-preflight`（跳过闸门）或 `--no-build`（不重建镜像）。**脚本幂等，重复执行安全。**

前置条件：Docker Engine + `docker compose` v2 插件。默认入口 `http://<服务器IP>:39300/`，管理员用户名默认 `admin`，密码在 `deploy/.env` 里（bootstrap 生成时会在终端只打印一次）。

**Windows**

```powershell
pwsh -File deploy\bootstrap.ps1
docker compose -p deploy --env-file deploy/.env -f deploy/compose.yml up --build -d
```

**⚠️ 已有数据的服务器做版本更新不要用上面这条**，改用更新包里的 `deploy/apply-update.sh`——它会先备份源码、`.env` 和 PostgreSQL dump，失败时三者一起回退。上线命令单与回滚手册见 `docs/UPDATE-COMMANDS-2026.09.12-platform-fixes.md` 与 `docs/DEPLOY_INCIDENT_RECOVERY_2026-09-12.md`。

**项目当前状态、未完成项与待办**：见 `docs/STATUS.md`。

## 已实现

- FastAPI + SQLAlchemy + Alembic + PostgreSQL 16 持久化。
- Android/Root/Ve HMAC、iPhone Bearer、Root HTTP/WS/MQTT 上报、凭据轮换和设备撤销。
- HMAC 时间窗口与持久 nonce 防重放。
- `(device_id, client_message_id)` 幂等约束；同请求重放返回 `200 duplicate=true`，同键异文返回 `409`。
- 消息正文、发送方、metadata、HMAC 密钥和访问码字段级 AES-GCM 加密。
- 4–8 位访问码识别、默认 10 分钟有效期、API Client 按手机号领取最新验证码、并发 Claim 保护；可用记录到期删除，已领取记录默认保留 1 天后删除。
- 7 天消息保留策略、验证码过期后最多约 60 秒自动清理、管理员手动清理。
- React 管理控制台：设备、消息、访问码、凭据轮换/撤销、保留清理和 API 凭据创建。
- Android 广播即时上传 + Room 加密队列 + WorkManager 失败重试；成功或终态后清空本地发送方和正文密文。
- iOS 快捷指令动作定义、Node 契约测试，以及 Android/iOS 的脱敏协议 smoke 脚本。

## 生产部署

1. 初始化配置（自动生成缺少的安全密钥，不覆盖已有值）：

```powershell
pwsh -File deploy/bootstrap.ps1
```

2. 按需修改 `deploy/.env`：

- `RELAY_SITE`：固定保持 `:80`，负责 `http://服务器IP:39300` 入口。它不是宿主机对外端口，不要改成 `:39300`。
- `RELAY_DOMAIN`：域名双模式开关。留空时只启用 IP/端口；填已解析的真实域名后，Caddy 同时保留 IP/端口入口并自动启用域名 HTTPS。
- `COMPOSE_PROJECT_NAME`：默认不设置。当前产品按单实例部署，Docker Compose 会从 `deploy` 目录推导出稳定项目名；不要手工改成其他值，否则会切到另一个空数据库卷。
- `HTTP_PORT` / `HTTPS_PORT`：服务器宿主机对外端口，默认 `39300` / `39301`。域名使用 `https://你的域名` 不带端口时，把 `HTTPS_PORT` 改为 `443`；保留 `39301` 时域名地址需要写成 `https://你的域名:39301`。
- `APP_PORT`：应用容器内部 FastAPI 端口，默认 `39200`；Caddy 会按同一个 `APP_PORT` 转发到应用容器。
- `ADMIN_USERNAME`：首次登录的管理员用户名，默认 `admin`。
- `ADMIN_PASSWORD`：首次登录的管理员密码；留空时由 bootstrap 自动生成并在终端只打印一次。
- `ADMIN_TOKEN`：兼容现有维护脚本的恢复令牌；管理台不提供填写入口，日常使用用户名和密码登录。
- `DATA_ENCRYPTION_KEY`：32 字节随机值的 base64url 编码。
- `POSTGRES_PASSWORD`：URL 安全的随机密码。
- `OTP_TTL_SECONDS`：访问码默认有效期，当前默认 `600` 秒（10 分钟）；更新脚本会自动把历史默认 `1800` 迁移为 `600`，管理员自定义的非默认值保持不变。
- `DEVICE_COMMAND_PENDING_TTL_SECONDS`：设备未轮询时指令的等待上限，默认 `600` 秒；超时后状态变为 `expired`，不会永久停留在 `pending`。
- `DEVICE_COMMAND_RESULT_TTL_SECONDS`：设备已领取但未回传结果的收口上限，默认 `1800` 秒；期间超过 10 分钟未回传会重新投递，最终仍未回传则变为 `expired`。
- `DATABASE_URL`：例如 `postgresql+psycopg://sms_relay:<password>@postgres:5432/sms_relay`，初始化脚本会根据 PostgreSQL 参数自动生成。

管理台只使用 `ADMIN_USERNAME` + `ADMIN_PASSWORD` 登录；登录后可在右上角修改账号。登录成功后浏览器自动保存短期会话，用户不需要填写管理令牌。`ADMIN_TOKEN` 的后端兼容入口保留给维护脚本。设备使用设备凭据，脚本取码使用单独的 API Client Bearer Token。

PowerShell 可在本机生成 URL 安全随机值：

```powershell
$bytes = New-Object byte[] 32
[Security.Cryptography.RandomNumberGenerator]::Fill($bytes)
[Convert]::ToBase64String($bytes).TrimEnd('=').Replace('+','-').Replace('/','_')
```

3. 启动并查看状态：

```powershell
docker compose -p deploy --env-file deploy/.env -f deploy/compose.yml up --build -d
docker compose -p deploy --env-file deploy/.env -f deploy/compose.yml ps
```

启动或更新前先运行 `deploy/preflight.sh deploy/.env`；Windows 本地可用 `pwsh -NoProfile -File deploy/preflight.ps1 -EnvFile deploy/.env -SkipDocker -SkipDns` 做配置检查。

生产更新必须固定 Compose 项目名。已有服务器若真实数据在 `deploy_postgres_data`，所有 Compose 命令都显式使用 `-p deploy`；不要让 Compose 根据解压目录推导项目名。更新脚本会自动锁定已有项目，并在发现两个项目共用同一份 `compose.yml` 时拒绝更新。双栈、空库、备份恢复和 `message_date` / `received_at` / `created_at` 三个时间字段的详细说明见 `deploy/README.md`。

容器启动顺序为 PostgreSQL 健康检查 → Alembic `upgrade head` → FastAPI 健康检查 → Caddy。默认管理界面是 `http://服务器IP:39300/`；域名解析完成后设置 `RELAY_DOMAIN=你的域名`、`PUBLIC_BASE_URL=https://你的域名`，并将 `HTTPS_PORT` 按需改为 `443`，重启后两个入口同时可用。详细说明见 `deploy/README.md`。

## 开发验证

后端只使用项目内虚拟环境：

```powershell
cd backend
.venv\Scripts\python.exe -m pytest -q
.venv\Scripts\python.exe -m ruff check app tests migrations
.venv\Scripts\python.exe -m mypy app tests
```

前端与 iOS 契约：

```powershell
cd web
npm test -- --run
npm run typecheck
npm run build

cd ..\ios-shortcut
node --test tests\*.test.js
```

## 存储边界

- 服务器生产数据：只使用 `deploy/.env` 中显式配置的 PostgreSQL `DATABASE_URL`，持久化到 Compose 命名卷 `postgres_data`。
- 本地管理台预览：只使用绝对路径 `debug/preview.db`；带管理员令牌访问 `/api/v1/admin/runtime`，用返回的 `database_fingerprint` 确认当前 8000 端口连接的具体库。
- Android 普通应用：加密待发队列位于应用私有 Room 文件 `sms-relay-queue.db`，由 Android 卸载/清除应用数据管理，不是服务器数据库。
- Android Root 模块：配置、游标、spool、inflight 与运行状态位于 `/data/adb/sms-relay`；模块卸载脚本会停止本模块进程并清理该目录和对应 worker 锁。
- Root 读取器的 SQLite fallback 只读取 Android 系统短信库并维护自己的游标，不会创建或切换服务器数据库。

工作区内其他 `.db` 文件视为测试产物或旧离线备份，默认由 Git 忽略；它们只有在某个启动入口显式引用时才可能成为活动库。

## 客户端认证参数

三类凭据不能混用，按客户端填写：

| 客户端 | 上报或取码接口 | 认证参数 | 设备 ID |
| --- | --- | --- | --- |
| iPhone 快捷指令 | `POST /api/v1/ingest/shortcut` | `Authorization: Bearer <iPhone 设备 Token>` | 手机端不填写，服务端从 Token 识别设备 |
| Android 应用 / Android Root | `POST /api/v1/ingest/messages` | 设备 UUID + HMAC 密钥；客户端生成时间戳、nonce 和签名 | 必填，用于选择对应设备密钥 |
| 合宙 724 / Python / 其他取码脚本 | `WebSocket /api/v1/ws/otp`、`POST /api/v1/otp/claim` | Script API Token + 目标手机号 | 不要求；仅在需要进一步限定来源设备时作为可选筛选条件 |

iPhone 设备 Token、Android/Root HMAC 密钥和 Script API Token 是三种独立凭据。脚本取码认证不会要求 iPhone 快捷指令或脚本提交 Android/Root 的设备 UUID。

Root 模块默认使用 HTTP；也可在模块控制台选择 WebSocket 或 MQTT。MQTT 上报使用 `relay/v1/devices/<device_id>/messages` 标准主题，WS/MQTT 失败时可回退到 HTTP 队列。Root 传输配置、Broker 地址和主题约束见 `clients/root-module/README.md`。

## 核心 API

| Method | Path | 鉴权 | 用途 |
| --- | --- | --- | --- |
| `GET` | `/api/v1/health` | 无 | 健康检查 |
| `POST` | `/api/v1/admin/devices` | `X-Admin-Token` | 注册 Android/iPhone 设备 |
| `POST` | `/api/v1/admin/devices/{id}/rotate-credential` | `X-Admin-Token` | 轮换一次性设备凭据 |
| `DELETE` | `/api/v1/admin/devices/{id}` | `X-Admin-Token` | 撤销设备 |
| `POST` | `/api/v1/ingest/shortcut` | iPhone 设备 Bearer | 接收整条快捷指令输入，由服务端生成协议字段和幂等键 |
| `POST` | `/api/v1/ingest/messages` | HMAC 或 Bearer | 接收 Android 或兼容旧客户端构造的完整协议消息 |
| `POST` | `/api/v1/admin/api-clients` | `X-Admin-Token` | 创建 Claim API Token |
| `WebSocket` | `/api/v1/ws/otp` | Script API Token 首帧鉴权 | 实时订阅并接收新 OTP |
| `POST` | `/api/v1/otp/claim` | API Client Bearer | 原子领取一个可用访问码 |
| `GET` | `/api/v1/admin/messages` | `X-Admin-Token` | 消息记录 |
| `GET` | `/api/v1/admin/otps` | `X-Admin-Token` | 访问码状态 |

### 脚本取码流程

1. 设备把新短信上报后，服务端解析出验证码并创建独立的 OTP `id`；OTP 的 `message_id` 只用于关联来源短信记录，不需要脚本提交或展示短信正文。
2. 正常取码使用 `/api/v1/ws/otp`：先发送 `{"type":"auth","token":"脚本 API 令牌"}`，再发送 `{"type":"subscribe","phone_number":"+8613800138000"}`（`phone_number` 必填；`device_id`、`sim_slot`、`sender`、`keyword` 为可选附加筛选）。平台只推送订阅后新产生并匹配的验证码，不发送短信正文。
3. **按手机号匹配规则（手机号必填 + 精确优先 + 绑定设备模式三兜底）**：
   - **流程闭环**：脚本用号码 A 提交上游 → 上游给号码 A 下发短信 → 手机（含模式三）收到后连同设备 ID（`device_id`）一起上报平台 → 脚本向平台传 `phone_number=A` 取码。平台先用号码 A 在「设备 SIM 绑定手机号」（`device_sim_profiles`）里查出绑定在哪台设备上，再取这台设备收到的验证码。
   - **第一优先（精确匹配）**：短信已识别出接收手机号时，严格按 `receiving_phone == phone_number` 匹配；卡 2 已识别号码的验证码绝不会推给卡 1 的脚本。
   - **第二优先（模式三「未设置」兜底）**：当精确池当前没有可领取的码时，平台自动从**绑定了该 `phone_number` 的设备**中取**最新一条接收号码为「未设置」的验证码**推送给脚本或供领取。解决模式三分不清卡槽导致一直「待领取」的问题。其他没绑定该号码设备上的「未设置」短信不会被领走。
   - **隔离边界**：语音通话转写记录（`source=voice_call`）保持严格卡槽隔离、不参与跨卡槽兜底。
4. 断线重连后可调用 `POST /api/v1/otp/claim`（JSON：`{"phone_number":"..."}`，可选 `device_id`、`sim_slot`、`sender`、`keyword`）或 `GET /api/v1/otp/claim.txt?phone_number=...` 补取，`Authorization: Bearer ...` 使用同一个脚本 API 令牌。返回 `code`、`otp_id`、`message_id`、`device_id`、`sim_slot`、`created_at`、`expires_at`。
5. `phone_number` 为必填参数（缺失或空字符串返回 `422 phone_number_required`）；`device_id`、`sim_slot`、`sender` 和 `keyword` 是可选附加筛选条件（`sender`、`keyword` 不区分大小写包含匹配）。没有可用记录时返回 `404 otp_not_available`。
6. 更旧但仍有效的 OTP 不会因领取最新一条而被批量删除，所以脚本不能持续轮询 Claim。在线时保持 WebSocket；断线恢复只 Claim 一次，并由客户端按 `otp_id`/`created_at` 去重过滤。
7. 可用 OTP 到期立即清理；成功领取的 OTP 保留 24 小时后清理。无论 WebSocket 成功投递还是 HTTP Claim 成功，平台都会自动把该取码记录标为「已领取（已消耗）」并把来源短信标为「已读」，无需脚本额外回执或 ACK 接口，后台「消息」与「取码记录」约 2 秒内同步显示。
8. WebSocket 首帧认证和首次手机号订阅分别有 10 秒超时；订阅后 3 分钟没有客户端活动会自动断开。每条控制帧限制为 8 KiB，只允许一次订阅，客户端应在 3 分钟内发送应用层 `{"type":"ping"}` 保持连接；仓库中的合宙和 Python 客户端默认每 25 秒发送一次。
9. 连续使用无效脚本令牌的同一 IP 达到 5 次后会暂时锁定脚本认证；快捷指令、Android 和 Root 的设备上报认证不经过这个脚本令牌锁定。

### 1.2.16 全链路取码与上报提速

- **SIM 绑定手机号反查索引化**：`device_sim_profiles.phone_lookup_hash`（迁移 `0013` 自动回填）+ 2 秒进程内短缓存，反查从「全表 AES 解密逐行比对」变为索引直查（热缓存命中约 **0.01ms**）。
- **数据库原子抢占、去进程全局锁**：HTTP `claim` 与 WS `reserve_otp_delivery` 不再持有 `self.lock` 和 `BEGIN IMMEDIATE` 长事务；按消息入库时间索引取最近候选 → 仅按需解密字段 → 单条条件 `UPDATE otps SET status=... WHERE status='available'` 原子抢占（跨进程、跨实例也只交付一次）。
- **SQLite WAL 并发读写 + 同号码分片锁**：SQLite 开启 WAL，网页 2 秒轮询不再阻塞短信上报入库；同一手机号并发领取本地分片排队，避免多线程抢同一批候选空转。
- **去掉热路径全库清理与重复查库**：列表查询用 SQL 过期过滤替代每次全表 `DELETE`（物理清理由后台周期执行且非阻塞）；取码记录列表只取最近 500 条；`store.ingest` 直接在内存构造 OTP 推送事件，不再回库二次解密。
- **采集端 `1.0.41 (42)` 发送提速**：新到内存短信直接优先并发发 HTTP，不再先发前查询解密最多 128 条本地积压队列；模式三通知的卡槽线索与 SIM 名称匹配移到后台线程并加 15 秒短缓存。
| `POST` | `/api/v1/admin/retention/run` | `X-Admin-Token` | 立即执行保留清理 |

所有错误统一为 `{"error":{"code":"...","message":"..."}}`。设备密钥和 API Client Token 只在创建或轮换响应中显示一次，不会出现在列表接口。

## 客户端与验收

- Android：`android/README.md`、`android/docs/private-distribution.md`、`android/docs/real-device-validation.md`。
- 会话接替审查报告：`docs/SESSION_01A06BD1_HANDOFF.md`。
- iPhone 快捷指令：`ios-shortcut/README.md`、`ios-shortcut/shortcut-definition.md`、`ios-shortcut/VALIDATION.md`。
- iPhone Ve 2.3.4 集成：`clients/ve-tweak/README.md`、`clients/ve-tweak/patches/README.md`（源码级验证，真机验收仍需 Theos/越狱设备）。
- Android 协议 smoke：`tests/android_ingest_e2e.ps1`。
- iPhone 协议 smoke：`ios-shortcut/smoke.ps1`。
- 通用脚本 WebSocket/Claim 客户端：`clients/script_api/otp_client.py`。
- 通用脚本真实 TCP 端到端测试：`backend/tests/test_script_api_network.py`。

smoke 脚本只打印状态码与错误代号；不会输出令牌、设备密钥、发送方或消息正文。真实凭据仅通过环境变量注入。

## 当前验证边界

本仓库的后端 pytest、Ruff、mypy、前端 Vitest/TypeScript/生产构建、iOS Node 契约和 PowerShell 语法均可自动验证。PostgreSQL/Caddy 容器启动需要本机 Docker；Android APK、WorkManager 行为和真机接收需要 JDK 17、Android SDK 与授权测试设备；iOS 自动化需要真实 iPhone。缺少这些外部条件时只能标记为“尚未执行真机/容器验收”，不能据此宣称端到端完成。
