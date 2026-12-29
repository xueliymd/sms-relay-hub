# Relay Hub 管理端 iOS 版（自签名 .ipa）

与安卓管理端同源的苹果原生管理端 App（SwiftUI，最低支持 iOS 15，兼容刘海屏与灵动岛安全区）。

## 功能
- 平台地址 + 管理员账号密码登录（支持 Token 直登、扫码识别平台地址）；
- 短信列表、正文关键词搜索、按设备筛选、下拉刷新、验证码一键复制、已读/未读、删除平台记录；
- 取码记录（查看脚本领取/过期状态）；
- 设备状态、SIM 卡档案、开启语音接听窗口、远程查电量/触发上传；
- 平台版本信息、内置完整网页控制台（SIM 绑定、转发规则、ASR、API 令牌等全功能）。

## 云端编译（无需 Mac）
在 GitHub 仓库 Actions 页选择 **Build iOS Manager IPA** → **Run workflow**，约 2 分钟后下载构建产物 `Relay-Hub-Manager-iOS-IPA`（解压即得 `.ipa`）。

## 用 Sideloadly 自签名安装
1. Windows 电脑安装官方桌面版 iTunes（不要微软商店版）和 Sideloadly（https://sideloadly.io/）。
2. 数据线连接 iPhone 并点“信任此电脑”。
3. 将 `.ipa` 拖入 Sideloadly → 选好手机 → 填 Apple ID → 点 Start（按提示输入双重认证验证码）。
4. 安装后手机端：设置 → 通用 → VPN与设备管理 → 信任该证书；iOS 16+ 如提示开发者模式，在 设置 → 隐私与安全性 → 开发者模式 打开并重启。
5. 免费 Apple ID 签名有效期 7 天，到期前用数据线再执行一次签名覆盖即可（数据保留）；付费开发者账号有效期 1 年。
