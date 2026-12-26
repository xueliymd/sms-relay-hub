# Relay 通用脚本 API 客户端

这个目录不是 Air724 专用适配器。`otp_client.py` 是普通 Python、服务器脚本、自动化任务和其他支持 WebSocket 的客户端可复用的参考实现。

## 实时取码

```python
from clients.script_api.otp_client import ScriptApiClient

client = ScriptApiClient(
    "http://127.0.0.1:39300",
    "后台创建的脚本 API 令牌",
    "+8613800138000",
)
otp = client.listen_once(timeout_seconds=60)
print(otp.code)
```

客户端会自动完成：

1. 将 `http://`/`https://` 平台地址转换成 `ws://`/`wss://`。
2. 连接 `/api/v1/ws/otp`。
3. 发送 Script API Token 完成鉴权。
4. 订阅指定接收手机号 `phone_number`（必填）；`device_id`、`sim_slot`、`sender`、`keyword` 可选。脚本令牌不要求绑定设备 ID。
5. 只返回平台新推送的 OTP 事件，不返回短信正文。
6. **平台 1.1.2 在 WS 发送完成后自动消耗该条验证码**，无需客户端 ACK、回调或第三方提交成功通知。收到事件后直接使用，不要再调用 Claim 确认同一个码。

同一码只交付一个匹配订阅，HTTP Claim 与 WS 竞争同一条可用记录；不会向所有订阅广播。没有匹配订阅、发送错误或超时不记为已领取，原到期时间不续期。取码页每 2 秒同步“已领取（已消耗）”，与短信已读、第三方兑换状态无关。无 ACK 时“成功”只指服务器发送完成，异常网络下不能保证对端业务代码读到或处理完成。进程崩溃留下的“投递中”不自动重发，到原有效期清理。

认证成功后必须在 10 秒内发送一次手机号订阅（`phone_number` 必填）；一条连接只能订阅一个手机号。参考客户端默认每 25 秒发送应用层 `{"type":"ping"}`，平台在 3 分钟没有任何客户端帧时自动断开连接。需要调整时可向 `listen_once` 传入 `ping_interval_seconds`。

## 断线补取

```python
otp = client.claim_latest(timeout_seconds=10)
if otp is not None:
    print(otp.code)
```

HTTP Claim 是断线恢复入口，不是正常轮询入口。请求必须带 `phone_number`（`device_id`、`sim_slot`、`sender`、`keyword` 为可选附加筛选）；在线状态使用 WebSocket，重连后最多调用一次 Claim，然后继续等待 WebSocket。成功后同样消耗；WS 已交付的码不会被 Claim 返回，没有其他新码则返回 404（参考客户端转换为 `None`）。

## 鉴权区别

- Android、Root、iPhone 的设备凭据用于短信上报。
- Script API Token 用于 WebSocket 取码和 HTTP Claim。
- Script API Token 不填写到 Android、Root 或 iPhone 的设备凭据位置。
- Script API Token 不要求绑定设备；目标手机号 `phone_number` 为必填订阅范围，`device_id` 仅为可选来源筛选条件。
- 平台按手机号匹配采用「精确手机号优先 + 绑定设备未设置兜底」：已识别卡槽号码的短信严格按手机号匹配；精确池为空时，自动从绑定了该手机号（SIM 资料里保存过该号码）的设备取最新一条「未设置」的短信验证码（模式三专用，语音转写记录不参与跨卡槽兜底）。领走后自动标记已领取与已读。

## 已验证链路

`backend/tests/test_script_api_network.py` 会启动隔离的真实 Uvicorn TCP 端口，创建设备和 Script API Token，再由独立 WebSocket 客户端等待推送。测试核对验证码和短信 `message_id`，验证无需 ACK 已自动变为 claimed，随后 Claim 不会重复返回；再断开 WS 上报新短信，验证 HTTP 补取一次后不可重领。这是本地生成测试数据的协议联调，不冒充生产短信验收。
