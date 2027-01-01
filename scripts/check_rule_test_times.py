#!/usr/bin/env python3
"""promtool 用例的 `eval_time` 与规则的 `for:`，是同一份「等多久才 firing」写在两个文件里。

`deploy/monitoring/prometheus/tests/*.test.yml` 的每条 `alert_rule_test` 都在说「到 eval_time
这一刻，这条告警应该/不应该在 firing」。而规则里的 `for: 30m` 意味着**告警先 PENDING 30 分钟**。
两者各自合法，写在一起也能跑绿，但——

1. **空断言落在 for 之前，恒真**。`exp_alerts: []` + `eval_time: 15m` + `for: 30m`：那一刻告警
   必然还在 PENDING，跟输入数据长什么样毫无关系。把 expr 改成 `vector(1)` 也照样通过。写的人
   以为自己验的是「只失败一次不许报」，实际什么都没验——本仓 `stock-reconcile-failed.test.yml`
   就这样写了一年多：注释说「只过 10 分钟不许报（滚动重启的窗口）」，而同一份数据在 36 分钟时
   确实 firing（实测：把 eval_time 改成 36m 立刻 `exp:[] got:[AthenaStockReconcileFailed]`）。
   规则的真实语义是「1 小时内失败过就报，只是晚 30 分钟」，注释和规则是反的。
2. **空断言挂到写错的 alertname 上，promtool 不报错**。实测：`exp_alerts: []` + 一个规则里根本
   不存在的 `alertname` → `SUCCESS`。promtool 只比对「这一刻 firing 的告警」，名字对不上就等于
   期望空、实际空。改规则名时用编辑器批量替换漏掉测试，测试从此空跑。

判据：

1. **硬**：每条 `alert_rule_test` 的 `alertname` 必须在它 `rule_files` 声明的规则里存在。
2. **硬**：`exp_alerts` 为空且 `eval_time <= for` → 这条断言恒真（除非它有意作为「for 边界」与
   另一条 `eval_time > for` 的非空断言成对出现，但那也不该写成 `<= for`，写 `for` 以内测不到边界）。
3. **硬**：`rule_files` 里的每个路径必须存在。

明确不做：

- **不查 `exp_alerts` 非空且 `eval_time <= for`**：那种 promtool 自己会红（期望 firing 但还在
  PENDING），显式失败，不需要第二道门禁。
- **不查用例是否覆盖了全部 45 条告警**：很多告警是「响了就代表有问题」，值不值得写用例是人的判断。
- **不比对 `exp_annotations` 的文案**：`verify.sh` 的 `[alertmanager]` 已经在查 runbook_url 与手册
  锚点，告警规则的 `for:` 与手册「持续 N」由 `[alert-for-duration]` 管，这里只碰时刻与门槛。
- **不改规则的 `for:`**：本门禁只判测试，规则语义要不要改是另一件事。

用法：
    python3 scripts/check_rule_test_times.py --root .
    python3 scripts/check_rule_test_times.py --root . --selftest   # 自测：故意改坏必须报错
"""

import argparse
import os
import re
import shutil
import sys
import tempfile

RULES = "deploy/monitoring/prometheus/rules"
TESTS = "deploy/monitoring/prometheus/tests"

try:
    import yaml
except ImportError:  # pragma: no cover - 环境问题，直接说清楚
    print("[rule-test-times] 需要 PyYAML：pip3 install pyyaml")
    sys.exit(2)

_UNIT = {"ms": 0.001, "s": 1, "m": 60, "h": 3600, "d": 86400, "w": 604800, "y": 31536000}


def parse_duration(value):
    """Prometheus 的时长：30m / 1h30m / 90s / 0m。认不出返回 None。"""
    if value is None:
        return 0.0
    text = str(value).strip()
    if text == "":
        return 0.0
    if re.fullmatch(r"\d+(?:\.\d+)?", text):  # 纯数字按秒
        return float(text)
    total, pos = 0.0, 0
    for match in re.finditer(r"(\d+(?:\.\d+)?)(ms|s|m|h|d|w|y)", text):
        if match.start() != pos:
            return None
        total += float(match.group(1)) * _UNIT[match.group(2)]
        pos = match.end()
    return total if pos == len(text) and pos > 0 else None


def load_yaml(path):
    with open(path, encoding="utf-8") as handle:
        return yaml.safe_load(handle) or {}


def alerts_of(path):
    """一个规则文件里的 {alert 名: (for 秒, for 原样写法)}。"""
    found = {}
    data = load_yaml(path)
    for group in data.get("groups") or []:
        for rule in group.get("rules") or []:
            if not isinstance(rule, dict) or "alert" not in rule:
                continue
            found[rule["alert"]] = (parse_duration(rule.get("for")), rule.get("for"))
    return found


