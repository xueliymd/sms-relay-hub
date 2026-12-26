# GitHub 备份、恢复与发布

## 当前版本：1.2.6（GitHub 恢复与发布说明）

**当前备份修订标签为 `v1.2.6`，平台运行版本为 `1.2.6`。** 默认分支为 **main**，直接在原仓库 [xueliymd/sms-relay-hub](https://github.com/xueliymd/sms-relay-hub) 的 `main` 历史之上快进更新，不强制推送、不重建仓库。

- 本轮包含：平台 `1.2.6`（后端 + 网页教程与发布目录）、安卓采集端 `1.0.36`（vc 37）、安卓管理端 `1.0.17`（vc 18）、Root 模块 `0.3.21`（vc 33，含多机型 RCS/MAAP 动态只读检测）、iOS WebMessage 伴生插件 `0.2.2` 的预编译产物与完整源码。
- `v1.2.6` Release 附件包含：`sms-relay-hub-update-1.2.6.zip` 与同名 `.sha256`（完整服务器更新包，约 20MB，不含数据库/密钥/模型权重）、`Relay-SMS-Forwarder-1.0.36.apk`（正式签名采集端）、`sms-relay-root-module-0.3.21.zip`、发布目录清单与核验报告。仓库内 `web/public/assets/releases/` 与 `web/public/assets/downloads/` 也保存了发布目录所引用的公开客户端包，保证从 GitHub 重新克隆后执行 `package-update.ps1` 不会缺包。
- **从 GitHub 拉取到本地编译更新**：见仓库根目录 [`README.md`](../README.md) 的「从 GitHub 拉取到本地编译更新」章节（覆盖服务器本地源码 `docker compose` 重建与 `apply-update.sh` 更新包两条路线、网页构建、安卓采集端与管理端签名编译+发布目录脚本、Root Go 交叉编译+打包脚本、推送前 CI 自检）。
- **不在 GitHub 中的私密资料**：`deploy/.env`、数据库与备份、Android/管理端签名私钥与 `release-signing.properties`、手机 `com.smsrelay.webmessage.plist` / `com.smsrelay.ve.plist` 连接配置、OpenSSH 私钥。换机恢复后请从私有备份把这些放回原路径。
- 下方 `v1.1.3-r1` 的发布记录保留为历史参考，其版本号和链接不适用于 `1.2.6` 恢复。

## 历史备份记录：1.1.3-r1（2026-11-18）

**当前备份修订标签为 v1.1.3-r1，平台运行版本仍是 1.1.3。** 原 v1.1.3 的 Android Actions 因 SDK 参数多行格式失败，未完成编译；该标签保留为历史，不移动、不冒充已通过版本。恢复请使用 main 或 v1.1.3-r1，并查看同一提交上的 android / source-verification 结果。

本项目已有仓库 [xueliymd/sms-relay-hub](https://github.com/xueliymd/sms-relay-hub)，默认分支是 **main**。无需重新建仓、删除历史或强制推送。后文 2026-09-12 的“没有远端”是首次上传前的历史记录，不能当作当前状态。

### 本轮备份范围

- 在原有 main 历史之上保留此前的设备指令超时、Android / Root 心跳、隐私显示等改动，增加 WebMessage 0.1.1、默认 90 秒可配置重试、WS 自动消耗、并发防重复领取、两款苹果插件教程与完整更新脚本。
- 跟踪后端、前端、Android、Root、管理端、iOS 快捷指令、Ve 补丁、WebMessage 源码及公开客户端资源。GitHub 自带的 Source code.zip 只代表 Git 源码快照，不等同于经过筛选/校验的服务器更新包。
- 服务器完整更新 ZIP、对应 .sha256 与不含隐私的核验报告应作为 **v1.1.3-r1 Release 附件**保存，不把 deploy/dist、node_modules、SDK、数据库或本机运行环境提交进源码。发布是否完成以远端 refs、Release 附件及重新拉取的哈希核验为准。
- 官方 Ve 2.3.4 两种 deb 走上游公开链接；它们不包含本平台上传通道。不能把本仓的 Ve 源码补丁称为已完成真机验收的集成 deb。

### 换电脑后恢复源码

先安装 Git。若仓库要求登录，通过 Git Credential Manager 的 GitHub 官方登录完成授权，不把密码或 Token 填入 URL、脚本或聊天。

```sh
git clone https://github.com/xueliymd/sms-relay-hub.git
cd sms-relay-hub
git fetch --tags origin
git switch main
git pull --ff-only origin main
git status --short
```

需要固定恢复修订版时，在已确认 v1.1.3-r1 标签存在后执行 git switch --detach v1.1.3-r1；后续要开发则新建工作分支，不在 detached 状态随意修改。已有本地改动时先检查差异并保存，不使用 reset --hard 覆盖。

### 开发与构建不需要把缓存上传

- 后端依赖在 backend/pyproject.toml；使用 Python 3.12+ 的项目虚拟环境。前端依赖和完整性校验在 web/package-lock.json，执行 npm ci，再运行测试和生产构建。
- Android / 管理端源码、构建配置与公开 APK 保留；再次签名发布仍需要本机私有签名库，GitHub 源码不能替代签名密钥。
- Root 原生源码和公开 runtime 保留；Theos / LLVM / iOS SDK 为外部工具链，不与本项目备份混装。WebMessage 已提供可直接安装的公共 deb，无需普通使用者编译。
- 源码内保留永久回归测试；临时 SMS/号码诊断、私密配置和临时日志不属于必须恢复的源码。

### 更新已有服务器

优先在 [Releases](https://github.com/xueliymd/sms-relay-hub/releases) 下载 v1.1.3-r1 的 sms-relay-hub-update-1.1.3-r1-verified.zip 和同名 .sha256，按 deploy/UPDATE-1.1.3.md 更新原安装；不要在已有数据库的服务器上当作新项目重新部署，也不要执行 docker compose down -v。

r1 没有改动短信转发、WS 消耗、数据库迁移或手机二进制。已经运行 1.1.3 / 伴生 0.1.1 的用户，不必只为修复 GitHub 构建而重装服务器或手机。服务器更新包不包含 Android / 管理端构建源码；完整开发源码在 Git 仓库，两者用途不同。

### 持续验证覆盖范围

- android：SDK 参数契约、JDK 17 / Gradle 8.9、单元测试、Lint 和 Debug APK 构建；Debug APK 仅用于源码可构建性检查，不能覆盖私有签名正式包。
- source-verification：全量后端与 WebMessage 本机策略/安装器测试、Root 行为/编码契约、前端 npm ci / 测试 / 生产构建，并在 GitHub Linux runner 中从完整更新 ZIP 解包构建实际 Docker 镜像。
- 发布附件另做网络下载后的 SHA-256 和源码比对。CI 通过不能代替真机短信、生产配置或真实服务器升级验收。
- 文本工作区可能受 Git 换行转换影响；回拉核验按 Git blob 与模式一致性，并单独记录严格 UTF-8 的 CRLF/LF 差异。APK / ZIP / DEB 等二进制始终逐字节比较，不做标准化。

如果服务器目录并不是 Git checkout，git pull 不适用；本项目支持上传 ZIP，再通过 apply-update.sh 自动检测已有 Compose 项目、备份并更新。GitHub 上传不会自动更新服务器容器或手机插件。

### 删除本机副本前的门槛

1. 从 GitHub 重新克隆，确认远端 main / 标签与预期提交一致。
2. 对所有应备份文件逐项比对 Git blob / SHA-256；对发布清单的每个资源核对路径、大小和哈希；检查源码、迁移、教程与 deb 都能恢复。
3. 重新下载 Release 附件并校验，不将“上传请求成功”当作可恢复证据。
4. 在干净克隆中检查依赖安装、构建和核心回归；记录没有验证的真机/生产部分。
5. 只清理明确属于本项目且已被远端覆盖的文件。混合工作目录必须逐项识别，不能整目录递归删除；符号链接、junction 或归属不明的文件保留。

### 不在 GitHub 中的私密资料

以下资料要由所有者在私密位置单独保管，不因源码已上传而自动删除：

- 服务器 .env、数据库及数据库备份；包含真实账号、加密密钥、设备绑定和消息数据。
- Android / 管理端的签名私钥和签名配置；丢失会影响旧应用原签名升级。
- 手机 com.smsrelay.webmessage.plist / com.smsrelay.ve.plist 连接配置，以及 OpenSSH 私钥等。

源码回拉可恢复程序，**不能恢复未备份的短信数据库、凭据或应用签名私钥**。本机清理不等于可以把这些内容上传到公共仓库。

---

# 历史记录：首次上传前的操作说明（2026-09-12 22:47）

> 下方仅记录 2026-09-12 首次上传前的状态和步骤，不再代表当前仓库状态。以本文件上方的 1.1.3 备份与恢复说明为准。

## 一、现状（为什么要先看这一节）

| 项 | 实测结果 |
| --- | --- |
| 远端 | **一个都没有**（`git remote -v` 为空）→ 从未推送过 |
| 当前分支 | `feature/phase-1`，HEAD = `f4dc5b5`，共 **15 个提交** |
| 另一分支 `master` | 只有 **2 个提交**（`.gitignore` + 设计规格文档），且 **`feature/phase-1..master` = 0** → master 完全被 feature/phase-1 包含，**不需单独推** |
| 已跟踪文件 | **393 个 / 167.0 MB** |
| 超 GitHub 单文件 100MB 硬上限的 | **0 个**（最大是 3 个容器部署包 31.4 / 31.2 / 27.3 MB） |
| 对象库 | 2325 个**松散对象**、234.29 MiB、**`in-pack: 0`** → 从来没打包过 |
| `.sh` 行尾 | 13 个全部 **LF**（含 `apply-update.sh` / `entrypoint.sh` / `service.sh`）→ 推送安全，不会因 CRLF 在服务器上失效 |
| `.gitignore` 覆盖 | `.env`、`*.jks`、`*.keystore`、`node_modules/`、`build/`、`.venv/`、`dist/`、`.tmp/` 均已忽略（`git check-ignore` 逐条验证） |
| 密钥扫描 | 跟踪文件里只命中**变量名/占位符**（`.env.example` 的 `ADMIN_TOKEN=`、构建脚本里的 `RELAY_SIGNING_STORE_PASSWORD` 键名、测试里的假值），**没有真实凭据、没有私钥** |
| 工作树 | 干净（`git status --short` 为空） |
| `gh` CLI | **未安装**（PATH 上找不到） |
| git 身份 | `Codex <codex@localhost>` ← 推上去**不归属任何 GitHub 账号** |

本仓库是 **worktree**：`.git` 是指向 `C:\Users\12071\Documents\Codex\2026-08-14\new-chat\outputs\sms-relay-hub\.git\worktrees\sms-relay-hub-phase1` 的文件。
在 worktree 里执行 `git remote add` / `push` 完全可以（与主库共享同一个对象库与配置）。

---

## 二、推送前必须做的三件事

### 1. 先设好提交身份（否则提交不归属你的账号）

```bash
git config user.name  "你的名字"
git config user.email "你的GitHub邮箱"
```

只影响**之后**的提交；已有 15 个提交的作者仍是 `Codex <codex@localhost>`。
（想改历史作者要 rewrite，属额外风险，除非你明确要求，否则不建议为此重写历史。）

### 2. 先打包（可选但强烈建议）

```bash
git gc
```

现在 `in-pack: 0`，2325 个松散对象散着放。打包后推送更快、远端也更干净。
（`warning: garbage found: .../worktrees/.../refs` 是 worktree 的无害提示，可忽略。）

### 3. 决定可见性：**建议私有**

仓库里有：服务器安装路径与容器/库名、服务器备份路径、完整运维手册与事故复盘、设备入网二维码文档，
以及整套"短信中转 + 远程控制（含规划中的远程发短信）"实现。**私有仓库**是合适的默认选择。

---

## 三、推送步骤

### 路线 A：浏览器建仓（无需装任何东西，最省事）

```bash
# 1) 在 github.com 新建**空**仓库：名字建议 sms-relay-hub，Private，
#    不要勾 "Add a README" / ".gitignore" / "license"（勾了会产生远端提交，导致首次 push 冲突）

# 2) 绑定远端
git remote add origin https://github.com/<你的用户名>/sms-relay-hub.git

# 3) 把 feature/phase-1 推成远端的 main
git push -u origin feature/phase-1:main
```

- 首次 push 会由 **Git Credential Manager**（本仓库 `credential.helper=manager`）弹浏览器登录，
  **不需要手工创建 PAT**。
- 预期上传量 **约 150–170 MB**（内容多是已压缩的 `.zip`/`.apk`，打包后不会再小多少），会慢一些。
- `master` 不必单独推；若你就是想让它以 `master` 名字出现在远端，再加：`git push origin master`。

### 路线 B：用 gh CLI（需要先安装）

```powershell
winget install --id GitHub.cli
gh auth login
# 一行建私有仓并推送（注意：它会把当前分支以同名推上去）
gh repo create sms-relay-hub --private --source . --remote origin --push
```

若要走 gh 但仍要求远端叫 `main`，用路线 A 的显式 `git push -u origin feature/phase-1:main`。

---

## 四、之后怎么推

```bash
git push                # 已 -u 绑定，直接推
git push origin feature/phase-1:main   # 想显式指定时
```

---

## 五、红线与注意

1. **不要为了"仓库变小"去删发布物。** 167 MB 里主要是：
   3 个容器部署包（90 MB）、2 个 root 模块包（18 MB）、若干 APK、2 个原生二进制（`clients/root-module/bin/runtime-linux-arm{,64}` 各约 10 MB）。
   `backend/tests/test_deploy.py` 断言**发布清单里每条记录的 size_bytes + sha256 与这些归档逐一匹配**，删了测试直接红。
   真要瘦身，得改成"归档走 GitHub Releases 外链 + 清单指向外部 URL"，那是独立一件事，别顺手做。
2. **绝不能提交**：`deploy/.env`（真实 token/口令）、`~/.sms-relay/signing/release-signing.p12`（发布签名私钥）。
   两者都在仓库外或已被 `.gitignore` 挡住；但**每次 `git add` 之前先 `git status` 看一眼**。
3. 发布签名私钥（`~\.sms-relay\signing`）**不要上传到任何地方**，但要**单独备份**——
   丢了就无法再给老用户原包升级（`android/setup-release-signing.ps1` 末尾也这么警告）。
4. **不要 `git push --force`**，尤其别对 `main`。
5. 若之后新增文件，注意 `.gitignore` 是否覆盖；新增二进制前先想清楚是否需要入库。

---

## 六、可选增强（不是必须）

- 加 `.gitattributes` 固化行尾，避免其他机器上 `core.autocrlf` 差异：
  ```
  * text=auto eol=lf
  *.sh text eol=lf
  *.zip binary
  *.apk binary
  *.png binary
  ```
- 把 167 MB 发布物迁到 GitHub Releases + 更新 `release-catalog.json` 的 `download_url` 为外链
  （会牵动后端 `release_catalog.py` 与打包脚本，需单独立项）。
