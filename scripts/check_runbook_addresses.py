#!/usr/bin/env python3
"""手册里让值班复制的地址，端口必须是那个服务真的在听的端口。

`docs/runbook.md` 的处置步骤是「第一眼看：`curl -s 'http://127.0.0.1:8020/order/reconciler'`」。
值的端口是从哪里来的？没人知道。`order-service` 的 `server.port` 是 **8011**，而 8020 在整个仓库里
只出现在这三行手册里——它不属于任何服务、任何 compose 配置、任何清单。值班照着敲，
拿到的是 `Connection refused`，然后他会怀疑服务挂了。

这一层为什么没被发现：`[runbook]` 管三件事——端点存在、每个端点有 curl 示例、POST 带 Content-Type；
`[k8s-ports]` 管 `containerPort` 与 `server.port` 一致。**手册里的地址不属于任何一边**：
它既不是端点声明，也不是清单。于是「服务端口」这份事实在第四处被抄了一遍，抄错了也没人喊。

判据：

1. 手册里出现的 `127.0.0.1:P` / `localhost:P`（`${PORT}` 这类占位不算），P 必须是某个模块的
   `server.port`，或是监控栈的端口（prometheus 9090 / alertmanager 9093 / grafana 3000，
   从 `deploy/monitoring/docker-compose.yml` 读）。
2. URL 路径首段能唯一对上某个服务时，端口还得是**那个**服务的——`/stock/...` 配 8031，
   配成 8011 也是错的（端口合法但服务不对，同样连不上或连到别人的接口）。
3. `docs/` 下的示例配置不算服务端口（`docs/Seata/application.yml` 是讲解用的，7091）。

用法：
    python3 scripts/check_runbook_addresses.py --root .
    python3 scripts/check_runbook_addresses.py --root . --selftest
"""

import argparse
import glob
import os
import re
import shutil
import sys
import tempfile

RUNBOOK = os.path.join("docs", "runbook.md")
COMPOSE = os.path.join("deploy", "monitoring", "docker-compose.yml")
APP_GLOB = os.path.join("**", "src", "main", "resources", "application.yml")
ADDRESS = re.compile(r"(?:127\.0\.0\.1|localhost):(\d+)(/[A-Za-z0-9\-/]*)?")


def server_ports(root):
    """{模块目录名: 端口}，只认 src/main/resources/application.yml 里的 server.port。"""
    ports = {}
    for path in glob.glob(os.path.join(root, APP_GLOB), recursive=True):
        if "target" in path.split(os.sep) or "docs" in path.split(os.sep):
            continue
        module = os.path.basename(os.path.dirname(os.path.dirname(os.path.dirname(os.path.dirname(path)))))
        port = None
        inside = False
        with open(path, encoding="utf-8", errors="replace") as handle:
            for line in handle:
                stripped = line.strip()
                if stripped == "server:":
                    inside = True
                    continue
                if inside:
                    match = re.match(r"\s+port:\s*(\d+)", line)
                    if match:
                        port = int(match.group(1))
                        break
                    if stripped and not line.startswith((" ", "\t")):
                        inside = False
        if port:
            ports[module] = port
    return ports


def service_name(module):
    name = module[len("athena-"):] if module.startswith("athena-") else module
    if name.endswith("-service"):
        name = name[: -len("-service")]
    return name


def infra_ports(root):
    path = os.path.join(root, COMPOSE)
    if not os.path.exists(path):
        return set()
    ports = set()
    with open(path, encoding="utf-8") as handle:
        for line in handle:
            match = re.search(r"-\s*[\"']?(?:\d+:)?(\d+)(?::\d+)?[\"']?\s*$", line.strip())
            if match and "ports" in line or (match and line.strip().startswith("-")):
                ports.add(int(match.group(1)))
    return ports


