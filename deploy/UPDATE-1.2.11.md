# SMS Relay Hub 1.2.11：语音验证码入池/接听提速、采集端 JSON 导入与权限拦截引导、管理端滚动修复

完整服务器更新包 `sms-relay-hub-update-1.2.11.zip`（`ReleaseHistory=1` 只带最新发布资产）。无数据库结构迁移。

## 本次修复与新增

1. **语音验证码入池与识别**：
   - 语音转写没有“验证码”关键词或只播读一遍时，若全文只有一个 4~8 位候选数字且不是 11 位手机号/热线号码，自动以 medium 置信度提取进验证码池（修复转写出 `12345678。` 却显示“未提取到”）。
   - 控制台「语音验证码」面板在接听窗口开启期间每 4 秒自动刷新记录与状态，不用手动刷页面。
2. **脚本开窗口后设备立即同步策略、减少反应慢**：
   - `POST /api/v1/voice/window`（或管理端开启窗口、修改语音策略）会自动给对应 `android_app` / `root_module` 设备入队一条 `sync_voice_policy` 指令（15 秒内去重，免设备端弹窗确认）。
   - 采集端 1.0.37 收到该指令立即拉取最新接听策略；同时来电响铃时如果本地缓存策略判定“不接听”，会在响铃瞬间立即异步拉取一次最新窗口策略，拉回来有效则立即补调度自动接听（缓存过期阈值由 120 秒降到 30 秒）。
   - 语音上传 `metadata.subscription_id` 记录 SIM 标识，方便多卡区分。
3. **安卓采集端 1.0.37（versionCode 38）**：
   - 连接配置页新增「粘贴 JSON 导入配置」，与 Root 模块一致支持导入 `{"v":1,"type":"sms-relay-enroll",...}` 一次性兑换 JSON。
   - 针对小米 HyperOS/MIUI 等「未知来源应用，系统已拒绝获取敏感权限」导致短信权限灰叉：App 内请求被拒时弹出专门引导框，提供「去应用详情开启（右上角 ⋮ 允许受限制的设置）」「复制 ADB 授权命令」「Root 自动授权」三个直接出口。
4. **安卓管理端 1.0.19（versionCode 20）**：
   - 修复点击设备/页内按钮、清除远程记录后自动跳回顶部的问题，同页操作保持原滚动位置。

## 脚本对接语音验证码建议顺序

1. 确保目标设备（如语音接听的安卓机）已在平台绑定手机号，脚本用 `POST /api/v1/voice/window` 传 `{"phone_number":"1xxxxxxxxxx","ttl_seconds":120}`（或 `device_id`）开启接听窗口。
2. 外部平台向该号码拨打语音验证码电话。
3. 脚本按原有 WS（`/ws/v1/otp`）或 HTTP 轮询按手机号取码；接听录音上传并 ASR 识别入池后会自动推送给订阅方。

## 小米短信权限被系统拒绝的电脑解锁命令（无 Root 也可）

USB 连接手机并开启 USB 调试后执行一次（ADB 安装/授权后系统会去掉未知来源限制）：

```sh
adb install -r -g app-release.apk
adb shell pm grant io.smsrelay.collector android.permission.RECEIVE_SMS
adb shell pm grant io.smsrelay.collector android.permission.READ_SMS
adb shell pm grant io.smsrelay.collector android.permission.READ_PHONE_STATE
adb shell pm grant io.smsrelay.collector android.permission.READ_PHONE_NUMBERS
```

## 服务器更新步骤

把 `sms-relay-hub-update-1.2.11.zip` 与 `sms-relay-hub-update-1.2.11.zip.sha256` 上传到服务器 `/root/` 后整段执行：

```sh
cd /root && \
df -h / && \
sha256sum -c sms-relay-hub-update-1.2.11.zip.sha256 && \
rm -rf /root/relay-update-1.2.11 && \
mkdir -p /root/relay-update-1.2.11 && \
unzip -q /root/sms-relay-hub-update-1.2.11.zip -d /root/relay-update-1.2.11 && \
sh /root/relay-update-1.2.11/deploy/apply-update.sh /root/relay
```

更新后在后台「应用更新 / 设备端发布」核对采集端为 `1.0.37`、管理端为 `1.0.19`；旧版 App 也可在各自 App 内点“检查更新”在线升级。
