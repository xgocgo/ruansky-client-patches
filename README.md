# 软天空客户端修复包（逆向分析 + 重写重打包）

对两款第三方「软天空」客户端做静态逆向、协议还原、缺陷修复与重新签名打包。
仓库里是**我重写的 Java 源码**，不含官方或原作者的反编译代码。

| 包 | 原作者包名 | 修复版 | 说明 |
|---|---|---|---|
| 软天空AI助手 | `com.zaka.rtk` 1.0 | **1.0-patched 2.6** | 自动逛版、让 AI 生成评论并发布、有人回就追评 |
| 家族自动审核 | `com.zaka.familyauto` 9.0.2 | **9.3-patched** | 家族内帖子审核 / 入族申请审核 |

两个包都用自有密钥重签（同一把），**安装前必须先卸载原版**（同包名、签名不同，无法覆盖）。

---

## 快速开始

依赖：JDK 17+、Android SDK（`build-tools` 含 `d8/apksigner/zipalign`、`platforms/android-34/android.jar`）、Python 3。

```bash
export SDK=/opt/android-sdk            # 你的 SDK 路径
export BT=$SDK/build-tools/34.0.0
export AJ=$SDK/platforms/android-34/android.jar

# 1) 编译
javac -source 8 -target 8 -bootclasspath "$AJ" -encoding UTF-8 -d build/classes \
      $(find app-ai-helper/src -name '*.java')

# 2) 转 dex
$BT/d8 --min-api 21 --lib "$AJ" --output build/dex $(find build/classes -name '*.class')

# 3) 二进制清单补丁（versionCode / allowBackup）
python3 tools/axml_patch.py <原包解出的 AndroidManifest.xml> build/AndroidManifest.xml

# 4) 用原包的 res/ 与 resources.arsc 重新组包（剔除旧签名），再对齐、签名
$BT/zipalign -f -p 4 build/unsigned.apk build/aligned.apk
$BT/apksigner sign --ks keys/rkbot.jks --ks-pass pass:rkbotpatch --key-pass pass:rkbotpatch \
      --ks-key-alias rkbot --v1-signing-enabled true --v2-signing-enabled true \
      --v3-signing-enabled true --out dist/软天空AI助手-2.6-patched.apk build/aligned.apk
```

`tools/build.sh` 里是两个包的一键构建脚本，改一下路径即可。

签名密钥：`keys/rkbot.jks`，store/key 口令均为 `rkbotpatch`，别名 `rkbot`，自签 2048 位 RSA。
**自己用没问题，别拿它去冒充别人。**

---

## 协议说明（核心结论）

完整版见 [docs/protocol.md](docs/protocol.md)，这里是要点：

- 接口根地址由服务端下发：`GET {host}/address/address` 返回 `data` / `data2`；
- 请求参数 `key = md5(SECRET + "&" + sorted("k=v" ...))`，参与签名的是
  `uid, token, display_mode, pid` + `channel, version, api_level, phone_model`；
- 响应全量 AES：`{"data":b64,"iv":b64}`，`AES/CBC/NoPadding`；
- **写接口的三个隐藏门槛**（本项目最花时间的部分）：
  1. `version` 必须 ≥ **8740**（客户端 versionCode，不是版本名）；
  2. `api_level` 必须发 **36**（与真机 SDK 无关）；
  3. 发评论时 `content` 必须是 **base64**，明文会被回以 `403 缺少必传参数`。

---

## 修复清单

见 [docs/bugs-and-fixes.md](docs/bugs-and-fixes.md)。摘要：

**AI 助手**
- AI 成功被当成失败（`chatOnce` 契约反了）；
- 去重表 `markDone` 写 `手机号:pid` 而 `isDone` 查 `|pid|`，永不命中 → 重复评论；
- 追评时把 `"帖子"+pid` 当标题喂给模型；
- 账号密码明文落盘 + `allowBackup` → AndroidKeyStore AES-GCM + `allowBackup=false`；
- 设备号随机 → 稳定派生；串行改账号级并行；日志落盘 + 可滚动可复制；
- 发布频繁 → 15 秒重试；停止立即中断。

**家族自动审核**
- `state3` 方向反了（3=通过、2=不通过，原版命中关键词反而发 3）；
- `cachedFams` 跨重启不失效、`mid` 永久缓存；
- 重登结果不向上传播 → 每家族各登一次；
- 入族申请无限量通过 → 单轮限流；
- 未申请通知权限、`onPause` 不落盘、异常只记类名、UI 刷新循环自我复制。

---

## 已知限制

- 登录接口 `http://rtkapi.ruansky.net` 只能明文（该主机 443 挂的是另一个站点，证书也错配）；
- AES 密钥与签名盐是同一把硬编码常量，属服务端协议，客户端只能照抄；
- 家族版密码仍为明文 SharedPreferences（`allowBackup=false`）；
- 新版服务端可能继续收紧校验（例如 `api_level` / `version` 再抬），此时改 `RkApi.apiLevel`、`RkApi.version` 或家族版配置里的对应项即可。

---

## 目录

```
app-ai-helper/src/com/zaka/rtk/     AI 助手源码（6 个类）
app-family-review/src/...          家族审核源码（4 个类）
docs/                               逆向报告、协议还原、缺陷与修复
tools/                              axml 补丁器、构建脚本、独立 Python 协议客户端
keys/                               自签名密钥库
dist/                               已签名的成品 APK
```

---

## 边界

仅供学习与他人自有账号的自动化使用。账号风险、平台条款、以及由此产生的一切后果由使用者自行承担。
