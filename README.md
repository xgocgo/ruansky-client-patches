# 软天空客户端协议还原与修复要点

对两款第三方「软天空」客户端（`com.zaka.rtk` 软天空AI助手、`com.zaka.familyauto` 家族自动审核）
做的静态逆向与协议还原。仓库**不放成品 APK**，源码也只保留协议实现那一层。

## 目录

```
app-ai-helper/src/com/zaka/rtk/RkApi.java          评论/帖子接口实现（签名、加密、参数装配）
app-family-review/src/com/zaka/familyauto/SsApi.java 家族审核接口实现（同上）
docs/protocol.md                                   协议还原：签名、AES、端点、参数表
docs/bugs-and-fixes.md                             两款客户端的缺陷与修复对照
docs/ai-helper-analysis.md                         原版 1.0 逆向报告
docs/family-review-analysis.md                     原版 9.0.2 逆向报告
tools/rksky_api.py                                 独立 Python 协议客户端，可脱离安卓直接调接口
```

## 协议要点

- 根地址由服务端 `address/address` 下发（`data` / `data2`），客户端默认还会内置一份混淆后的回落值；
- 签名：`md5(SECRET + "&" + sorted("k=v"))`，参与签名的只有
  `uid, token, display_mode, pid` + `channel, version, api_level, phone_model`；
- 响应全量 AES/CBC/NoPadding，`{"data":b64,"iv":b64}`；
- 写接口另有三个隐性条件：`version ≥ 8740`、`api_level=36`、`content` 必须 base64。

细节与实测数据见 [docs/protocol.md](docs/protocol.md)。

## 用法

`tools/rksky_api.py` 是可直接跑的客户端：

```bash
python3 tools/rksky_api.py login <手机号> <密码>
python3 tools/rksky_api.py posts 14 1 3
python3 tools/rksky_api.py comments <pid> 14
```

依赖 `cryptography`。改 `RkClient(version=…)` 可对齐版本门槛。

## 已知限制

- 登录接口 `http://rtkapi.ruansky.net` 只能明文（该主机 443 挂的是别的站点，证书也错配）；
- AES 密钥与签名盐是同一把硬编码常量，属服务端协议；
- 家族版密码为明文 SharedPreferences；
- 服务端若再收紧校验，改 `RkApi.apiLevel` / `RkApi.version` 即可。

## 边界

仅供学习与他人自有账号的自动化使用，账号与平台条款风险自负。
