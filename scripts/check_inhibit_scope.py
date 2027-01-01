#!/usr/bin/env python3
"""抑制规则的 target 兜多大，是「一条注释」和「一个 matcher」两处各自表述的同一件事。

`deploy/monitoring/alertmanager/alertmanager.yml` 里那条抑制写的是：

```
# 服务整体 5xx 已经报了，就别再报同一服务的单条下游失败：同源，看一条就够
- source_matchers: ['alertname="AthenaHttpServerErrorRateHigh"']
  target_matchers: ['severity=~"warning|critical"']
  equal: [application]
```

注释说的是「同一服务的单条**下游失败**」，matcher 写的是「**全部** warning/critical」。两边各自
都合法、`amtool check-config` 也过——抑制规则的 matcher 只要能编译，就没人再看它兜多大。

后果是实的：`AthenaHttpServerErrorRateHigh` 是**任意服务**的 5xx 比例告警（`sum by (application)`），
它一响，**该服务名下所有** warning 告警全部被静默——`AthenaStockReconcileFailed`（账不平）、
`AthenaPointExpireStalled`（过期不推进）、`AthenaReleaseSmokeFailed`（发布没通过）都在这张网里。
服务 5xx 的那十分钟，正好是账最可能不平、发布最可能出问题的时候，而这些告警一条都不发。
值班看到的是「只有一个 5xx 告警」，实际有四五个问题同时发生。

换成 `alertname` 维度兜住也不行：`alertname=~".*"` 与「不写 alertname」等价，`alertname=~".+"`
同样兜住全部。所以要判的不是「有没有写 alertname」，而是「写了之后到底选中了几条告警」。

判据：

1. **硬**：每条 `inhibit_rules` 都有非空的 `source_matchers` 与 `target_matchers`。
2. **硬**：`target_matchers` 里必须有一个 `alertname` 维度的正向 matcher（`=` / `=~`）。只按
   `severity` 这类「全体告警共有的维度」兜住，等于把抑制范围交给别人以后怎么标 severity。
3. **硬**：`target_matchers` 的 `alertname` 条件匹配到的告警数必须**小于**告警总数——匹配到全部
   就是 `alertname=~".*"` 换了个写法，与判据 2 的初衷相反。匹配到 0 条同样报（名字写错，
   抑制永远不触发）。
4. **硬**：`source_matchers` 里凡是写了 `alertname` 的，值必须匹配到至少一条真实告警。

明确不做：

- **不判 `equal` 的 label 是否真被两侧携带**：那要做 PromQL 的 label 推导（`sum(` 与 `sum by (x)`
  保留的 label 不同、recording rule 还要递归），收益不抵脆弱度。本仓用一条用例钉住它：
  `athena-gateway-route-timeout.yml` 的 `sum by (application, route)` 就是为了让这条告警能被
  `equal: [application]` 抑制住。
- **不判抑制的「同源」语义对不对**：`AthenaGatewayDownstreamUnavailable` 到底算不算 gateway 自身
  故障，是人的判断；门禁只保证抑制范围是**显式列举**的，不是按 severity 一把兜。
- **不查 `for`/`group_wait` 这类时序**：第 96 件与 `[alert-for-duration]` 管。

用法：
    python3 scripts/check_inhibit_scope.py --root .
    python3 scripts/check_inhibit_scope.py --root . --selftest   # 自测：故意改坏必须报错
"""

import argparse
import glob
import os
import re
import shutil
import sys
import tempfile

AM = os.path.join("deploy", "monitoring", "alertmanager", "alertmanager.yml")
RULES = os.path.join("deploy", "monitoring", "prometheus", "rules")

try:
    import yaml
except ImportError:  # pragma: no cover - 环境问题，直接说清楚
    print("[inhibit-scope] 需要 PyYAML：pip3 install pyyaml")
    sys.exit(2)

# alertmanager 的 matcher：'label=~"regex"' / 'label="value"' / 'label!="value"'
MATCHER = re.compile(r'^\s*([A-Za-z_][A-Za-z0-9_]*)\s*(=~|!~|!=|=)\s*"([^"]*)"\s*$')


