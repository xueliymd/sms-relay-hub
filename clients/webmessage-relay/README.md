# SMS Relay for WebMessage 0.1.1

面向 **iPhone 6 / iOS 12 / Chimera rootful 越狱**的独立伴生插件。使用官方 WebMessage 的实时入站事件，将单条新短信通过 HTTPS 主动提交到 SMS Relay Hub。不需要电脑常开、同一 Wi-Fi、隧道或 WebSocket 客户端。

**验证边界：** 旧伴生包 0.1.0-1 已在 iPhone 6 / iOS 12.5.8 / Chimera 上通过 USB / Filza 核对安装与配置，用户确认过新短信到达平台。本版 0.1.1 增加可配置的上传窗口，默认 90 秒；原生算法、安装脚本及安装包检查不等于断网 90 秒边界已真机验收。上游说明支持 iOS 12–14，但作者注明 iOS 12 未充分测试。

**升级分两处：** 要把手机从固定 180 秒改成默认 90 秒，安装本版 0.1.1 deb；安装会保留已有平台地址、Token 和配置，无需卸载官方 WebMessage、重新创建设备或轮换凭据。要让后台下载按钮、二维码、配置生成及教程也提供新版，请更新平台至 1.1.3。只升级服务器不会自动升级手机，单独给旧 0.1.0 / 0.1.0-1 配置加字段也不会改变其固定 180 秒逻辑。

平台 1.1.2 的 WS 自动消耗修复在 1.1.3 中继续保留，与本次手机上传窗口独立；既有短信接收接口无需为 90 秒调整。

## 先分清：deb 安装插件，plist 连接平台

| 文件 | 从哪里取得 | 在 Filza 中怎么做 | 是否私密 |
| --- | --- | --- | --- |
| `com.smsrelay.webmessage_0.1.1_iphoneos-arm.deb` | 教程的“下载 WebMessage 伴生插件 .deb”或公开下载二维码 | 打开，点击“安装”；已有旧版时直接升级 | 包内没有你的 Token |
| `com.smsrelay.webmessage.plist` | **后台添加 iOS WebMessage 设备后，点击“下载 WebMessage 配置”** | 复制到指定 Preferences 目录，设置权限，**不是点击安装** | 含该设备 Token，不能公开分享 |

**手动 Filza 导入的就是第二行的 plist。** 它不是 deb，不是 IPA，也不是要在系统“描述文件”中安装的 mobileconfig。首次安装 deb 并不会自动知道你的平台地址和 Token；先装插件，再导入自己的配置。已连接平台的旧版手机只升级 deb，不覆盖现有配置。

## 先更新后台

平台 1.1.1 已包含 ios_webmessage 设备类型和 POST /api/v1/ingest/webmessage 接口；**WS 发送成功自动消耗需要平台 1.1.2**。旧版只更新手机不能修复服务器取码状态。后台“设备 → 添加设备”选择 **iOS WebMessage**，认证自动选择 Bearer。

平台 1.1.3 创建或轮换凭据后点击 **下载 WebMessage 配置**。文件名是 com.smsrelay.webmessage.plist，包含 Enabled、BaseURL、Token、RetryWindowSeconds 四个字段。配置在浏览器本机生成，不上传第三方，不放进公共二维码。已有三字段配置继续可用，0.1.1 缺少新字段时默认 90 秒，不用为了添加字段而轮换凭据。

### 配置会自动填好什么？

**会自动填写，准确时机是点击“下载 WebMessage 配置”时，而不是安装 deb 时。** 页面读取平台提供的公网地址和刚生成的设备凭据，生成可直接导入的 plist；不是扫描服务器 IP，也不需要提供服务器 SSH 账号。

