# WebMessage 手机上传窗口：90 秒与手动配置

> 以下是 1.1.3 交付前后的历史验收快照。后续 GitHub 备份/回拉与清理流程见 GITHUB_UPLOAD.md；当时“未推送”不代表之后没有发布。

## 已确认范围

- 用户要求：当前通过 USB 连接的 iPhone 6 改为 90 秒，并支持以后手动配置。只改手机伴生插件，保留官方 WebMessage、平台地址和 Token，不重启整机、不注销、不改平台 10 分钟取码窗口。
- USB 只读核对：iPhone 6 / iOS 12.5.8，官方 WebMessage 0.6.2、伴生插件 0.1.0-1 均为 install ok installed；Filza 文件服务可用。
- 旧版本在动态库内固定 180 秒，现有 plist 只有 Enabled、BaseURL、Token；仅修改 plist 无法改变旧动态库。

## 实施计划

1. 伴生插件升级为 0.1.1，默认 90 秒；增加可选整数 RetryWindowSeconds，允许 1–180 秒，缺失或非法值回退 90 秒，不出现无限重试。
2. 每条新短信在首次入队时固定本条窗口，计时仍从首次事件开始并包含休眠；重试不续期，修改配置只影响后续新短信，成功或永久失败移除任务，不删除原短信。
3. 老配置缺少新字段也能以 90 秒运行；不改写或打包当前设备凭据。更新首次安装模板、下载配置生成器和教程，为后续手动设置提供字段。
4. 维护脚本保留已有配置，只重载 WebMessage daemon，提供不含凭据的安装报告。复用已验证的 Chimera 重载回退方式。
5. 验证实际 C 窗口算法、前端配置生成、安装脚本和 deb 的架构/签名/条目；传至手机后核对文件哈希，由 Filza 安装（没有可用已认证 SSH 时需用户点击一次）。
6. 安装后通过 USB 核对 dpkg、动态库哈希、安装报告及实际配置的有效窗口；不收集短信正文或真实业务验证码，不把离线测试当成真实断网边界验收。

## 状态

- 已完成：0.1.1 新包构建、签名/架构校验、USB 上传及安装后核验；见下方证据。
- 已完成：平台 1.1.3 本地全量回归、两款苹果教程同步、完整包逐文件与下载核验；最终文件校验值见包旁 .sha256 与 .verification.json，生产服务器仍由用户更新。
- 本轮不操作服务器或 GitHub；Ve 的兼容机型安装包任务尚未完成，不在本次手机变更中混装。

## Snapshot：2026-11-18 / USB / 0.1.1 安装

- 原生生产 C 头 RetryPolicy.h 的主机测试及真实 postinst 外部工具隔离测试：26 passed；不是仅模拟一份重试算法。
- iOS 交叉编译开启 -Werror，目标 arm64 / iOS 12.0；显式链接 CoreFoundation，使用 ldid ad-hoc 签名。
- 公共 deb 31,078 字节，SHA-256：7304646142ab5b07780055d899fdd9b921ad9b75dcd3e0a0448ab511004868e5。
- USB PUT 后 GET 回读哈希一致，包内无平台地址/Token；用户在 Filza 点击安装，本机未执行 SSH 或手机 UI 操作。
- 安装后 dpkg：官方 com.sgtaziz.webmessage 0.6.2 与 com.smsrelay.webmessage 0.1.1 均为 install ok installed。
- 手机动态库 88,992 字节，SHA-256：5d0133c8c85bb0e6a95e0fa10cfd60c9cc1e4daf81c4f3f886b221d949806bdc，与新 deb 动态库一致。
- 安装报告 daemon_reload=kickstart_ok，存在新 PID；原配置字节与安装前一致，Enabled=true、无 RetryWindowSeconds，因此有效默认值为 90 秒。只保存不可逆对比指纹，不落盘/打印真实 Token、URL 或短信。
- USB 无凭据健康探测：官方 8180 HTTP OPTIONS=200、未认证请求=403，服务正常应答。官方本地 TLS 仍有历史 SSLEOFError / HTTP 回退，不更改证书或暴露到公网，手机向平台的 HTTPS 验证未放宽。
- Gap：未发送新短信、未主动断网测试 90 秒截止，未登录生产服务器；不能以安装核验代替这些端到端结果。

