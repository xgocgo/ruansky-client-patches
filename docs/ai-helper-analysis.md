# 软天空AI助手 1.0 —— 逆向分析报告

样本：`软天空AI助手_1.0.apk.1`｜SHA-256 `e73e4bbc…50a032`｜33,256 B

---

## 0. 一句话定性

一个 33 KB 的**自写薄壳爬虫/水军客户端**：用 HttpURLConnection 直连软天空移动端私有 API，
把「登录 → 拉新帖 → 让 DeepSeek 生成评论 → 发评论 → 盯自己的帖 → 有人回就自动追问」
做成前台服务里的死循环。没有第三方框架，没有混淆，DEX 里保留了 `RkApi.java / BotService.java`
这样的原始文件名，逻辑几乎可以逐行还原。

| 项 | 值 |
|---|---|
| 包名 / 版本 | `com.zaka.rtk` / 1.0 (versionCode 1) |
| 签名 | SHA256withRSA，`C=CN, O=Zaka, OU=Dev, CN=Zaka`，2026-11-27 起 30 年（自签） |
| minSdk / targetSdk / compileSdk | 21 / 33 / 34 |
| 体积构成 | `classes.dex` 39,608 B（唯一代码），`resources.arsc` 780 B，一张 649 B 图标，**没有布局 XML** |
| 依赖 | 无。纯 `android.*` + `org.json` + `javax.crypto`；UA 伪装成 `okhttp/3.12.0` |
| 权限 | INTERNET、ACCESS_NETWORK_STATE、FOREGROUND_SERVICE、POST_NOTIFICATIONS、WAKE_LOCK |
| 混淆 | 无。DEX 带 `debug` 编译标记、`has-checksums:false` |

界面不是 XML，是 `buildUi()` 里手搓 ScrollView + LinearLayout + EditText，
一套 `#0B0E11` / `#22D3EE` 的暗色 token 硬编码在代码里（`buildUi`、`head`、`tip`、`input`、`btn`）。
所以 `res/` 基本是空的。

---

## 1. 组件与职责

| 类 | 职责 |
|---|---|
| `MainActivity` | 手建全部 UI：账号多行框、DeepSeek Key/BaseURL/Model/人设、板块 ID、每轮条数、间隔、两个开关、日志框。按钮只有「登录全部账号 / 开始 / 停止 / 清空日志」。 |
| `BotService` | 前台服务（`startForeground(1, …)`），起 `bot-loop` 线程跑 `loop()`；通知标题「软天空AI助手运行中」。 |
| `RkApi` | 软天空协议实现：签名、AES 解密、登录、拉帖、读评论、发评论。 |
| `DeepSeek` | 直连 `{base}/chat/completions` 的 OpenAI 兼容调用。 |
| `Store` | `SharedPreferences("rkbot")` 的取值/落盘包装。 |
| `Bus` | 静态 `synchronizedList` 日志环，超过 400 条从头部丢；UI 每 1 秒轮询 `dump()` 刷屏。 |

`BotService.onStartCommand` 里 `if (!running)` 才起线程，`onDestroy` 置 `running=false`，
线程用 `this.running` 做循环条件，停止是协作式的（`sleep()` 每 500 ms 检查一次）。

---

## 2. 主循环到底在做什么

```
loop():
  while running:
      oneRound()                       // 吞掉 InterruptedException，只记类名
      gap = max(15, prefs.gap)         // 默认 60 秒
      忙等 gap 秒

oneRound():
  accounts = prefs.accounts            // 空则「没有账号，先导入」
  ds = new DeepSeek(ds_key, ds_base(默认 api.deepseek.com),
                    ds_model(默认 deepseek-chat), ds_persona)
  for acc in accounts:                 // 逐个账号串行
      api = new RkApi(deviceId, deviceName(BRAND_MODEL))
      api.uid = acc.uid; api.token = acc.token
      if ensureLogin(api, acc, acc.phone):
          if auto_comment: doComment(api, phone, ds)
          if auto_reply:   doReplies(api, phone, ds)
```

