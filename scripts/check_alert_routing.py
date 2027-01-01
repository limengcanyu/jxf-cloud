#!/usr/bin/env python3
"""值班手册里写的告警节奏，和 `alertmanager.yml` 里的数值，是同一份事实。

第 8 节那段是值班真正会照着做的东西：

```
分组按 `alertname + application`，`critical` 走另一条路由（10s 后发、每小时重提），
warning 是 30s 后发、每 4 小时重提。
```

它描述的是 `alertmanager.yml` 的 `group_by` / `group_wait` / `repeat_interval`。两边各自都对，
改一处不报错：把 warning 的 `repeat_interval` 从 `4h` 调到 `12h`（「太吵了」最常见的处理），
手册还写着「每 4 小时重提」——值班看见一条响了两小时的告警，以为「再过两小时还会再提一次」，
实际要等十小时。反方向更险：手册写 4 小时、实际 12 小时，人会以为「没再提就是已经恢复了」。

第 9 节的静默上限同理：手册写「默认 30 分钟、最长 4 小时」，`silence.sh` 里是
`MAX_SECONDS=14400` 和 `duration="30m"`。上限被调小之后手册还写 4 小时，值班会以为静默还在，
实际早就到期、告警已经发出去了。

判据：

1. **硬**：手册「分组按 `…`」里列的维度，必须与 `route.group_by` 一致（顺序不管）。
2. **硬**：`route.group_wait` / `route.repeat_interval`（warning 那条），手册里必须写出对应文本
   （「30s 后发」「每 4 小时重提」）；critical 子路由的对应值同样要写、要一致。
3. **硬**：手册里「`repeat_interval`（warning 4h、critical 1h）」那句的两个值，必须与配置一致。
4. **硬**：`silence.sh` 的 `MAX_SECONDS` 与默认时长，必须与手册「默认 30 分钟、最长 4 小时」一致。

写法认多套：`4h` / `4 小时` / `四小时`、`1h` / `每小时`、`30m` / `30 分钟` 都算。认不出就报「手册里
没写这一项」，而不是静默跳过——这样删掉那句话也会红。

明确不做：

- **不解析手册的散文**：只认第 8/9 节那几句固定句式，其余描述不碰。
- **不查 `group_interval`**：手册没写这一项，硬加会逼出一句谁都不读的话。
- **不改 `alertmanager.yml`**：本门禁只判手册与脚本，调值是另一件事。
- **不查 `inhibit_rules`**：抑制的语义由用例与本仓的 `[alertmanager]` 管，这里只管数字。

用法：
    python3 scripts/check_alert_routing.py --root .
    python3 scripts/check_alert_routing.py --root . --selftest   # 自测：故意改坏必须报错
"""

import argparse
import os
import re
import shutil
import sys
import tempfile

ALERTMANAGER = "deploy/monitoring/alertmanager/alertmanager.yml"
RUNBOOK = "docs/runbook.md"
SILENCE = "scripts/silence.sh"

try:
    import yaml
except ImportError:  # pragma: no cover - 环境问题，直接说清楚
    print("[alert-routing] 需要 PyYAML：pip3 install pyyaml")
    sys.exit(2)

_UNIT = {"ms": 0.001, "s": 1, "m": 60, "h": 3600, "d": 86400, "w": 604800, "y": 31536000}
_CN = {1: "一", 2: "两", 3: "三", 4: "四", 5: "五", 6: "六", 7: "七", 8: "八", 9: "九", 10: "十"}


def parse_duration(value):
    if value is None:
        return 0
    text = str(value).strip()
    if re.fullmatch(r"\d+(?:\.\d+)?", text):
        return int(float(text))
    total, pos = 0.0, 0
    for match in re.finditer(r"(\d+(?:\.\d+)?)(ms|s|m|h|d|w|y)", text):
        if match.start() != pos:
            return None
        total += float(match.group(1)) * _UNIT[match.group(2)]
        pos = match.end()
    return int(total) if pos == len(text) and pos > 0 else None


