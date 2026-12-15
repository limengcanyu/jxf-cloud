#!/usr/bin/env python3
"""监控资产一致性检查：代码里注册的指标 ↔ 看板查询 ↔ 告警规则。

只查「发布指标」（`athena.*.release.*` 一行里的 `athena.release.*`）这一条线，原因：
其它 `athena.*` 字符串里混着 `@ConfigurationProperties(prefix = ...)` 这类**属性前缀**，
全局扫描会把它们当成指标，报出一堆假红。发布指标是这条链路上最容易被改名字的东西
（三条 Gauge 分散在面板 28/29 与两条告警里），所以先把它钉住。

三个方向各查一遍：

1. 代码注册了、看板没引用 —— 白采集，没人看的 series。
2. 看板引用了、代码没注册 —— 面板静默空白，且不会触发任何告警。
3. 告警规则引用了、代码没注册 —— 规则永远不触发，等于这条告警不存在。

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

# 指标名的「点分声明」→ Prometheus 的「下划线形式」
SCOPE_PREFIX = "athena.release."

BUILDER_PATTERN = re.compile(
    r'(?:Gauge|Counter|Timer|DistributionSummary|LongTaskTimer|FunctionCounter|FunctionTimer)'
    r'\.builder\(\s*"([A-Za-z0-9._\-]+)"')

DASHBOARD_DIR = os.path.join("deploy", "monitoring", "grafana", "provisioning", "dashboards")
RULES_DIR = os.path.join("deploy", "monitoring", "prometheus", "rules")


def prometheus_name(declared):
    return declared.replace(".", "_").replace("-", "_")


def registered_metrics(root):
    """Java 里通过 *Builder.builder("...") 注册的指标名（点分形式）。"""
    metrics = {}
    for path in glob.glob(os.path.join(root, "**", "*.java"), recursive=True):
        if os.sep + "target" + os.sep in path or os.sep + "test" + os.sep in path:
            continue
        with open(path, encoding="utf-8") as handle:
            text = handle.read()
        for name in BUILDER_PATTERN.findall(text):
            if name.startswith(SCOPE_PREFIX):
                metrics.setdefault(name, set()).add(os.path.basename(path))
    return metrics


def collect_exprs(root):
    """(来源说明, 查询表达式) 列表：看板每个 panel 的 target + 每条告警规则的 expr。"""
    exprs = []
    for path in sorted(glob.glob(os.path.join(root, DASHBOARD_DIR, "**", "*.json"), recursive=True)):
        with open(path, encoding="utf-8") as handle:
            dash = json.load(handle)
        for panel in dash.get("panels", []):
            title = panel.get("title") or panel.get("type") or "?"
            for target in panel.get("targets", []):
                exprs.append(("%s/%s" % (os.path.basename(path), title), target.get("expr", "")))
    for path in sorted(glob.glob(os.path.join(root, RULES_DIR, "*.yml"))):
        with open(path, encoding="utf-8") as handle:
            text = handle.read()
        # 规则文件里每段 - alert: 下的 expr 单独看，报错时能指出是哪条告警
        for block in re.split(r"\n\s*-\s+alert:", text)[1:]:
            alert = block.strip().splitlines()[0].strip().strip('"')
            for expr in re.findall(r"expr:\s*(.+)", block):
                exprs.append(("%s/%s" % (os.path.basename(path), alert), expr))
    return exprs


def check(root):
    """返回 (统计, 错误列表)。统计用于打印一行摘要。"""
    metrics = registered_metrics(root)
    # Prometheus 形式 -> (点分声明, 声明它的文件)
    by_prom = {prometheus_name(name): (name, files) for name, files in metrics.items()}
    registered = set(by_prom)
    scoped_prefix = prometheus_name(SCOPE_PREFIX)  # athena_release_
    errors = []

    exprs = collect_exprs(root)
    referenced = {}  # 指标名 -> 引用它的地方
    for where, expr in exprs:
        for name in re.findall(r"\b(athena_[a-z0-9_]+)\b", expr or ""):
            if not name.startswith(scoped_prefix):
                continue
            base = name
            for suffix in ("_total", "_seconds", "_count"):
                if base.endswith(suffix):
                    base = base[: -len(suffix)]
                    break
            if base not in registered:
                errors.append("%s: 指标 %s 在代码里没有注册（改名了？面板会静默空白）" % (where, name))
            referenced.setdefault(base, set()).add(where)

    for name in sorted(registered):
        if name not in referenced:
            declared, files = by_prom[name]
            errors.append("指标 %s（%s，声明在 %s）没有被任何看板面板或告警规则引用，采了没人看"
                          % (name, declared, "/".join(sorted(files))))
        elif not any("athena-runtime.json" in where for where in referenced[name]):
            errors.append("指标 %s 只在告警规则里出现，看板上没有：%s"
                          % (name, ", ".join(sorted(referenced[name]))))

    stats = {
        "registered": len(registered),
        "referenced": len(referenced),
        "exprs": len(exprs),
    }
    return stats, errors


def selftest():
    """用一份临时目录自测：改坏看板里的指标名必须报错，改回来必须通过。"""
    with tempfile.TemporaryDirectory() as tmp:
        java_dir = os.path.join(tmp, "module")
        os.makedirs(java_dir)
        with open(os.path.join(java_dir, "Metrics.java"), "w", encoding="utf-8") as handle:
            handle.write('Gauge.builder("athena.release.smoke.ok", ref, r -> 1.0).register(registry);\n'
                         'Gauge.builder("athena.release.finished.timestamp", ref, r -> 1.0).register(registry);\n')

        dashboard_dir = os.path.join(tmp, DASHBOARD_DIR)
        os.makedirs(dashboard_dir)
        dashboard = {
            "uid": "selftest",
            "title": "selftest",
            "panels": [{"title": "smoke", "targets": [
                {"expr": 'max by (service) (athena_release_smoke_ok{job=~"$job"})'},
                {"expr": '(time() - max by (service) (athena_release_finished_timestamp)) < bool 600'},
            ]}],
        }
        dashboard_path = os.path.join(dashboard_dir, "athena-runtime.json")

        def write_dashboard(expr_smoke, expr_finished):
            dashboard["panels"][0]["targets"][0]["expr"] = expr_smoke
            dashboard["panels"][0]["targets"][1]["expr"] = expr_finished
            with open(dashboard_path, "w", encoding="utf-8") as handle:
                json.dump(dashboard, handle)

        os.makedirs(os.path.join(tmp, RULES_DIR))

        # 1) 正常：两条都对齐，必须零错误
        write_dashboard('max by (service) (athena_release_smoke_ok{job=~"$job"})',
                        '(time() - max by (service) (athena_release_finished_timestamp)) < bool 600')
        _, errors = check(tmp)
        if errors:
            print("[selftest] FAILED 正常样本不该报错：" + "；".join(errors))
            return 1

        # 2) 看板写成不存在的指标名：必须报「没有注册」
        write_dashboard('max by (service) (athena_release_smoke_oks{job=~"$job"})',
                        '(time() - max by (service) (athena_release_finished_timestamp)) < bool 600')
        _, errors = check(tmp)
        if not any("athena_release_smoke_oks" in item for item in errors):
            print("[selftest] FAILED 拼错的指标名没被拦下")
            return 1

        # 3) 看板漏掉一条已注册指标：必须报「采了没人看」
        write_dashboard('max by (service) (athena_release_smoke_ok{job=~"$job"})', 'up')
        _, errors = check(tmp)
        if not any("athena_release_finished_timestamp" in item and "没有被任何看板" in item for item in errors):
            print("[selftest] FAILED 漏引用的指标没被拦下")
            return 1

    print("[metrics] 自测 OK（拼错名、漏引用都能拦住）")
    return 0


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--root", default=".")
    parser.add_argument("--selftest", action="store_true")
    args = parser.parse_args()

    if args.selftest:
        return selftest()

    stats, errors = check(args.root)
    print("[metrics] 发布指标 %d 条：看板/规则引用 %d 条、查询语句 %d 条"
          % (stats["registered"], stats["referenced"], stats["exprs"]))
    if errors:
        for item in errors:
            print("[metrics] FAILED " + item)
        return 1
    print("[metrics] OK")
    return 0


if __name__ == "__main__":
    sys.exit(main())