def collect_alerts(root):
    """全部规则文件里的告警：{名字: (文件, for 秒, 有没有 for)}。"""
    result = {}
    directory = os.path.join(root, RULES)
    for name in sorted(os.listdir(directory)):
        if not name.endswith((".yml", ".yaml")):
            continue
        path = os.path.join(directory, name)
        for alert, (for_seconds, raw) in alerts_of(path).items():
            result[alert] = (path, for_seconds, raw)
    return result


def rule_file_paths(test_path, test_data):
    """用例里 rule_files 声明的规则文件，相对用例文件所在目录展开。"""
    base = os.path.dirname(test_path)
    paths = []
    for item in test_data.get("rule_files") or []:
        paths.append(os.path.normpath(os.path.join(base, str(item))))
    return paths


def run(root):
    errors = []
    tests_dir = os.path.join(root, TESTS)
    if not os.path.isdir(tests_dir):
        return [], {"tests": 0, "asserts": 0, "alerts": 0}

    total_asserts = 0
    total_cases = 0
    for name in sorted(os.listdir(tests_dir)):
        if not name.endswith((".yml", ".yaml")):
            continue
        path = os.path.join(tests_dir, name)
        try:
            data = load_yaml(path)
        except Exception as exc:  # noqa: BLE001 - 校验脚本，语法错误要原样报出来
            errors.append("%s 解析失败：%s" % (name, exc))
            continue

        # 判据 3：rule_files 必须存在，并据此建立 alertname → for 的表
        known = {}
        missing = False
        for rule_path in rule_file_paths(path, data):
            if not os.path.isfile(rule_path):
                errors.append("%s 的 rule_files 指向 %s，文件不存在——这份用例一份规则都没加载"
                              % (name, os.path.relpath(rule_path, root).replace(os.sep, "/")))
                missing = True
                continue
            for alert_name, (for_seconds, raw) in alerts_of(rule_path).items():
                known[alert_name] = (rule_path, for_seconds, raw)
        if missing:
            continue

        for index, case in enumerate(data.get("tests") or [], start=1):
            total_cases += 1
            for assert_index, item in enumerate(case.get("alert_rule_test") or [], start=1):
                total_asserts += 1
                alert = item.get("alertname")
                eval_time = item.get("eval_time")
                where = "%s 第 %d 组用例第 %d 条断言（%s）" % (
                    name, index, assert_index, alert)

                # 判据 1：alertname 必须真的在规则里
                if alert not in known:
                    errors.append(
                        "%s：rule_files 里没有这个告警名。空断言时 promtool 照样 SUCCESS"
                        "（期望空、实际空），这条断言等于没写；改规则名时测试没跟上就是这么静默的"
                        % where)
                    continue

                # 判据 2：空断言 + eval_time 没跨过 for
                expects = item.get("exp_alerts") or []
                if expects:
                    continue  # promtool 自己会红，不重复管
                for_seconds = known[alert][1]
                eval_seconds = parse_duration(eval_time)
                if for_seconds is None or eval_seconds is None:
                    errors.append("%s：认不出 for=%r 或 eval_time=%r 的时长写法"
                                  % (where, known[alert][1] if for_seconds is None else "ok",
                                     eval_time))
                    continue
                if eval_seconds <= for_seconds:
                    errors.append(
                        "%s：exp_alerts 为空、eval_time=%s，而规则的 for: %s——那一刻告警必然还在 "
                        "PENDING，这条空断言跟输入数据无关、恒真，证明不了「不该报」。要测 for 的"
                        "等待期就写成成对的（for 之前空、for 之后非空），要测「不该报」就取 "
                        "eval_time > for"
                        % (where, eval_time, known[alert][2] or "0m"))
    return errors, {"tests": total_cases, "asserts": total_asserts,
                    "alerts": len(collect_alerts(root))}


# ---------------------------------------------------------------- 自测

FIXTURE_RULES = """groups:
  - name: demo
    rules:
      - alert: DemoSlow
        expr: up == 0
        for: 30m
        labels:
          severity: warning
        annotations:
          summary: s
          runbook_url: u
      - alert: DemoInstant
        expr: up == 1
        labels:
          severity: warning
        annotations:
          summary: s
          runbook_url: u
"""


