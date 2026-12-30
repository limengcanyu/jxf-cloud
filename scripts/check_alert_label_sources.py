#!/usr/bin/env python3
"""告警标签来源检查：分组 / 聚合 / 抑制用到的每个 label，都必须有东西真的产生它。

为什么要有这一条：`add` 一个 label 名从来不报错，`by (x)` 里写一个没人注册的 label 也不报错——
PromQL 会照常算（分组键里没有这个 label 就等于不按它分组），Alertmanager 照常路由和抑制
（两侧都缺这个 label 就视为相等）。所有东西都「绿着」，只是语义悄悄变了：
面板一个服务都分不出来、抑制跨服务误伤、通知正文里的「服务：」永远不渲染。

本仓踩过的那一次：告警规则、Alertmanager 的 `group_by` 与 `inhibit_rules.equal`、
通知模板三处都写死了 `application`，可没有任何代码注册过它，Micrometer 的
`http_server_requests_*` 只带 `method/uri/status/outcome`。于是「服务整体 5xx 高」
会抑制**所有服务**的下游失败告警。

判据：

1. **硬**：告警规则与看板里 `by (...)` / `without (...)` 列的 label、Alertmanager 的
   `group_by` 与 `inhibit_rules.equal` 列的 label，必须能在下面任一来源里找到：
   - 源码里注册过：`.tag("x", …)`、`.tags("x", …)`（成对的 key 都算）、`commonTags("x", …)`、
     `Tags.of("x", …)`；
   - 配置里注册过：`management.metrics.tags.<x>:`；
   - 框架内置：Prometheus / Micrometer 自己就带的（见 `BUILTIN`）；
   - 豁免：写进 `deploy/monitoring/label-waivers.txt`，一行「label 原因」。
2. **硬**：豁免双向校验——豁免的组合再也没被用到时报「豁免过期」；缺理由也报。

用法：
    python3 scripts/check_alert_label_sources.py --root .
    python3 scripts/check_alert_label_sources.py --root . --selftest   # 自测：故意改坏必须报错
"""

import argparse
import glob
import os
import re
import shutil
import sys
import tempfile

RULES_GLOB = "deploy/monitoring/prometheus/rules/*.yml"
GRAFANA_GLOB = "deploy/monitoring/grafana/**/*.json"
ALERTMANAGER = "deploy/monitoring/alertmanager/alertmanager.yml"
WAIVERS = "deploy/monitoring/label-waivers.txt"
JAVA_GLOB = "**/*.java"
YML_GLOB = "**/src/main/resources/application*.yml"

# 框架自带、不需要本仓注册的 label。每一条都要能说清是谁带的，不要为了消红往里塞。
BUILTIN = {
    "alertname",  # Prometheus 每条告警自动带，Alertmanager 也按它分组
    "le",  # Histogram 的桶边界，micrometer 生成
    "quantile",  # Summary 的分位数
    "__name__",  # Prometheus 的指标名本身
    "uri",  # micrometer http_server_requests：Observation 生成的路径模板
    "outcome",  # micrometer http_server_requests：SUCCESS / CLIENT_ERROR / SERVER_ERROR
    "method",  # micrometer http_server_requests
    "exception",  # micrometer http_server_requests
}

GROUPING = re.compile(r"\b(?:by|without)\s*\(([^)]*)\)")
TAG_CALL = re.compile(r"(?:\.tag|\.tags|commonTags|Tags\.of)\(")
STRING_KEY = re.compile(r'"([A-Za-z_][A-Za-z0-9_]*)"')
YML_TAG_KEY = re.compile(r"^\s+([A-Za-z_][A-Za-z0-9_]*)\s*:", re.M)
LINE_OF = re.compile(r"\n")


def rel(path, root):
    return os.path.relpath(path, root).replace(os.sep, "/")


def skip(path):
    return "/target/" in path or "/node_modules/" in path or "/.git/" in path


def read(path):
    with open(path, encoding="utf-8", errors="ignore") as handle:
        return handle.read()


def split_args(text):
    """按顶层逗号切参数。嵌套的括号/方括号里的逗号不算分隔符。"""
    parts, depth, current = [], 0, ""
    for char in text:
        if char in "([":
            depth += 1
        elif char in ")]":
            depth -= 1
        if char == "," and depth == 0:
            parts.append(current)
            current = ""
        else:
            current += char
    parts.append(current)
    return [part.strip() for part in parts]


def java_tag_keys(root):
    """源码里注册过的 label 名：只认成对 key 的偶数位参数是纯字符串字面量的那种。"""
    keys = {}
    for path in glob.glob(os.path.join(root, JAVA_GLOB), recursive=True):
        if skip(path):
            continue
        text = read(path)
        for match in TAG_CALL.finditer(text):
            index, depth = match.end(), 1
            while index < len(text) and depth > 0:
                if text[index] == "(":
                    depth += 1
                elif text[index] == ")":
                    depth -= 1
                index += 1
            args = split_args(text[match.end():index - 1])
            for position in range(0, len(args), 2):
                literal = STRING_KEY.fullmatch(args[position])
                if literal:
                    line = text.count("\n", 0, match.start()) + 1
                    keys.setdefault(literal.group(1), f"{rel(path, root)}:{line}")
    return keys


