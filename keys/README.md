# 签名密钥

`rkbot.jks` —— 自签 2048 位 RSA，有效期 10000 天。

| 项 | 值 |
|---|---|
| storepass | `rkbotpatch` |
| keypass | `rkbotpatch` |
| alias | `rkbot` |
| 证书 | `CN=SoftSky AI Helper patched build, OU=rev, O=atlas, C=CN` |

用于给自己的修复包签名。**不要用它冒充他人**；如果你要长期维护，请换成自己的密钥并更新 CI。
