# 软天空移动端协议还原

来源：对 `com.rtk.app` 8.7.3（官方）、`com.rtk.k.dian` K点 4.5（改版）、
以及两款第三方客户端 `com.zaka.rtk` / `com.zaka.familyauto` 的静态分析与现网实测。

---

## 1. 地址下发

客户端启动时先探测接口地址：

```
GET {bootstrap_host}/address/address?channel=rtk&version=<ver>&api_level=<n>&phone_model=<brand_model>&os_info=<rom>&key=<sign>
```

响应（AES 加密）解密后：

```json
{"code":0,"data":{
  "data":"http://rtkapi.ruansky.net/",
  "data2":"http://rtkapi2.ruansky.net/",
  "upload":"http://down.ruansky.com/",
  "videoUpload":"http://video.upload.ruansky.com/"
}}
```

`data` 用于登录/会员类接口，`data2` 用于 bbs/评论类接口。客户端里这 4 个地址还被
「每字节 -1 + base64」混淆后作为回落值内置（如 `bHS0cDovL3J0a2FwaS5ydWFuY2t5Lm5ldC8+` 之类）。

> 实测：`rtkapi` 主机的 443 挂的是另一套站点（任意路径返回 404 网页），证书也是 `rtkapi2` 的；
> 因此登录类接口只能走 http。`rtkapi2` 的 https 正常。

---

## 2. 签名

```
key = md5( SECRET + "&" + join("&", sorted([f"{k}={v}", ...])) )
SECRET = "P.8CGq@Wr~Vs]!4!"
```

- 参与签名的字段**只有一小撮**：`uid, token, display_mode, pid` + 公共参数 `channel, version, api_level, phone_model`；
- `os_info`、`msg3`、以及 `$*$` 前缀的参数**不参与签名**（客户端内部用 `$*$` 标记"勿签"，发出前去掉前缀）；
- 签名用**原始值**，传输用 URL 编码后的值；
- 服务端会校验：签名不符回 `{"code":"403"/"密钥错误"}`。

**实测验证**：用一条真实抓包 body 反算

```
md5("P.8CGq@Wr~Vs]!4!" + "&" + sorted[uid=…, token=…, display_mode=2, pid=…,
    channel=rtk, version=8740, api_level=36, phone_model=…])
= cf05fc5f86c16cbbb274f0eaba3d530c   ← 与抓包中的 key 完全一致
```

---

## 3. 加密

响应体：

```json
{"validation":true,"data":"<base64 密文>","iv":"<base64 iv>"}
```

- 算法：`AES/CBC/NoPadding`，密钥即上面的 `SECRET`（16 字节）；
- `iv` 缺失或长度 < 16 时，用密钥本身当 IV；
- 解密后按尾部 `\0` 裁剪（部分客户端还裁剪空格/换行）。

请求本身**不加密**，只做签名 + URL 编码。

---

## 4. 常用端点

| 用途 | 方法与路径 | 关键参数 |
|---|---|---|
| 登录 | `GET http://rtkapi.ruansky.net/member/loginVerify` | `uname`, `upsw=md5(pwd)`, `device_id`, `device_name`, `client_id=1` |
| 板块列表 | `GET /members/modulesListForHome` | — |
| 帖子列表 | `GET /members/postsList` | `mid`, `type=0`, `tags`, `page`, `limit` |
| 帖子详情 | `GET https://rtkapi2.ruansky.net/bbs/detail` | `pid`, `page`, `limit`, `order`, `owner`, `di` |
| 评论列表 | `GET /bbs/comment-list` | `pid`, `mid`, `page`, `limit`, `order=2` |
| **发评论** | `POST /bbs/posts/comment` | 见下 |
| 家族首页 | `GET /family/home-page` | `family_id`（返回 `data.module_list.id` 即 mid） |
| 入族申请列表 | `GET /family/join/user-list` | `family_id`, `page`, `status=1`(待审) |
| 入族审核 | `POST /family/join/user-result` | `family_id`, `id`, `status`（3=通过 2=拒绝） |
| 家族帖子待审 | `GET /family/bbs/check/list` | `family_id`, `mid`, `state3=1` |
| 家族帖子审核 | `POST /family/bbs/check/operate` | `family_id`, `pid`, `state3`（3=通过 2=不通过）, `msg3` |

---

## 5. 发评论的完整参数（实测抓包）

```
api_level=36&display_mode=2&os_version=iOS+26&channel=rtk&mid=7&pid=1630520
&version=8740&content=MTEx&phone_model=JDY-AN00+By+RuanSky+Neo
&token=<32位>&toUser=8093214&uid=8261647&device_name=JDY-AN00+By+RuanSky+Neo
&os_info=V1__MagicOS__MagicOS_8.0.0&root_cmt_id=0&key=<md5>&reply_cmt_id=0&
```

要点：

| 字段 | 规则 |
|---|---|
| `version` | 客户端 **versionCode**（8740），不是版本名 `8.7.3`；低于门槛直接拒 |
| `api_level` | 固定 **36**，与真机 SDK 无关 |
| `content` | **base64**（`111` → `MTEx`），明文会回 `403 缺少必传参数` |
| `toUser` | 楼主 uid，空值会被判为未传 |
| `root_cmt_id` / `reply_cmt_id` | 顶层评论为 `0`；楼中楼填真实 id |
| `os_version` | 不校验（改版直接填 `iOS 26`） |
| `os_info` | `V1__<ROM>__<版本>…`，识别不到用 `V1__unknown` |
| `phone_model` / `device_name` | `BRAND_MODEL`，可加后缀 |

> `403 缺少必传参数` 是服务端的**通用**参数错误文案，不带字段名——这是整个排查最耗时的地方，
> 最终靠真实抓包 body 逐字段比对 + 反推 `key` 才定位到 `content` 的 base64。

---

## 6. 响应码

| code | 含义 |
|---|---|
| `0` / `200` | 成功（注意 code 可能是**字符串**） |
| `2001` | 登录态失效，需重新登录 |
| `3002` | 未登录 |
| `403` | 参数错误 / 缺少必传参数 |
| `400` | 含 `密钥` 时表示签名不符 |

---

## 7. 设备标识

- `di`：把 16 位十六进制 device_id **每 8 字符反转**（`0123456789abcdef` → `76543210fedcba98`）；
- 官方 `device_id` = `Settings.System.android_id`；`device_name` / `phone_model` = `Build.BRAND + "_" + Build.MODEL`。