def yml_tag_keys(root):
    """`management.metrics.tags.<name>:` 形态，值由配置给。

    只认 `metrics.tags` 这一条路径：`alert-service` 的 `application.yml` 里还有个
    `notify.tags.application`（告警通知的标签），按「任意 `tags:` 下面的键」扫会把它当成
    指标标签的来源，于是 `application` 永远「有来源」，门禁等于没开。
    """
    keys = {}
    for path in glob.glob(os.path.join(root, YML_GLOB), recursive=True):
        if skip(path):
            continue
        lines = read(path).splitlines()
        stack = []  # [(缩进, 键)]，只保留当前行的祖先链
        for number, line in enumerate(lines, start=1):
            stripped = line.strip()
            if not stripped or stripped.startswith("#"):
                continue
            indent = len(line) - len(line.lstrip())
            match = re.match(r"\s*([A-Za-z0-9_.\-]+)\s*:\s*(.*)$", line)
            if not match:
                continue
            while stack and stack[-1][0] >= indent:
                stack.pop()
            key, value = match.group(1), match.group(2).strip()
            parent = [name for _, name in stack]
            if value.startswith("#"):
                value = ""
            if not value:
                stack.append((indent, key))
                continue
            if parent[-2:] == ["metrics", "tags"]:
                keys.setdefault(key, f"{rel(path, root)}:{number}")
    return keys


def grouping_labels(root):
    """规则与看板里「按 label 分组/聚合」的用法，带出处行号。"""
    found = []
    for pattern in (RULES_GLOB, GRAFANA_GLOB):
        for path in glob.glob(os.path.join(root, pattern), recursive=True):
            if skip(path):
                continue
            text = read(path)
            for match in GROUPING.finditer(text):
                line = text.count("\n", 0, match.start()) + 1
                for label in match.group(1).split(","):
                    label = label.strip().strip('\\').strip()
                    if label:
                        found.append((label, f"{rel(path, root)}:{line}"))
    return found


def alertmanager_labels(root):
    """Alertmanager 的 group_by 与 inhibit_rules.equal。按行扫，避免为一个列表引一个 YAML 依赖。"""
    path = os.path.join(root, ALERTMANAGER)
    if not os.path.exists(path):
        return []
    found = []
    lines = read(path).splitlines()
    index = 0
    while index < len(lines):
        line = lines[index]
        stripped = line.strip()
        for keyword in ("group_by:", "equal:"):
            if not stripped.startswith(keyword):
                continue
            rest = stripped[len(keyword):].strip()
            if rest.startswith("["):
                body = rest
                while "]" not in body and index + 1 < len(lines):
                    index += 1
                    body += lines[index].strip()
                body = body[1:body.index("]")]
                for label in body.split(","):
                    label = label.strip().strip("\"'")
                    if label:
                        found.append((label, f"{rel(path, root)}:{index + 1}"))
            else:
                # 列表写成多行 YAML：- group_by: 后面紧跟 - alertname 这种
                cursor = index + 1
                while cursor < len(lines) and lines[cursor].strip().startswith("- "):
                    label = lines[cursor].strip()[2:].strip().strip("\"'")
                    if label:
                        found.append((label, f"{rel(path, root)}:{cursor + 1}"))
                    cursor += 1
        index += 1
    return found


def load_waivers(root):
    """豁免文件：一行「label 原因」。空行与 # 开头的行跳过。"""
    path = os.path.join(root, WAIVERS)
    waivers = {}
    if not os.path.exists(path):
        return waivers
    for number, line in enumerate(read(path).splitlines(), start=1):
        stripped = line.strip()
        if not stripped or stripped.startswith("#"):
            continue
        parts = stripped.split(None, 1)
        if len(parts) < 2 or not parts[1].strip():
            waivers.setdefault("__no_reason__", []).append(f"{rel(path, root)}:{number}")
            continue
        waivers[parts[0]] = parts[1].strip()
    return waivers


def run(root):
    problems = []
    sources = {}
    for name, where in java_tag_keys(root).items():
        sources.setdefault(name, where)
    for name, where in yml_tag_keys(root).items():
        sources.setdefault(name, where)

    usages = grouping_labels(root) + alertmanager_labels(root)
    used = {label for label, _ in usages}
    waivers = load_waivers(root)

    for where in waivers.pop("__no_reason__", []):
        problems.append(f"{where} 只写了 label 名，没写为什么允许它没有来源")

    for label, where in usages:
        if label in BUILTIN or label in sources:
            continue
        if label in waivers:
            continue
        problems.append(
            f"{where} 按 {label} 分组/聚合/抑制，但源码与配置里都没有注册过这个 label"
            f"（PromQL 不会报错，只是静默不按它分组）"
        )

    for label in sorted(waivers):
        if label not in used:
            problems.append(f"{rel(os.path.join(root, WAIVERS), root)} 里豁免了 {label}，但现在已经没人用它了，删掉这行")

    print(f"[alert-labels] 分组/抑制用了 {len(usages)} 处、{len(used)} 个 label；"
          f"源码注册 {len(sources)} 个、内置 {len(BUILTIN)} 个、豁免 {len(waivers)} 个；报出 {len(problems)} 条")
    for problem in problems:
        print(f"FAILED: {problem}")
    return 1 if problems else 0