def parse_matcher(text):
    """'alertname=~"A.+"' → ('alertname', '=~', 'A.+')；认不出返回 None。"""
    match = MATCHER.match(str(text))
    if not match:
        return None
    return match.group(1), match.group(2), match.group(3)


def load_alerts(root):
    """规则里全部 alertname → 定义它的文件名。"""
    alerts = {}
    for path in sorted(glob.glob(os.path.join(root, RULES, "*.yml"))):
        data = yaml.safe_load(open(path, encoding="utf-8")) or {}
        for group in data.get("groups") or []:
            for rule in group.get("rules") or []:
                if rule.get("alert"):
                    alerts[rule["alert"]] = os.path.basename(path)
    return alerts


def selected(alerts, matchers):
    """正向 alertname matcher 选中的告警名。忽略负向 matcher（!= / !~ 只会缩小范围）。"""
    names = set()
    for text in matchers:
        parsed = parse_matcher(text)
        if not parsed or parsed[0] != "alertname" or parsed[1] in ("!=", "!~"):
            continue
        _, op, value = parsed
        for name in alerts:
            if op == "=" and name == value:
                names.add(name)
            elif op == "=~" and re.fullmatch(value, name):
                names.add(name)
    return names


def run(root):
    path = os.path.join(root, AM)
    if not os.path.exists(path):
        print("[inhibit-scope] 没有 %s，跳过" % AM)
        return 0
    try:
        config = yaml.safe_load(open(path, encoding="utf-8")) or {}
    except Exception as exc:  # noqa: BLE001 - 校验脚本，语法错误要原样报给用户
        print("[inhibit-scope] FAILED alertmanager.yml 解析失败：%s" % exc)
        return 1

    alerts = load_alerts(root)
    if not alerts:
        print("[inhibit-scope] FAILED 一条告警规则都没读到（%s）" % RULES)
        return 1

    errors = []
    rules = config.get("inhibit_rules") or []
    target_names = set()
    source_names = set()
    for index, rule in enumerate(rules, start=1):
        where = "第 %d 条 inhibit_rules" % index
        source = rule.get("source_matchers") or []
        target = rule.get("target_matchers") or []
        if not source:
            errors.append("%s 没有 source_matchers，这条抑制永远不会触发" % where)
        if not target:
            errors.append("%s 没有 target_matchers，这条抑制不抑制任何东西" % where)
        if not source or not target:
            continue

        # 2/3. target 必须按 alertname 显式列举，且不能兜住全部
        hit = selected(alerts, target)
        if not any((parse_matcher(t) or ("",))[0] == "alertname" for t in target):
            errors.append(
                "%s 的 target_matchers 没有 alertname 维度：按 severity 这类全体共有的维度兜住，"
                "等于把抑制范围交给「以后谁标了 severity」——本仓这条当前会吞掉全部 %d 条告警"
                % (where, len(alerts)))
        elif not hit:
            errors.append("%s 的 target_matchers 一条告警都匹配不到（名字写错，抑制永远不触发）" % where)
        elif len(hit) == len(alerts):
            errors.append(
                "%s 的 target_matchers 用 alertname 兜住了全部 %d 条告警，与不写 alertname 等价"
                % (where, len(alerts)))
        target_names |= hit

        # 4. source 的 alertname 必须真实存在
        source_hit = selected(alerts, source)
        if not any((parse_matcher(t) or ("",))[0] == "alertname" for t in source):
            errors.append("%s 的 source_matchers 没有 alertname 维度，说不清是「谁响了才抑制」" % where)
        elif not source_hit:
            errors.append("%s 的 source_matchers 一条告警都匹配不到（名字写错，抑制永远不触发）" % where)
        source_names |= source_hit

    print("[inhibit-scope] 抑制规则 %d 条、target 选中 %d 条、source 命中 %d 条"
          % (len(rules), len(target_names), len(source_names)))
    if errors:
        for item in errors:
            print("[inhibit-scope] FAILED " + item)
        return 1
    print("[inhibit-scope] OK")
    return 0


