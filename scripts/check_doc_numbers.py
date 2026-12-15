#!/usr/bin/env python3
"""文档数字对账：`TESTING.md` / `README.md` 里写死的那几个计数，必须等于仓库里真实的数。

为什么要有这条：这些数字是「上一轮改动时的真相」，改完代码没人回头改文档，
它们就会慢慢变成谎言——`curl 示例 19 条` 在手册里已经有 23 条时还在，读者会以为漏了 4 条。
数字本身不好用「大概对」判断，所以只对账**固定句式**里的数字，句子变了就不管（不猜意图）。

对账项：
    `告警 N 条`            → rules/*.yml 里 `- alert:` 的条数
    `自定义端点 N 个`      → 代码里 `@Endpoint(id="...")` 的去重个数
    `curl 示例 N 条`       → docs/runbook.md 里含 `curl` 的行数
    `N 个规则文件`         → rules/*.yml 的文件数
    `N 组规则`             → rules/*.yml 里 `- name:` 的组数
    `receiver N 个`        → alertmanager.yml 里 receivers 的条数
    `模板 N 个`            → alertmanager.yml 里 templates 的条数

用法：
    python3 scripts/check_doc_numbers.py --root .
    python3 scripts/check_doc_numbers.py --root . --selftest
"""

import argparse
import glob
import os
import re
import sys
import tempfile

DOCS = ("TESTING.md", "README.md")

RULES_DIR = os.path.join("deploy", "monitoring", "prometheus", "rules")
ALERTMANAGER_FILE = os.path.join("deploy", "monitoring", "alertmanager", "alertmanager.yml")

# (句式, 说明, 取值函数名)
PATTERNS = (
    (r"告警\s*(\d+)\s*条", "告警条数", "alerts"),
    (r"自定义端点\s*(\d+)\s*个", "自定义端点数", "endpoints"),
    (r"curl\s*示例\s*(\d+)\s*条", "手册 curl 示例数", "curls"),
    (r"(\d+)\s*个规则文件", "规则文件数", "rule_files"),
    (r"(\d+)\s*组规则", "规则组数", "rule_groups"),
    (r"receiver\s*(\d+)\s*个", "Alertmanager receiver 数", "receivers"),
    (r"模板\s*(\d+)\s*个", "Alertmanager 模板数", "templates"),
)


def read(path):
    with open(path, encoding="utf-8") as handle:
        return handle.read()


def count_rules(root):
    files = sorted(glob.glob(os.path.join(root, RULES_DIR, "*.yml")))
    alerts = 0
    groups = 0
    for path in files:
        text = read(path)
        alerts += len(re.findall(r"^\s*-\s+alert:", text, re.M))
        groups += len(re.findall(r"^\s*-\s+name:", text, re.M))
    return alerts, groups, len(files)


def count_endpoints(root):
    names = set()
    for path in glob.glob(os.path.join(root, "**", "*.java"), recursive=True):
        if os.sep + "target" + os.sep in path:
            continue
        names.update(re.findall(r'@Endpoint\(id\s*=\s*"([a-z0-9-]+)"\)', read(path)))
    return len(names)


def count_curls(root):
    doc = os.path.join(root, "docs", "runbook.md")
    if not os.path.exists(doc):
        return 0
    return sum(1 for line in read(doc).splitlines() if "curl" in line)


def count_alertmanager(root):
    """receiver / 模板条数：不引 pyyaml，按缩进块数；这段只数 `- name:` 与 `templates:` 的列表项。"""
    path = os.path.join(root, ALERTMANAGER_FILE)
    if not os.path.exists(path):
        return 0, 0
    text = read(path)
    receivers = 0
    templates = 0
    section = None
    for raw in text.splitlines():
        stripped = raw.strip()
        indent = len(raw) - len(raw.lstrip())
        if indent == 0 and stripped.endswith(":"):
            section = stripped[:-1]
            continue
        if indent == 0:
            section = None
            continue
        if section == "receivers" and stripped.startswith("- name:"):
            receivers += 1
        if section in ("templates", "tmpl") and stripped.startswith("- "):
            templates += 1
    return receivers, templates


def actual_counts(root):
    alerts, groups, rule_files = count_rules(root)
    receivers, templates = count_alertmanager(root)
    return {
        "alerts": alerts,
        "endpoints": count_endpoints(root),
        "curls": count_curls(root),
        "rule_files": rule_files,
        "rule_groups": groups,
        "receivers": receivers,
        "templates": templates,
    }


