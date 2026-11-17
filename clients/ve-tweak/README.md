# WingCH/Ve：官方安装与 SMS Relay Hub 对接教程

> **先选用途，不要混装。** 官方 Ve 有现成 deb，负责通知记录 / Bark 等官方功能；本平台的 SMS Relay 通道是额外源码补丁，官方 deb 不自带此通道。本目录和后台的 ve-tweak-source.zip 仍是 GPL-3.0 源码集成包，不是已编译的中转版安装包。

> **当前 iPhone 6 / iOS 12 / Chimera 不使用 Ve。** 本教程面向以后支持 iOS 14+ rootless / RootHide 的设备，当前手机继续使用 WebMessage 伴生插件。iOS 12 没有“信息”自动化，不能换成快捷指令自动转发。

## 1. 官方 2.3.4 已有 deb，不是只有源码

2026-11-18 已实际查看全部 Releases 页面展开的 2.3.4 Assets，并核对对应发布 API 和 BUILD-INFO。2.3.4 是 **Pre-release（预发布）**，但明确提供两个预编译 deb；GitHub 的 releases/latest 只返回非预发布 2.2，不能据此漏掉 2.3.4。

| 文件 / 版本 | 用途 | 是否直接接入本短信平台 |
| --- | --- | --- |
| 官方 Ve 2.3.4 deb | 2.3.4 预发布页的成品安装包，按越狱类型选包 | **否**，没有本平台 SMS Relay 通道 |
| Ve 2.3.4 固定源码 + 本目录补丁 | 在源码中增加独立 HMAC 上传通道 | 需要对应工具链编译、安装并配置，尚未完成兼容真机端到端验收 |
| ve-tweak-source.zip | 补丁、客户端源码、Makefile、许可和本教程 | 不是 deb，不能在 Filza 中点“安装” |
| com.smsrelay.ve.plist | 已集成客户端的私密连接配置 | 不是安装包，官方原包不会读取这份中转配置 |

**安装官方包之后，仅创建中转 plist 并不能接通平台。** 也不能把平台 Token 当作 Bark API Key、把 WebMessage 的 Bearer 配置改名冒充 Ve 配置。

**“官方有 deb”和“官方已经对接本平台”是两件事。** 官方 2.3.4 的发布构建源码为 c71140e99930692c3b71f58b4717759f9813de0c；本目录补丁原审查基准为 a69204defc3e7fb6b14638f32dc8225807655aa9，均标称 2.3.4，但不能忽略提交差异。后续检查版本应查看全部 Releases（含 Pre-release）和实际 Assets；固定源码补丁不是给已编译 deb 打补丁。

## 2. 官方 deb 下载（路线 A）

