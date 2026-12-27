# SMS Relay Hub 1.2.19 更新说明

本次重点解决「安卓采集端（App 设备）短信显示未设置 / SIM 弹窗提示尚未检测到设备 SIM、设备卡片显示离线或未上报版本」，同时严格按**事件驱动**设计，不增加后台定时上报或网页定时全量刷新。

## 一、根因（真机反编译 + App 队列实测）

1. **同一台手机出现两行短信（一行有号码、一行「未设置」）**：
   Root 模块与安卓 App 在平台是**两条独立的设备记录**（不同 `device_id`）。手机号/SIM 档案按设备隔离，App 设备不会自动继承 Root 设备绑定的手机号；且两者 `source` 不同（`root_module` vs `android_app`），各自入库。
2. **小米 11（MIUI）App 上报 `sim_slot=null`**：
   MIUI 隐私保护机制（`AppOpsServiceStubImpl`）把 `READ_PHONE_STATE(51)` / `READ_PHONE_NUMBERS(65)` 映射到真实权限 `AppOps 10032`。当该应用 `10032 = ignore`（隐私返回空数据）时，系统权限页仍显示「已允许」，但 `SubscriptionManager.activeSubscriptionInfoList` 静默返回空列表。
   旧代码随后在 `SubscriptionSnapshot` 里把 `subscriptionId` 也清成 `null`，导致上报里连 `sim_slot` 和 `subscription_id` 都没有，平台无法按卡槽匹配手机号，也不会自动建立 SIM 槽位档案。
3. **一加 13（ColorOS）正常**：ColorOS 没有这套 `10032` 拦截，App 能正常读到卡槽和 SIM 号码并随短信上报，所以自动填入接收手机号。
4. **设备卡片显示「离线 / 未上报版本 / 尚未上报」**：
   - 设备只在收到短信时才更新 `last_seen_at`，超过 3 分钟没新短信就显示离线；App 每 20 秒的指令轮询此前不刷新活跃时间。
   - 管理端只有短信列表自动刷新，设备卡片停留在登录/上次手动刷新时的旧缓存。

## 二、本次修改内容

### 1. 安卓采集端 `1.0.48 (49)`（无 Root 也可用）
- **免权限卡槽解析**：新增 `SubscriptionManager.getSlotIndex(subId)` 与 `getSubscriptionIds(slot)` 兜底（源码与真机验证：不做 `10032` AppOps 拦截）。即便 MIUI 隐私保护让 SIM 列表返回空，也能拿到真实在用卡槽（如 `subId=5 → 卡槽2`、`subId=6 → 卡槽1`）和 `subscription_id` 并随短信上报。
- **绝不误丢 subId**：`SubscriptionInfo` 查询 `Missing` 时，只要 `getSlotIndex` 证实该 `subId` 属于当前在用槽位，就保留并补齐 `slotIndex`（真正过期的历史 subId 仍会被 `getSlotIndex=-1` 剔除）。
- **本机号码读取增强**：支持 `READ_SMS` 作为 `line1Number` 读取权限兜底，运营商名称通过 `simOperatorName` 补充。
- **事件驱动 SIM 主动上报（无定时器）**：新增 `SimProfileReporter` + 平台接口 `POST /api/v1/devices/self/sim-profiles`：
  - 首次配置保存（手动保存 / 扫码 / 粘贴 JSON）、App 冷启动、返回 App 前台（权限开启后）时读取当前在用 SIM 并比对本地指纹；**只有首次未上报或卡槽/subId/运营商/号码发生变化时才发包**（空列表不会清空平台已有档案）；
  - 收到短信解析出平台尚未见过的新卡槽、或已有卡槽新读出手机号时，立即增量触发一次上报；
  - 若指纹未变化，直接跳过，0 网络开销。
- **MIUI 隐私拦截检测与一键引导**：
  - 新增 `10032`（真实手机信息）原始 AppOps mode 检测；当标准电话权限显示已开但 `10032` 未允许时，在「SIM 号码权限」页显示醒目红字提醒，一键引导弹窗直达本应用 MIUI 权限页（也可复制 ADB 命令，或用户亲自点击「Root 一键允许」）。
  - 修复原「通知类短信」跳转中包含 `exported=false` 的 `AppPermissionItemActivity` 导致静默失败的问题；权限清单和首次启动检查同步纳入 `10032` 拦截项。

### 2. 后端（`1.2.19`）
- 新增 `POST /api/v1/devices/self/sim-profiles`（HMAC 鉴权 + nonce 防重放）：
  - **绝不覆盖手动绑定的手机号**，用户手动删除的映射也不会被自动复活；
  - 仅当 SIM 档案发生真实新增或号码/subId 变化时，自动补算该设备历史「未设置」消息的接收手机号（不在短信入库热路径做全表扫，保证短信转发 0 额外延迟）。
- 设备指令轮询 `/devices/{id}/commands/pending` 鉴权通过后顺带刷新 `last_seen_at`（30 秒内合并一次写，不增加任何额外网络请求），App / Root 在线状态准确显示。

### 3. 管理端 Web
- **零新增定时器**：仅在你从其他标签页切回「设备」页时拉取一次最新设备状态；后台不做全量设备轮询。
- 消息列表新增「来源设备」列（显示设备名称与 `App` / `Root模块` 标识，悬停看完整设备 ID），一眼分清同一条短信是 Root 还是 App 推送的。
- SIM 弹窗新增「运营商 / 来源（自动识别 / 手动绑定）」列和说明文字；手动保存手机号后会自动刷新消息列表并提示历史「未设置」已自动补算。

## 三、服务器更新命令（安装目录 `/root/relay`）

将 `sms-relay-hub-update-1.2.19.zip` 上传到服务器 `/root/` 后执行：

```bash
rm -rf /root/relay-update-1.2.19
mkdir -p /root/relay-update-1.2.19
unzip -q -o /root/sms-relay-hub-update-1.2.19.zip -d /root/relay-update-1.2.19
sh /root/relay-update-1.2.19/deploy/apply-update.sh /root/relay
rm -rf /root/relay-update-1.2.19
docker compose -p deploy -f /root/relay/deploy/compose.yml exec -T app python3 -c "from app.core.config import settings; print('PLATFORM_VERSION:', settings.platform_version)"
```

更新后浏览器按 `Ctrl + F5` 强制刷新后台页面。

## 四、手机端说明

1. **无 Root 手机（如一加 13、小米 14）**：App 更新到 `1.0.48` 后，即使电话/SIM 列表被隐私保护拦截，也能自动识别并上报卡槽；若系统对手机号本身做了隐私隐藏（返回空），在「权限与设置 → SIM 号码权限」里按提示开启对应隐私权限，开启后返回 App 会自动重新读取并在有变化时上报。
2. **小米 / 红米**：覆盖安装 MIUI 会把「通知类短信（10018）」重置为拒绝；若收到权限被重置提醒，点通知在系统弹窗选「始终允许」即可。
3. **只想保留一个渠道推送**：Root 模块和 App 同时开会各自产生一条来源记录（平台标记「重复采集」属预期提示）。若要只用 App，可停掉 Root 模块；若要只用 Root，可把 App 转发开关关掉（App 不再用于采集）。
