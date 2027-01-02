#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""silence.sh 的行为自测：用一个假 Alertmanager 验「不叠加、可复用、只撤自己的」。

为什么不用真 Alertmanager：这里要验的是脚本的**判断逻辑**（复用 / 更新 / 只删自己建的），
真实例只会让断言变慢、变脆，还得起容器。假服务只实现 v2 silences 的三个动作，够用。

跑法：python3 scripts/tests/silence_selftest.py
"""

import json
import os
import re
import subprocess
import sys
import threading
from datetime import datetime, timedelta, timezone
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

ROOT = os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
SCRIPT = os.path.join(ROOT, "scripts", "silence.sh")
MARK = "[silence.sh]"

STATE = {"items": [], "seq": 0, "hits": 0}
LOCK = threading.Lock()


def iso(moment):
    return moment.astimezone(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")


class Handler(BaseHTTPRequestHandler):
    def log_message(self, *args):  # 静音访问日志
        pass

    def _send(self, code, body):
        raw = json.dumps(body, ensure_ascii=False).encode("utf-8")
        self.send_response(code)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(raw)))
        self.end_headers()
        self.wfile.write(raw)

    def _view(self, item):
        copy = dict(item)
        copy["status"] = {"state": "active" if item["endsAt"] > iso(datetime.now(timezone.utc))
                          else "expired"}
        return copy

    def do_GET(self):
        with LOCK:
            STATE["hits"] += 1
        if self.path != "/api/v2/silences":
            self._send(404, {"message": "not found"})
            return
        with LOCK:
            self._send(200, [self._view(one) for one in STATE["items"]])

    def do_POST(self):
        with LOCK:
            STATE["hits"] += 1
        if self.path != "/api/v2/silences":
            self._send(404, {"message": "not found"})
            return
        length = int(self.headers.get("Content-Length") or 0)
        payload = json.loads(self.rfile.read(length).decode("utf-8"))
        with LOCK:
            STATE["seq"] += 1
            item = dict(payload)
            item["id"] = "stub-%03d" % STATE["seq"]
            STATE["items"].append(item)
            self._send(200, {"silenceID": item["id"]})

    def do_DELETE(self):
        with LOCK:
            STATE["hits"] += 1
        match = re.fullmatch(r"/api/v2/silence/([^/]+)", self.path)
        if not match:
            self._send(404, {"message": "not found"})
            return
        target = match.group(1)
        with LOCK:
            kept = [one for one in STATE["items"] if one["id"] != target]
            found = len(kept) != len(STATE["items"])
            STATE["items"] = kept
        if not found:
            self._send(404, {"message": "silence not found"})
            return
        self._send(200, {"silenceID": target})


def start_server():
    server = ThreadingHTTPServer(("127.0.0.1", 0), Handler)
    threading.Thread(target=server.serve_forever, daemon=True).start()
    return server, "http://127.0.0.1:%d" % server.server_address[1]


def run(base, *args):
    env = dict(os.environ, ALERTMANAGER_URL=base)
    done = subprocess.run(["bash", SCRIPT] + list(args), capture_output=True, text=True, env=env)
    return done.returncode, done.stdout + done.stderr


def reset(extra=None):
    with LOCK:
        STATE["items"] = list(extra or [])
        STATE["seq"] = 100  # 每个场景的 id 都不同，便于断言
        STATE["hits"] = 0


def mine(app, minutes, comment="测试"):
    now = datetime.now(timezone.utc)
    return {"id": "seed-%s" % minutes, "createdBy": "silence.sh",
            "comment": "%s %s" % (MARK, comment),
            "matchers": [{"name": "application", "value": app, "isRegex": False, "isEqual": True}],
            "startsAt": iso(now), "endsAt": iso(now + timedelta(minutes=minutes))}


def manual(app, minutes):
    now = datetime.now(timezone.utc)
    return {"id": "hand-%s" % minutes, "createdBy": "rock",
            "comment": "手工加的，别动",
            "matchers": [{"name": "application", "value": app, "isRegex": False, "isEqual": True}],
            "startsAt": iso(now), "endsAt": iso(now + timedelta(minutes=minutes))}


FAILED = []


PASSED = [0]


def check(name, ok, detail=""):
    print("%s %s%s" % ("ok  " if ok else "FAIL", name, "" if ok else "  <- " + detail))
    if ok:
        PASSED[0] += 1
    else:
        FAILED.append(name)


def ids():
    with LOCK:
        return sorted(one["id"] for one in STATE["items"])


def main():
    server, base = start_server()
    try:
        # 1 没有静默时 status 退出 0
        reset()
        code, out = run(base, "status", "order-service")
        check("status 无静默退出 0", code == 0, "code=%d out=%s" % (code, out.strip()))

        # 2 start 建一条
        code, out = run(base, "start", "order-service", "--for", "45m")
        check("start 退出 0 且建了 1 条", code == 0 and len(ids()) == 1,
              "code=%d ids=%s out=%s" % (code, ids(), out.strip()))
        first = ids()[0]

        # 3 再来一次更短的：复用，不叠加
        code, out = run(base, "start", "order-service", "--for", "30m")
        check("更短的重跑是复用而不是叠加", code == 0 and ids() == [first] and "复用" in out,
              "code=%d ids=%s out=%s" % (code, ids(), out.strip()))

        # 4 再来一次更长的：建新删旧，仍然只有 1 条且换了 id
        code, out = run(base, "start", "order-service", "--for", "90m")
        current = ids()
        check("更长的重跑是更新（旧的被撤）", code == 0 and len(current) == 1 and current[0] != first,
              "code=%d ids=%s out=%s" % (code, ids(), out.strip()))
        check("更新时会说清楚撤掉了哪条", "撤掉更早到期的旧静默" in out, out.strip())

        # 5 别的服务不受影响
        code, out = run(base, "start", "stock-service", "--for", "30m")
        check("不同服务各建各的", code == 0 and len(ids()) == 2, "ids=%s" % ids())

        # 6 手工静默：list 标 [手工]，status 退出 1，stop 不碰它
        reset([mine("order-service", 60), manual("order-service", 120)])
        code, out = run(base, "list")
        check("list 把手工静默标出来", "[手工]" in out and "[本脚本]" in out, out.strip())
        check("list 说明手工的不归 stop 管", "不会撤它们" in out, out.strip())

        code, out = run(base, "status", "order-service")
        check("status 有静默时退出 1", code == 1 and "还有 2 条" in out,
              "code=%d out=%s" % (code, out.strip()))

        code, out = run(base, "stop", "order-service")
        left = ids()
        check("stop 只撤自己建的那条", code == 0 and left == ["hand-120"], "ids=%s" % left)

        # 7 撤完自己的还挂着手工的：status 仍退出 1，正是 release.sh 要提示的
        code, out = run(base, "status", "order-service")
        check("撤完自己的仍能查出手工残留", code == 1 and "[手工]" in out,
              "code=%d out=%s" % (code, out.strip()))

        code, out = run(base, "stop", "--id", "hand-120")
        check("stop --id 能撤手工的（人手指定）", code == 0 and ids() == [],
              "code=%d ids=%s out=%s" % (code, ids(), out.strip()))

        # 8 用法护栏
        code, out = run(base, "status")
        check("status 缺 application 退出 2", code == 2, "code=%d out=%s" % (code, out.strip()))

        # 9 拼错的 application：三个入口都拒，且一个请求都不发。
        #    Alertmanager 会照收一条永远匹配不到告警的 matcher——start 说「静默已生效」、
        #    退出 0，值班以为压住了，实际一条都没压住。所以名字必须在发请求之前认出来。
        reset()
        code, out = run(base, "start", "order-servic", "--for", "30m")
        check("拼错的名字 start 退出 2", code == 2, "code=%d out=%s" % (code, out.strip()))
        check("拼错的名字 start 一个请求都不发", STATE["hits"] == 0, "hits=%d" % STATE["hits"])
        check("拼错的名字 start 说清「压不住告警」", "一条告警都压不住" in out, out.strip())
        check("拼错的名字 start 列出规范名", "order-service" in out and "user-service" in out,
              out.strip())

        reset()
        code, out = run(base, "status", "order-servic")
        check("拼错的名字 status 退出 2（不再说「没有生效中的静默」）", code == 2,
              "code=%d out=%s" % (code, out.strip()))
        check("拼错的名字 status 一个请求都不发", STATE["hits"] == 0, "hits=%d" % STATE["hits"])

        reset([mine("order-service", 60)])
        code, out = run(base, "stop", "order-servic")
        check("拼错的名字 stop 退出 2", code == 2, "code=%d out=%s" % (code, out.strip()))
        check("拼错的名字 stop 不动别人的静默", ids() == ["seed-60"] and STATE["hits"] == 0,
              "ids=%s hits=%d" % (ids(), STATE["hits"]))

        # 对的名字照旧：stop --id 是人手指定的，不查名字
        code, out = run(base, "stop", "--id", "seed-60")
        check("stop --id 不查名字（人手指定）", code == 0 and ids() == [],
              "code=%d ids=%s" % (code, ids()))
    finally:
        server.shutdown()

    if FAILED:
        print("\n[silence-selftest] FAILED %d 条：%s" % (len(FAILED), "、".join(FAILED)))
        return 1
    print("\n[silence-selftest] %d 条全部通过" % (PASSED[0]))
    return 0


if __name__ == "__main__":
    sys.exit(main())