def texts(seconds, kind):
    """一个秒数在手册里可能怎么写。kind: wait（X 后发）/ repeat（每 X 重提）/ max（最长 X）。"""
    if seconds is None:
        return set()
    if seconds % 3600 == 0:
        hours = seconds // 3600
        options = ["%dh" % hours, "%d 小时" % hours, "%d小时" % hours]
        if hours == 1:
            options += ["每小时", "每 1 小时", "每1小时", "1 小时", "一小时"]
            if kind == "max":
                options += ["1 小时", "一小时"]
        if hours in _CN:  # 「四小时」这种连写也常见
            options.append("%s小时" % _CN[hours])
        return set(options)
    if seconds % 60 == 0:
        minutes = seconds // 60
        return {"%dm" % minutes, "%d 分钟" % minutes, "%d分钟" % minutes}
    return {"%ds" % seconds, "%d 秒" % seconds, "%d秒" % seconds}


def route_of(config):
    """(warning 的 group_wait/repeat_interval, critical 子路由的值, 子路由有没有显式覆盖)。"""
    route = config.get("route") or {}
    base_wait = parse_duration(route.get("group_wait"))
    base_repeat = parse_duration(route.get("repeat_interval"))
    for sub in route.get("routes") or []:
        matchers = [str(item) for item in sub.get("matchers") or []]
        if any("severity" in item and "critical" in item for item in matchers):
            return (base_wait, base_repeat,
                    parse_duration(sub.get("group_wait")),
                    parse_duration(sub.get("repeat_interval")))
    return base_wait, base_repeat, None, None


