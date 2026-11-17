# SMS Relay Hub 1.1.1 服务器更新说明

这是**原平台的完整源码更新包**，不是仅含苹果补丁的增量包。包含当前后端、前端、部署脚本、Android/Root/管理端发布资源、Air724、Ve 和新的 WebMessage 伴生插件；也保留本地已有的取码/推送、页面和指令过期修复。服务器会重新构建 app 镜像，不用重新建数据库。

本包不含 Docker 镜像层、SDK、编译器、Python 虚拟环境、node_modules、本机 .env、短信库或旧的服务器更新包；较小不代表漏掉前面的修复。构建时服务器需要能拉取基础镜像、npm 与 Python 依赖。

## 操作分工与顺序

1. 用户上传并执行服务器更新。
2. 确认后台版本 1.1.1、设备列表中可创建 iOS WebMessage、教程可以下载 deb。
3. 再安装/配置手机，做真实新短信验证。此包准备阶段没有安装、注销或重启手机。
4. 用户测试通过后再推送 GitHub；当前 git pull 不能取得未推送的本地更改。

## 上传两个文件

- sms-relay-hub-update-1.1.1-webmessage.zip
- sms-relay-hub-update-1.1.1-webmessage.zip.sha256

下面命令假定文件上传在 /root，旧安装目录为 /root/relay。**/root/relay 是此前使用的目录，本轮没有连接服务器复核；如果实际不同，只改 TARGET，别新建空目录冒充旧安装。**

以下命令在 Linux 服务器执行，不是在 Windows PowerShell 或 iPhone 上执行：

    cd /root
    sha256sum -c sms-relay-hub-update-1.1.1-webmessage.zip.sha256

校验显示 OK 后，单独执行准备与识别：

    TARGET=/root/relay
    UPDATE_DIR=$(mktemp -d /root/relay-update-1.1.1.XXXXXX)
    unzip -q /root/sms-relay-hub-update-1.1.1-webmessage.zip -d "$UPDATE_DIR"
    RELAY_UPDATE_DETECT_ONLY=1 sh "$UPDATE_DIR/deploy/apply-update.sh" "$TARGET"

最后一条只识别现有 Docker Compose 项目，不备份、不换文件、不修改容器。如果报告多套项目或没有对应项目，先处理识别问题，不要手动创建第二套项目。

确认识别的是有原数据的实例，在**同一个终端**执行：

    sh "$UPDATE_DIR/deploy/apply-update.sh" "$TARGET"

更新器会：

- 保留现有 Compose 项目名，沿用原数据库卷。
- 备份源码、deploy/.env 和 PostgreSQL dump 到旧目录外的 relay-update-history。
- 替换平台代码/下载资源，恢复原凭据，迁移旧的默认取码时长，并将 PLATFORM_VERSION 更新为 1.1.1。
- 使用可复用的构建缓存重建 app，然后等待容器健康，最长 180 秒。
- 构建或健康启动失败进入原有源码、配置及数据库回退流程，保留备份；回退自身失败时会提示手工恢复路径。

不要运行 docker compose down -v，不要删除数据库卷，不要从更新目录执行首次部署脚本，也不要覆盖原 deploy/.env。更新与数据库快照间仍应避开高峰；本工具不是零停机数据库迁移系统。

## 更新后检查

浏览器强制刷新后台，确认：

1. “总览”中的平台版本是 1.1.1，原有设备和消息仍在。
2. “添加设备”里有 iOS WebMessage，鉴权为 Bearer。
3. “演示教程 → iOS 12 WebMessage”能下载安装包和说明。
4. 为新设备保存一次性配置文件，按需在后台绑定唯一手机号。

配置文件只在你点击后由浏览器生成，含设备 Token，禁止放入公共目录、截图、聊天或 GitHub。二维码仅用于下载无凭据安装包。

## 苹果安装包为什么只有几十 KB

deb 仅包含已签名的伴生动态库、注入范围配置、安装脚本和说明。官方 WebMessage 0.6.2 及其依赖通过 Sileo 官方源安装，所以小体积是正常的。这不是源码压缩包，也不是完整的官方 WebMessage 替代品。

官方源：<https://sgtaziz.github.io/repo>。官方守护进程仍监听 8180，先设独立的非空密码，不要向公网映射这个端口；平台上传不使用它。完整手机步骤见 clients/webmessage-relay/README.md 或后台的新教程。

## 验证范围

本地后端/前端回归、前端生产构建、deb 结构/arm64/最低系统/签名页哈希检查可在电脑上完成。

**没有在此电脑运行生产 Docker 构建或连接生产服务器，也尚未在这台 iPhone 上验收实际短信。** 手机能启动官方服务、Hook 命中、HTTPS 到达平台、断网 3 分钟后不补发，仍需上线后分别确认。
