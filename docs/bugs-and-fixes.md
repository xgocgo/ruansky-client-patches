# 缺陷清单与修复记录

按发现顺序，证据均来自反编译（androguard + baksmali）与现网实测。

---

## 一、软天空AI助手（`com.zaka.rtk` 1.0 → 2.6）

### 原版缺陷

| # | 缺陷 | 证据 | 后果 |
|---|---|---|---|
| 1 | 去重表永不命中 | `markDone` 写 `\|手机号:pid\|`，`isDone` 查 `\|pid\|`（smali 指令级复核） | 同一批热帖每轮重复评论 |
| 2 | 账号表明文 | `SharedPreferences("rkbot")` 直接存 `phone/pwd/uid/token`，`allowBackup=true` | 备份即带走凭据 |
| 3 | 设备号随机 | 16 位随机 hex，清数据即换身份 | 风控易识别批量号 |
| 4 | 串行执行 | 一条线程遍历账号 | 账号多时一轮拖几十分钟 |
| 5 | 日志不落盘 | `Bus` 仅内存环形队列 | 进程一死无痕 |
| 6 | 异常空吞 | 大量 `catch (Throwable)` 只记类名 | 排障无信息 |
| 7 | 追评喂错上下文 | 提示词里传 `"帖子"+pid` 当标题 | 模型答非所问 |
| 8 | 登录走明文 HTTP | `http://rtkapi.ruansky.net/` | 密码 md5 与 token 裸传 |

### 修复（1.1）

- 去重改 `手机号|板块|pid` 单一键、集合查 + JSON 落盘（上限 3000）；
- 账号表改 AndroidKeyStore AES-256/GCM 加密，旧明文自动迁移，`allowBackup=false`；
- 设备号由 `ANDROID_ID` 稳定派生；账号级并行（1~8，默认 3）；
- 日志同时写 `files/rkbot.log`（512KB 轮转）+ UI 可滚动/可选/可复制；
- 全量异常记 `toString()`；追评传入真实标题；AI 输出含"作为AI"直接丢弃。

### 后续

| 版本 | 变更 |
|---|---|
| 1.2 | 修正 `chatOnce/chat` 的成败契约（成功被当失败、每条评论白重试一次） |
| 1.3~2.6 | 为打通评论接口做的一系列对齐（详见下节）：`family_id`、`img/at`、`$*$` 变量、`client_id=1`、`version=8740`、`api_level=36`、`toUser=楼主uid`、`content=base64` |
| 2.x | 发布频繁 → 等 15 秒重试；停止立即中断；请求结构/参数档位诊断按钮 |

### 评论 403 的排查路径（最花时间的一段）

服务端只回 `403 缺少必传参数`，不带字段名。依次排除：

1. 参数名：与官方 `PostCommentSecondActivity` 逐字段比对 → 一致；
2. 签名：用真实抓包的 `key` 反算 → 算法与字段集合完全一致；
3. 传输：query+form / 仅 body / 仅 query / multipart / 加 charset / http 与 https → 全部 403；
4. 结构体：`os_info`、`device_id`、`platform`、`img`、`at`、`type`、`module_id`、`brand`、`model` 等十余个候选字段逐个加 → 全部 403；
5. 值语义：`root_cmt_id/reply_cmt_id/toUser` 试 `0`/空/`null`/`-1` → 全部 403；
6. 目标：12 个板块逐个试发 → 全部 403（排除版块权限）；
7. **定位**：拿到能正常发评论的改版的真实请求 body，逐字段 diff ——
   - `version` 8730 → **8740**；
   - `api_level` 34 → **36**；
   - `toUser` 空 → **楼主 uid**；
   - `content` 明文 → **base64**（唯一的硬差异，也是最后一次命中的那一项）。

---

## 二、家族自动审核（`com.zaka.familyauto` 9.0.2 → 9.3）

| # | 缺陷 | 证据 | 后果 |
|---|---|---|---|
| 1 | **审核方向反了** | `doPosts` 命中关键词发 `state3="3"`，日志却记"不通过"；同一份平台的开源实现写死 `STATE3_APPROVED="3"`、`STATE3_REJECTED="2"` | 垃圾帖全放行、正常帖全拒 |
| 2 | 家族缓存跨重启不失效 | `onStartCommand` 重置了计数器，未清 `cachedFams` | 换账号后 5 分钟内仍按旧清单巡检 |
| 3 | `mid` 永久缓存 | `prefs["mid_"+fid]` 写入后永不刷新 | 取错一次即该家族审核永久静默失效 |
| 4 | 重登结果不向上传播 | `doPosts/doJoins` 内部重登后换新实例，`tick` 仍持旧 token | 每个家族各触发一次登录 |
| 5 | 入族申请无限量通过 | 只拉第 1 页后全部放行，无上限无过滤 | 长期占满工作线程、易被刷号 |
| 6 | 未申请通知权限 | 声明了 `POST_NOTIFICATIONS` 但无 `requestPermissions` | Android 13+ 通知不显示 |
| 7 | `onPause` 不落盘 | `onResume → fill()` 用预存值覆盖输入 | 改到一半切走即丢失 |
| 8 | 刷新循环自我复制 | `h.post(refresh)` 在 5 处调用，而 `refresh` 每 1.5s 自投递 | 按钮按几次就有几条永久循环 |
| 9 | 异常只记类名 | 多处 `catch` 仅 `getSimpleName()` | 排障无信息 |
| 10 | `unwrap` 误判 | `data` 为对象且无 `code` 时被当密文解密 | 真实数据被吞 |

### 修复（9.1 ~ 9.3）

- `state3` 默认改为 `通过=3 / 不通过=2`，并保留「审核值互换」开关应对服务端再变；
- 启动强制清家族缓存，新增「清家族缓存」按钮（连 `mid` 与参数档位一起清）；
- `mid` 缓存 24 小时过期，取不到即清并下轮重试；
- 全服务单实例 + `setAuth()` 写回，重登只发生一次；
- 入族单轮限流（默认 20，可配 1~200），跳过自己，超出留到下一轮；
- 启动申请 `POST_NOTIFICATIONS`；`onPause` 落盘；
- 刷新循环加 `looping` 标志，`onPause` 停、`onResume` 起；
- 异常记完整文本；写接口遇到「缺少必传参数」自动补 `device_id/platform/client` 升档；
- 日志可滚动/可选/可复制。
