#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
软天空 (ruansky) 移动端 API 客户端 —— 依据 软天空AI助手 1.0 (com.zaka.rtk) 实测还原

协议要点（完全对齐 APK 内 RkApi 类）：
  1) 请求：HTTP(S) GET/POST，参数拼在 query string（POST 时同一串再作为 body）。
  2) 签名：key = md5( SECRET + "&" + "&".join(sorted(["k=v", ...])) )
     参与签名的字段 = COMMON_KEYS(channel,version,api_level,phone_model) + 端点指定的字段名。
     注意：伪排序是 Collections.sort(字符串列表)，即按字典序，且只看 "k=v" 整串。
  3) 响应：JSON {"data": base64, "iv": base64}，AES/CBC/NoPadding，
     密钥与签名盐同为 16 字节常量，解密后按尾部 \0 \t \n \r 空格 裁掉。
  4) 登录：upsw = md5(明文密码)。

用法：
  python3 rksky_api.py login   <账号> <密码>
  python3 rksky_api.py posts   <mid> [page] [limit]
  python3 rksky_api.py detail  <pid>
  python3 rksky_api.py comments <pid> [mid]
  python3 rksky_api.py comment <pid> <mid> <内容...>
  python3 rksky_api.py reply   <pid> <mid> <内容...> [--to USER] [--root CMID] [--rpid CID]
  python3 rksky_api.py modules
  python3 rksky_api.py myposts [page]

