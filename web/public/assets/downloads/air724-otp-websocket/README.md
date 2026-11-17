# Relay Air724 OTP 客户端

这个客户端用于合宙 Air724/Air724U 设备连接 Relay 短信转发平台，接收平台推送的最新短信验证码。

## 兼容运行时

- 当前脚本使用合宙官方 `openLuat/Luat_Lua_Air724U` 旧版 Lua 5.1 运行时接口。
- 依赖 `socket.tcp`、`http.request`、`json` 和 `crypto`，不使用新版 LuatOS 的 `websocket` 模块。
- 新版 LuatOS 硬件不直接运行本文件；后续适配新版硬件时只替换客户端适配层，服务端 WebSocket 协议不变。

## 配置

编辑 `main.lua` 顶部的 `CONFIG`：

- `host`：Relay 服务器地址或 IP，不填协议头。
- `port`：Relay 对外入口端口，默认部署为 `39300`；TLS/WSS 填反向代理对应端口，不要直接填写容器内的 `8000`。
- `tls`：使用 HTTPS/WSS 时设为 `true`，局域网 HTTP/WS 测试设为 `false`。
- `script_api_token`：在后台“设备”页添加“合宙 724 取码”设备后显示一次的脚本 API 令牌。
- `phone_number`：取码手机号，必须与平台中短信接收号码一致。
- `device_id`、`sender`、`keyword`：可选筛选条件，留空表示不增加该条件。

## 工作方式

1. 客户端通过 WebSocket 发送 `auth` 和 `subscribe`。
2. 平台收到新短信并提取验证码后，向一个匹配的 WebSocket 连接推送 `otp` 事件。平台 1.1.2 发送成功即自动消耗，不要求客户端 ACK、回调或第三方提交结果。
3. 客户端按 `otp_id` 去重，并通过系统消息事件 `RELAY_AIR724_OTP` 提供验证码。
4. WebSocket 断线重连并完成订阅后，仅执行一次 HTTP Claim 作为漏发恢复；正常取码不轮询 HTTP。
5. WebSocket 每 25 秒发送应用层 ping，3 分钟无客户端帧会被关闭；网络失败使用递增重连等待，避免高频空转。

同一码只交付一个领取端，WS 和 HTTP 共用一次性领取状态。WS 收到码后直接使用，不要再 Claim 确认同一码；没有其他新码时 Claim 返回 404。没有匹配订阅或发送失败不算已领取，不延长原有效期。取码页每 2 秒同步，与短信已读状态独立。无 ACK 时服务器只能确认发送完成，异常断网下不能保证客户端业务处理完成。

已正常接入的脚本无需为此修复重新刷写，只更新服务器。

这个脚本是取码端，不是短信上报端。Android 应用、Android Root 和 iPhone 快捷指令仍使用原有 HTTP 上报接口。