`ensureLogin` 只在 uid/token 缺失时走 `login(phone, pwd)`，成功后把 uid/token 写回账号表。

### 2.1 发评论（`doComment`）

`posts(mid, 1, 12)` 取版块最新 12 帖 → 逐帖跳过已记录过的 → 标题取 `title`，
为空则用 `oldContent` 截 30 字符 → `genPostComment(标题, 昵称)` → `clean()`（去引号/弯引号、截 120 字）
→ `comment(pid, mid, 文本)`。返回码非 0 且为 `2001` 时 `relogin()` **重试一次**；
其余错误只记日志。成功后 `markDone` + `watch()`（把 pid 加进最多 20 条的监视表），
然后**随机睡 6~13 秒**，本轮到 `per_round`（默认 2）条即停。

### 2.2 自动追评（`doReplies`）

遍历 `watch_list` 里属于当前账号的帖子 → `comments(pid, mid, 1, 30)` →
`pickArray()`（在 `data.replyList|comments|items|top` 里兜底找数组）→
对每条「非自己发的、未回复过的」评论 `genReply(帖子pid, 评论正文)` →
`replyComment(pid, mid, 文本, toUser=评论者uid, root_cmt_id=顶层评论id, reply_cmt_id=本条评论id)`，
成功记 `markReplied` 并睡 6~11 秒。只回一层，不进楼中楼。

### 2.3 提示词

`DeepSeek.genPostComment`：只输出正文、12~30 字、像真人随手打字、可带一个表情、
贴合标题别应付、「不要提自己是AI」。`genReply` 同构，10~25 字、承接对方、只回一层。
请求体固定 `temperature=0.7`、`max_tokens=220`、`stream=false`；
默认人设「你是一个普通网友，说话口语化、简短、接地气，喜欢用网络用语，不装不端着。」

### 2.4 记账方式

`done_list` / `replied_list` 都是 `SharedPreferences` 里的一个长字符串，
格式 `|pid|` 与 `|手机号:pid|`，超 6000 字符就砍到尾部 5000。

---

## 3. 软天空接口（本次核心产出）

协议是移动端私有 API，**服务端全量 AES 加密响应**。以下为 `RkApi` 的逐字还原。

### 3.1 端点

| 方法 | 完整地址 | 关键参数 | 是否需 token |
|---|---|---|---|
| 登录 | `POST?/GET http://rtkapi.ruansky.net/member/loginVerify` | `uname`, `upsw=md5(密码)`, `device_id`, `device_name` | 否 |
| 首页板块 | `http://rtkapi.ruansky.net/members/modulesListForHome` | 仅公共参数 + uid/token | 是（实测免） |
| 帖子列表 | `http://rtkapi.ruansky.net/members/postsList` | `mid`, `type=0`, `tags`, `page`, `limit` | 是（实测免） |
| 我的帖子 | `http://rtkapi.ruansky.net/members/myPosts` | `page`, `limit` | 是 |
| 帖子详情 | `https://rtkapi2.ruansky.net/bbs/detail` | `pid`, `page`, `limit`, `order=0`, `owner=0`, `di` | 是（实测免） |
| 评论列表 | `https://rtkapi2.ruansky.net/bbs/comment-list` | `pid`, `mid`, `page`, `limit`, `order=2`, `owner=0` | 是（实测免） |
| 发评论 | `POST https://rtkapi2.ruansky.net/bbs/posts/comment` | `pid`, `mid`, `content`, `display_mode=2`, `root_cmt_id`, `reply_cmt_id`, `toUser`, `device_name`, `os_version` | 是 |

公共参数恒为 `channel=rtk&version=8.7.3&api_level=<SDK_INT>&phone_model=<BRAND_MODEL>`。
实际验证：**读接口不校验 uid/token**，随便传空串就能拿到数据；写接口必须带。

### 3.2 签名

