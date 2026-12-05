#!/usr/bin/env python3
"""创建 GitHub 仓库并推送。用法: python3 gh_push.py <TOKEN> [OWNER] [REPO] [DIR] [MSG]"""
import sys, json, os, subprocess, urllib.request, urllib.error

OPENER = urllib.request.build_opener(urllib.request.ProxyHandler({}))

def api(method, path, token, data=None):
    url = "https://api.github.com" + path
    body = json.dumps(data).encode() if data else None
    req = urllib.request.Request(url, data=body, method=method, headers={
        "Authorization": "token " + token,
        "Accept": "application/vnd.github+json",
        "User-Agent": "antbms-monitor",
        "Content-Type": "application/json",
    })
    try:
        with OPENER.open(req, timeout=40) as r:
            return r.status, json.loads(r.read() or b"{}")
    except urllib.error.HTTPError as e:
        try: return e.code, json.loads(e.read() or b"{}")
        except Exception: return e.code, {"message": str(e)}

def main():
    token = sys.argv[1]
    owner = sys.argv[2] if len(sys.argv) > 2 else None
    repo  = sys.argv[3] if len(sys.argv) > 3 else "antbms-monitor"
    workdir = sys.argv[4] if len(sys.argv) > 4 else "."
    msg = sys.argv[5] if len(sys.argv) > 5 else "更新"

    st, me = api("GET", "/user", token)
    if st != 200:
        print("token 无效:", me.get("message")); sys.exit(1)
    login = me["login"]
    if not owner: owner = login
    print("已认证:", login)

    st, ex = api("GET", "/repos/%s/%s" % (owner, repo), token)
    if st == 200:
        print("仓库已存在:", ex["full_name"], "| 默认分支:", ex["default_branch"])
    else:
        st, cr = api("POST", "/user/repos", token, {
            "name": repo,
            "description": "蚂蚁保护板（ANT BMS）充电状态监视器 —— Android BLE 客户端，支持企业微信机器人定时推送",
            "private": False, "has_issues": True, "has_wiki": False, "has_projects": False,
        })
        if st not in (200, 201):
            print("创建失败:", cr.get("message")); sys.exit(1)
        print("仓库已创建:", cr["full_name"])

    os.chdir(workdir)
    subprocess.run(["git", "init", "-q"], capture_output=True)
    subprocess.run(["git", "config", "user.email", "noreply@example.com"], capture_output=True)
    subprocess.run(["git", "config", "user.name", "antbms-monitor"], capture_output=True)
    subprocess.run(["git", "add", "-A"], check=True)
    r = subprocess.run(["git", "commit", "-q", "-m", msg], capture_output=True, text=True)
    if r.returncode != 0 and "nothing to commit" not in (r.stdout + r.stderr):
        print("提交输出:", (r.stdout + r.stderr).strip()[-400:])

    subprocess.run(["git", "remote", "remove", "origin"], capture_output=True)
    subprocess.run(["git", "remote", "add", "origin",
                    "https://%s@github.com/%s/%s.git" % (token, owner, repo)], check=True)
    subprocess.run(["git", "branch", "-M", "main"], capture_output=True)

    print("==> 推送中...")
    env = dict(os.environ)
    for k in ("HTTPS_PROXY", "HTTP_PROXY", "ALL_PROXY", "https_proxy", "http_proxy", "all_proxy"):
        env.pop(k, None)
    env["no_proxy"] = "github.com,api.github.com"
    r = subprocess.run(["git", "push", "-u", "origin", "main", "--force"],
                       capture_output=True, text=True, env=env)
    out = r.stdout + r.stderr
    print(out.replace(token, "***").strip()[-1500:])
    if r.returncode != 0:
        print("推送失败"); sys.exit(1)

    subprocess.run(["git", "remote", "set-url", "origin",
                    "https://github.com/%s/%s.git" % (owner, repo)], capture_output=True)
    print("完成: https://github.com/%s/%s" % (owner, repo))

if __name__ == "__main__":
    main()
