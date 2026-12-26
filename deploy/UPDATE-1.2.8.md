# SMS Relay Hub 1.2.8：Root 模块 0.3.23 在线热切换挂载保持与读取稳定性更新包

这是**完整服务器更新包**（`sms-relay-hub-update-1.2.8.zip`），默认 `ReleaseHistory=1`：每个平台只打包最新一版客户端二进制（不内嵌历史旧包和 155MB 语音模型权重），包体仍约 20 MB 量级。

## 一、本次修复内容（Root 模块 `0.3.21` → `0.3.23`，versionCode `35`）

针对小米 11（MIUI）真机排查到的“模块服务未运行 / 点击更新报错 / 卡死 / 大量历史未识别号码短信”问题，定位并修复了 4 个叠加根因：

1. **编译漏掉 `-tags sqlite_fallback`**：`native/build.ps1` 本身带此标签，但之前绕过脚本手工 `go build` 出的二进制缺少 SQLite 直读实现，退回 Content Provider 慢速逐字段查询。本次已通过 `native/build.ps1` 重新编译双架构运行时（arm64 + arm），并在 `README.md` 同步明确编译标签。
2. **`USR1` 唤醒信号打断 `wait` 产生孤儿 reader**：`service.sh` 旧版在 `wait "$reader_pid"` 时收到 `inotifyd` 发来的 `USR1` 会提前跳出等待，旧 reader 未退出又启动新 reader（真机抓到 4 个并发 `read` 叠加）。新版改为循环等待并检查子进程存活/僵尸状态，超 65 秒未完成主动终止回收；热切换停止 worker 时也会清扫残留的 `read` 子进程。
3. **外部 `content` 命令无超时**：Java `app_process` 子进程卡死后 `read` 永不退出、整条转发停摆。现所有外部命令统一加 6 秒超时并在超时/取消时杀掉整个进程组；批量投影去掉 MIUI 不存在的 `slot_index` 列，减少逐字段回退。
4. **旧 Provider 游标重放历史短信**：旧游标停留在数月前导致一次捞出 482 条历史短信。现增加历史防倒灌保护（单次待处理 ID 超过 50 条时直接将游标对齐到当前最新尾部，绝不把历史批量塞入转发队列）。

其它端版本保持不变：安卓采集端 `1.0.36`（vc `37`）、安卓管理端 `1.0.17`（vc `18`）、iOS WebMessage 伴生插件 `0.2.2`。无新增数据库迁移。

## 二、服务器更新步骤（在宝塔终端整段粘贴）

先把 `sms-relay-hub-update-1.2.8.zip` 和 `sms-relay-hub-update-1.2.8.zip.sha256` 上传到服务器 `/root/`，然后执行：

```sh
cd /root && \
df -h / && \
sha256sum -c sms-relay-hub-update-1.2.8.zip.sha256 && \
rm -rf /root/relay-update-1.2.8 && \
mkdir -p /root/relay-update-1.2.8 && \
unzip -q /root/sms-relay-hub-update-1.2.8.zip -d /root/relay-update-1.2.8 && \
sh /root/relay-update-1.2.8/deploy/apply-update.sh /root/relay
```

更新后验证：

```sh
curl -fsS 'http://127.0.0.1:39300/api/v1/health'; echo
curl -fsS 'http://127.0.0.1:39300/api/v1/releases/root/latest'; echo
curl -fsS 'http://127.0.0.1:39300/api/v1/releases/root/update.json'; echo
```

预期 `/api/v1/releases/root/latest` 和 `update.json` 返回 `versionCode=35`、`versionName=0.3.23`。

## 三、各 Root 手机怎么更新到 0.3.23

- **已通过本次 USB 直装修复的小米 11**：本机模块文件已替换为 `0.3.23`，无需重启手机；确认服务器已升到 1.2.8 后，也可在模块控制台点「检查更新」核对版本一致。
- **其它安装了 `0.3.20` / `0.3.21` 的 Root 手机**：服务器更新到 1.2.8 后，打开模块本机控制台（`http://127.0.0.1:35000`，带 token 的完整地址见 `/data/adb/sms-relay/run/web.url`）点「检查更新 / 在线更新」即可热切换免重启升级到 `0.3.23`；或直接在 APatch / Magisk 里刷入 `sms-relay-root-module-0.3.23.zip`（在服务器更新后也可从 `/assets/releases/root/34/sms-relay-root-module-0.3.23.zip` 下载）。

## 四、Root 0.3.23 追加修复（针对首次刷入、在线更新、二次刷入）

1. **修复热切换目录改名导致 APatch `/system/bin` 挂载失效**：旧热切换用 `os.Rename` 替换整个模块目录，而 `/system/bin/sms-relay-runtime` 绑定挂载仍指向旧目录 inode，导致 `sms-relay-upload` 启动旧二进制。0.3.23 热切换改为**原地覆盖文件内容、保持目录与文件 inode 不变**，并补充失败原地回滚。
2. **上传路径与模块内运行时解耦**：`service.sh` 调用上传脚本时显式传入 `SMS_RELAY_RUNTIME`（模块内 `system/bin/sms-relay-runtime`），不再依赖 `/system/bin` 挂载指向；`customize.sh` 覆盖安装时同样原地写入，避免二次刷入破坏已有挂载。
3. **热切换自动重启上传守护与 Web 控制台**：热切换同步停掉旧 `uploader-daemon`，并在返回更新成功响应后延时重启 Web 控制台，避免控制台残留旧版本（例如旧版导致的「数据库验证未通过」）。
4. **SIM 号码清洗 `"NULL"` 字符串**：过滤 SIM 信息读取中的 `NULL`/`null` 字符串，避免把字面量 `"NULL"` 当成手机号写入缓存或上报。