```
签名基串 = "P.8CGq@Wr~Vs]!4!" + "&" + "&".join(sorted( [f"{k}={v}", ...] ))
key      = md5(签名基串)
```

参与签名的字段 = 4 个公共参数 + 端点指定的字段名（源码里就是 `keys(new String[]{...})`
把 `COMMON_KEYS` 拼上额外字段），**不含 `key` 自身**。
`doComment` 签 `uid, token, display_mode, pid`；`comments` 只签 `pid, order`。
服务端对签名缺失回 `code=400` 且 msg 含「密钥」，客户端此时会退化为只签公共参数重试一次。

### 3.3 封包与加密

- 参数全部 URLEncode 后拼 `k=v&k=v`，GET 挂 query；POST 时同一串**既进 URL 也进 body**，
  `Content-Type: application/x-www-form-urlencoded`。
- 响应体是 `{"data":"<b64 密文>","iv":"<b64 iv>"}`，`AES/CBC/NoPadding`，密钥即上面那 16 字节常量，
  解密后靠 `rstrip("\0 \t\r\n ")` 去填充 —— 没有 PKCS#7。
- `di` 参数是对 16 位十六进制 `device_id` **每 8 字符反转一次**（`0123456789abcdef` → `76543210fedcba98`）。

### 3.4 实测

```
GET members/postsList?…  → code 0，真实帖文（视频直链、uid、addtime 全在）
GET bbs/detail?…         → code 0，完整帖子元数据
GET bbs/comment-list?…   → code 0，{"data":{"replyList":[]}}
POST member/loginVerify  → code 7701「账号或者密码错误，可联系客服QQ(2190921729)」
```

板块 ID（`modulesListForHome` 实拉）：`14 视频分享`、`1 资源分享`、`2 原创技术`、`3 游戏交流`、
`4 交友自拍`、`6 恶搞斗图`、`11 手机美化`、`12 二次元`、`7 福利共享`、`10 闲聊吐槽`、
`9 求助许愿`、`8 版务指南`。

可运行客户端：同目录 `rksky_api.py`，已按上述协议逐项实现并跑通读接口。

---

## 4. 缺陷

1. **`isDone` 永远不命中。** `markDone` 写入 `|手机号:pid|`，`isDone` 却检查 `contains("|pid|")`——
   存的串里根本没有 `|pid|` 这个子串（前面是冒号）。结果是同一批置顶/热帖**每轮都会被重复评论**，
   `done_list` 形同虚设。
2. **登录走明文 HTTP**（`http://rtkapi.ruansky.net/`），只有 `upsw` 是 md5，`device_id` 与 uid/token 裸奔；
   好在发评论用了 https。
3. **AES 密钥 = 签名盐，且硬编码**在 DEX 里，从此任何请求可离线构造。
4. `NoPadding` + 尾部空白裁剪：正文以空格结尾就会被吃掉；密文长度非 16 倍数时服务端直接崩。
5. `SharedPreferences` 明文存平台密码与 token，`allowBackup=true`，备份即可整包带走。
6. `device_id` 是随机 16 hex 而非 ANDROID_ID/序列号，换机/清数据即变，风控侧可据此识别模拟器群。
7. 异常处理大量 `catch (Throwable)` 空吞，出问题只剩一句类名。
8. `Bus` 日志只在内存，无落盘，进程被杀就没了。
9. 无并发：多账号在一条线程里串行，账号多时一轮能拖几十分钟。

---

## 5. 复现方式

```bash
python3 rksky_api.py login   <手机号> <密码>      # 拿 uid/token，存 .rksky_session.json
python3 rksky_api.py posts 14 1 3                # 免登录读最新帖
python3 rksky_api.py comments 1655050 14
python3 rksky_api.py comment   1655050 14 "顶一个"   # 写，需登录态
python3 rksky_api.py reply     1655050 14 "确实" --to <对方uid> --root <顶层cmid> --rpid <cmid>
```

依赖 `cryptography`。改 `RkClient(version=…)` 可对齐服务端较新的版本号要求。
