#!/usr/bin/env python3
"""监控资产一致性检查：代码里声明的指标 ↔ 看板查询 ↔ 告警规则 ↔ promtool 测试。

第 55 件只钉住发布指标（`athena.release.*`）这一条线，理由是「全仓扫 `athena.*` 会把
`@ConfigurationProperties(prefix = ...)` 这类属性前缀当成指标，报出一堆假红」。那个理由是真的，
但它限制的是**扫描方式**，不是范围。这一件换一种扫法，把门开到全部 `athena` 指标：

1. **声明点按形态认，不按前缀猜**。指标名在 Java 里只有三种落脚方式——`static final String`
   常量、`Gauge/Counter/Timer/...Builder.builder("...")`、`registry.counter/gauge/timer/summary("...")`。
   只认这三种，属性前缀自然进不来。第 73 件之前，`athena.alert.*` 全是直调形态，一条都没被看过。
2. **Prometheus 会给指标加后缀**。Counter 是 `_total`，Timer 展开成 `_seconds_count` /
   `_seconds_sum` / `_seconds_bucket`。对着名字逐字比会得出「`athena_consumer_duration_seconds_count`
   没声明」这种假红，所以要循环剥后缀再比（剥一次 `_count` 还剩 `_seconds`，得继续剥）。
3. **`expr: |` 是多行块**。原来用 `re.findall(r"expr:\\s*(.+)")` 只抓得到第一行的 `|`，
   于是所有写成多行的 PromQL 从来没被对账过——`athena-kafka-lag.yml`、
   `athena-gateway-downstream.yml` 整份规则都在盲区里。改成 YAML 解析。
4. **annotation 里的表名不是指标**。`athena-outbox-patrol.yml` 的 description 写着「确认
   `athena_outbox_message` 的索引还在」，全文扫会把它当成一个没声明的指标。只取 `expr` 字段。

判据：

1. **硬**：看板 / 告警规则 / promtool 测试的 `expr` 里出现的每个 `athena_*` 指标，剥后缀后必须
   能在 main 源码里找到声明点。找不到就是「规则引用了不存在的东西」——面板静默空白、告警永远不
   触发，而 promtool 测试还会因为样本造不出来一直绿着。
2. **硬（只对 release 线）**：`athena.release.*` 声明了就必须被看板引用，且不能只出现在告警里。
   这条线是发布流程的判据，每条都必须有看板；其余业务指标允许「采了留着看」，只报读数。
3. **豁免**：确实要引用一个不由本仓声明的指标（将来接外部 exporter），写进
   `deploy/monitoring/metric-waivers.txt`，一行「指标名 原因」，双向校验——豁免的组合再也没
   触发过时报「豁免过期」。

用法：
    python3 scripts/check_metrics_consistency.py --root .
    python3 scripts/check_metrics_consistency.py --root . --selftest   # 自测：故意改坏必须报错
"""

import argparse
import glob
import json
import os
import re
import sys
import tempfile

import yaml

# 指标名在 Java 里的三种落脚方式：常量声明、builder、registry 直调
DECLARATION_PATTERNS = (
    re.compile(r'static\s+final\s+String\s+\w+\s*=\s*"(athena\.[A-Za-z0-9._\-]+)"'),
    re.compile(r'(?:Gauge|Counter|Timer|DistributionSummary|LongTaskTimer|FunctionCounter|FunctionTimer)'
               r'\s*\.\s*builder\s*\(\s*"(athena\.[A-Za-z0-9._\-]+)"'),
    re.compile(r'\b\w*[Rr]egistry\s*\.\s*(?:counter|gauge|timer|summary)\s*\(\s*"(athena\.[A-Za-z0-9._\-]+)"'),
)

# Micrometer 的类型决定 Prometheus 名的后缀，剥的时候要循环：`_seconds_count` 得剥两次
PROMETHEUS_SUFFIXES = ("_total", "_seconds", "_count", "_sum", "_bucket", "_max", "_min", "_info", "_created")

# 这条线的指标声明了就必须有看板（第 55 件钉的），其余线只报读数
STRICT_PREFIX = "athena_release_"

DASHBOARD_DIR = os.path.join("deploy", "monitoring", "grafana", "provisioning", "dashboards")
RULES_DIR = os.path.join("deploy", "monitoring", "prometheus", "rules")
TESTS_DIR = os.path.join("deploy", "monitoring", "prometheus", "tests")
WAIVER_PATH = os.path.join("deploy", "monitoring", "metric-waivers.txt")

METRIC_IN_EXPR = re.compile(r"\b(athena_[a-z0-9_]+)\b")


def prometheus_name(declared):
    return declared.replace(".", "_").replace("-", "_")


