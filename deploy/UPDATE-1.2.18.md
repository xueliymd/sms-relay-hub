# SMS Relay Hub 1.2.18 更新说明

本次更新修复扫码/粘贴 JSON 自动配置提示「二维码无效或已被使用」、配置不填充的完整链路问题，并同步收录最新客户端：

- 安卓采集端 `1.0.47 (48)`
- 安卓管理端 `1.0.22 (23)`
- Root 模块 `0.4.1 (39)`（本地源码补充 `expected_client_type` 请求，向后兼容，可在后续重编模块时生效）

## 一、根因与后端修复

1. 旧逻辑在平台消费一次性 token 后，采集端才本地检查 `client_type == "android_app"`：如果用户拿安卓采集端去扫 `root_module` 设备的二维码，平台先把一次性 token 扣掉，客户端随后报「二维码不是采集端配置」且不填配置；再次扫描同一个码时平台返回 400，提示「二维码无效或已被使用」。
2. 后端 `/api/v1/enrollment/consume` 新增可选字段 `expected_client_type`（支持 `android_app` / `root_module`，不传则保持旧版兼容）：
   - 在**消费 token 之前**先校验设备类型是否匹配；不匹配返回 `409 device_client_type_mismatch`，**不扣掉 token**，真正的目标客户端仍可继续用同一个码。
   - 设备被停用/不可用检查同样提前到扣 token 之前，避免异常白扣一次性码。
3. `release-catalog.json` 修复了 `android` 平台历史条目乱序问题，统一按 `version_code` 降序排列并补齐无 BOM UTF-8，确保客户端在线更新稳定读取最新版本。

## 二、安卓采集端 1.0.45 (46)

- 「粘贴 JSON 导入配置」优先使用剪贴板中新复制的 JSON，不再被输入框内上一次失败的旧 JSON 残留覆盖。
- 「从相册选择二维码」下方新增常驻导入结果提示（绿色成功 / 红色失败原因），不再被 `refreshStatus()` 自动覆盖擦除；首页底部运行状态也会保留最近一次导入失败原因。
- 直接解析并展示平台返回的具体错误码：类型不匹配、已过期、已被同设备新二维码替换、设备已停用、网络超时/连接失败一目了然。
- 请求 `/api/v1/enrollment/consume` 时携带 `expected_client_type: "android_app"`。
- 同步包含 1.0.44 的小米 11（MIUI 13 Android 12）控制中心磁贴引导修复。

## 三、安卓管理端 1.0.22 (23)

- 生成二维码弹窗顶部明确标注「适用端：安卓采集端 App / Root 模块控制台」，防止拿错类型扫码。
- 明确提示「对同一设备重新生成二维码，会使上一张未使用的旧二维码立即失效」，避免扫旧码。

### 1.0.46 (47) 紧急修复（真机实测定位）

1. **扫码报「二维码有效期无效」**：后端 `datetime.isoformat()` 输出的 `expires_at` 形如 `2026-12-27T16:05:00.123456+00:00`（结尾 `+00:00`）。JDK 17 的 `Instant.parse` 能解析，但 Android 12（MIUI 13）自带的 libcore `Instant.parse` 不认 `+00:00`（仅支持 `Z` 结尾），在真机上解析直接抛 `DateTimeParseException`，在本地就中断退出，请求根本没发到平台。1.0.46 改为 `Instant.parse` → `OffsetDateTime.parse(ISO_OFFSET_DATE_TIME)` → `LocalDateTime`（视为 UTC）依次回退解析，彻底兼容后端所有时间格式。
2. **扫码过程字颠倒**：ZXing 库在 Manifest 中默认给 `CaptureActivity` 设置了 `screenOrientation="sensorLandscape"`，与代码 `setOrientationLocked(false)` 冲突导致扫码页提示文字旋转颠倒。1.0.46 在清单中覆盖为 `portrait` 竖屏并锁定方向。

## 四、服务器更新命令（安装目录 `/root/relay`，无占位符）

将 `sms-relay-hub-update-1.2.18.zip` 上传到服务器 `/root/` 后执行：

```bash
rm -rf /root/relay-update-1.2.18
mkdir -p /root/relay-update-1.2.18
unzip -q -o /root/sms-relay-hub-update-1.2.18.zip -d /root/relay-update-1.2.18
sh /root/relay-update-1.2.18/deploy/apply-update.sh /root/relay
rm -rf /root/relay-update-1.2.18
docker compose -p deploy -f /root/relay/deploy/compose.yml exec -T app python3 -c "from app.core.config import settings; print('PLATFORM_VERSION:', settings.platform_version)"
```

更新后浏览器按 `Ctrl + F5` 强制刷新后台页面。

## 五、安卓采集端 1.0.47 (48) —— 全品牌短信通道大修与广播极速优化