| 字段 | 自动填写的内容 |
| --- | --- |
| `Enabled` | `true`，启用上报 |
| `BaseURL` | 优先使用服务器的 `PUBLIC_BASE_URL`；没有配置或页面尚未取得运行信息时，使用当前浏览器打开后台的协议、域名及端口，不带页面路径 |
| `Token` | 本次新建或轮换的 **iOS WebMessage 设备上报凭据**，不是脚本取码令牌，也不是官方 WebMessage 的访问密码 |
| `RetryWindowSeconds` | 整数 `90`，手机上传失败的最长重试窗口，后续可在 Filza 手动改为 1–180 的整数 |

通常不需要手写这些字段，但仍需把下载的 plist 用 Filza 导入手机；创建后台设备和扫码下载 deb 都不会自动把配置装进手机。

- **地址必须是手机可访问的平台地址。** 推荐在服务器配置正确的 `PUBLIC_BASE_URL` 并重建/更新容器使其生效，再刷新后台页面下载。如果未配置，则通过手机可访问的 HTTPS 域名打开后台；不要使用 `localhost`、`127.0.0.1` 或 Docker 内部地址生成给手机用的配置，手机上的回环地址指向手机自身。
- **下载的是当时的一份静态配置。** 后续更换域名或轮换设备 Token，不会自动修改已经导入手机的 plist，需要更新手机配置。只改域名且原 Token 仍有效时，可私下只修改 `BaseURL`，无需为此轮换 Token；轮换凭据后必须重新下载并导入。
- 正常升级平台版本而域名、设备凭据未变，不需要重新生成、导入 plist 或重装 deb。

### 地址与凭据注意事项

- BaseURL 是平台根地址，不要附加 /api/v1/ingest/webmessage。
- 公网必须 HTTPS，保留系统证书校验；只允许 localhost、127/8、10/8、172.16/12、192.168/16 使用 HTTP 测试。
- 不需要填写 UUID、HMAC、IMEI、UDID 或 SIM 鉴权参数。
- 如需按接收手机号取码，在后台给该设备绑定唯一手机号，手机不需要上报手机号。
- 配置含设备 Token，勿截图、上传 GitHub 或发到群聊。安装后删除下载目录及手机 Documents 的多余副本。凭据丢失时从后台轮换，不能用脚本取码令牌代替。

## 手机安装顺序

1. 手机保持已越狱。在 Sileo 添加官方源 <https://sgtaziz.github.io/repo>，安装 **WebMessage 0.6.2**，由 Sileo 处理 libmryipc、Substrate-compatible 框架、OpenSSL、PreferenceLoader 等依赖。不使用爱思助手安装 deb，它不是 ipa 应用。
2. **官方 WebMessage 本身仍会启动 8180 服务。** 在“设置 → WebMessage”先设一个独立、非空的访问密码，不要填平台 Token，不要把 8180 映射到公网。本伴生插件不通过该端口上传，但不会改写或关闭官方服务。该机官方本地服务曾回退为 HTTP，不能把 SSL 开关当作实际 TLS 证据；这与手机向平台 HTTPS 上报无关。官方安装若提示注销，由用户按 Sileo 提示完成；不要为伴生包反复重启整机。
3. 下载 com.smsrelay.webmessage_0.1.1_iphoneos-arm.deb，用 Filza 打开后安装，或通过已有 OpenSSH 上传到手机 Documents 后运行下方 dpkg 命令。它是 **rootful / arm64 / 最低 iOS 12.0** 包，不适用于 rootless / RootHide。旧版直接升级；不要先卸载或清空配置。
4. 首次安装默认关闭，不上传历史短信。将后台下载的配置文件传到手机，再按下方 Filza 或 root SSH 方式导入；配置已包含启用开关。
5. 发来一条**新的测试短信**，在后台“消息”页确认接收。验证前不要卸载正常组件，不要重新启用此前暂停的 smsrelay3。

**没有桌面图标正常：官方 WebMessage 和伴生包都是越狱后台组件，不是桌面 App。** 官方设置入口在“设置 → WebMessage”；伴生包读取自己的 plist，不需要打开任何 App。不能从桌面是否出现图标判断安装成功。