def prometheus_base(name):
    """剥掉 Prometheus 加的类型后缀，回到声明名。"""
    changed = True
    while changed:
        changed = False
        for suffix in PROMETHEUS_SUFFIXES:
            if name.endswith(suffix) and len(name) > len(suffix):
                name = name[: -len(suffix)]
                changed = True
    return name


def registered_metrics(root):
    """代码里声明的 athena 指标：{Prometheus 名: (点分声明名, {文件})}。"""
    metrics = {}
    for path in glob.glob(os.path.join(root, "**", "*.java"), recursive=True):
        if os.sep + "target" + os.sep in path or os.sep + "test" + os.sep in path:
            continue
        with open(path, encoding="utf-8", errors="replace") as handle:
            text = handle.read()
        for pattern in DECLARATION_PATTERNS:
            for declared in pattern.findall(text):
                name = prometheus_name(declared)
                if name not in metrics:
                    metrics[name] = (declared, set())
                metrics[name][1].add(os.path.basename(path))
    return metrics


def read_waivers(root):
    path = os.path.join(root, WAIVER_PATH)
    waivers = {}
    if not os.path.exists(path):
        return waivers
    with open(path, encoding="utf-8") as handle:
        for line in handle:
            stripped = line.strip()
            if not stripped or stripped.startswith("#"):
                continue
            parts = stripped.split(None, 1)
            waivers[parts[0]] = parts[1] if len(parts) > 1 else ""
    return waivers


def dashboard_exprs(root):
    found = []
    pattern = os.path.join(root, DASHBOARD_DIR, "**", "*.json")
    for path in sorted(glob.glob(pattern, recursive=True)):
        with open(path, encoding="utf-8") as handle:
            dash = json.load(handle)
        for panel in dash.get("panels", []):
            title = panel.get("title") or panel.get("type") or "?"
            for target in panel.get("targets", []):
                found.append(("dashboard", "%s/%s" % (os.path.basename(path), title),
                              target.get("expr") or ""))
    return found


def walk_exprs(node, kind, source, found):
    """YAML 里所有 expr 字段——`expr: |` 的块内容由解析器展开，不会只剩一个竖线。"""
    if isinstance(node, dict):
        expr = node.get("expr")
        if isinstance(expr, str):
            label = node.get("alert") or node.get("record") or "?"
            found.append((kind, "%s/%s" % (source, label), expr))
        for value in node.values():
            walk_exprs(value, kind, source, found)
    elif isinstance(node, list):
        for value in node:
            walk_exprs(value, kind, source, found)


def rule_and_test_exprs(root):
    found = []
    for kind, directory, suffix in (("rule", RULES_DIR, "*.yml"), ("test", TESTS_DIR, "*.test.yml")):
        for path in sorted(glob.glob(os.path.join(root, directory, suffix))):
            with open(path, encoding="utf-8") as handle:
                document = yaml.safe_load(handle)
            walk_exprs(document, kind, os.path.basename(path), found)
    return found


def collect_exprs(root):
    """(来源类型, 来源说明, 查询表达式)。来源类型是 dashboard / rule / test。"""
    return dashboard_exprs(root) + rule_and_test_exprs(root)


def check(root):
    """返回 (统计, 错误列表)。统计用于打印一行摘要。"""
    metrics = registered_metrics(root)
    waivers = read_waivers(root)
    exprs = collect_exprs(root)
    errors = []
    triggered = set()
    referenced = {}

    for kind, where, expr in exprs:
        for name in METRIC_IN_EXPR.findall(expr or ""):
            base = prometheus_base(name)
            if base not in metrics:
                if base in waivers:
                    triggered.add(base)
                    continue
                errors.append("%s: 指标 %s 在代码里没有声明（改名了？面板会静默空白，告警永远不触发）"
                              % (where, name))
                continue
            referenced.setdefault(base, set()).add((kind, where))

    for name, (declared, files) in sorted(metrics.items()):
        if not name.startswith(STRICT_PREFIX):
            continue
        places = referenced.get(name)
        if not places:
            errors.append("指标 %s（%s，声明在 %s）没有被任何看板面板或告警规则引用，采了没人看"
                          % (name, declared, "/".join(sorted(files))))
            continue
        if not any(kind == "dashboard" for kind, _ in places):
            errors.append("指标 %s 只在告警/测试里出现，看板上没有：%s"
                          % (name, ", ".join(sorted(where for _, where in places))))

    for name, reason in sorted(waivers.items()):
        if name not in triggered:
            errors.append("%s: 豁免了 %s（%s），但没有任何查询表达式引用它——豁免过期了，删掉这一行"
                          % (WAIVER_PATH, name, reason or "没有原因"))

    stats = {
        "declared": len(metrics),
        "referenced": len(referenced),
        "unused": len(set(metrics) - set(referenced)),
        "exprs": len(exprs),
        "waivers": len(waivers),
    }
    return stats, errors


