# SMS Relay Hub 1.2.4：三端转发提速、保活修复与统一浅色 UI 完整更新包

这是**完整服务器更新包**（`sms-relay-hub-update-1.2.4.zip`），不是只改某一个页面的增量补丁。包内包含当前后端、数据库迁移、前端、部署脚本、发布目录索引，以及三端最新客户端安装包（只带每端最新一版，不塞历史旧包，避免更新包和镜像无限膨胀）。

## 包内对应的客户端版本

| 端 | 版本 | 发布目录（服务器在线更新/网页下载同源） |
| --- | --- | --- |
| 安卓采集端 App | `1.0.33`（versionCode `34`） | `/assets/releases/android/34/Relay-SMS-Forwarder-1.0.33.apk` |
| 安卓软件管理端 App | `1.0.15`（versionCode `16`） | `/assets/releases/manager/16/Relay-Hub-Manager-1.0.15.apk` |
| Root 模块 | `0.3.19`（versionCode `31`） | `/assets/releases/root/31/sms-relay-root-module-0.3.19.zip` |

## 本次主要改动

- **安卓采集端 App**
  - HTTP 改为共享 OkHttp 连接池（读完响应体归还 socket 复用，不再每次重新 TCP+TLS 握手）；指令轮询、指令回传、语音上传、在线更新全部复用同一连接池。
  - 收到广播立即异步预热连接；SIM 卡槽/号码快照改为 60 秒 TTL 缓存（换卡/订阅变化自动失效，支持仅带 slot 的广播命中缓存）；HMAC `Mac`/`SecretKeySpec` 与本地加密 `Cipher` 复用。
  - 本地加密入库与 HTTP 上传并发执行（入库 Future 在标记已上传前才等待，防先标记后落库漏标）；内存队列与数据库队列统一去重合并、4 路并发上传；短暂失败除 WorkManager 退避外增加有限次数的 2 秒起快速重试，网络恢复立即补传。
  - 保活与磁贴：前台服务 `stopWithTask=false`；最近任务划掉后服务不被杀，且异常销毁时走「延迟 AlarmManager（精确失败自动降级非精确）+ WorkManager 10 秒兜底」双通道复活；开机/`QUICKBOOT_POWERON`/应用覆盖安装自启；磁贴 `onTileAdded` 与展开通知栏自愈；转发开关 `.commit()` 同步落盘防瞬杀丢状态；用户主动暂停时不复活。
  - 新增「后台隐藏」持久开关（不在最近任务显示卡片，后台转发照常运行），保留「立即隐藏卡片」单次按钮。
  - UI 保持浅色 GKD 风格（底部「首页 / 权限与设置」文字+图标导航），状态栏底色与窗口背景统一为 `#F7F8FC` 防白色光圈/白边；修复「接听与录音权限」按钮折行、语音状态显示「验证码 null」（无验证码时显示转写摘要）。
- **Root 模块**
  - 短信 provider 批量行读取（一次 `content query` 替代每条短信 8 次逐字段子进程，异常自动回退逐字段路径）+ SIM 信息磁盘缓存（60 秒 TTL）。
  - 共享 HTTP Transport/TLS Session 缓存/连接池、DNS 解析缓存与一次 `getprop` 读取；新增本地常驻上传守护进程复用 HTTP 长连接/持久 WS 连接，脚本 `sms-relay-upload` 原 HMAC/awk/curl 契约不变（守护进程不可用时自动回退原路径）。
  - 本机 Web 控制台（`http://127.0.0.1:35000`）改为与安卓 App 同风格的浅色卡片 + 底部四栏导航（首页 / 配置 / 高级 / 日志），完整保留原配置、指令、语音、在线更新与诊断功能；`action.sh` 排版整理、显示配置目录绝对路径并支持手动输入路径。