登录态保存在同目录 .rksky_session.json (uid/token)，后续命令自动带上。
"""
import base64
import hashlib
import json
import os
import sys
import urllib.error
import urllib.parse
import urllib.request

# ---- 从 APK 里还原出来的常量 ---------------------------------------------
SECRET = "P.8CGq@Wr~Vs]!4!"          # 同时用作 AES 密钥与签名盐
SECRET_B = SECRET.encode()
API_V1 = "http://rtkapi.ruansky.net/"      # 登录 / 会员 / 帖子列表
API_V2 = "https://rtkapi2.ruansky.net/"    # 帖子详情 / 评论读写
VERSION = "8.7.3"                          # 客户端版本号，服务端会校验
CHANNEL = "rtk"
COMMON_KEYS = ["channel", "version", "api_level", "phone_model"]
UA = "okhttp/3.12.0"
SESSION = os.path.join(os.path.dirname(os.path.abspath(__file__)), ".rksky_session.json")


def md5(s):
    return hashlib.md5(s.encode("utf-8")).hexdigest()


def pkcs_unpad(s):
    """APK 用 NoPadding，只做尾部空白/控制符裁剪。"""
    return s.rstrip("\0 \t\r\n\x0b\x0c")


def sign_pairs(pairs):
    """pairs: ['k=v', ...] -> md5(SECRET & sorted...)"""
    return md5(SECRET + "&" + "&".join(sorted(pairs)))


def decrypt(payload):
    """payload: 响应原文 JSON 字符串 -> 明文 JSON 字符串"""
    obj = json.loads(payload)
    ct = base64.b64decode(obj["data"])
    iv = base64.b64decode(obj["iv"])
    from cryptography.hazmat.primitives.ciphers import Cipher, algorithms, modes
    dec = Cipher(algorithms.AES(SECRET_B), modes.CBC(iv)).decryptor()
    pt = (dec.update(ct) + dec.finalize()).decode("utf-8", "ignore")
    return pkcs_unpad(pt)


class RkClient:
    def __init__(self, device_id=None, device_name="Android_Phone", version=VERSION):
        self.uid = ""
        self.token = ""
        self.version = version
        self.channel = CHANNEL
        self.device_id = device_id or "0123456789abcdef"
        self.device_name = device_name

    # -- 协议层 -----------------------------------------------------------
    def _common(self):
        return {
            "channel": self.channel,
            "version": self.version,
            "api_level": "34",
            "phone_model": self.device_name,
        }

    @staticmethod
    def _q(v):
        return urllib.parse.quote("" if v is None else str(v), safe="")

    def _build_query(self, params):
        return "&".join("%s=%s" % (self._q(k), self._q(v)) for k, v in params.items())

    def call(self, base, path, params, sign_keys, post=False, retry=True):
        merged = self._common()
        merged.update(params or {})
        signed = ["%s=%s" % (k, merged.get(k) if merged.get(k) is not None else "") for k in sign_keys]
        merged["key"] = sign_pairs(signed)
        query = self._build_query(merged)
        url = "%s%s?%s" % (base, path, query)
        data = query.encode() if post else None
        req = urllib.request.Request(url, data=data)
        req.add_header("User-Agent", UA)
        req.add_header("Accept", "*/*")
        if post:
            req.add_header("Content-Type", "application/x-www-form-urlencoded")
        try:
            with urllib.request.urlopen(req, timeout=25) as r:
                raw = r.read().decode("utf-8", "ignore")
        except urllib.error.HTTPError as e:
            raw = e.read().decode("utf-8", "ignore")
        if not raw.strip():
            return None
        try:
            obj = json.loads(decrypt(raw))
        except Exception as e:
            return {"_decrypt_error": repr(e), "_raw": raw[:400]}
        # 服务端偶发报「密钥」错误时，APK 会退化为只签 COMMON_KEYS 重试一次
        if retry and obj.get("code") == 400 and "密钥" in str(obj.get("msg", "")):
            return self.call(base, path, params, COMMON_KEYS, post, retry=False)
        return obj

    # -- 端点 -------------------------------------------------------------
    def login(self, uname, upsw):
        r = self.call(API_V1, "member/loginVerify", {
            "uname": uname,
            "upsw": md5(upsw),
            "device_id": self.device_id,
            "device_name": self.device_name,
        }, COMMON_KEYS + ["uname", "upsw", "device_id", "device_name"])
        if r and r.get("code") == 0:
            self.uid = str(self._find(r.get("data"), "uid") or "")
            self.token = str(self._find(r.get("data"), "token") or "")
        return r

    @staticmethod
    def _find(obj, key):
        """APK 里 uid/token 藏在 data 的任意一层，递归找。"""
        if isinstance(obj, dict):
            v = obj.get(key)
            if v not in (None, "", "null"):
                return v
            for vv in obj.values():
                if isinstance(vv, dict):
                    r = RkClient._find(vv, key)
                    if r is not None:
                        return r
        return None

    def posts(self, mid, page=1, limit=12):
        return self.call(API_V1, "members/postsList", {
            "uid": self.uid, "token": self.token, "mid": mid,
            "type": "0", "tags": "", "page": str(page), "limit": str(limit),
        }, COMMON_KEYS)

    def my_posts(self, page=1):
        return self.call(API_V1, "members/myPosts", {
            "uid": self.uid, "token": self.token,
            "page": str(page), "limit": "10",
        }, COMMON_KEYS)

    def modules(self):
        return self.call(API_V1, "members/modulesListForHome",
                         {"uid": self.uid, "token": self.token}, COMMON_KEYS)

    def detail(self, pid):
        return self.call(API_V2, "bbs/detail", {
            "pid": pid, "page": "1", "limit": "10", "order": "0", "owner": "0",
            "di": self.di(), "uid": self.uid, "token": self.token,
        }, COMMON_KEYS + ["pid", "di"])

    def comments(self, pid, mid, page=1, limit=30):
        return self.call(API_V2, "bbs/comment-list", {
            "pid": pid, "mid": mid, "uid": self.uid, "token": self.token,
            "page": str(page), "limit": str(limit), "order": "2", "owner": "0",
        }, COMMON_KEYS + ["pid", "order"])

    def comment(self, pid, mid, content, root_cmt_id="0", reply_cmt_id="0", to_user=""):
        return self.call(API_V2, "bbs/posts/comment", {
            "pid": pid, "mid": mid, "content": content, "display_mode": "2",
            "root_cmt_id": str(root_cmt_id), "reply_cmt_id": str(reply_cmt_id),
            "toUser": to_user, "device_name": self.device_name,
            "os_version": self.os_version(), "uid": self.uid, "token": self.token,
        }, COMMON_KEYS + ["uid", "token", "display_mode", "pid"], post=True)

    def reply(self, pid, mid, content, to_user="", root_cmt_id="", reply_cmt_id=""):
        return self.call(API_V2, "bbs/posts/comment", {
            "pid": pid, "mid": mid, "content": content, "display_mode": "2",
            "toUser": to_user, "root_cmt_id": root_cmt_id, "reply_cmt_id": reply_cmt_id,
            "device_name": self.device_name, "os_version": self.os_version(),
            "uid": self.uid, "token": self.token,
        }, COMMON_KEYS + ["uid", "token", "display_mode", "pid"], post=True)

    @staticmethod
    def os_version():
        return "14"

    def di(self):
        """设备号混淆：每 8 字符反转一次。"""
        s, out, i = self.device_id or "", [], 0
        while i + 8 <= len(s):
            out.append(s[i:i + 8][::-1])
            i += 8
        out.append(s[i:])
        return "".join(out)

    # -- 会话 -------------------------------------------------------------
    def save(self):
        with open(SESSION, "w") as f:
            json.dump({"uid": self.uid, "token": self.token,
                       "device_id": self.device_id, "device_name": self.device_name}, f)

    @classmethod
    def load(cls):
        c = cls()
        if os.path.exists(SESSION):
            try:
                d = json.load(open(SESSION))
                c.uid, c.token = d.get("uid", ""), d.get("token", "")
                c.device_id = d.get("device_id", c.device_id)
                c.device_name = d.get("device_name", c.device_name)
            except Exception:
                pass
        return c


def main(argv):
    if len(argv) < 2:
        print(__doc__)
        return 1
    cmd, args = argv[1], argv[2:]
    c = RkClient.load()

    if cmd == "login":
        r = c.login(args[0], args[1])
        print(json.dumps(r, ensure_ascii=False, indent=2))
        if c.uid:
            c.save()
            print("uid=%s token=%s..." % (c.uid, c.token[:12]))
        return 0

    out = None
    if cmd == "posts":
        out = c.posts(args[0], int(args[1]) if len(args) > 1 else 1,
                      int(args[2]) if len(args) > 2 else 12)
    elif cmd == "myposts":
        out = c.my_posts(int(args[0]) if args else 1)
    elif cmd == "modules":
        out = c.modules()
    elif cmd == "detail":
        out = c.detail(args[0])
    elif cmd == "comments":
        out = c.comments(args[0], args[1] if len(args) > 1 else "14")
    elif cmd in ("comment", "reply"):
        pid, mid, text = args[0], args[1], " ".join(args[2:])
        if cmd == "comment":
            out = c.comment(pid, mid, text)
        else:
            kw = {}
            rest, i = [], 2
            while i < len(args):
                if args[i].startswith("--"):
                    kw[args[i][2:]] = args[i + 1]; i += 2
                else:
                    rest.append(args[i]); i += 1
            out = c.reply(pid, mid, " ".join(rest), kw.get("to", ""),
                          kw.get("root", ""), kw.get("rpid", ""))
    else:
        print(__doc__)
        return 1
    print(json.dumps(out, ensure_ascii=False, indent=2))
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv))