def write_fixture(root, test_body, rule_body=FIXTURE_RULES, extra_test_files=None):
    os.makedirs(os.path.join(root, RULES), exist_ok=True)
    os.makedirs(os.path.join(root, TESTS), exist_ok=True)
    with open(os.path.join(root, RULES, "demo.yml"), "w", encoding="utf-8") as handle:
        handle.write(rule_body)
    with open(os.path.join(root, TESTS, "demo.test.yml"), "w", encoding="utf-8") as handle:
        handle.write(test_body)
    for name, body in (extra_test_files or {}).items():
        with open(os.path.join(root, TESTS, name), "w", encoding="utf-8") as handle:
            handle.write(body)


def case(title, test_body, expected, **kwargs):
    tmp = tempfile.mkdtemp(prefix="rule-test-times-")
    try:
        write_fixture(tmp, test_body, **kwargs)
        errors, stats = run(tmp)
        want = expected
        if len(errors) != want:
            print("[rule-test-times] FAILED 自测「%s」：期望 %d 条，实际 %d 条" % (title, want, len(errors)))
            for line in errors:
                print("    " + line)
            return False
        print("[rule-test-times] 自测「%s」→ %d 条，符合预期" % (title, len(errors)))
        return True
    finally:
        shutil.rmtree(tmp, ignore_errors=True)


def selftest():
    head = """rule_files:
  - ../rules/demo.yml
evaluation_interval: 1m
tests:
  - interval: 1m
    input_series:
      - series: 'up{job="x"}'
        values: '0x60'
    alert_rule_test:
"""
    ok = True
    # 1. 空断言在 for 之后 → 放行
    ok &= case("空断言 eval_time 跨过 for", head + """      - eval_time: 40m
        alertname: DemoSlow
        exp_alerts: []
""", 0)
    # 2. 空断言在 for 之前 → 恒真
    ok &= case("空断言 eval_time 在 for 之前", head + """      - eval_time: 15m
        alertname: DemoSlow
        exp_alerts: []
""", 1)
    # 3. 空断言正好等于 for → 边界仍是 PENDING
    ok &= case("空断言 eval_time 等于 for", head + """      - eval_time: 30m
        alertname: DemoSlow
        exp_alerts: []
""", 1)
    # 4. 非空断言在 for 之前 → 交给 promtool，不重复报
    ok &= case("非空断言 eval_time 在 for 之前不归本门禁", head + """      - eval_time: 10m
        alertname: DemoSlow
        exp_alerts:
          - exp_labels:
              severity: warning
""", 0)
    # 5. 空断言挂到不存在的 alertname → promtool 会绿，必须报
    ok &= case("空断言 alertname 写错", head + """      - eval_time: 40m
        alertname: DemoNoSuch
        exp_alerts: []
""", 1)
    # 6. 没有 for 的告警，空断言任何时候都有意义
    ok &= case("无 for 的告警空断言放行", head + """      - eval_time: 1m
        alertname: DemoInstant
        exp_alerts: []
""", 0)
    # 7. rule_files 指向不存在的文件
    ok &= case("rule_files 缺文件", """rule_files:
  - ../rules/nope.yml
evaluation_interval: 1m
tests:
  - interval: 1m
    input_series:
      - series: 'up{job="x"}'
        values: '0x60'
    alert_rule_test:
      - eval_time: 40m
        alertname: DemoSlow
        exp_alerts: []
""", 1)
    # 8. 多条断言里只挑出恒真的那一条
    ok &= case("多条断言只报恒真的那条", head + """      - eval_time: 40m
        alertname: DemoSlow
        exp_alerts: []
      - eval_time: 12m
        alertname: DemoSlow
        exp_alerts: []
      - eval_time: 50m
        alertname: DemoSlow
        exp_alerts: []
""", 1)
    # 9. 复合时长 1h30m 也要认
    ok &= case("复合时长 eval_time 1h30m 跨过 for", head.replace("eval_time: 1m", "eval_time: 1m") + """      - eval_time: 1h30m
        alertname: DemoSlow
        exp_alerts: []
""", 0)
    if ok:
        print("[rule-test-times] 自测通过")
        return 0
    print("[rule-test-times] 自测未通过")
    return 1


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--root", default=".")
    parser.add_argument("--selftest", action="store_true")
    args = parser.parse_args()
    root = os.path.abspath(args.root)
    if args.selftest:
        return selftest()

    errors, stats = run(root)
    for line in errors:
        print("[rule-test-times] FAILED %s" % line)
    print("[rule-test-times] 用例 %d 组、断言 %d 条、规则里告警 %d 条；报出 %d 条"
          % (stats["tests"], stats["asserts"], stats["alerts"], len(errors)))
    return 1 if errors else 0


if __name__ == "__main__":
    sys.exit(main())
