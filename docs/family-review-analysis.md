# 家族自动审核 9.0.2 —— 逆向分析与缺陷清单

样本：`家族自动审核_9.0.2.apk.1`｜SHA-256 `46969f38…f989d8`｜54,073 B

---

## 0. 一句话定性

同一个作者（`com.zaka`，证书 `CN=Zaka`）写的**家族管理员外挂**：登录软天空账号后，
每 20 秒巡检一遍自己名下所有有审核权的家族，把**待审帖子默认放行、命中关键词的拒绝**，
再把**所有待审的入族申请全部通过**。协议与 `软天空AI助手` 同源（同一把密钥、同一套签名），
只是换到了 `family/*` 一组接口。

| 项 | 值 |
|---|---|
| 包名 / 版本 | `com.zaka.familyauto` / 9.0.2 (versionCode 3) |
| 签名 | SHA256withRSA，`CN=Zaka`（与上一款同证书） |
| minSdk / targetSdk | 21 / 34（比上一款高，已按 Android 14 规范声明 `FOREGROUND_SERVICE_DATA_SYNC`） |
| 权限 | INTERNET、ACCESS_NETWORK_STATE、FOREGROUND_SERVICE、FOREGROUND_SERVICE_DATA_SYNC、POST_NOTIFICATIONS、WAKE_LOCK |
| 清单 | `allowBackup=false`（好）、`usesCleartextTraffic=true`（登录走明文）、`foregroundServiceType=0x1`(dataSync) |
| 代码 | `classes.dex` 约 45 KB，无混淆、无第三方库，纯 `android.* + org.json + javax.crypto` |
| 组件 | `MainActivity`（代码建 UI）、`AutoApproveService`（前台服务 + 单线程调度） |

---

## 1. 它是怎么工作的

```
MainActivity
  ├─ 登录 → SsApi.login(user, md5(pass)) 存 uid/token/user/pass 到 SharedPreferences("family_auto")
  ├─ 识别家族 → SsApi.myFamily() → parseFamilies() 判定每个家族里"我"的角色
  └─ 开始自动审核 → startForegroundService(AutoApproveService)

AutoApproveService（ScheduledExecutorService，默认 20 秒固定延迟）
  tick():
    running? → 否则退出
    logged() || relogin()            账号级失效自动重登
    家族列表：缓存 5 分钟（cachedFams + famFetchedAt）
    for fam in 家族列表:
        canPost?  ──否──→ 记一条"无审核权限，跳过"（每进程只记一次）→ 下一个
          是↓
        mid = prefs["mid_"+fam.id]   没有就 home-page 取 module_list.id 并缓存
        若 postOn:  doPosts(api, fam, mid)
        若 joinOn 且 canJoin: doJoins(api, fam)
        sleep 800ms
    汇总写日志 + 更新常驻通知
```

**帖子审核 `doPosts`**：`family/bbs/check/list(family_id, state3=1, mid, page=1, limit=50)`
→ 取 `data`/`data.list` 数组 → 最多处理 30 条 → 对每条：
`postText()`（title + " " + content）交给 `matchKeyword()`（全程小写、子串匹配）
→ 命中则 `state3="3"`，未命中 `state3="2"` → `family/bbs/check/operate(family_id, pid, state3, msg3="")`
→ 每条之间 `sleep(700)`。日志里命中记「不通过（关键词：X）」，未命中记「已通过」。

**加入审核 `doJoins`**：`family/join/user-list(family_id, page=1, status=1)`
→ `collectApplies()` 递归找出所有像申请单的对象（需同时有 `id`/`apply_id`，且带 `uid`/`nickname`/`face`）
→ 对每条 `family/join/user-result(family_id, id, status=3, msg="")`
→ `sleep(700)`。**没有关键词、没有数量上限、不分页。**

**容错**：每个业务调用前判断 `needLogin()`（code==2001）就 `relogin()` 重试一次；
2001 之外失败只写日志。`interval` 下限 20 秒，UI 可调。

---

## 2. 协议还原（与上一款同源）

### 2.1 公共参数与签名

```
公共: channel=rtk, version=8740, api_level=<max(SDK_INT,29)>, phone_model=<BRAND_MODEL>
os_info = "android_" + api_level     （额外参数，不参与签名）
签名: md5( "P.8CGq@Wr~Vs]!4!" + "&" + "&".join(sorted( ["k=v", ...] )) )
跳过: key 字段名以 "$*$" 开头、或等于 "key"、或等于 "msg3" 的参数不参与签名
```

注意与上一款的两处差异：`version=8740`（不是 8.7.3）；签名前会剔除 `msg3`。

### 2.2 加密

响应体 `{"validation":true,"data":"<b64>","iv":"<b64>"}`，
`AES/CBC/NoPadding`，密钥仍是那 16 字节常量，解密后**只裁尾部 NUL**（比上一款干净）。
`iv` 缺失或不足 16 字节时用密钥本身当 IV。