### 1. 小米 11 实测根因（铁证）
- 同一条服务号/平台验证码短信，Root 模块能收到、安卓采集端没收到：**不是两个渠道只能二选一**，而是 MIUI 对第三方应用默认把私有权限 `OP_READ_NOTIFICATION_SMS`（AppOps `10018`）设为 `ignore`。
- 这一个开关同时造成两重拦截：
  1. 广播层：`miui-services.jar` 的 `BroadcastQueueImpl` 发现短信带 `miui.intent.SERVICE_NUMBER=true` 且本应用 `10018 != allow` 时，直接跳过投递（日志 `MIUILOG- Sms Filter packageName : io.smsrelay.collector`）；
  2. 数据库层：`MmsSmsUtils.allowReadNotificationSms()` 同样检查 `checkOp(10018)`，不为 `allow` 就给非默认短信应用的查询强制叠加 `sp_type = 0` 过滤条件，导致数据库兜底连补抓也读不到这条短信。
- 额外实机验证：**MIUI 每次 `adb install -r` 覆盖安装都会把 `10018` 重置回 `ignore`**。

### 2. 全品牌修复内容
- 新增 `SmsDeliveryRestriction`：自动识别 MIUI/澎湃 OS，实时检测 `10018` 是否允许（走原始 mode 读取，避免 `MODE_DEFAULT` 被误判为允许）；未允许时首页红字提醒，「权限与设置」「逐项权限快捷开启」一键拉起 MIUI 原生「通知类短信：拒绝 / 始终允许」单项授权弹窗（用户亲自点「始终允许」即生效，无 Root 也能用）。
- 覆盖安装后自动巡检：发现 `10018` 被 MIUI 重置时，推送高优先级通知「更新后 MIUI 重置了『通知类短信』权限」，点通知直达系统授权弹窗恢复。
- 数据库兜底通道重写（`SmsInboxObserverController`）：
  - 监听 `content://sms` 父 URI（修复监听子 URI `content://sms/inbox` 永远收不到系统对父 URI 发出的通知回调的 bug）；
  - 0.35s 防抖 + 5s 周期兜底 + 启动立即补抓 + 开机/模式切换补抓，游标初始化放到独立 Handler 线程，绝不阻塞主线程；
  - 显式列名探测缓存（避免部分机型不存在 `sim_id`/`phone_id` 列导致整条 SQL 抛 `SQLiteException`），只传 `projection` 不传单列 `null`。
- 新增跨品牌卡槽解析器 `SimSlotResolver`：兼容 MIUI `sim_id` 存 `subscriptionId`（如 5/6 对应槽位 1/0）、华为 EMUI `sub_id` 存物理槽位（0/1）、OEM 广播把 `subId` 塞进 `slot`、部分厂商大小写不同的 key（`simId`/`slotId` 等），统一对照当前活跃订阅 `SubscriptionManager.getActiveSubscriptionInfoList()` 判定真实卡槽。
- 广播兼容扩展：在保留 manifest 接收器的同时，新增受系统 `BROADCAST_SMS` 权限保护的运行时接收器，并兼容 `android.provider.OppoSpeechAssist.SMS_RECEIVED` 文本广播，切换「免短信权限模式」时严格停用。

### 3. 广播读取与推送速度优化
- **独立广播快车道**：广播实时上报与历史积压/重试队列完全分离，新短信不再排在历史补传后等待；每条广播单独完成即单独结束 `goAsync()`，不被同批慢请求拖累；并发线程池独立互不抢占。
- **绝不误吞广播**：广播主链路去掉「45 秒内相同验证码数字」「96 字前缀相同」的模糊去重，只按 `发件人 + 卡槽提示 + 运营商时间 + 正文 SHA-256` 精确去重（仅防 manifest 与动态接收器重复投递同一条广播），第二条同验证码短信照常 100% 上报。
- **广播优先不抢跑**：广播在收到瞬间用无锁内存 Map（O(1)，主线程 0 磁盘/0 JSON/0 Binder/0 解密）登记已处理指纹（覆盖运营商时间与接收时间双基准），数据库兜底补抓时二次检查，绝不会抢在广播前发出不带卡槽的数据库副本或重复上报。
- **连接保活**：移动数据（4G/5G）下也每 4 分钟保持一次极小健康检查，避免长时间闲置后第一条短信现场做 TCP/TLS 握手（省 300~1500ms 首包握手耗时）。

## 六、更新后手机端操作提醒

安卓采集端在「检查软件更新」中在线升级到 `1.0.47` 后：
- 小米 / 红米（MIUI / 澎湃 OS）手机如果收到「更新后 MIUI 重置了『通知类短信』权限」通知，点一下通知在弹出的系统窗口选「始终允许」即可；平时也可在 App 内「权限与设置 → MIUI 通知类短信权限」随时检查开启。
- 华为 / 荣耀、OPPO / 一加 / realme、vivo / iQOO、三星、Pixel 原生等非小米机型会自动走标准广播 + 父 URI 数据库兜底双通道，并按当前在用 SIM 自动纠正卡槽映射，无需额外开关。