- **短信中转平台后端**
  - 各 ingest 入口的数据库写入放到工作线程执行（不阻塞 asyncio 事件循环）；落库提交后立即返回 HTTP 响应 / WS `accepted` ack，OTP 推送（WebSocket 订阅）与管理端广播改后台并行投递，不再阻塞设备上传响应；WS 取码订阅仍能实时收到推送并正常登记/结算预留。
  - 管理端 `/admin/messages` 在不带 `sender`/`keyword` 的普通翻页时改为 SQL `offset/limit`（不再全量读进内存再切片）；关键词语义与全站一致为正文关键词（先过滤再分页）。
  - 平台版本号统一为 `1.2.4`（代码默认值、compose、`.env.example`、更新脚本迁移值一致）。
- **安卓软件管理端 App（`1.0.15` / `versionCode 16`）**
  - 整体改为与采集端一致的浅色 GKD 风格：浅灰白底 `#F7F8FC` + 深色状态栏/导航栏图标、单层大标题页头、白底圆角卡片与线性图标、底部五栏图标+文字导航（短信 / 语音 / 设备 / 平台 / 接口），安全区（状态栏/刘海/底部手势条/键盘）防遮挡。
  - 短信页新增**正文关键词搜索**：走服务端 `/admin/messages?keyword=` 全库搜索（非只搜当前页），支持回车/点按钮搜索、一键清除回到实时 WS 列表、搜索结果分页加载、切换设备/SIM 时带关键词重查、匹配实时消息并入结果；搜索态批量删除只删除当前展示的搜索结果并在确认框写明范围。搜索输入框不会被实时刷新覆盖，旧请求晚返回不会覆盖新关键词结果。

## 服务器正式更新步骤（无 XXXXXX 占位符）

先通过宝塔文件管理把下面两个文件上传到服务器 `/root`（如果放在别的目录，把命令里的 `/root` 改掉即可）：

- `sms-relay-hub-update-1.2.4.zip`
- `sms-relay-hub-update-1.2.4.zip.sha256`

在宝塔终端或 SSH 终端按顺序执行（**安装目录沿用 `/root/relay`、Compose 项目 `deploy`，不是 `/root/relay` 的话只改最后一条命令最后的参数**）。

### 第 1 步：先清理构建缓存与悬空镜像（防止磁盘不足导致构建失败）

你之前下载语音模型时出现过 `No space left on device`。下面三条只清理 Docker 构建缓存、悬空旧镜像和超限系统日志，**不会删数据库卷、不会删运行中的容器和镜像**：

```sh
df -h /
docker builder prune -af
docker image prune -f
journalctl --vacuum-size=200M 2>/dev/null || true
df -h /
```

确保 `/` 至少有 3GB 可用空间再继续。不要执行 `docker compose down -v` 或 `docker volume prune`。

### 第 2 步：校验、解压并正式更新

整段直接复制执行（固定目录名，没有需要手改的 `XXXXXX`）：

```sh
(
  set -eu
  cd /root
  sha256sum -c sms-relay-hub-update-1.2.4.zip.sha256
  if [ -e /root/relay-update-1.2.4 ]; then
    mv /root/relay-update-1.2.4 "/root/relay-update-1.2.4.old.$(date +%s)"
  fi
  mkdir -p /root/relay-update-1.2.4
  unzip -q /root/sms-relay-hub-update-1.2.4.zip -d /root/relay-update-1.2.4
  sh /root/relay-update-1.2.4/deploy/apply-update.sh /root/relay
)
```

更新脚本会自动：识别正在运行的 Compose 项目（`deploy`）→ 备份旧源码、`deploy/.env`、发布目录和 PostgreSQL 备份到 `/root/relay-update-history/` → 保留原 `.env` 和数据库卷 → 迁移新环境变量默认值 → 重建 `app` 镜像并等待健康检查。失败会自动回滚旧代码与数据库。

### 第 3 步：更新后核对

```sh
docker compose -p deploy --env-file /root/relay/deploy/.env -f /root/relay/deploy/compose.yml ps
curl -fsS http://127.0.0.1:39300/api/v1/health
curl -fsS 'http://127.0.0.1:39300/api/v1/releases/android/latest'
curl -fsS 'http://127.0.0.1:39300/api/v1/releases/root/latest'
```