### 2.3 实测（本次全部现网跑通，签名均被服务端接受）

| 接口 | 方法 | 关键参数 | 实测 |
|---|---|---|---|
| `http://rtkapi.ruansky.net/member/loginVerify` | GET | `uname`,`upsw=md5(pw)`,`device_id`,`device_name` | `{"code":7701,"msg":"账号或者密码错误…"}`（version=8740 也认） |
| `https://rtkapi2.ruansky.net/family/my-family` | GET | `uid`,`token`,`page=1` | `{"code":"3002","msg":"请先登录"}` |
| `…/family/home-page` | GET | `uid`,`token`,`family_id` | 同上；`data.module_list.id` 就是要用的 `mid` |
| `…/family/join/user-list` | GET | `uid`,`token`,`family_id`,`page`,`status` | 同上 |
| `…/family/join/user-result` | POST | `uid`,`token`,`family_id`,`id`,`status`,`msg` | 同上 |
| `…/family/bbs/check/list` | GET | `uid`,`token`,`family_id`,`state3=1`,`mid`,`page`,`limit=50` | 同上 |
| `…/family/bbs/check/operate` | POST | `uid`,`token`,`family_id`,`pid`,`state3`,`msg3` | 同上 |

`code` 是**字符串**（"3002"、"7701"），所以 `SsApi.code()` 专门做了 `Number` 判断 + `parseInt` 兜底 —— 这点处理是对的。

---

## 3. 缺陷清单

### P0 — 会直接把审核做反

**1. `state3` 与 `status` 的 1/2/3 语义在两处相反，必有一处是错的**

- 帖子：命中关键词 → 发 `state3="3"`，日志写「不通过」；未命中 → `"2"`，日志写「已通过」。
  证据（baksmali 原样）：
  ```
  invoke-direct {v1, v12, v9}, matchKeyword
  if-nez v12, :cond_d2      # 没命中
  const-string v14, "3"     # 命中 → 3
  goto :goto_d4
  :cond_d2
  const-string v14, "2"     # 没命中 → 2
  ```
- 加入申请：`joinResult(..., status=3)`，日志写「已通过加入」。

如果后端这两个枚举是同一套（非常常见），那么**要么帖子审核全反（黑名单放行、正常帖全拒），
要么入族审核全反（点"通过"其实在拒绝）**。静态无法判定谁错——实测 10 个普通帖 `state3` 全是 `"1"`，
说明 `1` 并不是"待审"专用值，更没法据此推断 `2/3`。

> 30 秒验证法：挑一个自己的家族，关键词只填一个必定命中的词（比如 `的`），
> 跑一轮后去 App 里看那几条帖子到底是"通过"还是"拒绝"——一次就能定死方向。

### P1 — 会造成实际损失

**2. 通知刷新回调重复堆积（每按一次按钮多一条永久循环）**

`MainActivity.refresh` 每 1.5 秒自我重投，而 `handler.post(refresh)` 在 5 个地方都调了一遍：
`onCreate`、登录成功、识别成功、开始、停止。同一个 Runnable 被多次投递后，
**队列里就有 N 份互相独立的循环**，每次都再各自重投，跑一会儿就是 N 条并行刷新，
反复读 SharedPreferences、反复 setText —— 界面卡顿、耗电上升。`onDestroy` 能清掉，但一次会话内会持续累积。

**3. 入族申请无限量、无过滤地批量通过**

`doJoins` 只拉第 1 页 `status=1`，然后把返回的**每一条**都按 700ms 的速度全部通过，
既没有关键词过滤，也没有单轮上限，只有"循环里检查 running"。家族被批量小号冲击时，
这个功能等于自动开门，且长时间占满唯一的工作线程（其它家族这一轮全部排队）。

**4. 登录仍走明文 HTTP**

`http://rtkapi.ruansky.net`，`usesCleartextTraffic=true`。发出的 `md5(密码)`、`device_id`、
`device_name` 全程可被同网段读走。同服务器 `rtkapi2` 有 HTTPS，但 v1 主机的 443 挂的是另一个站点，
客户端没法简单改协议——和上一款是同一个坑。

**5. 密码明文落盘**

`SharedPreferences("family_auto")` 里的 `pass` 就是明文密码，`user`/`token` 同样明文。
（`allowBackup=false`，至少备份带不走。）

**6. 从不申请 POST_NOTIFICATIONS 运行时权限**

清单里声明了，全工程搜不到 `requestPermissions`。targetSdk 34 + Android 13 以上时，
前台服务通知**不会显示**，`updateNoti()` 静默失败——用户看不到"巡检 N 个家族"的状态，
以为程序没在跑，实际它还在每 20 秒发请求。

**7. 家族缓存跨重启不失效**

`onStartCommand` 重置了 `postOk/postNo/joinOk/failCount/skipLogged`，**却没有清 `cachedFams`**。
退出再开始（尤其是换了账号）后，最多 5 分钟内仍按上一个账号的家族清单去巡检。