def run(root):
    errors = []
    config = yaml.safe_load(open(os.path.join(root, ALERTMANAGER), encoding="utf-8")) or {}
    runbook = open(os.path.join(root, RUNBOOK), encoding="utf-8").read()
    silence = open(os.path.join(root, SILENCE), encoding="utf-8").read()

    # 判据 1：group_by
    group_by = [str(item) for item in (config.get("route") or {}).get("group_by") or []]
    matched = re.search(r"分组按\s*`([^`]+)`", runbook)
    if not matched:
        errors.append("%s 里找不到「分组按 `…`」那句——分组维度写在配置里，手册没写就等于没记" % RUNBOOK)
    else:
        written = [part.strip() for part in re.split(r"[+,、]", matched.group(1)) if part.strip()]
        if sorted(written) != sorted(group_by):
            errors.append("%s 写「分组按 %s」，而 alertmanager.yml 的 route.group_by 是 %s"
                          % (RUNBOOK, " + ".join(written), group_by))

    # 判据 2：warning 与 critical 的 group_wait / repeat_interval
    base_wait, base_repeat, crit_wait, crit_repeat = route_of(config)
    for label, wait, repeat in (("warning", base_wait, base_repeat),
                                ("critical", crit_wait, crit_repeat)):
        if wait is None and repeat is None:
            errors.append("alertmanager.yml 里没有 severity=critical 的子路由，手册写的「critical 走"
                          "另一条路由」在配置里不存在")
            continue
        if wait is not None:
            options = texts(wait, "wait")
            if not any(("%s 后发" % item) in runbook or ("%s后发" % item) in runbook
                       for item in options):
                errors.append("alertmanager.yml 的 %s group_wait=%d 秒，手册里没有「X 后发」这句"
                              "（X 认这些写法：%s）"
                              % (label, wait, "、".join(sorted(options))))
        if repeat is not None:
            options = texts(repeat, "repeat")
            if not any(("%s重提" % item) in runbook or ("%s 重提" % item) in runbook
                       for item in options):
                errors.append("alertmanager.yml 的 %s repeat_interval=%d 秒，手册里没有「每 X 重提」"
                              "这句（X 认这些写法：%s）"
                              % (label, repeat, "、".join(sorted(options))))

    # 判据 3：手册自己那处 repeat_interval（warning X、critical Y）
    line = None
    for candidate in runbook.splitlines():
        if "repeat_interval" in candidate and "warning" in candidate:
            line = candidate
            break
    if line is None:
        errors.append("%s 里没有「`repeat_interval`（warning …、critical …）」那句" % RUNBOOK)
    else:
        pairs = dict(re.findall(r"(warning|critical)\s+(\d+[smhdw])", line))
        if "warning" in pairs:
            written = parse_duration(pairs["warning"])
            if written != base_repeat:
                errors.append("%s 写 repeat_interval 的 warning=%s，而 alertmanager.yml 是 %s"
                              % (RUNBOOK, pairs["warning"],
                                 "没有这个值" if base_repeat is None else "%d 秒" % base_repeat))
        else:
            errors.append("%s 的 repeat_interval 那句没写 warning 的值" % RUNBOOK)
        if "critical" in pairs:
            written = parse_duration(pairs["critical"])
            if written != crit_repeat:
                errors.append("%s 写 repeat_interval 的 critical=%s，而 alertmanager.yml 是 %s"
                              % (RUNBOOK, pairs["critical"],
                                 "没有这个值" if crit_repeat is None else "%d 秒" % crit_repeat))
        else:
            errors.append("%s 的 repeat_interval 那句没写 critical 的值" % RUNBOOK)

    # 判据 4：静默上限与默认时长
    max_match = re.search(r"^MAX_SECONDS=(\d+)", silence, re.M)
    default_match = re.search(r'^\s*duration="([^"]+)"', silence, re.M)
    if not max_match:
        errors.append("scripts/silence.sh 里找不到 MAX_SECONDS，手册的「最长 N」没有实现可对账")
    else:
        max_seconds = int(max_match.group(1))
        options = texts(max_seconds, "max")
        if not any(("最长 %s" % item) in runbook or ("最长%s" % item) in runbook for item in options):
            errors.append("scripts/silence.sh 的 MAX_SECONDS=%d，手册里没有「最长 %s」这句"
                          % (max_seconds, sorted(options)[0]))
    if not default_match:
        errors.append("scripts/silence.sh 里找不到默认 duration，手册的「默认 N」没有实现可对账")
    else:
        default_seconds = parse_duration(default_match.group(1))
        options = texts(default_seconds, "max")
        if not any(("默认 %s" % item) in runbook or ("默认%s" % item) in runbook for item in options):
            errors.append("scripts/silence.sh 的默认时长是 %s（%d 秒），手册里没有「默认 %s」这句"
                          % (default_match.group(1), default_seconds, sorted(options)[0]))

    stats = {
        "group_by": group_by,
        "warning": (base_wait, base_repeat),
        "critical": (crit_wait, crit_repeat),
        "max_seconds": int(max_match.group(1)) if max_match else None,
    }
    return errors, stats


# ---------------------------------------------------------------- 自测

FIXTURE_AM = """route:
  receiver: athena-default
  group_by: [alertname, application]
  group_wait: 30s
  group_interval: 5m
  repeat_interval: 4h
  routes:
    - matchers: ['severity="critical"']
      receiver: athena-critical
      group_wait: 10s
      repeat_interval: 1h
receivers:
  - name: athena-default
  - name: athena-critical
"""

FIXTURE_RUNBOOK = """# 手册

分组按 `alertname + application`，`critical` 走另一条路由（10s 后发、每小时重提），
warning 是 30s 后发、每 4 小时重提。

不需要补历史数据：Alertmanager 会按 `repeat_interval`（warning 4h、critical 1h）重投仍在响的告警。

## 静默

- **默认 30 分钟、最长 4 小时**：超过要显式 `--force`。
"""

FIXTURE_SILENCE = """#!/usr/bin/env sh
MAX_SECONDS=14400

start() {
  duration="30m"
}
"""