官方发布页：[Ve 2.3.4 / Assets（Pre-release）](https://github.com/WingCH/Ve/releases/tag/2.3.4)；后续版本：[全部 Releases（含预发布）](https://github.com/WingCH/Ve/releases)。

| 越狱环境 | 官方文件 | 大小 | SHA-256 |
| --- | --- | --- | --- |
| 标准 rootless | [codes.wingchan.ve-enhanced_2.3.4_rootless_iphoneos-arm64.deb](https://github.com/WingCH/Ve/releases/download/2.3.4/codes.wingchan.ve-enhanced_2.3.4_rootless_iphoneos-arm64.deb) | 163,052 字节（约 159.2 KiB） | 287bdb3e447a702c3ab2f2d0e603500b9d19deb9be171955b6657fbf5500766e |
| RootHide / Relaxin | [codes.wingchan.ve-enhanced_2.3.4_roothide-relaxin_iphoneos-arm64e.deb](https://github.com/WingCH/Ve/releases/download/2.3.4/codes.wingchan.ve-enhanced_2.3.4_roothide-relaxin_iphoneos-arm64e.deb) | 158,912 字节（约 155.2 KiB） | 8125c97dfec6d6bda83c2fc9ea969a427b46ee920579f0844c4228efba703e9d |

以上是**官方直链**，不是本平台重新编译/集成版。后台教程分别提供两种 deb 的二维码，二维码不含配置或密钥。手机需能访问 GitHub；下载失败从发布页 Assets 重试，不要下载 Source code.zip / tar.gz 代替 deb。

官方同时提供 [SHA256SUMS](https://github.com/WingCH/Ve/releases/download/2.3.4/SHA256SUMS-2.3.4.txt)、[BUILD-INFO](https://github.com/WingCH/Ve/releases/download/2.3.4/BUILD-INFO-2.3.4.json) 和 [RUNTIME-VERIFICATION](https://github.com/WingCH/Ve/releases/download/2.3.4/RUNTIME-VERIFICATION-2.3.4.json)。Pre-release 不代表没有安装包，也不代表所有兼容系统都已物理机验收；官方记录的指定 RootHide vphone 测试不能扩大为所有 rootless/RootHide 真机均可用。

### 2.2 以后的更新要点

- **2.2.3**：修复 Respring 后历史通知重复转发，保留内容变化、新日期等真正的新通知。
- **2.3.0**：可选 AI 分类/过滤、观察模式、独立 provider 设置、人工修正上下文。仅需忠实转发时避免无意启用 AI Filter；Observe 与 Filter 的行为不同。
- **2.3.1–2.3.3**：完善英文设置与 provider 字段，通知列表后台加载/排序、API 原文分区与分页。
- **2.3.4**：完整 API request/response 原文、人工修正规则及诈骗/钓鱼判定提示。原文可包含凭据、请求头和正文，不能直接公开截图/导出；上游明确真实分类准确率仍有未测试范围。

这些是官方功能，不是给短信平台新增的通道。本次只补齐教程和官方入口，不在当前 iPhone 6 安装 Ve，不修改平台的验证码规则。

### 确认能不能装

1. 系统需满足官方 firmware >= 14.0 要求，同时具备该包支持的越狱注入环境；仅“iOS 14 以上”并不足以保证所有机型兼容。
2. 在已越狱手机的 NewTerm / SSH 执行 dpkg --print-architecture 核对包管理架构：标准 rootless 为 iphoneos-arm64，RootHide / Relaxin 为 iphoneos-arm64e。
3. 包架构不等于按处理器名字选择；两种包不可混用。若结果是 iphoneos-arm 或不确定越狱类型，先停下核对，不使用 --force-architecture 或忽略依赖强装。

### 下载后怎么安装

1. 在支持的手机上下载正确的 deb，选择“在 Filza 中打开”并点击“安装”；也可导入支持本地 deb 的 Sileo / Zebra。deb 是越狱包，不是 IPA，不能用爱思助手的 App 安装入口。
2. 包管理器会检查 mobilesubstrate 兼容框架、PreferenceLoader 等依赖。缺依赖时用既有越狱软件源解决，不安装来历不明的修复脚本。
3. 按包管理器要求 Respring（注销 / 重载用户空间界面），不是整机重启。半越狱整机重启后通常需重新激活越狱。
4. 打开“设置 → VE Enhanced”。这是越狱设置组件，没有单独桌面 App 图标不表示失败。
5. 只用官方功能时配置通知记录 / Bark 转发；Bark 使用其自己的地址和 API Key。想发到 SMS Relay Hub 则继续路线 B，不能在这里粘贴平台 Token 冒充 Bark 凭据。

## 3. 接入本短信平台（路线 B）

**尚无本平台 Ve 集成版的真机验收预编译 deb。** 不会把官方包标成“安装即接通中转”。以下供有匹配工具链和兼容测试设备的维护者使用；不在当前 iPhone 6 上编译或安装。

1. 使用本目录的固定 2.3.4 源码补丁构建集成版，具体命令见后文及 patches/README.md。普通 rootless 用上游 Theos；RootHide / Relaxin 必须用 roothide/theos，不能通过简单改文件名转换。
2. 安装构建出的包并按包管理器提示 Respring。不要同时启用独立 VeSMSRelay 示例和集成补丁，两者会重复处理同一通知。
3. 后台“设备 → 添加设备”选择 **iOS Ve**，鉴权使用 **HMAC**，保存一次性显示的 Device UUID 和 HMAC 密钥。
4. 当前 Ve 没有 WebMessage 的自动配置下载按钮。用 Filza 手动创建下面的私密 plist，将真实数据填写到对应字段；用属性列表编辑器可避免 XML 特殊字符转义错误。

| 配置字段 | 类型与填写方式 |
| --- | --- |
| Enabled | 布尔，填完配置后设为 true；空模板默认 false |
| BaseURL | 手机可访问的平台 HTTPS 根地址，不加 /api/v1/ingest/messages，不用手机回环地址、Docker 内部地址，不带账号/查询参数/片段 |
| DeviceID | 本次创建的 iOS Ve 设备 UUID |
| HMACSecret | 同一设备的 HMAC 原值，base64url 解码为 32 字节；不是 WebMessage Token、脚本取码令牌或 Bark Key |

最终路径：/var/mobile/Library/Preferences/com.smsrelay.ve.plist。

5. Filza 属性：所有者 **mobile**，组 **mobile**，权限 **0600**，只勾选所有者读写。不照抄 WebMessage 的 root:wheel，也不手工拼 RootHide 的随机 jbroot 路径。拒绝符号链接。
6. 安装/首次启用后按 Ve 要求 Respring，让 SpringBoard 加载 Hook；这与 WebMessage 修改重试秒数不需重载的方式不同。
7. 若需按接收号码取码，在平台给此设备手动绑定 SIM 号码。当前两款已核对上游都没有可直接接入的本机 SIM 号码查询，不为此采集额外手机标识。

只更换平台域名时可私下修改 BaseURL，不必无故轮换凭据。轮换后需要更新手机配置；不要把私密 plist 放入公共二维码、源代码或安装包。

## 4. 验证范围与排障

- 用另一台手机发送**新的普通 SMS**，先确认手机收到，再看平台“消息”页的 ve_tweak 来源，不用旧短信或是否有桌面图标判断。
- Ve 捕获的是系统“信息”通知，不查短信数据库、不补发历史、不上传附件。通知未产生或正文被系统隐藏/截断时，不能承诺读到完整短信；按实际通知权限和预览设置检查，并注意预览会影响锁屏隐私。
- 没有验证码并不等于转发失败；普通短信可能只进消息页，提取出验证码后才进入取码流程。平台 1.1.2+ 的 WS 自动消耗不需要脚本 ACK 或第三方回调。
- **Ve 不使用 WebMessage 的 RetryWindowSeconds，没有本次 90 秒内存重试队列。** 不要向 Ve plist 添加这个键并以为它生效。当前 Ve 客户端单次请求/资源超时与平台取码默认 10 分钟是独立设置。
- 无消息时先确认实际安装的是包含补丁的构建，再依次核对通知产生、plist 路径/权限、HTTPS、UUID/密钥、Respring。401/403 时核对是否用错设备、停用或轮换过凭据，不要连续新建设备碰运气。
- 不要开启 Ve 的“完整 API 捕获”排查本平台；上游该功能可能保留未打码请求头、Token 和正文。公开求助只提供版本、错误码和已打码字段。
- 本平台补丁的源级验证不等于兼容真机验收；官方 Release 声称的真机测试只属于官方包。未完成本平台集成构建安装和真实新短信上传前，不标记“已对接成功”。

## 开发者参考（Developer reference）

This directory contains the source-level iPhone integration for SMS Relay Hub.
It supports two mutually exclusive deployment modes:

1. A standalone Theos tweak named `VeSMSRelay`.
2. A patch that merges the same relay client into `WingCH/Ve` 2.3.4.

Both modes hook `BBServer publishBulletin:destinations:`, accept only the
`com.apple.MobileSMS` section, and delegate validation/signing/networking to
`SMSRelayClient`. Do not install both modes at the same time.

## Ve 2.3.4 integrated mode

The reviewed upstream baseline is:

- Repository: `https://github.com/WingCH/Ve`
- Commit: `a69204defc3e7fb6b14638f32dc8225807655aa9`
- Version: `2.3.4`
- Upstream tag: `c71140e99930692c3b71f58b4717759f9813de0c`
- License: GPL-3.0; see `COPYING`

The integration patch is:

`patches/ve-core-2.3.4-sms-relay.patch`

Apply it only to the exact upstream commit. The patch keeps Ve's own logging,
blocked-sender, Bark, and AI behavior intact while adding SMS Relay as an
independent channel. It also keeps the hook installed when Ve logging is off
but SMS Relay is on.

Full copy/apply/build instructions are in `patches/README.md`. In short:

```sh
git clone https://github.com/WingCH/Ve.git
cd Ve
git checkout a69204defc3e7fb6b14638f32dc8225807655aa9
cp /path/to/sms-relay-hub/clients/ve-tweak/SMSRelayClient.h Manager/
cp /path/to/sms-relay-hub/clients/ve-tweak/SMSRelayClient.m Manager/
git apply /path/to/sms-relay-hub/clients/ve-tweak/patches/ve-core-2.3.4-sms-relay.patch
```

Build the package variant matching the jailbreak:

```sh
# Standard rootless
make clean package FINALPACKAGE=1 THEOS_PACKAGE_SCHEME=rootless

# Relaxin / RootHide
THEOS=/absolute/path/to/roothide-theos \
  make clean package FINALPACKAGE=1 THEOS_PACKAGE_SCHEME=roothide
```

Standard rootless and RootHide/Relaxin packages are not interchangeable.
Respring after installation or preference changes.

## Independent switch

The relay plist is separate from Ve's own preferences:

`/var/mobile/Library/Preferences/com.smsrelay.ve.plist`

`SMSRelayClient.isEnabled` reads only the relay `Enabled` boolean. This means
Ve logging can be disabled while SMS Relay remains enabled. If both channels
are disabled at SpringBoard start, neither hook is installed; re-enable the
desired channel and respring.

Use this disabled schema before enrollment. Empty credentials are intentionally
rejected whenever `Enabled` is true:

```xml
<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
<plist version="1.0">
<dict>
    <key>Enabled</key>
    <false/>
    <key>BaseURL</key>
    <string></string>
    <key>DeviceID</key>
    <string></string>
    <key>HMACSecret</key>
    <string></string>
</dict>
</plist>
```

The enrolled values must be supplied by the relay administrator. `BaseURL`
must be HTTPS with no user info, query, or fragment. `DeviceID` must be a UUID.
`HMACSecret` must be unpadded base64url that decodes to exactly 32 bytes. Zero,
repeated-byte, and placeholder secrets are rejected.

Keep the plist private:

```sh
chown mobile:mobile /var/mobile/Library/Preferences/com.smsrelay.ve.plist
chmod 0600 /var/mobile/Library/Preferences/com.smsrelay.ve.plist
```

Both commands are required. SMSRelayClient opens the plist only when its
owner matches SpringBoard's effective user and when no group/other permission
bits are present.

The client opens this exact path with symlink following disabled, accepts only
a regular file owned by the SpringBoard effective user, rejects all group/other
permission bits, and caps the plist at 16384 bytes. It parses the bytes read
from the same descriptor, so replacing the path cannot redirect an already
started configuration read.

## Standalone build

Build the standalone package with the user's jailbreak and Theos toolchain:

```sh
make clean package
make package install
```

The Makefile targets arm64 and arm64e, links Foundation and Security, uses
Objective-C ARC, and targets SpringBoard. The upstream injection filter and the
private BulletinBoard selector remain toolchain/device integration points.

## Rotation, revocation, and recovery

For rotation, set `Enabled` to false, respring, replace `BaseURL`, `DeviceID`,
and `HMACSecret` atomically, set mode 0600, enable the client, and respring
again. Register the new device and secret on the server before enabling it.

For revocation, disable the client and revoke the old device credential on the
server. Remove or replace the old secret from the plist. A revoked credential
must not be retried as a new credential. To recover, provision a new UUID and
secret, verify the endpoint, then enable and respring.

## Data flow and privacy

Only the notification sender/display title, body, and notification date are
passed to `SMSRelayClient`. The payload source is `ve_tweak`, uses a stable
sender/body/date message ID, and is signed with HMAC-SHA256 over timestamp,
nonce, and body hash. The client never queries the Messages database, never
uploads attachments, and never logs the secret, signature, URL, request or
response body, sender, or SMS body.

Ve 2.3.4 introduces an optional full API request/response capture that is
explicitly unredacted and can contain tokens, headers, and plaintext bodies.
The relay client does not consume that capture. If full capture is enabled in
Ve itself, treat its local data as secret material and delete it when no longer
needed.

## Verification and limits

PowerShell source-level contract checks and HMAC vectors are the repository
verification. The patch has also been checked against the exact clean Ve 2.3.4
commit. These checks do not prove runtime compatibility with every iOS build.

External acceptance is still required for the exact private
`BBServer publishBulletin:destinations:` selector on the target iOS version,
standalone/integrated tweak injection, real iPhone build/install, and real network acceptance. These require an authorized jailbroken test device, the
matching Theos or RootHide toolchain, enrolled credentials, and a reachable
HTTPS relay. Until those steps are executed, the integration is source-level
verified, not real-device verified.