## 导入平台配置（两种方式选一种）

### 方式 A：Filza，不需要 SSH 登录

1. 首次接入时，在后台“设备 → 添加设备”选择 **iOS WebMessage**，创建后在一次性凭据区点击 **下载 WebMessage 配置**。得到的文件名是 `com.smsrelay.webmessage.plist`，四个字段已生成，不用手写 Token。已有正常配置时跳过本节。
2. 把这个文件私下传到手机 Documents。例如通过已经启用的 Filza Web 服务，在可信局域网上传；用完关闭文件服务，不能把它映射到公网。配置不是 OpenSSH 密钥。
3. 在 Filza 选中该 plist，选择复制，进入 `/var/mobile/Library/Preferences/` 后粘贴。最终必须是下面的文件完整路径，而不是同名子目录：

   ```text
   /var/mobile/Library/Preferences/com.smsrelay.webmessage.plist
   ```

4. 如果下载重复导致文件名带 `(1)`、`(2)` 或 `.txt` 后缀，先改回准确名字。首次配置或确实变更地址/凭据时才覆盖该同名文件；不要动官方的 `com.sgtaziz.webmessage.plist`。
5. 在该文件属性中设置所有者 **root**、组 **wheel**、权限 **0600**：只允许所有者读和写；执行、组权限和其他用户权限全部关闭。不同 Filza 版本属性入口名字可能不同；拒绝符号链接，不要使用 0777。
6. 核对字段：Enabled 为 true；BaseURL 为平台 HTTPS 根地址，不含 `/api/v1/ingest/webmessage`；Token 是该 **iOS WebMessage 设备**的上报凭据；RetryWindowSeconds 为整数 90。官方 WebMessage 的 Password、设备上报 Token、脚本取码令牌是三种不同凭据，不能混填。
7. 保存后等一条新短信触发即可。配置每次新事件读取，导入后不需要反复安装 deb、注销或重启整机。**已正常上报的手机无需重复以上操作。**

下载按钮只在新建/轮换设备凭据后出现。配置丢失且确实需要重新连接时才轮换原设备凭据、重新下载并导入；轮换会让旧 Token 失效，不要为了看教程而轮换。

### 方式 B：已有 root OpenSSH 登录

OpenSSH 是连接服务，不意味着免密码；需要已有账号和密码/密钥。以下命令在**手机的 root OpenSSH 会话**执行，不是在 Windows PowerShell 或服务器执行。假定两个文件均已上传到 /var/mobile/Documents：

    dpkg -i /var/mobile/Documents/com.smsrelay.webmessage_0.1.1_iphoneos-arm.deb

    CONFIG=/var/mobile/Library/Preferences/com.smsrelay.webmessage.plist
    if [ -L "$CONFIG" ]; then
      printf '%s\n' '拒绝覆盖符号链接，请检查配置路径' >&2
    else
      cp /var/mobile/Documents/com.smsrelay.webmessage.plist "$CONFIG" &&
      chown root:wheel "$CONFIG" &&
      chmod 600 "$CONFIG"
    fi

安装脚本仅重载 com.sgtaziz.webmessage 守护进程，不自动 respring、不重启系统。每次新事件都会读取配置，导入配置后通常无需再次重载。依赖缺失时回 Sileo 安装依赖，不要强制忽略依赖。

### 扫码下载能做什么

平台“演示教程 → iOS 12 WebMessage”的二维码只指向公开 deb，可以用能访问服务器的手机远程扫码下载；不要求与电脑同 Wi-Fi。打开的是 localhost / 127.0.0.1 时要先换成手机可访问的服务器地址。**扫码只下载，不会自动安装，也不会自动导入配置**。带 Token 的 plist 不在公开下载库，不应塞进公开二维码、源码或更新包。

## 接收手机号：在平台手动绑定