def write(path, text):
    os.makedirs(os.path.dirname(path), exist_ok=True)
    with open(path, "w", encoding="utf-8") as handle:
        handle.write(text)


def case(name, files, expect):
    """建一个最小仓库，跑一遍，比对报出条数。"""
    root = tempfile.mkdtemp(prefix="alert-label-")
    try:
        for relative, text in files.items():
            write(os.path.join(root, relative), text)
        print(f"  -- {name}")
        code = run(root)
        reported = 1 if code else 0
        if reported == expect:
            print(f"     OK（报出 {reported}，期望 {expect}）")
            return True
        print(f"     FAILED（报出 {reported}，期望 {expect}）")
        return False
    finally:
        shutil.rmtree(root, ignore_errors=True)


def rule(expr, labels="severity: warning"):
    return (
        "groups:\n"
        "  - name: demo\n"
        "    rules:\n"
        "      - alert: Demo\n"
        f"        expr: {expr}\n"
        "        for: 5m\n"
        "        labels:\n"
        f"          {labels}\n"
        "        annotations:\n"
        '          summary: "demo"\n'
    )


def alertmanager(group_by="[alertname, application]", equal="[application]"):
    return (
        "route:\n"
        "  receiver: default\n"
        f"  group_by: {group_by}\n"
        "inhibit_rules:\n"
        f"  - source_matchers: ['alertname=\"X\"']\n"
        f"    target_matchers: ['severity=~\"warning\"']\n"
        f"    equal: {equal}\n"
        "receivers:\n"
        "  - name: default\n"
    )


JAVA_WITH_TAG = (
    "package demo;\n"
    "class Demo {\n"
    "    void f(io.micrometer.core.instrument.MeterRegistry registry) {\n"
    '        registry.config().commonTags("application", "order-service");\n'
    "    }\n"
    "}\n"
)


def selftest():
    print("[alert-labels] 自测")
    ok = True

    ok &= case(
        "标签有来源，全绿",
        {
            "deploy/monitoring/prometheus/rules/a.yml": rule("sum by (application) (x) > 0"),
            "deploy/monitoring/alertmanager/alertmanager.yml": alertmanager(),
            "services/demo/src/main/java/demo/Demo.java": JAVA_WITH_TAG,
        },
        0,
    )

    ok &= case(
        "规则按一个没人注册的 label 聚合",
        {
            "deploy/monitoring/prometheus/rules/a.yml": rule("sum by (nonexistent) (x) > 0"),
            "deploy/monitoring/alertmanager/alertmanager.yml": alertmanager("[alertname]", "[]"),
        },
        1,
    )

    ok &= case(
        "Alertmanager 按一个没人注册的 label 抑制",
        {
            "deploy/monitoring/prometheus/rules/a.yml": rule("sum by (application) (x) > 0", "severity: warning"),
            "deploy/monitoring/alertmanager/alertmanager.yml": alertmanager("[alertname]", "[ghost]"),
            "services/demo/src/main/java/demo/Demo.java": JAVA_WITH_TAG,
        },
        1,
    )

    ok &= case(
        "framework 自带 label（alertname / le）放行",
        {
            "deploy/monitoring/prometheus/rules/a.yml": rule("histogram_quantile(0.9, sum by (le) (rate(x_bucket[5m]))) > 0"),
            "deploy/monitoring/alertmanager/alertmanager.yml": alertmanager("[alertname]", "[]"),
        },
        0,
    )

    ok &= case(
        "豁免文件里写了就放行",
        {
            "deploy/monitoring/prometheus/rules/a.yml": rule("sum by (external_thing) (x) > 0"),
            "deploy/monitoring/alertmanager/alertmanager.yml": alertmanager("[alertname]", "[]"),
            "deploy/monitoring/label-waivers.txt": "external_thing 由将来的外部 exporter 带，本仓不产\n",
        },
        0,
    )

    ok &= case(
        "豁免过期（豁免了但没人用）",
        {
            "deploy/monitoring/prometheus/rules/a.yml": rule("sum by (application) (x) > 0"),
            "deploy/monitoring/alertmanager/alertmanager.yml": alertmanager("[alertname]", "[]"),
            "services/demo/src/main/java/demo/Demo.java": JAVA_WITH_TAG,
            "deploy/monitoring/label-waivers.txt": "external_thing 由将来的外部 exporter 带，本仓不产\n",
        },
        1,
    )

    print(f"[alert-labels] 自测{'通过' if ok else '失败'}")
    return 0 if ok else 1


def main():
    parser = argparse.ArgumentParser(description="告警标签来源检查")
    parser.add_argument("--root", default=".", help="仓库根目录")
    parser.add_argument("--selftest", action="store_true", help="自测：故意改坏必须报错")
    args = parser.parse_args()
    if args.selftest:
        return selftest()
    return run(os.path.abspath(args.root))


if __name__ == "__main__":
    sys.exit(main())
