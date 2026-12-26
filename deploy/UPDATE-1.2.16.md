# SMS Relay Hub 1.2.16（手机号必填统一 + 取码/上报全链路提速）

本版包含 `1.2.15` 的模式三兜底取码能力，把取码入口**统一为 `phone_number`（手机号）必填**（收回 `1.2.15` 里「只传 `device_id` 不填手机号也可领取」的写法，避免歧义），并按实测对整条链路做了并发与查询性能优化。

## 一、统一后的取码逻辑（脚本传手机号即可）

1. 脚本用手机号 A 去上游提交任务 → 上游给号码 A 下发短信。
2. 手机（含模式三）收到后连同本机 `device_id` 上报平台。模式三只认得出 `device_id`、认不出卡槽时，短信「接收号码」显示为「未设置」。
3. 脚本向平台取码传 `phone_number=A`（必填）：
   - **第一优先 · 精确匹配**：已识别 `receiving_phone == A` 的短信严格匹配 A，绝不串卡。
   - **第二优先 · 绑定设备「未设置」兜底**：精确池当前为空时，取**绑定了 A 的设备**最新一条（按平台入库时间）「未设置」的短信验证码（排除 `voice_call` 语音转写）。其他没绑定 A 的设备上的「未设置」绝不会推给 A。
4. 领走后平台自动把取码记录标为「已领取」、来源短信标为「已读」，无需脚本再发 ACK。

可选附加过滤：`device_id`、`sim_slot`、`sender`、`keyword`（即使额外传了 `device_id`，「未设置」兜底仍要求该设备确实绑定了手机号 A）。

## 二、性能优化（实测对比）

测试环境：Windows 11 同机背靠背对比 `1.2.15` 与 `1.2.16` 代码，库内 100 个 SIM 绑定、5000 条历史消息、1000 条 OTP。

### 单次操作延迟（P50）

| 环节 | 1.2.15 | 1.2.16 | 提升 |
| --- | --- | --- | --- |
| 手机号反查绑定设备（缓存命中） | 1.46 ms | 0.01 ms | ~146 倍 |
| HTTP `claim` 单次领取 | 8.06 ms | 3.12 ms | **2.6 倍** |
| WS `reserve_otp_delivery` 投递预留 | 2.98 ms | 1.15 ms | **2.6 倍** |
| WS 投递预留 + 发送 + 结算端到端 | 6.27 ms | 3.61 ms | **1.7 倍** |

### 高并发混合压测（8 个脚本抢码 + 6 个上报线程 + 2 个后台网页刷新线程，0 报错）

| 指标 | 1.2.15 | 1.2.16 |
| --- | --- | --- |
| 压测总耗时 | 5.25 s | **2.90 s（吞吐 +45%）** |
| 领取延迟 P50 | 112.3 ms | **30.9 ms** |
| 短信上报入库 P95 | 273.6 ms | **112.7 ms** |

### 具体改了什么

- **索引 + 缓存**：新增 `device_sim_profiles.phone_lookup_hash` 索引列（迁移自动回填存量加密手机号）和 `otps(created_at)`、`messages(receiving_phone_lookup_hash, created_at)`、`messages(device_id, created_at)` 复合索引。
- **去全局锁 + 数据库原子抢占**：HTTP 领取和 WS 投递预留不再持有 `self.lock` 和 `BEGIN IMMEDIATE` 长事务；只读会话查出候选并在会话外解密后，用单条条件 `UPDATE ... WHERE status='available'` 原子抢占，多进程/多实例也只会发出去一次。
- **SQLite WAL + 分片锁**：SQLite 开启 `journal_mode=WAL`、`synchronous=NORMAL`、30 秒 `busy_timeout`，网页轮询不再卡住短信入库；同一手机号并发领取本地分片排队，不再互相撞车重试。
- **去掉热路径全库清理和二次查询**：列表查询用 SQL 过期条件替代每次先全表 `DELETE`（物理清理由后台周期执行且非阻塞）；`list_otp_sources` 只取最近 500 条、只解密发件人和正文；入库成功后直接在内存构造 WS 推送事件，不再回库重查重解密。
- **采集端 `1.0.41 (42)` 上报提速**：内存新短信直接并发发 HTTP（不再先查库解密最多 128 条历史积压队列再发）；模式三通知监听里嵌套 Bundle 扫描和 `SubscriptionManager` SIM 名称匹配移出系统主回调线程，并加 15 秒短缓存。

## 三、「API 调用说明」更新位置

1. 网页后台「API 调用说明」弹窗与首页脚本 API 卡片：包含 5 步匹配流程、`sender`/`keyword` 防串号示例、`POST` 与 `claim.txt` 按手机号示例、Python `requests` 与 WS 代码示例。
2. 安卓管理端 App `1.0.21 (22)`「接口」页：新增「取码参数与模式三兜底说明」卡片与 8 条一键复制示例。
3. `README.md`、`clients/script_api/README.md` 与参考脚本 `clients/script_api/otp_client.py` 已同步为手机号必填与 E.164 规范化（裸 11 位自动补 `+86`）。

## 四、服务器更新命令（安装目录 `/root/relay`，无占位符）

将 `sms-relay-hub-update-1.2.16.zip` 上传到服务器 `/root/` 后执行：

```bash
rm -rf /root/relay-update-1.2.16
mkdir -p /root/relay-update-1.2.16
unzip -q -o /root/sms-relay-hub-update-1.2.16.zip -d /root/relay-update-1.2.16
sh /root/relay-update-1.2.16/deploy/apply-update.sh /root/relay
rm -rf /root/relay-update-1.2.16
docker compose -p deploy -f /root/relay/deploy/compose.yml exec -T app python3 -c "from app.core.config import settings; print('PLATFORM_VERSION:', settings.platform_version)"
```

更新后浏览器按 `Ctrl + F5` 强制刷新后台页面。

- **采集端**：升级至 `1.0.41 (42)`（App 内在线更新即可，或安装 `Relay-SMS-Forwarder-1.0.41.apk`）才能吃到手机端上报提速。
- **管理端**：覆盖安装 `Relay-Hub-Manager-1.0.21.apk` 或在管理端内在线更新。