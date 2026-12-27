# SMS Relay Hub 1.2.17 更新说明（开发版）

本地源码版本为安卓采集端 `1.0.44 (45)`、安卓管理端 `1.0.21 (22)`、Root 模块 `0.4.1 (39)` 与 iOS WebMessage 伴生插件 `0.2.3`。

## 一、权限与设置

- 「逐项快捷弹窗开启」显示各项权限的当前状态。普通权限使用系统授权框，批量申请按权限组依次进行。系统决定可用的授权选项和弹窗样式。
- 「通知使用权」在 Android 11 及以上优先打开应用的系统详情页。系统拒绝打开详情页时，应用依次尝试通知使用权列表和应用信息页。Android 10 及以下从列表页开始。
- 从设置返回后，应用复查授权和连接状态。用户可以在系统设置里查看或撤销通知使用权。
- 「启动时检查权限」可在设置中关闭。设备管理器有单独的确认说明，激活后卸载应用前需先解除激活。

## 二、控制中心磁贴

- Android 13（API 33）及以上点「添加到控制中心」，由系统显示确认框。若系统无法提供弹窗，应用显示手动添加指引。
- Android 12、12L 及以下点「查看手动添加步骤」只打开说明。小米 11（MIUI 13 新版控制中心）从右上角下拉，点右上角编辑图标进入快捷设置编辑器，在下方「未添加开关」找到「Relay」，点击图标右上角「＋」圆标（不要只点图标中间，也不要长按往下拖，MIUI 不支持从未添加区拖出），最后点右上角「完成」保存。旧版按钮在 Android 12 上不会发起添加请求，且误写了「长按从未添加区拖出」，本版已修正引导。
- 卸载 App 会同步移除控制中心里的磁贴并清除磁贴回调状态。重装后需要重新执行一次上述添加步骤；覆盖安装（不清除数据）不会移除磁贴。
- 首页磁贴卡片不再混入转发开关状态。未收到回调时显示「尚未收到系统的磁贴添加确认」，收到确认后显示上次添加或移除的结果。该状态不是实时查询系统布局；打开编辑器、预览或关闭说明均不会被计为已添加。
- Android 14（API 34）对应磁贴打开应用的 `startActivityAndCollapse(PendingIntent)` 接口。添加磁贴的 `requestAddTileService` 从 Android 13 开始提供。
- 解决旧的磁贴启动标记残留导致应用再次打开时退出的问题。

## 三、模式三参考双卡助手补齐

- 新增可选开关「转发后清除通知栏原通知」（默认关闭，位置：权限与设置 → 5G 消息 / RCS 与验证码保护）：开启后，通知直收成功加入上报队列并触发上传时自动调用 `cancelNotification` 清除对应的原通知；转发暂停时不清除，防止漏看。

## 四、服务器更新命令（安装目录 `/root/relay`，无占位符）

将 `sms-relay-hub-update-1.2.17.zip` 上传到服务器 `/root/` 后执行：

```bash
rm -rf /root/relay-update-1.2.17
mkdir -p /root/relay-update-1.2.17
unzip -q -o /root/sms-relay-hub-update-1.2.17.zip -d /root/relay-update-1.2.17
sh /root/relay-update-1.2.17/deploy/apply-update.sh /root/relay
rm -rf /root/relay-update-1.2.17
docker compose -p deploy -f /root/relay/deploy/compose.yml exec -T app python3 -c "from app.core.config import settings; print('PLATFORM_VERSION:', settings.platform_version)"
```

更新后浏览器按 `Ctrl + F5` 强制刷新后台页面。

- **采集端**的已安装版本和本地旧包均可能显示 `1.0.43 (44)`，请按实际构建内容核对界面。
- **管理端**的版本为 `1.0.21 (22)`。