def check(root):
    counts = actual_counts(root)
    errors = []
    seen = 0
    for doc_name in DOCS:
        path = os.path.join(root, doc_name)
        if not os.path.exists(path):
            continue
        for number, line in enumerate(read(path).splitlines(), start=1):
            for pattern, label, key in PATTERNS:
                for found in re.findall(pattern, line):
                    seen += 1
                    if int(found) != counts[key]:
                        errors.append("%s:%d %s写成 %s，实际 %d —— %s"
                                      % (doc_name, number, label, found, counts[key], line.strip()))
    return counts, seen, errors


def selftest():
    """造一份最小仓库：数字写对必须通过，写错必须报出文件与行号。"""
    with tempfile.TemporaryDirectory() as tmp:
        rules = os.path.join(tmp, RULES_DIR)
        os.makedirs(rules)
        with open(os.path.join(rules, "a.yml"), "w", encoding="utf-8") as handle:
            handle.write("groups:\n  - name: g1\n    rules:\n      - alert: A1\n        expr: up == 0\n"
                         "      - alert: A2\n        expr: up == 1\n")
        with open(os.path.join(rules, "b.yml"), "w", encoding="utf-8") as handle:
            handle.write("groups:\n  - name: g2\n    rules:\n      - alert: B1\n        expr: up == 2\n")

        am_dir = os.path.join(tmp, os.path.dirname(ALERTMANAGER_FILE))
        os.makedirs(am_dir)
        with open(os.path.join(tmp, ALERTMANAGER_FILE), "w", encoding="utf-8") as handle:
            handle.write("route:\n  receiver: a\nreceivers:\n  - name: a\n  - name: b\n"
                         "templates:\n  - /etc/alertmanager/templates/athena.tmpl\n")

        docs = os.path.join(tmp, "docs")
        os.makedirs(docs)
        with open(os.path.join(docs, "runbook.md"), "w", encoding="utf-8") as handle:
            handle.write("curl -s a\ncurl -s b\ncurl -s c\n")

        module = os.path.join(tmp, "module")
        os.makedirs(module)
        with open(os.path.join(module, "Endpoint.java"), "w", encoding="utf-8") as handle:
            handle.write('@Endpoint(id = "outbox")\n@Endpoint(id = "gateway-routes")\n')

        def write_doc(text):
            with open(os.path.join(tmp, "TESTING.md"), "w", encoding="utf-8") as handle:
                handle.write(text)

        # 1) 数字全对：零错误
        write_doc("当前 `告警 3 条、自定义端点 2 个、curl 示例 3 条`；2 个规则文件、2 组规则；"
                  "`告警 3 条、receiver 2 个、模板 1 个`\n")
        _, seen, errors = check(tmp)
        if errors:
            print("[docs] FAILED 自测：数字全对却报错 → " + "；".join(errors))
            return 1
        if seen != 8:
            print("[docs] FAILED 自测：应认出 8 处数字（含重复出现的告警条数），实际 %d" % seen)
            return 1

        # 2) 把 curl 条数写错：必须报出文件与行号
        write_doc("当前 `告警 3 条、自定义端点 2 个、curl 示例 19 条`\n")
        _, _, errors = check(tmp)
        if not any("curl 示例" in item and "19" in item for item in errors):
            print("[docs] FAILED 自测：写错的 curl 条数没被拦下")
            return 1

        # 3) 告警数写错：同样要拦
        write_doc("当前 `告警 5 条`\n")
        _, _, errors = check(tmp)
        if not any("告警条数写成 5" in item for item in errors):
            print("[docs] FAILED 自测：写错的告警条数没被拦下")
            return 1

    print("[docs] 自测 OK（数字写错能定位到文件与行号）")
    return 0


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--root", default=".")
    parser.add_argument("--selftest", action="store_true")
    args = parser.parse_args()

    if args.selftest:
        return selftest()

    counts, seen, errors = check(args.root)
    print("[docs] 文档数字 %d 处：告警 %d 条、端点 %d 个、curl %d 条、规则 %d 文件/%d 组、"
          "receiver %d 个、模板 %d 个"
          % (seen, counts["alerts"], counts["endpoints"], counts["curls"], counts["rule_files"],
             counts["rule_groups"], counts["receivers"], counts["templates"]))
    if errors:
        for item in errors:
            print("[docs] FAILED " + item)
        return 1
    print("[docs] OK")
    return 0


if __name__ == "__main__":
    sys.exit(main())