# SMS Relay Hub 1.1.2 完整服务器更新

这是**完整源码更新包，不是仅取码补丁包**。包含当前后端、前端、数据库迁移、部署脚本、公开 Android / Root / 管理端发布资源、Air724、Ve 集成源码、WebMessage 伴生 deb 和教程；保留此前本地已有的指令超时、页面与推送修复。服务器重新构建 app 镜像，沿用原数据库卷，不重新建库。

不包含 SDK、编译器、Docker 镜像层、虚拟环境、node_modules、手机私密配置、短信数据库、旧更新包。构建时需要能下载基础镜像、npm 和 Python 依赖。小包不等于增量包。

与 1.1.1 完整包保持相同的精简策略：只内置 Android、管理端、Root 各自最新版，不重复携带上一版二进制。`package-update.ps1` 已默认使用 `ReleaseHistory=1`，不会因为普通打包入口默认保留两版而突然把上传包增大约 15 MB。

## 本次修复

- **WS 自动消耗**：服务器先原子预占一个验证码，只向一个匹配订阅交付；发送成功变为 claimed。脚本不需要 ACK、回调或再调用 Claim 确认。第三方提交/兑换结果不参与平台状态。
- **重复领取保护**：WS 与 HTTP Claim 竞争同一可用记录；WS 交付成功后，HTTP 不会再次返回同一码。无其他新码时返回 404。
- **失败边界**：没有匹配订阅、发送异常或超时不算已领取，不延长原到期时间。异常进程中断留下的 delivering 不自动重发，原有效期后清理。
- **页面同步**：取码页可见时每 2 秒刷新，回到页面立即同步；“已领取（已消耗）”保留作核对，不再次返回该码，不删除原短信。
- **教程**：补齐 iPhone 6 / iOS 12.5.8 / Chimera 的 Filza 导入配置、没有桌面图标、手动手机号映射、公开下载 QR 和 Ve 源码不是 deb 的系统限制。

“成功”只表示服务器完成 WS 发送或 HTTP Claim 成功；无应用层 ACK 时不能确认对端业务代码处理完成，异常断网存在送达不确定窗口，不承诺端到端 exactly-once。平台默认取码窗口仍为 10 分钟，手机上传重试仍为 180 秒，两者独立。

## 不用更新什么

- **已经正常上报的 iPhone 不用重装插件，也不用覆盖配置。** 原设备 Token、手动号码绑定保留。
- Android / Root / Air724 和已对接的第三方 WS 脚本不用为本次修复升级。
- 不需要提供 GitHub、服务器或手机密码。本次由用户上传执行；GitHub 尚未推送，git pull 取不到此本地版本。

## 服务器更新步骤

上传以下两个文件到服务器 `/root`：

- `sms-relay-hub-update-1.1.2-ws-claim.zip`
- `sms-relay-hub-update-1.1.2-ws-claim.zip.sha256`

**下面在 Linux 服务器 SSH 终端执行，不是在 Windows 或手机执行。** `/root/relay` 是历史使用目录，本轮没有登录服务器复核；如果安装路径不同，只改 TARGET，不能创建空目录替代现有安装。

### 1. 校验文件

```sh
cd /root
sha256sum -c sms-relay-hub-update-1.1.2-ws-claim.zip.sha256
```

必须显示 `OK`。不一致时重新上传，不执行更新。

### 2. 解压到安装目录之外，只读识别原实例

```sh
TARGET=/root/relay
UPDATE_DIR=$(mktemp -d /root/relay-update-1.1.2.XXXXXX)
unzip -q /root/sms-relay-hub-update-1.1.2-ws-claim.zip -d "$UPDATE_DIR"
RELAY_UPDATE_DETECT_ONLY=1 sh "$UPDATE_DIR/deploy/apply-update.sh" "$TARGET"
```

最后一条只检测 Compose 项目，不改容器/文件/数据库。必须是原来有数据的实例；有歧义或识别失败就停止，不要新起第二套空实例。

### 3. 在同一个终端执行更新

```sh
sh "$UPDATE_DIR/deploy/apply-update.sh" "$TARGET"
```

更新器会保留项目名和数据库卷，在安装目录外的 `relay-update-history` 备份源码、`.env` 和 PostgreSQL dump；替换完整平台代码及资源、保留凭据，推进版本到 1.1.2。容器 entrypoint 自动执行 `alembic upgrade head`，新增 `20261117_0011` 迁移中的 nullable `delivery_token` 列，不清空数据。随后等待容器健康，最多 180 秒。

构建或健康失败会恢复此前源码、`.env` 和数据库快照；如果回退也失败，按终端提示保留备份并人工恢复。快照之后的新写入在回退中可能丢失，建议避开短信高峰，临时暂停取码脚本再更新。本工具不是零停机迁移系统。

**不要**运行 `docker compose down -v`、删除数据库卷、覆盖原 `deploy/.env`、在更新目录运行首次部署，或为了本次更新重启手机。

## 更新后只测试新码

1. 浏览器强制刷新后台，“总览”应显示 **1.1.2**，原设备、绑定号码和历史消息仍在。
2. 打开“演示教程 → iOS 12 WebMessage”，核对新教程与 deb 下载二维码。
3. 让现有取码脚本完成 WS 鉴权和手机号订阅，再给对应手机发送一条**新的**含验证码测试短信。
4. “消息”页出现这条短信；脚本收到 `otp` 事件；取码页约 2 秒内变为“已领取（已消耗）”并有领取时间。无需脚本回调，无需等第三方提交结果。
5. 仅在隔离测试且没有其他新码时验证 HTTP Claim 返回 404。若有其他新码，Claim 会消耗那个新码，不能在日常业务中随手调用来确认旧码。
6. 再暂停 WS 接收端，用另一条新测试短信验证“没有匹配订阅仍待领取”；不要把页面标记已读当作领取。

旧版本 available 记录无法可靠推断过去是否通过 WS 送达；本次不批量伪造历史领取状态。它们遵循原有效期清理，验收使用升级后的新短信。

## 验证范围

本地执行后端单测/集成回归、SQLite 迁移升级与降级、真实 Uvicorn TCP + 独立 WS 客户端、前端测试和生产构建；更新脚本用真实 shell + 隔离 Docker stub 覆盖成功/失败回退。完整证据见 `docs/WS-OTP-CONSUMPTION-2026-11-17.md`。

没有登录生产服务器，也没有在此 Windows 主机运行真实生产 PostgreSQL/Docker 更新。生产修复是否生效，以用户完成以上更新和新短信验收为准，不以本地测试冒充。
