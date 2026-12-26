# SMS Relay Hub 1.2.14（采集端 1.0.39 权限弹窗与一键直达优化）

本版只更新安卓采集端（管理端仍为 `1.0.20`，Root 模块仍为 `0.4.0`）：

1. **弹窗 UI 全面重构（自绘 `ModernDialog`）**
   - 彻底移除原生 `AlertDialog`，不再受 MIUI / 澎湃系统默认绿色按钮、大字体缩放裁切影响。
   - 统一白底 24dp 圆角卡片 + 蓝色主按钮胶囊；标题与底部按钮固定不压缩，正文区域独立限高滚动（正文超高只滚中间，按钮永远完整可见）。
2. **权限交互对齐双卡助手「点一下直达」（不分机型判断）**
   - 电池优化 → 直接弹系统「一直在后台运行吗？」确认框；
   - 无障碍保活 → 有写入安全设置权限自动开启，否则直接跳系统无障碍列表；
   - 通知使用权、悬浮窗、省电/自启动 → 点击直接跳对应系统设置页；
   - 短信权限、SIM 号码权限、后台通知权限 → 点击直接弹系统权限申请框（被拒时才弹受限解除引导，内含 Root / 应用详情受限设置 / 复制 ADB / 免短信权限 4 个通用出口）；长按「短信权限」可查看用途说明。
3. **首次安装自动权限引导（与双卡助手 `checkPermission` + `ignoreBatteryOptimization` 一致）**
   - 首次打开 App（或升级到 1.0.39 后第一次打开）自动弹出圆角蓝色「权限说明」→ 点「去开启」一次批量申请缺失权限（触发系统合并权限列表弹窗）→ 授权结束自动弹「后台运行」→ 点「允许」直接弹系统电池白名单确认框。
4. **「短信接收模式」弹窗改为两张可选卡片**
   - 卡片包含粗体标题 + 完整说明 + 自定义圆点，绝不被裁切；点一下卡片立即切换并直达所需设置（选「极速模式」未授权时直接弹短信权限框；选「免短信权限模式」未授权通知使用权时直接跳通知使用权列表）。

## 服务器更新方法

将 `sms-relay-hub-update-1.2.14.zip` 上传到服务器 `/root/` 后执行：

```bash
rm -rf /root/relay-update-1.2.14
mkdir -p /root/relay-update-1.2.14
unzip -q -o /root/sms-relay-hub-update-1.2.14.zip -d /root/relay-update-1.2.14
sh /root/relay-update-1.2.14/deploy/apply-update.sh /root/relay
rm -rf /root/relay-update-1.2.14
docker compose -p deploy -f /root/relay/deploy/compose.yml exec -T app python3 -c "from app.core.config import settings; print('PLATFORM_VERSION:', settings.platform_version)"
```
