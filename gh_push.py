#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""用 GitHub REST API 建仓并推送（不依赖 git / github.com 可达性）。

github.com 与 raw.githubusercontent.com 在本机不可达，只有 api.github.com 通，
因此用 Git Data API 逐 blob → tree → commit → ref 完成一次真实提交。

用法：GH_TOKEN=xxx python3 gh_push.py <仓库名> [私有 true/false]
"""
import base64
import json
import os
import sys
import urllib.error
import urllib.request

API = "https://api.github.com"
REPO_DIR = os.path.dirname(os.path.abspath(__file__))
COMMIT_MSG = ("软天空客户端修复包：协议还原、缺陷修复与重签名\n\n"
              "- app-ai-helper: com.zaka.rtk 1.0 -> 2.6 重写（6 类）\n"
              "- app-family-review: com.zaka.familyauto 9.0.2 -> 9.3 重写（4 类）\n"
              "- docs: 协议还原（签名字段集实证、AES、端点、api_level/version/content 三道门槛）\n"
              "- tools: axml 补丁器、一键构建、独立 Python 协议客户端\n"
              "- dist: 已签名成品 APK")
DESC = "软天空第三方客户端逆向、协议还原与修复重打包（AI 助手 / 家族自动审核）"

TOKEN = os.environ.get("GH_TOKEN", "").strip()
if not TOKEN:
    sys.exit("缺少 GH_TOKEN")


def api(method, path, body=None, raw=False):
    url = path if path.startswith("http") else API + path
    data = None
    headers = {
        "Authorization": "Bearer " + TOKEN,
        "Accept": "application/vnd.github+json",
        "X-GitHub-Api-Version": "2022-11-28",
        "User-Agent": "atlas-push",
    }
    if body is not None:
        data = json.dumps(body).encode()
        headers["Content-Type"] = "application/json"
    req = urllib.request.Request(url, data=data, headers=headers, method=method)
    try:
        with urllib.request.urlopen(req, timeout=60) as r:
            payload = r.read()
            return payload if raw else (json.loads(payload) if payload else {})
    except urllib.error.HTTPError as e:
        detail = e.read().decode("utf-8", "ignore")[:400]
        sys.exit("HTTP %s %s %s\n%s" % (e.code, method, path, detail))


def walk():
    skip = {".git", "__pycache__", "build", "x", "smali", "smali2"}
    out = []
    for root, dirs, files in os.walk(REPO_DIR):
        dirs[:] = [d for d in dirs if d not in skip and not d.endswith(".dex")]
        for f in files:
            if f.endswith((".unsigned", ".aligned", ".pyc")):
                continue
            p = os.path.join(root, f)
            rel = os.path.relpath(p, REPO_DIR).replace(os.sep, "/")
            out.append((rel, p))
    return sorted(out)


def main():
    name = sys.argv[1] if len(sys.argv) > 1 else "ruansky-client-patches"
    private = len(sys.argv) > 2 and sys.argv[2].lower() in ("true", "1", "private")

    me = api("GET", "/user")
    login = me["login"]
    print("登录为:", login)

    repo = api("POST", "/user/repos", {
        "name": name, "description": DESC, "private": private,
        "has_issues": True, "has_wiki": False, "auto_init": False,
    })
    print("仓库已建:", repo["html_url"])

    files = walk()
    print("待推送文件:", len(files))
    tree = []
    for i, (rel, path) in enumerate(files, 1):
        content = open(path, "rb").read()
        blob = api("POST", "/repos/%s/%s/git/blobs" % (login, name), {
            "content": base64.b64encode(content).decode(),
            "encoding": "base64",
        })
        tree.append({"path": rel, "mode": "100644", "type": "blob", "sha": blob["sha"]})
        print("  [%d/%d] %s (%d B)" % (i, len(files), rel, len(content)))

    t = api("POST", "/repos/%s/%s/git/trees" % (login, name), {"tree": tree})
    c = api("POST", "/repos/%s/%s/git/commits" % (login, name),
            {"message": COMMIT_MSG, "tree": t["sha"], "parents": []})
    api("POST", "/repos/%s/%s/git/refs" % (login, name),
        {"ref": "refs/heads/main", "sha": c["sha"]})

    # 把 main 设为默认分支
    try:
        api("PATCH", "/repos/%s/%s" % (login, name), {"default_branch": "main"})
    except SystemExit:
        pass

    print("\n完成: https://github.com/%s/%s" % (login, name))
    print("commit:", c["sha"])


if __name__ == "__main__":
    main()