已核对的 WebMessage 0.6.2 和 Ve 2.3.4 没有现成的本机 SIM 手机号查询实现；不等于系统在所有情形下都不可能读取。当前路线不再尝试读取 SIM，平台绑定即可：

1. “设备” → 找到这台 iOS WebMessage → “设备手机号”；或在“消息”对应行点击卡片图标“设置手机号”。
2. iPhone 6 单卡选择 **SIM 1**，填接收短信的本机号码，保存映射；不是短信发送方。无需给手机填写 subscription_id。
3. 脚本以相同手机号订阅，可选设备 ID / 发件人 / 关键词筛选。绑定只修复仍在原有效期内的记录，不复活过期或已消耗的码。

不要为读取号码而切换到 Ve。当前 Ve 2.3.4 集成面向 iOS 14+ rootless / RootHide，平台提供的是源码，不是给 iPhone 6 / iOS 12 可直接安装的 deb。iOS 12 没有快捷指令的“信息”自动化，也不能以该路线替代。

## 默认 90 秒的手机上传窗口

- 只接受官方实时回调的 GUID，然后只读查询 WHERE message.guid = ? LIMIT 1；不扫描历史短信、不做游标追赶。
- 只转发 is_from_me = 0 且非空的文本，不发出站消息、不上传附件。
- 失败后仅把 GUID、计时和尝试次数留在内存，最多 32 条；等待时不保存短信正文副本，不写磁盘队列。
- 从首次回调开始计 **默认 90 秒**；每条新短信首次入队时固定当时的配置窗口，重试不续期。退避 1、2、5、10、15、30 秒，裁剪到剩余时间。
- 计时包含休眠；醒来发现过期不再发请求。成功或永久失败立即移出队列，进程重启不恢复。
- 不能撤回截止前已被服务器接收的请求，相同 GUID 的网络重试由后台去重。
- **不是取码有效期。** 平台验证码仍默认 10 分钟；平台 1.1.2 在 WS 成功投递或 HTTP Claim 成功时自动消耗。苹果上传窗口与取码窗口独立，平台窗口也不保证第三方业务仍接受该码。

### 以后自己在 Filza 改时间

前提：Sileo / Filza 的已安装包版本为 **SMS Relay for WebMessage 0.1.1 或更高兼容版本**。旧版固定 180 秒，不能仅靠改配置实现。

1. 用 Filza 打开 `/var/mobile/Library/Preferences/com.smsrelay.webmessage.plist`。不要改官方 `com.sgtaziz.webmessage.plist`，不要截图或公开分享其中的 Token。
2. 添加或修改键 `RetryWindowSeconds`，类型选 **整数 / Integer / Number（无小数）**。要 90 秒填 `90`，1 分钟填 `60`，3 分钟填 `180`。不要选文本、布尔值或 Real 浮点数。
3. 保存并保持所有者 **root**、组 **wheel**、权限 **0600**。其余 Enabled、BaseURL、Token 不动。
4. 下条新短信起使用新值，不用重新安装、注销、重启手机，也不用更新服务器。已在重试中的短信保持首次入队的期限，不被延长；过期短信不会复活或补发。

只添加下面这对键值到原文件的 `<dict>` 内，**不要用片段覆盖整个配置文件**：

```xml
<key>RetryWindowSeconds</key>
<integer>90</integer>
```

允许范围是 **1–180 秒的整数**。缺字段、字符串、布尔、浮点、零、负数或超过 180 都回退到 90 秒；`0` 不是无限重试或关闭。要停用转发请将 Enabled 设为 false。

安装后可用 Filza 查看 `/var/mobile/Documents/sms-relay-webmessage-status.txt` 的无凭据报告，核对 `companion_version=0.1.1` 和 `daemon_reload=kickstart_ok` 或 `reload_ok`。报告里的 `default_retry_window_seconds=90` 是版本默认值，不是对自定义值的实时检测。`not_loaded` / `reload_failed` 表示尚需检查官方 WebMessage 服务，不能只凭“安装完成”判断已生效。