## Snapshot：2026-11-18 / Ve 官方下载与教程

- 初次仅查询 /releases/latest 返回 2.2，漏掉预发布；用户指出 2.3.4 Assets 后纠正。实际读取浏览器全部 Releases 页面确认 2.3.4 Pre-release 的两个 deb、BUILD-INFO、RUNTIME-VERIFICATION 和 SHA256SUMS，禁止继续称“官方 2.3.4 只有源码”。
- 下载 2.3.4 的五个发布附件，逐一对照 GitHub asset digest 与 SHA256SUMS 一致；原始 GitHub 下载有网络超时，改用官方 assets API 的 octet-stream 下载成功，未关闭 TLS 校验。
- 两份 deb 解包读取 control，均为 2.3.4 / firmware >=14.0，分别 iphoneos-arm64（rootless）和 iphoneos-arm64e（RootHide / Relaxin），没有执行包内代码。
- rootless deb 163,052 字节，SHA-256：287bdb3e447a702c3ab2f2d0e603500b9d19deb9be171955b6657fbf5500766e。
- RootHide deb 158,912 字节，SHA-256：8125c97dfec6d6bda83c2fc9ea969a427b46ee920579f0844c4228efba703e9d。
- BUILD-INFO 指向发布源码 c71140e99930692c3b71f58b4717759f9813de0c；本平台补丁继续固定原审查基准 a69204defc3e7fb6b14638f32dc8225807655aa9。下载发布源码及两份动态库未找到 SMSRelayClient / com.smsrelay.ve / 本平台 ingest 路径，不能把官方 deb 当成已集成版。
- 网页教程新增官方 deb 直链、两个二维码、SHA 校验与源文件/安装包区分；完整中文安装说明同步到公开 README 和源码 ZIP。
- 官方包不含本平台通道；中转需要已打补丁构建 + 私密 HMAC plist。Ve 没有 WebMessage 的 90 秒队列，未做兼容 Ve 真机集成验收。

## Snapshot：2026-11-18 / 本地回归与完整包交付

- 后端与 WebMessage 生产 C 策略 / 安装器回归合计 341 passed；前端 9 个测试文件、90 tests passed，TypeScript / Vite 生产构建成功。Starlette/httpx 有一项弃用提示，不是测试失败。
- 完整客户端签名向量、Root POSIX 行为、Ve 静态契约回归通过。旧脚本把中文 Markdown 当成非法 ASCII 的问题已复现并修复：仅 Markdown 允许合法 UTF-8，源码/补丁继续限定 ASCII，BOM、CRLF、缺失尾换行与非法 UTF-8 继续拒绝。新增 10 项文本契约回归并接入完整向量检查。
- 完整 ZIP 共 173 个文件；172 个与当前工作区源文件逐字节一致，唯一有意差异为仅保留各客户端最新版的发布索引。所有条目 CRC、正斜杠/ASCII 路径、无重复条目及私密路径排除检查通过。
- 对比上一份 1.1.2 完整包，没有丢失旧包条目；除版本设置之外的后端业务代码及数据库迁移共 36 个文件保持字节一致，保留 WS 自动消耗和并发防重复领取修复。
- Android 1.0.23、管理端 1.0.12、Root 0.3.11 的目录索引、大小和 SHA-256 一致；0.1.1 WebMessage deb 内 README、安装脚本与源码一致，动态库身份和 ad-hoc 签名页校验通过。
- 用仅监听电脑回环地址的临时 HTTP 服务实际请求构建后的 deb、SHA 文件、两份教程、Ve 源码 ZIP：5 项均 HTTP 200 且与包内文件逐字节一致。构建 JS 引用 0.1.1、RetryWindowSeconds 及两种官方 2.3.4 deb 的精确地址；服务验收后关闭。
- 包内不含手机私密 plist、PRIVATE/REPAIR 包、SDK、node_modules、.work、数据库或嵌套旧服务器包；完整包约 18.6 MB，不是仅教程增量。验包详细结果在 deploy/dist 下，不回填哈希造成自引用。
- 边界仍未改变：没有执行生产更新、没有推送 GitHub、没有再发真实短信或测试真实断网 90 秒截止；没有把 Ve 官方包宣称为已验收的本平台集成 deb。