def write_fixture(root, runbook=FIXTURE_RUNBOOK, alertmanager=FIXTURE_AM, silence=FIXTURE_SILENCE):
    for rel_path, body in ((ALERTMANAGER, alertmanager), (RUNBOOK, runbook), (SILENCE, silence)):
        path = os.path.join(root, rel_path)
        os.makedirs(os.path.dirname(path), exist_ok=True)
        with open(path, "w", encoding="utf-8") as handle:
            handle.write(body)


def case(title, expected, **kwargs):
    tmp = tempfile.mkdtemp(prefix="alert-routing-")
    try:
        write_fixture(tmp, **kwargs)
        errors, _ = run(tmp)
        if len(errors) != expected:
            print("[alert-routing] FAILED 自测「%s」：期望 %d 条，实际 %d 条"
                  % (title, expected, len(errors)))
            for line in errors:
                print("    " + line)
            return False
        print("[alert-routing] 自测「%s」→ %d 条，符合预期" % (title, len(errors)))
        return True
    finally:
        shutil.rmtree(tmp, ignore_errors=True)


def selftest():
    ok = True
    # 1. 全对 → 0
    ok &= case("全对", 0)
    # 2. warning 的 repeat_interval 从 4h 调到 12h，手册没改 → 2 条（「每 4 小时重提」+ 手册那句 4h）
    ok &= case("warning repeat 调到 12h",
               2, alertmanager=FIXTURE_AM.replace("  repeat_interval: 4h", "  repeat_interval: 12h"))
    # 3. critical 的 group_wait 从 10s 调到 20s → 1 条（「10s 后发」）
    ok &= case("critical group_wait 调到 20s", 1,
               alertmanager=FIXTURE_AM.replace("      group_wait: 10s", "      group_wait: 20s"))
    # 4. 分组维度少了 application → 1 条
    ok &= case("group_by 少了 application", 1,
               alertmanager=FIXTURE_AM.replace("group_by: [alertname, application]", "group_by: [alertname]"))
    # 5. 手册那句「分组按」被删 → 1 条
    ok &= case("手册删掉分组那句", 1,
               runbook=FIXTURE_RUNBOOK.replace("分组按 `alertname + application`，", ""))
    # 6. silence 上限从 4h 收到 1h → 1 条
    ok &= case("静默上限收到 1h", 1, silence=FIXTURE_SILENCE.replace("MAX_SECONDS=14400", "MAX_SECONDS=3600"))
    # 7. silence 默认从 30m 调到 1h → 1 条
    ok &= case("静默默认调到 1h", 1, silence=FIXTURE_SILENCE.replace('duration="30m"', 'duration="1h"'))
    # 8. critical 子路由被删 → 2 条（子路由不存在 + 手册那句 critical=1h 没处对账）
    ok &= case("critical 子路由被删", 2,
               alertmanager=FIXTURE_AM.replace("""  routes:
    - matchers: ['severity="critical"']
      receiver: athena-critical
      group_wait: 10s
      repeat_interval: 1h
""", ""))
    # 9. 手册用「四小时」这种写法也要认
    ok &= case("中文数字写法也认", 0,
               runbook=FIXTURE_RUNBOOK.replace("每 4 小时重提", "每四小时重提")
                                       .replace("最长 4 小时", "最长四小时"))
    if ok:
        print("[alert-routing] 自测通过")
        return 0
    print("[alert-routing] 自测未通过")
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
        print("[alert-routing] FAILED %s" % line)
    print("[alert-routing] 分组 %s、warning %s/%s、critical %s/%s、静默上限 %s 秒；报出 %d 条"
          % (stats["group_by"],
             stats["warning"][0], stats["warning"][1],
             stats["critical"][0], stats["critical"][1],
             stats["max_seconds"], len(errors)))
    return 1 if errors else 0


if __name__ == "__main__":
    sys.exit(main())