（如果 `HTTP_PORT` 不是默认 `39300`，看 `deploy/.env` 里的 `HTTP_PORT` 改端口；也可以直接访问面板域名核对 `/api/v1/health` 和网页底部版本 `1.2.4`。）

### 可选：本地语音识别模型（本地识别需要，云端识别不需要）

本地 SenseVoice 模型查找目录为 `/data/voice-models/sensevoice-small-int8`（数据库里若改过本地模型目录，以面板「语音」设置为准）。若还没下载成功，**不要再用往 `/tmp` 写压缩包的内联脚本**，服务器更新完成后直接执行仓库自带脚本（直接写入挂载卷 `voice_models`，不占 `/tmp` tmpfs）：

```sh
docker compose -p deploy --env-file /root/relay/deploy/.env -f /root/relay/deploy/compose.yml exec -T app sh < /root/relay/deploy/download-voice-model.sh
```

下载完成后在管理端「语音」页查看本地模型状态是否 ready。内存较小的机器可在「语音」设置把识别线程数保持默认 2，或选择「本地优先 + 云端兜底 / 仅云端」。

## 更新服务器后，三端怎么更新

服务器更新完成后，三端的最新安装包已经在服务器的 `/assets/releases/...` 与 `/api/v1/releases/<platform>/latest` 上就绪：

1. **安卓采集端 App（1.0.33）**
   - 在线更新：打开 App →「运行状态与版本更新」→「检查软件更新」→「下载并安装更新」（校验 versionCode、文件大小、SHA-256 与签名证书指纹一致后调起系统安装）。
   - 或网页教程页点「下载 Relay短信转发」按钮下载安装，也可直接用电脑 `adb install -r Relay-SMS-Forwarder-1.0.33.apk` 覆盖安装（签名与旧版一致，配置保留）。
2. **安卓软件管理端 App（1.0.15）**
   - 在管理端原有的「检查更新」入口在线更新（读取 `/api/v1/releases/manager/latest`），或在面板发布记录/教程页下载 `Relay-Hub-Manager-1.0.15.apk` 覆盖安装（签名一致，平台配置保留）。
3. **Root 模块（0.3.19）**
   - 在线更新：在 Root 模块控制台（本机 `http://127.0.0.1:35000` 或 `action.sh` 显示的地址）点「检查更新 / 在线更新」，会从已配置的 `base_url` 请求 `/api/v1/releases/root/latest` 下载 zip、核对 SHA-256 后安装并重启模块脚本；若旧版模块尚未带在线更新修复，先在 Magisk / KernelSU / APatch 里手动刷入 `sms-relay-root-module-0.3.19.zip`，以后版本即可用在线更新。
   - 更新 Root 模块后若脚本未自动重启，执行模块 `action.sh` 的重启服务选项，或在管理器里重启模块服务；**不需要重启整机**（若刷机管理器要求重启，按其提示）。

## 边界与注意

- 本机 Windows 没有连接手机时，APK/模块只做了编译、单元测试、契约测试与包完整性核验，**未宣称真机已验证**；装好后请发一条普通测试短信查看采集端「最近上报」里的「广播到响应 / HTTP」耗时（暖连接下应明显下降）。
- 划掉最近任务后服务继续运行；部分国产 ROM（小米/红米、OPPO/一加/realme、vivo 等）还需在「权限与设置」里把「电池优化」设为不限制、「省电/自启动」设为允许自启动，否则系统强力清理（一键清理后台进程）仍可能杀掉进程。
- 「后台隐藏」开启后最近任务不再显示本应用卡片，需要从桌面图标重新打开主界面；关闭该开关即恢复在最近任务显示。
- 本次不包含数据库 schema 迁移（保留 1.2.x 现有迁移），取码 10 分钟有效期与领取后消耗逻辑保持不变。