FIXTURE_RULES = """\
groups:
  - name: fixture
    rules:
      - alert: AthenaHttpServerErrorRateHigh
        expr: sum by (application) (rate(http_server_requests_seconds_count[5m])) > 0.05
        labels: {severity: warning}
      - alert: AthenaGatewayDownstreamUnavailable
        expr: increase(athena_gateway_downstream_failure_total{type="unavailable"}[5m]) > 0
        labels: {severity: critical}
      - alert: AthenaStockReconcileFailed
        expr: increase(athena_stock_reconcile_failed_total[1h]) > 0
        labels: {severity: warning}
"""

FIXTURE_AM = """\
route:
  receiver: athena-default
  group_by: [alertname, application]
inhibit_rules:
  - source_matchers: ['alertname="AthenaHttpServerErrorRateHigh"']
    target_matchers: ['alertname=~"AthenaGateway.+"']
    equal: [application]
receivers:
  - name: athena-default
"""


def write_fixture(root, alertmanager=None, rules=None):
    os.makedirs(os.path.join(root, RULES), exist_ok=True)
    os.makedirs(os.path.dirname(os.path.join(root, AM)), exist_ok=True)
    open(os.path.join(root, AM), "w", encoding="utf-8").write(
        FIXTURE_AM if alertmanager is None else alertmanager)
    open(os.path.join(root, RULES, "fixture.yml"), "w", encoding="utf-8").write(
        FIXTURE_RULES if rules is None else rules)


def case(title, expect, alertmanager=None, rules=None):
    tmp = tempfile.mkdtemp(prefix="inhibit-scope-")
    try:
        write_fixture(tmp, alertmanager, rules)
        import io
        from contextlib import redirect_stdout
        buffer = io.StringIO()
        with redirect_stdout(buffer):
            code = run(tmp)
        text = buffer.getvalue()
        fired = text.count("FAILED")
        if (code != 0) != (expect > 0) or fired != expect:
            print("[inhibit-scope] 自测「%s」→ 期望报 %d 条，实际 %d 条（exit=%d）"
                  % (title, expect, fired, code))
            print(text)
            return False
        print("[inhibit-scope] 自测「%s」→ %d 条，符合预期" % (title, fired))
        return True
    finally:
        shutil.rmtree(tmp, ignore_errors=True)


def selftest():
    ok = True
    ok &= case("target 显式列举 alertname", 0)
    ok &= case("target 只有 severity",
               1, alertmanager=FIXTURE_AM.replace(
                   """target_matchers: ['alertname=~"AthenaGateway.+""']""".replace('""', '"'),
                   """target_matchers: ['severity=~"warning|critical"']"""))
    ok &= case("target 用 .* 兜住全部",
               1, alertmanager=FIXTURE_AM.replace(
                   """['alertname=~"AthenaGateway.+""']""".replace('""', '"'),
                   """['alertname=~".*"']"""))
    ok &= case("target 名字写错",
               1, alertmanager=FIXTURE_AM.replace("AthenaGateway.+", "AthenaGatewayDownstream.?"))
    ok &= case("source 名字写错",
               1, alertmanager=FIXTURE_AM.replace(
                   'alertname="AthenaHttpServerErrorRateHigh"', 'alertname="AthenaHttpServerError"'))
    ok &= case("没有 target_matchers",
               1, alertmanager=FIXTURE_AM.replace(
                   """    target_matchers: ['alertname=~"AthenaGateway.+""']\n""".replace('""', '"'), ""))
    ok &= case("没有 alertmanager.yml",
               0, alertmanager="route:\n  receiver: athena-default\nreceivers:\n  - name: athena-default\n")
    if ok:
        print("[inhibit-scope] 自测通过")
        return 0
    return 1


def main():
    parser = argparse.ArgumentParser(description="抑制规则的 target 兜多大：必须显式列举 alertname")
    parser.add_argument("--root", default=".")
    parser.add_argument("--selftest", action="store_true", help="用临时 fixture 故意改坏，必须报错")
    args = parser.parse_args()
    if args.selftest:
        sys.exit(selftest())
    sys.exit(run(os.path.abspath(args.root)))


if __name__ == "__main__":
    main()
