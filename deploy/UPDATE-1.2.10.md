# SMS Relay Hub 1.2.10：Root 模块 0.3.24 修复息屏/卡顿漏转与 SIM 卡槽识别

完整服务器更新包 `sms-relay-hub-update-1.2.10.zip`（`ReleaseHistory=1` 只带最新发布资产）。无数据库结构迁移。

## 根因与修复

1. **Root 模块 0.3.24（versionCode 36）**：
   - MIUI `content://telephony/siminfo` 不支持 `slot_index` / `subscription_id` 投影列，整批查询返回 `No result found.` 后退化到每行每字段单独拉起 `app_process`（30~100 秒），触发 `service.sh` 65 秒读取超时，表现为“亮屏有时能转、息屏/频繁来短信不转”；
   - 改为只查跨 ROM 通用列 `_id,sim_id,number,carrier_name` 单次批量读取 + `dumpsys isub`（2 秒硬超时）补卡槽；过滤字面量 `NULL` 号码；
   - SQLite 读取路径优先使用磁盘 SIM 缓存（过期缓存仍可用于稳定号码归属），冷启动单次 4 秒硬上限，SIM 查询永不阻塞短信写入 spool 和上传；
   - `sms-relay-wake`（inotify 触发）与 worker 读取/轮询阶段短暂写入 `/sys/power/wake_lock`（15~25 秒自动过期），避免息屏后 CPU/网络立即休眠打断上报，无需常驻唤醒锁，不增加日常耗电。

2. 服务端 `PLATFORM_VERSION` 升级到 `1.2.10`，发布目录已包含 Root `0.3.24`（SHA-256 与 size 已写入 `release-catalog.json`），模块可在控制台点“在线更新”拉取。

## 服务器更新步骤

把 `sms-relay-hub-update-1.2.10.zip` 与 `sms-relay-hub-update-1.2.10.zip.sha256` 上传到服务器 `/root/` 后整段执行：

```sh
cd /root && \
df -h / && \
sha256sum -c sms-relay-hub-update-1.2.10.zip.sha256 && \
rm -rf /root/relay-update-1.2.10 && \
mkdir -p /root/relay-update-1.2.10 && \
unzip -q /root/sms-relay-hub-update-1.2.10.zip -d /root/relay-update-1.2.10 && \
sh /root/relay-update-1.2.10/deploy/apply-update.sh /root/relay
```

更新完成后验证：

```sh
curl -fsSL https://sms.426813.xyz/api/v1/releases/root/update.json
```

应返回 `"version":"0.3.24"` 且 `versionCode` 为 `36`。其他 Root 手机在模块控制台点「在线更新」即可升到 `0.3.24`，无需重启手机。
