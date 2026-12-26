# UPDATE 1.2.12 — Root 模块 0.4.0（纯 Go 守护进程 + 自动接听语音验证码）

本次仅升级 Root 模块与发布目录（平台业务代码版本仍为 1.2.11 同代，兼容现有数据库与语音模型）。

## 包含内容
- Root 模块 `0.4.0`（versionCode 38，arm64 / armv7 双架构）：
  - 纯 Go 常驻守护进程（`sms-relay-runtime daemon`），无 Shell 轮询循环；
  - 内核 inotify 按文件名过滤监听短信库，优先读库并用 HTTP 长连接直传，息屏可实时转发；
  - 支持 Root 来电自动接听（耳机键模拟）、自动开启 MIUI 系统通话录音、最长录音秒数后自动挂断，挂断后立即上传并识别；
  - 不写内核 wake_lock、不批量补发历史短信、不自动注册新设备；与旧 `action.sh` 启停和在线热切换完全兼容。
- 服务器更新后，所有 Root 设备可在本机控制台「高级 → 检查更新」在线升级到 `0.4.0`。

## 服务器更新命令
将 `sms-relay-hub-update-1.2.12.zip` 上传到 `/root/` 后执行：

```bash
UPDATE_DIR=$(mktemp -d /root/relay-update.XXXXXX)
unzip -q -o /root/sms-relay-hub-update-1.2.12.zip -d "$UPDATE_DIR"
sh "$UPDATE_DIR/deploy/apply-update.sh" /root/relay
```
