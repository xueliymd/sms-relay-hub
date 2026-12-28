# SMS Relay Hub 1.2.20 更新说明

本次紧急修复「安卓管理端 / 网页后台搜索短信报错」问题（搜「驿站」「123」等任何能匹配到短信的关键词都报 HTTP 500，以及网页报 `筛选失败：invalid_filter`）。修复已在本地 **PostgreSQL 16.4 真实数据库** 上完成「旧代码复现 500 → 新代码全部 200」端到端对照验证。

## 一、根因（真实 PostgreSQL 16.4 复现证实）

### 1. 安卓管理端一搜索就 HTTP 500（搜「驿站」、搜「123」都报）
后端短信列表接口 `GET /api/v1/admin/messages` 有两条查询分支：
- **不带关键词的普通列表**：查询验证码状态时传入的是数据库字符串 ID（`str`），SQL 生成 `otps.message_id IN (%s::VARCHAR)`，正常返回 200。
- **关键词 / 发送者搜索分支**（`store.py` 的 `list_messages`）：把结果列表的 `m.id`（`UUID` 对象）直接传给 `OtpModel.message_id.in_(...)`。PostgreSQL 方言会编译成 `otps.message_id IN (%s::UUID)`，而数据库列 `otps.message_id` 是 **`VARCHAR(36)`**。

PostgreSQL 严格区分 `varchar` 和 `uuid`，两者直接比较没有对应运算符，直接抛数据库错误：
`ERROR: operator does not exist: character varying = uuid`（SQLSTATE 42883）→ 接口返回 **HTTP 500**。

这也完美解释了两个现象：
- **只要搜索匹配到至少 1 条短信就必 500**（「驿站」「123」都能匹配到历史短信）；如果搜的是完全匹配不到的词，不执行那段带 UUID 的 SQL，反而返回 200 空列表。
- 本地开发跑单元测试默认用 SQLite，SQLite 会自动把 UUID 参数转成字符串，所以测试全绿，只有线上 PostgreSQL 才会炸。

### 2. 网页后台报「筛选失败：invalid_filter」
- 截图中「驿站」被填进了左侧的「接收手机号」框（只接受数字手机号），后端返回 422 `invalid_filter`。
- 网页前端原先把后端返回的具体原因（`message`）丢掉了，只显示 `error.code`（`invalid_filter`），导致只看到看不懂的英文错误码。

## 二、修复内容

### 1. 后端（平台版本 `1.2.20`）
- **核心修复**：关键词 / 发送者搜索分支的验证码状态查询改为绑定字符串 ID（`str(m.id)`），PostgreSQL 下生成 `::VARCHAR`，与表字段类型一致，搜索恢复 200。
- **历史坏数据容错加固**：新增列表专用的宽容解码方法——单条历史短信若因旧密钥轮换导致密文校验失败、元数据 JSON 损坏或 OTP 密文损坏，只跳过对应损坏字段并记日志，绝不让一条坏数据把整个搜索或列表拖成 500。
- **清晰的参数错误提示**：当 `phone_number` 填入汉字等非数字内容时，返回明确中文原因（提示只能填数字、搜文字请用正文关键词），错误码仍为 `invalid_filter` 保持接口兼容。
- 新增 `backend/tests/test_message_search_pg.py` 回归测试（锁定 PostgreSQL 下不出现 `::UUID`、损坏历史密文不 500、手机号筛选中文报错）。

### 2. 管理端网页（Web）
- 正文关键词输入框新增占位提示「搜索短信内容，如：驿站、取件码、123」；接收手机号框提示「填写数字手机号；搜文字请用右侧正文关键词」。
- **防呆自动转关键词**：如果把「驿站」这类非数字文字填进了「接收手机号」且「正文关键词」为空，点击筛选时会自动把它放进「正文关键词」去搜，并在顶部提示「已转入正文关键词筛选」；若两个框都填了且手机号框含文字，则给出明确提示不再盲发请求。
- 筛选报错不再只显示 `invalid_filter`，而是同时显示后端返回的具体中文原因。

### 3. 安卓管理端（`1.0.23 (vc=24)`）
- 请求失败时直接显示后端返回的具体原因（`原因：...`），不再只显示一串截断的 URL。
- **注意**：搜索 500 根因在服务器端。只要服务器升级到 `1.2.20`，你手机上现有的管理端 `1.0.22` 不用重装也能立刻正常搜索。安装 `1.0.23` 则多一层具体错误原因展示，可在服务器升级后通过管理端内「平台 → 在线更新」安装，或直接用附件 APK 覆盖安装。

## 三、服务器更新命令（默认安装目录 `/root/relay`）

将 `sms-relay-hub-update-1.2.20.zip` 上传到服务器 `/root/` 后，在宝塔终端执行（原数据、`.env`、数据库全部保留，脚本自动备份，失败自动回滚）：

```bash
rm -rf /root/relay-update-1.2.20
mkdir -p /root/relay-update-1.2.20
unzip -q -o /root/sms-relay-hub-update-1.2.20.zip -d /root/relay-update-1.2.20
sh /root/relay-update-1.2.20/deploy/apply-update.sh /root/relay
rm -rf /root/relay-update-1.2.20
docker compose -p deploy -f /root/relay/deploy/compose.yml exec -T app python3 -c "from app.core.config import settings; print('PLATFORM_VERSION:', settings.platform_version)"
```

> 如果你安装平台时不是放在 `/root/relay`（例如 `/www/wwwroot/relay`），把上面命令里的两处 `/root/relay` 换成你的实际安装目录即可（`docker compose -f` 后面指向该目录下的 `deploy/compose.yml`）。

更新后：
- 安卓管理端直接搜「驿站」「123」验证（无需重装 App）；
- 网页后台按 `Ctrl + F5` 强制刷新页面后再使用筛选。