def selftest():
    """每种「会让人写出假红」的形态都要有一例，每种真错都要能红。"""
    cases = []

    def case(name, java, dashboards, rules, tests, waivers, expect_error, expect_text=None):
        cases.append((name, java, dashboards, rules, tests, waivers, expect_error, expect_text))

    base_java = (
        'static final String SMOKE = "athena.release.smoke.ok";\n'
        'Gauge.builder("athena.release.finished.timestamp", ref, r -> 1.0).register(registry);\n'
        'registry.counter("athena.alert.event", "status", status).increment();\n'
        'public static final String LAG = "athena.kafka.consumer.lag";\n'
        'public static final String DURATION = "athena.consumer.duration";\n'
    )
    base_dash = [{"title": "smoke", "targets": [
        {"expr": 'max by (service) (athena_release_smoke_ok{job=~"$job"})'},
        {"expr": '(time() - max by (service) (athena_release_finished_timestamp)) < bool 600'},
        {"expr": 'sum by (status) (athena_alert_event_total)'},
        {"expr": "sum by (group) (athena_kafka_consumer_lag)"},
    ]}]
    base_rule = (
        "groups:\n  - name: g\n    rules:\n      - alert: Stalled\n"
        "        expr: |\n"
        "          (sum by (group) (athena_kafka_consumer_lag) > 0)\n"
        "            and on () (athena_kafka_consumer_collect_success == 1)\n"
        "        annotations:\n"
        "          description: \"确认 athena_outbox_message 的索引还在\"\n"
    )
    rule_ok = base_rule.replace(
        "            and on () (athena_kafka_consumer_collect_success == 1)\n", "")
    # collect_success 在下面的 base_java 里没有声明，单独补一条
    java_with_collect = base_java + 'public static final String COLLECT = "athena.kafka.consumer.collect.success";\n'

    case("全对齐", java_with_collect, base_dash, base_rule, None, {}, False)
    case("直调形态也算声明", base_java, base_dash,
         base_rule.replace("athena_kafka_consumer_collect_success == 1", "1 == 1"), None, {}, False)
    case("Timer 的 _seconds_count 不误判", java_with_collect,
         [{"title": "dur", "targets": [
             {"expr": 'histogram_quantile(0.99, rate(athena_consumer_duration_seconds_bucket[5m]))'},
             {"expr": 'sum(rate(athena_consumer_duration_seconds_count[5m]))'},
             {"expr": 'sum(rate(athena_consumer_duration_seconds_sum[5m]))'},
             {"expr": 'max by (service) (athena_release_smoke_ok)'},
             {"expr": 'max by (service) (athena_release_finished_timestamp)'},
             {"expr": 'sum by (status) (athena_alert_event_total)'},
         ]}],
         rule_ok, None, {}, False)
    case("多行 expr 块里的指标也要查", java_with_collect,
         [{"title": "d", "targets": [
             {"expr": 'max by (service) (athena_release_smoke_ok)'},
             {"expr": 'max by (service) (athena_release_finished_timestamp)'},
             {"expr": 'sum by (status) (athena_alert_event_total)'},
         ]}],
         base_rule.replace("athena_kafka_consumer_collect_success", "athena_kafka_consumer_collect_okay"),
         None, {}, True, "athena_kafka_consumer_collect_okay")
    case("description 里的表名不算指标", java_with_collect,
         [{"title": "d", "targets": [
             {"expr": 'max by (service) (athena_release_smoke_ok)'},
             {"expr": 'max by (service) (athena_release_finished_timestamp)'},
             {"expr": 'sum by (status) (athena_alert_event_total)'},
         ]}],
         base_rule, None, {}, False)
    case("拼错指标名", java_with_collect,
         [{"title": "d", "targets": [
             {"expr": 'max by (service) (athena_release_smoke_oks)'},
             {"expr": 'max by (service) (athena_release_finished_timestamp)'},
             {"expr": 'sum by (status) (athena_alert_event_total)'},
         ]}],
         rule_ok, None, {}, True, "athena_release_smoke_oks")
    case("promtool 测试里的 expr 也查", java_with_collect,
         [{"title": "d", "targets": [
             {"expr": 'max by (service) (athena_release_smoke_ok)'},
             {"expr": 'max by (service) (athena_release_finished_timestamp)'},
             {"expr": 'sum by (status) (athena_alert_event_total)'},
         ]}],
         rule_ok,
         "rule_files:\n  - x.yml\npromql_expr_test:\n  - expr: athena_point_expire_runs_total\n",
         {}, True, "athena_point_expire_runs_total")
    case("release 线采了没人看", java_with_collect,
         [{"title": "d", "targets": [{"expr": 'max by (service) (athena_release_smoke_ok)'}]}],
         rule_ok, None, {}, True, "athena_release_finished_timestamp")
    case("release 线只在告警里", java_with_collect,
         [{"title": "d", "targets": [
             {"expr": 'max by (service) (athena_release_finished_timestamp)'},
             {"expr": 'sum by (status) (athena_alert_event_total)'},
         ]}],
         base_rule.replace("sum by (group) (athena_kafka_consumer_lag) > 0", "1 == 1")
                 .replace("      - alert: Stalled\n", "      - alert: SmokeMissing\n        expr: athena_release_smoke_ok == 0\n      - alert: Stalled\n"),
         "rule_files:\n  - x.yml\npromql_expr_test:\n  - expr: athena_kafka_consumer_lag\n", {}, True, "只在告警")
    case("非 release 线采了没人看只报读数", java_with_collect,
         [{"title": "d", "targets": [
             {"expr": 'max by (service) (athena_release_smoke_ok)'},
             {"expr": 'max by (service) (athena_release_finished_timestamp)'},
             {"expr": 'sum by (status) (athena_alert_event_total)'},
         ]}],
         rule_ok, None, {}, False)
    case("外部 exporter 指标要豁免", java_with_collect,
         [{"title": "d", "targets": [
             {"expr": 'max by (service) (athena_release_smoke_ok)'},
             {"expr": 'max by (service) (athena_release_finished_timestamp)'},
             {"expr": 'sum by (status) (athena_alert_event_total)'},
             {"expr": 'athena_external_probe_up'},
         ]}],
         rule_ok, None, {"athena_external_probe_up": "外部 exporter 提供"}, False)
    case("豁免过期", java_with_collect,
         [{"title": "d", "targets": [
             {"expr": 'max by (service) (athena_release_smoke_ok)'},
             {"expr": 'max by (service) (athena_release_finished_timestamp)'},
             {"expr": 'sum by (status) (athena_alert_event_total)'},
         ]}],
         rule_ok, None, {"athena_gone_probe": "已经没有这个 exporter 了"}, True, "豁免过期")

    failed = 0
    for name, java, dashboards, rules, tests, waivers, expect_error, expect_text in cases:
        with tempfile.TemporaryDirectory() as root:
            java_path = os.path.join(root, "module", "Metrics.java")
            os.makedirs(os.path.dirname(java_path))
            with open(java_path, "w", encoding="utf-8") as handle:
                handle.write(java)
            dashboard_dir = os.path.join(root, DASHBOARD_DIR)
            os.makedirs(dashboard_dir)
            with open(os.path.join(dashboard_dir, "athena-runtime.json"), "w", encoding="utf-8") as handle:
                json.dump({"uid": "selftest", "title": "selftest", "panels": dashboards}, handle)
            rules_dir = os.path.join(root, RULES_DIR)
            os.makedirs(rules_dir)
            with open(os.path.join(rules_dir, "athena-demo.yml"), "w", encoding="utf-8") as handle:
                handle.write(rules)
            if tests:
                tests_dir = os.path.join(root, TESTS_DIR)
                os.makedirs(tests_dir)
                with open(os.path.join(tests_dir, "demo.test.yml"), "w", encoding="utf-8") as handle:
                    handle.write(tests)
            if waivers:
                waiver_file = os.path.join(root, WAIVER_PATH)
                os.makedirs(os.path.dirname(waiver_file), exist_ok=True)
                with open(waiver_file, "w", encoding="utf-8") as handle:
                    for metric, reason in waivers.items():
                        handle.write("%s %s\n" % (metric, reason))
            _, errors = check(root)
            if expect_error and not errors:
                print("  [自测失败] %s：该红没红" % name)
                failed += 1
            elif not expect_error and errors:
                print("  [自测失败] %s：不该红却红了——%s" % (name, "；".join(errors)))
                failed += 1
            elif expect_text and not any(expect_text in item for item in errors):
                print("  [自测失败] %s：报错里没提到 %s——%s" % (name, expect_text, "；".join(errors)))
                failed += 1

    if failed:
        print("[metrics] 自测 %d 种里失败 %d 种" % (len(cases), failed))
        return 1
    print("[metrics] 自测 OK（%d 种：声明形态、后缀归一、多行 expr、表名、豁免都判对）" % len(cases))
    return 0


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--root", default=".")
    parser.add_argument("--selftest", action="store_true")
    args = parser.parse_args()

    if args.selftest:
        return selftest()

    stats, errors = check(args.root)
    print("[metrics] %d 个指标声明：被引用 %d 个、未被引用 %d 个、查询语句 %d 条、豁免 %d 条"
          % (stats["declared"], stats["referenced"], stats["unused"], stats["exprs"], stats["waivers"]))
    if errors:
        for item in errors:
            print("[metrics] FAILED " + item)
        return 1
    print("[metrics] OK")
    return 0


if __name__ == "__main__":
    sys.exit(main())