## 取码状态怎么判断

- “待领取”：仍可交付；没有匹配的在线订阅、未领取或发送失败。
- “投递中”：服务器已原子预占，正在发送；此时其他 WS / HTTP 不能重复领取。进程意外崩溃留下的预占不自动重发，到原有效期清理。
- “已领取（已消耗）”：WS 发送完成或 HTTP Claim 已成功，记录保留供核对，但不再返回该验证码。取码页可见时每 2 秒同步。
- **不需要脚本 ACK、回调、再次 Claim 确认，也不等待第三方提交结果。** 短信已读状态、奖励到账和取码消耗是独立概念。
- 无应用层 ACK 时只能确认服务器发送完成，不能保证对端业务代码已经处理；异常断网仍存在送达不确定窗口。发送失败恢复待领取，不延长原有效期。

## 排障与回退

- 没有 App 图标正常：伴生包注入 WebMessage 守护进程，不是需要打开的 App。
- 后台没有 iOS WebMessage 或接口返回 404：先更新完整服务器包并刷新网页。
- 401：设备 Token 无效/轮换/停用。重新下载该设备配置。
- 422：类型或请求不匹配，不能复用快捷指令、Ve 或脚本取码 Token。
- 无上报：检查 dpkg-query -W com.sgtaziz.webmessage com.smsrelay.webmessage、launchctl list com.sgtaziz.webmessage、配置权限及启用状态；不要展示配置原文或整份系统日志。
- 本插件不发心跳，只有近期上传才更新“最后上报时间”；界面“离线”不能单独作为故障依据。
- 排查顺序：**手机“信息”先收到 → 平台“消息”出现 → 含验证码的新短信被 WS 领取**。手机本身没收到时先查信号/SIM/运营商；普通短信不一定生成取码记录。
- 官方 iOS 12 服务启动失败需先查依赖和崩溃原因，不能以编译通过代替运行成功。
- 暂停可从后台停用设备；停止伴生转发可用 Sileo 卸载 SMS Relay for WebMessage，或 dpkg -r com.smsrelay.webmessage。只重载 WebMessage，不动其他插件。
- 配置为了重装保留；不再使用应手工安全删除，并在后台撤销 Token。

## 可重复构建（开发者）

用户安装预编译 deb 即可，不需要自己编译。维护者运行 build_package.py --help，传入 LLVM bin、iPhoneOS SDK、ldid 和输出路径。仅需 Python 标准库，也保留了 Theos Makefile。

本次工具来源：

| 组件 | 上游 | SHA-256 |
| --- | --- | --- |
| Windows LLVM | CacheW/TheosWin toolchain-v1 / theos-windows-toolchain-pinned.tar.gz | 478392ba62fd8687aef2447ac87ae7e8ec329d7c3721fd5f6b542621a69a72d6 |
| SDK | CacheW/TheosWin sdks-v1 / iPhoneOS16.5-windows.sdk.tar.gz | c6eb983aec355aed327d6f2ad97d2093176fe80b70a357cd9f46c5310ab9df72 |
| ldid | ProcursusTeam/ldid v2.1.5-procursus8 / ldid_w64_x86_64.exe | 731054927436b05090e59ea58dd369eb11fcc4aab460c0ba1ae0c3a86b7ca475 |

SDK 仅为编译输入，部署目标固定 iOS 12.0，安装包不含 SDK、编译器、手机配置、Token、短信库或第三方注入框架。

build_package.py --verify 配合 deb 路径检查 Debian 结构、白名单、权限、arm64、最低系统版本、依赖及 ad-hoc 签名页哈希。它不是 Apple App Store 签名，不能代替越狱真机验收。

官方源码参考：<https://github.com/sgtaziz/WebMessage-Tweak>。本包独立调用官方回调，未内嵌或修改官方二进制。