**8. `mid` 永久缓存、错了也不自愈**

`prefs["mid_"+family_id]` 一旦写入就永不刷新。服务端板块结构一变（或第一次取到脏值），
该家族的帖子审核会**永久静默失效**，只留一条"没取到 mid"的日志，UI 上完全看不出来。

**9. 重登结果没有向上传播 → 登录风暴**

`relogin(p7)` 改的是传进去那个 `SsApi` 实例的 uid/token；但 `doPosts`/`doJoins` 在内部重登后
会 `new SsApi(this)` 换新实例，而 `tick()` 手里的 `v0` 仍是旧 token。于是**同一轮里剩下的每个家族
都会各触发一次 2001 → 再登一次**。10 个家族过期时 = 一轮 10 次登录，容易触发风控。

### P2 — 健壮性 / 体验

**10. 异常只记类名，真因全丢。** `doPosts` 外层 catch、`readConn`、`get()` 的 catch 都是
`e.getClass().getSimpleName()`，永远看不到 `IllegalStateException: ...` 后面的那句话。
`tick` 的 catch 更是把任何 Throwable 都报成"网络异常，稍后重试"。

**11. `unwrap()` 会把明文响应当密文解。** 判定条件是
`data 非空 && (有 iv || 有 validation || 没有 code)`；
若某接口返回 `{"data":{...}, ...}`（`data` 是对象）且没有 `code`，
`optString("data")` 会拿到对象的字符串表示，直接送进 AES → 报"响应解密失败"，真实数据被吞掉。

**12. `readConn` 不区分 HTTP 状态码。** 只要正文能解析成 JSON 就当成功；
3xx/5xx 的 HTML 页面统一变成"返回格式异常(HTTP 500)"，无法区分"服务器挂了"和"接口改了"。

**13. 死代码一箩筐。**
- 签名里的 `$*$` 跳过规则：全工程只有这一处字面量，没有任何地方产生带 `$*$` 的键；
- `failCount` 只增不减、从不读取（日志和通知都没用）；
- `auto_on` 标记只写不读（`Prefs.autoOn()` 没有调用者），服务被系统杀掉后它还是 1；
- `WAKE_LOCK`、`ACCESS_NETWORK_STATE` 声明了但从不使用（也就没有断网判断）。

**14. 没有 `onPause` 保存，`onResume → fill()` 会覆盖输入。**
用户在关键词框里改完、切去别的 App 再回来，改动被预存值冲掉；
密码框同理（`fill()` 每次都把 `pass` 填回去）。

**15. 日志区体验差。** 一个 200dp 的内层 `ScrollView` 套在外层 `ScrollView` 里，
触摸事件互相抢，而且**从不自动滚到底**——每轮新增的十几行必须手动滑才能看到。

**16. `busy` 只靠 UI 线程复位。** 登录/识别置 `busy=1`，只有 `runOnUiThread` 里才清 0；
后台线程里没有任何 try/catch，一旦在回调之前抛异常，两个按钮就永久失效，只能重启 App。

**17. 版本号与 `os_info` 硬编码。** `version=8740`、`os_info=android_<max(sdk,29)>` 写死在代码里，
界面不可改。服务端一旦抬最低版本，整个 App 立刻报错且无解。

**18. `collectApplies` 的判定会误伤。** 规则是"有 `id`/`apply_id` 且有 `uid`/`nickname`/`face` 就当申请单"。
若响应外层容器恰好同时带 `id` 和 `uid`，容器本身会被当成一条申请去 `join/user-result`，
用一个垃圾 id 去改状态。

---

## 4. 做对的地方（别改坏）

- `allowBackup=false`；
- `device_id` 用 `ANDROID_ID`（比上一款的随机 16 hex 稳定得多）；
- 服务声明了 `foregroundServiceType=dataSync` 并单独申请了 Android 14 权限，前台服务不会被判违规；
- `code` 兼容字符串/数字两种返回；
- 每轮 `skipLogged` 让"无审核权限"只记一次日志；
- 家族列表 5 分钟缓存、`lastIdle` 让"没家族"提示 5 分钟一次——省接口调用；
- 有 2001 自动重登。

---

## 5. 复核方式

```bash
# 反编译（本机已备好工具链）
baksmali d x/classes.dex -o smali          # 带标签的精确跳转
# 协议实测（Python，复用上一版的 rksky_api.py，把 version 改成 8740）
python3 - <<'PY'
import rksky_api as r
c=r.RkClient(); c.version="8740"
print(c.call("https://rtkapi2.ruansky.net/","family/bbs/check/list",
  {"uid":"","token":"","family_id":"1","state3":"1","mid":"14"},
  r.COMMON_KEYS+["uid","token","family_id","state3","mid"]))
PY
# → {"code": "3002", "msg": "请先登录"}  说明签名被接受，只缺登录态
```

产物：`dad.txt`（androguard 伪代码全文，2240 行）、`smali/`（baksmali 精确输出）、`axml` 清单。
