# SMS Relay Hub 1.2.15（模式三手机号兜底取码 + 采集端 1.0.40 卡槽线索增强）

## 解决什么问题

使用采集端「免短信权限模式（模式三）」时，通知栏消息经常不带卡槽 `sub_id/slot`。双卡设备若在后台绑定了两个手机号，平台无法判断消息属于哪张卡，接收号码会显示为「未设置」。旧版平台：
- `POST /otp/claim` 与 `GET /otp/claim.txt` 强制要求 `phone_number` 且只按手机号哈希查库 → 未设置的短信永远领不到；
- `/ws/otp` 遇到 `receiving_phone` 为空直接跳过，且要求身份状态为 `resolved` → 未设置的短信永远不推送；
- 结果页面上一直挂「待领取」「未读」，脚本读不到码。

## 新取码规则（脚本原来怎么写都不用改）

脚本照常按手机号订阅/领取：`{"phone_number":"手机号"}`。平台内部自动走两级匹配：

1. **第一优先 · 精确手机号匹配**：短信已识别出接收手机号时，严格按 `receiving_phone == phone_number` 匹配。卡 2 已识别号码的验证码绝不会发给卡 1 的脚本。
2. **第二优先 · 绑定设备「未设置」兜底**：当精确匹配当前没有可领取的码时，平台自动查**绑定了该 `phone_number` 的设备**（在设备 SIM 资料里保存过该手机号），从这些设备里按入库时间倒序取**最新一条接收号码为「未设置」的验证码**交付给脚本。若订阅里同时指定了 `device_id`，兜底也只在这台设备里找。**语音通话转写记录（`source=voice_call`）保持严格卡槽隔离，不参与跨卡槽兜底**，避免双卡语音任务串码。
3. **只传 `device_id` 也支持**：`/ws/otp` 订阅帧、`POST /otp/claim`、`GET /otp/claim.txt` 均允许只传 `device_id`（可选再加 `sim_slot` / `sender` / `keyword`），直接取这台设备最新一条可用验证码（含「未设置」）。`phone_number`、`device_id`、`sim_slot` 至少传一个。
4. **领走即消耗、自动已读**：无论 WS 投递成功还是 HTTP Claim 成功，都会原子标记 `otp.status = claimed`，同时把对应短信 `read_at` 置为当前时间，页面 2 秒内自动从「待领取 / 未读」变为「已领取 / 已读」，不会重复发码。

## 模式三卡槽识别增强（采集端 1.0.40）

在保持通知 0ms 直发、不增加延迟的前提下，新增本地卡槽线索解析（`NotificationSlotHintParser`）：
- 支持字符串形式的 `sub_id` / `slot`（如 `"1"`、`"slot_index=0"`）、嵌套 Bundle、`groupKey` / intent data URI 中的 `slot=` / `sub_id=`；
- 支持标题提示词解析（`卡1` / `卡二` / `SIM2` / `主卡` / `副卡`）及用户给 SIM 自定义的唯一名称匹配；
- 能解析出卡槽时直接按第一优先精确匹配手机号；解析不出时走第二优先兜底，保证脚本一定能取到码。

## 服务器更新命令（安装目录 `/root/relay`）

将 `sms-relay-hub-update-1.2.15.zip` 上传到服务器 `/root/` 后执行：

```bash
rm -rf /root/relay-update-1.2.15
mkdir -p /root/relay-update-1.2.15
unzip -q -o /root/sms-relay-hub-update-1.2.15.zip -d /root/relay-update-1.2.15
sh /root/relay-update-1.2.15/deploy/apply-update.sh /root/relay
rm -rf /root/relay-update-1.2.15
docker compose -p deploy -f /root/relay/deploy/compose.yml exec -T app python3 -c "from app.core.config import settings; print('PLATFORM_VERSION:', settings.platform_version)"
```

## 手机端更新

- 方式一（推荐）：服务器更新后，打开采集端在线更新（平台已内置 `1.0.40 (41)` 发布目录）。
- 方式二：直接安装 `Relay-SMS-Forwarder-1.0.40.apk` 覆盖旧版（同签名，保留配置与队列）。
