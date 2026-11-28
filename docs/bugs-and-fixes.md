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
| 1.3~2.6 | 对齐写接口：`client_id=1`、`version=8740`、`api_level=36`、`toUser=楼主uid`、`content=base64` |
| 2.x | 发布频繁 → 等 15 秒重试；停止立即中断；请求结构/参数档位诊断按钮 |