def check(root):
    path = os.path.join(root, RUNBOOK)
    if not os.path.exists(path):
        print("[runbook-addr] 没有 docs/runbook.md，跳过")
        return []
    ports = server_ports(root)
    allowed = set(ports.values()) | infra_ports(root)
    by_name = {}
    for module, port in ports.items():
        by_name.setdefault(service_name(module), []).append(port)
    errors = []
    total = 0
    with open(path, encoding="utf-8", errors="replace") as handle:
        for number, line in enumerate(handle, 1):
            for match in ADDRESS.finditer(line):
                total += 1
                port = int(match.group(1))
                first = (match.group(2) or "/").strip("/").split("/")[0]
                if port not in allowed:
                    errors.append("{} 第 {} 行写着 :{}，但没有任何服务的 server.port 是这个值".format(
                        RUNBOOK, number, port))
                    continue
                expected = by_name.get(first)
                if expected and len(expected) == 1 and expected[0] != port:
                    errors.append("{} 第 {} 行是 /{} 的地址却用了 {}，{} 听在 {}".format(
                        RUNBOOK, number, first, port, first, expected[0]))
    print("[runbook-addr] 手册地址 {} 处、服务端口 {} 个 + 监控栈 {} 个、报出 {} 条".format(
        total, len(ports), len(infra_ports(root)), len(errors)))
    return errors


def selftest():
    cases = []

    def case(name, files, expect):
        cases.append((name, files, expect))

    def app(module, port):
        return {"{}/src/main/resources/application.yml".format(module):
                "server:\n  port: {}\n".format(port)}

    base = {}
    base.update(app("services/athena-order-service", 8011))
    base.update(app("services/athena-stock-service", 8031))
    base[COMPOSE] = "services:\n  alertmanager:\n    ports:\n      - \"9093:9093\"\n"

    ok = dict(base)
    ok[RUNBOOK] = "curl http://127.0.0.1:8031/stock/reconciler\n"
    case("端口与服务一致", ok, 0)

    bad = dict(base)
    bad[RUNBOOK] = "curl http://127.0.0.1:8020/order/reconciler\n"
    case("端口不属于任何服务", bad, 1)

    wrong = dict(base)
    wrong[RUNBOOK] = "curl http://127.0.0.1:8011/stock/reconciler\n"
    case("端口合法但服务不对", wrong, 1)

    infra = dict(base)
    infra[RUNBOOK] = "curl http://127.0.0.1:9093/-/ready\n"
    case("监控栈端口放行", infra, 0)

    placeholder = dict(base)
    placeholder[RUNBOOK] = "curl \"http://127.0.0.1:${PORT}/actuator/outbox\"\n"
    case("占位端口不算地址", placeholder, 0)

    no_doc = dict(base)
    case("没有 runbook 时跳过", no_doc, 0)

    failed = 0
    for name, files, expect in cases:
        root = tempfile.mkdtemp(prefix="runbook-addr-")
        try:
            for rel, body in files.items():
                full = os.path.join(root, rel)
                os.makedirs(os.path.dirname(full) or root, exist_ok=True)
                with open(full, "w", encoding="utf-8") as handle:
                    handle.write(body)
            got = len(check(root))
            if got != expect:
                print("  [自测失败] {}：期望 {} 条，实际 {} 条".format(name, expect, got))
                failed += 1
        finally:
            shutil.rmtree(root, ignore_errors=True)
    if failed:
        print("自测 {} 种里失败 {} 种".format(len(cases), failed))
        return 1
    print("自测 OK（{} 种都判对）：{}".format(len(cases), "、".join(item[0] for item in cases)))
    return 0


def main():
    parser = argparse.ArgumentParser(description="手册里的地址端口必须是服务真的在听的端口")
    parser.add_argument("--root", default=".")
    parser.add_argument("--selftest", action="store_true")
    args = parser.parse_args()
    if args.selftest:
        return selftest()
    errors = check(os.path.abspath(args.root))
    if errors:
        for error in errors:
            print("FAILED: " + error)
        return 1
    print("OK")
    return 0


if __name__ == "__main__":
    sys.exit(main())
