# SMS Relay Hub 1.2.9：管理端配置二维码 + SIM 手机号删除不复活修复

完整服务器更新包 `sms-relay-hub-update-1.2.9.zip`（约 19MB，`ReleaseHistory=1` 只带最新三端资产）。Root 模块保持 `0.3.23`（vc `35`），安卓采集端保持 `1.0.36`（vc `37`）。无数据库结构迁移。

## 本次变更

1. **安卓软件管理端 `1.0.18`（versionCode `19`）新增「生成配置二维码」**：
   - 设备页 → 启用中的设备卡片 →「生成配置二维码（5分钟有效）」；
   - 本地生成高清二维码图片展示，支持一键复制扫码内容，二维码 5 分钟有效且只能兑换一次，不含长期密钥；
   - 同签名（`f6bfe7a6…`），可直接覆盖安装 `1.0.17`。
2. **修复「删除 SIM 手机号映射」删后复活**：
   - 根因：后端 `list_sim_profiles()` 每次查询会从设备历史短信元数据自动补建 SIM 记录，之前 DELETE 直接删行，下一次刷新又被历史短信重建，看起来“删不掉”；
   - 修复：删除时清空号码密文并保留手动抑制占位，列表/单查接口不返回该占位行，历史短信不再把它复活；后续手动重新「修改号码」绑定新号码可正常恢复。必须更新服务端才能生效。

## 服务器更新步骤

把 `sms-relay-hub-update-1.2.9.zip` 与 `sms-relay-hub-update-1.2.9.zip.sha256` 上传到服务器 `/root/` 后整段执行：

```sh
cd /root && \
df -h / && \
sha256sum -c sms-relay-hub-update-1.2.9.zip.sha256 && \
rm -rf /root/relay-update-1.2.9 && \
mkdir -p /root/relay-update-1.2.9 && \
unzip -q /root/sms-relay-hub-update-1.2.9.zip -d /root/relay-update-1.2.9 && \
sh /root/relay-update-1.2.9/deploy/apply-update.sh /root/relay
```

更新后管理端 App 内「检查更新」可拉取 `1.0.18`，或直接用 Release 中的 `Relay-Hub-Manager-1.0.18.apk` 覆盖安装。
