# WebMessage 主动上报接入记录

> 下方“执行方案 / 待上线验收”是历史快照，其中 180 秒为旧插件固定值。2026-11-18 已安装 0.1.1、默认 90 秒并支持配置；最新事实见 WEBMESSAGE-RETRY-90S-2026-11-18.md。平台 1.1.3 的服务器部署仍由用户执行。

## 2026-11-17：执行方案

用户已授权分步操作，并明确服务器更新由用户自己执行；本轮继续准备安装包和配套平台更新包，不登录或安装手机。GitHub 推送保留到用户测试通过之后。

1. 本地检查并构建 arm64 / iOS 12.0 的伴生 `.deb`，先补齐安装、配置和卸载脚本。
2. 完成后台 `ios_webmessage` Bearer 接入、设备创建、教程和下载资源。打包时排除工具链、虚拟环境和任何私密配置。
3. 生成原有平台的完整更新包，通过已有 `apply-update.sh` 备份并更新生产实例，核对健康状态和新增接口。
4. 通过已有 OpenSSH 通道确认 iPhone 型号、系统、越狱状态与依赖，再安装官方 WebMessage 和伴生插件；仅重载 WebMessage 进程。
5. 新短信入库、去重、出站拒绝、3 分钟过期做真实验证。缺少连接信息或设备操作时明确记录，不能将离线测试写成真机成功。

### 已确认的约束

- iPhone 6 / iOS 12.5.8 / Chimera，使用 rootful `iphoneos-arm` 包。
- 只接受实时回调给出的 GUID，通过只读 SQLite 查询这一条入站消息，无历史扫描。
- HTTPS 主动 POST，手机端仅配置地址与 Bearer Token。公网拒绝明文 HTTP；私网 IPv4 可以测试。
- 内存重试窗口自首次回调起 180 秒，重试不续期；成功和永久失败即时删除。时钟使用包含休眠的单调时间。
- `.deb` 必须通过结构、架构、最低系统版本、动态库依赖和签名检查。
- 不在文档、测试日志或公共产物内保存短信、手机号、SSH 口令、设备标识和 Token。

### 上游证据

- 官方源：<https://sgtaziz.github.io/repo>，WebMessage 0.6.2。
- 官方包 SHA-256：`8a5fb8790289fc33a09861f1f6584a4054a2bcbbc832f160f5535a961eb71f9a`。
- 官方守护进程 `/usr/bin/WebMessage`，LaunchDaemon `com.sgtaziz.webmessage`，运行用户 root。
- `IPCSender.m` 中 `IPCWatcher.handleReceivedTextWithCallback:` 接受短信 GUID；上游在没有 WebSocket 客户端时不处理短信正文，伴生插件独立处理该回调。

### 当前验证状态

- 本轮完整后端回归 281 项通过，前端 84 项通过；前端生产构建通过。
- WebMessage 专项覆盖正常上传、重复、出站拒绝、无效凭据、类型隔离、GUID 冲突及只在后台绑定手机号后的取码/不复活。
- 更新脚本真实 shell + 隔离 Docker stub 验证：成功等待健康、版本推进、保留自定义配置；健康失败恢复源码/.env/数据库的分支通过。不是生产 Docker 启动验证。
- arm64 动态库以 iOS 12.0 为目标，启用 ARC、Wall/Wextra/Werror 与 availability 检查；Debian 采用旧 dpkg 可用的 gzip tar。
- deb 核验包含注入白名单、脚本权限、Mach-O 架构与最低系统、系统动态库依赖、ad-hoc 签名页哈希；不代表 iOS 运行验证。

- 前轮后端及源码合约检查 124 项通过；不代表 iOS 运行验证。
- 本轮已下载并校验 Windows LLVM 19 工具链和 iPhoneOS 16.5 SDK，将部署目标设置为 12.0。
- 当前尚未更新服务器或安装手机。

### Snapshot：待上线验收

- 手机配置只包含 Enabled / BaseURL / Token，在一次性凭据区本机生成；不进入公共 QR 或源码。
- 上游仍开放 8180 的 REST/WS 服务，安装前后需设置独立密码并禁止公网映射；伴生插件不使用 WebSocket。
- 官方 receivedText 回调过滤了带 oldMsg 的修改事件，但上游的进程探活与 iOS 12 初始化仍需真机确认。
- 本轮未使用 SMServer12/smsrelay3，未进行 respring 或系统重启。
- 测试用 Python 解释器按用户要求为既有 3.13；项目旧 .venv 的 3.12 扩展不兼容，依赖改为 .work 中的隔离目录，不改用户全局环境。
- 构建器与打包器排除 .work、虚拟环境、node_modules、数据库、私密配置和旧服务器包，服务器包仍包含全部当前平台源码及客户端资源。

### Snapshot：手机安装已核对，后续只更新平台取码

- Time / Scope：2026-11-17；USB / Filza 只读检查 iPhone 6、iOS 12.5.8、Chimera rootful。
- 官方 com.sgtaziz.webmessage 0.6.2 与伴生 com.smsrelay.webmessage 0.1.0-1 均为 install ok installed。
- 0.1.0-1 修复的是早前私人包安装脚本依赖缺失，伴生动态库不变；无需重复安装或降级到公共 0.1.0。
- 设备配置 Enabled / BaseURL / Token 与本机私密配置语义一致，未在文档保存配置原文；OpenSSH 服务可连接不等于已免密登录。
- 官方 8180 服务在该机回退到 HTTP，并有独立访问密码；与伴生插件 HTTPS POST 上报无关，禁止公网映射。
- 用户随后提供新短信进入平台的证据，接收手机号已手动绑定；这不是平台替第三方确认奖励到账。
- 两款上游无现成本机 SIM 号码查询接入。用户明确选择手动绑定，不再继续手机读号实验。
- Gap：没有真机覆盖 180 秒断网/休眠边界或所有运营商；不能把电脑上的测试写成这些场景已完成。
- Next：按 docs/WS-OTP-CONSUMPTION-2026-11-17.md 完成平台 1.1.2；用户更新服务器后，用新短信和现有 WS 脚本验收 claimed。当前不操作手机、不连接服务器、不推 GitHub。
