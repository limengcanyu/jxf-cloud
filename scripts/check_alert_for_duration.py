#!/usr/bin/env python3
"""告警的 `for:` 与值班手册正文里写的「持续 N」，是同一份事实写在两个文件里。

`deploy/monitoring/prometheus/rules/*.yml` 里写 `for: 10m`，`docs/runbook.md` 的对应
章节里写「`PENDING` 超过 1000 条持续 10 分钟」。两者各自合法，改一处不报错：

1. **调了 `for:`、没改正文**。「告警太吵」最常见的处理就是把 `for: 10m` 拉到 `30m`，
   改的是一个 yaml 字符串，`git diff` 里看不出手册有事。失真后告警响起来时问题已经
   持续 30 分钟，手册还写着 10 分钟——值班按「刚抖了一下」的紧急度，处理一件已经
   持续半小时的事。
2. **反方向更险**：`30m` 缩到 `5m` 而手册还写「持续 30 分钟」。值班看见告警，以为
   「这是挂了半小时的老问题」，实际是刚出现 5 分钟的新故障；或者看见一条「要持续
   30 分钟才响」的告警还没响，以为还有 25 分钟缓冲，其实 5 分钟后就会响。

这里只查这一件事。同一个文件里另外两根线（`runbook_url` 锚点、`<a id>` 与章节名）
已经有人管，不重复实现：

- `verify.sh` 的 `[runbook]` 判据 5：每条告警小节必须有 `<a id="alert-<小写告警名>">`；
- `verify.sh` 的 `[alertmanager]` 判据 3：每条规则的 `runbook_url` 必须精确等于
  `<BASE>#alert-<小写告警名>`，且该锚点在手册里存在。

判据（单向）：章节正文里写的「持续 N 秒/分钟/小时」，必须有一个等于该告警的 `for:`。
没写持续时间不报错——现有 45 条告警里 28 条没写，很多是「响了就代表有问题、等多久
不影响判断」，强制补写不是这件要解决的问题。

口径细节：一个章节里可能有多处「持续 N」（例如「1 小时内失败 > 0，持续 30 分钟」——
`[1h]` 是查询窗口、`30m` 才是 `for`），所以取「**任一等于 `for:` 即通过**」，
一处都不等于才报错，报错时把规则里真实的 `for:` 打出来。只认「持续」+ 数字 + 时间
单位这个句式，`持续触发`、`持续不降` 这类不带数字的不参与。

章节按 `Athena` 前缀识别（`### 6.1 可直接复制的命令` 这类跳过）；章节名在规则里
找不到时跳过——「有没有这个告警」是 `[runbook]` 判据 1 管的事。

用法：
    python3 scripts/check_alert_for_duration.py --root .
    python3 scripts/check_alert_for_duration.py --root . --selftest
"""

import argparse
import glob
import os
import re
import sys

import yaml

RULES_DIR = os.path.join("deploy", "monitoring", "prometheus", "rules")
RUNBOOK = os.path.join("docs", "runbook.md")

SECTION = re.compile(r"^###\s+", re.M)
ALERT_HEADING = re.compile(r"^(Athena[A-Za-z0-9_]+)")
# 「持续 10 分钟」「持续 6 小时」「持续 1 天」
DURATION = re.compile(r"持续\s*(\d+)\s*(秒|分钟|分|小时|天)")
# for: 10m / 30s / 6h / 1d
FOR_VALUE = re.compile(r"^(\d+)([smhd])$")

UNIT = {"秒": 1, "s": 1, "分钟": 60, "分": 60, "m": 60,
        "小时": 3600, "h": 3600, "天": 86400, "d": 86400}

# 供报错时把秒数说成人话，从大到小
HUMAN = [(86400, "天"), (3600, "小时"), (60, "分钟"), (1, "秒")]


def human(seconds):
    if seconds is None:
        return "（未设置）"
    if seconds == 0:
        return "0s（立即触发）"
    for size, unit in HUMAN:
        if seconds >= size and seconds % size == 0:
            return "{} {}".format(seconds // size, unit)
    return "{} 秒".format(seconds)


def for_seconds(rule):
    """把 `for: 15m` 换成秒；没写 for 时按 Prometheus 的默认 0s 处理。"""
    raw = rule.get("for")
    if raw is None:
        return 0
    match = FOR_VALUE.match(str(raw).strip())
    if not match:
        return None
    return int(match.group(1)) * UNIT[match.group(2)]


def load_alerts(root):
    """规则目录里的告警：name -> (文件名, for 秒)。"""
    alerts = {}
    base = os.path.join(root, RULES_DIR)
    for path in sorted(glob.glob(os.path.join(base, "*.yml"))):
        with open(path, encoding="utf-8", errors="replace") as handle:
            for doc in yaml.safe_load_all(handle):
                if not isinstance(doc, dict):
                    continue
                for group in doc.get("groups") or []:
                    for rule in group.get("rules") or []:
                        name = rule.get("alert")
                        if name:
                            alerts[name] = (os.path.basename(path), for_seconds(rule))
    return alerts


def load_sections(root):
    """手册里以 Athena 开头的三级章节：name -> (行号, 正文)。"""
    path = os.path.join(root, RUNBOOK)
    if not os.path.isfile(path):
        return None
    text = open(path, encoding="utf-8", errors="replace").read()
    heads = list(SECTION.finditer(text))
    sections = {}
    for index, match in enumerate(heads):
        start = match.end()
        end = heads[index + 1].start() if index + 1 < len(heads) else len(text)
        first, _, body = text[start:end].partition("\n")
        name = ALERT_HEADING.match(first.strip())
        if not name:
            continue
        sections[name.group(1)] = (text.count("\n", 0, match.start()) + 1, body)
    return sections


def check(root):
    alerts = load_alerts(root)
    sections = load_sections(root)
    if sections is None:
        return alerts, {}, {}, ["找不到 {}——判据无从校验".format(RUNBOOK)]

    errors = []
    described = {}
    for name, (line, body) in sorted(sections.items()):
        written = {(int(num) * UNIT[unit]) for num, unit in DURATION.findall(body)}
        if not written:
            continue
        described[name] = written
        if name not in alerts:
            # 「手册里有、规则里没有」由 [runbook] 判据 1 报，这里不重复
            continue
        where, seconds = alerts[name]
        if seconds not in written:
            errors.append("{}:{} 的章节 {} 正文写的是持续 {}，规则 {} 里 for: 是 {}"
                          "——调了 for: 没同步手册".format(
                              RUNBOOK, line, name,
                              " / ".join(sorted(human(value) for value in written)),
                              where, human(seconds)))
    return alerts, sections, described, errors


def sample(runbook_for="10 分钟", rule_for="10m", with_duration=True,
           heading="AthenaDemoAlert", extra_section=False, rule_has_alert=True):
    duration = "持续 {}。".format(runbook_for) if with_duration else "响了就代表有问题。"
    runbook = (
        "# 值班手册\n\n"
        "## 5 告警处置\n\n"
        "### {}（演示告警） <a id=\"alert-{}\"></a>\n\n"
        "- **含义**：指标 > 0 {} \n".format(heading, heading.lower(), duration)
    )
    if extra_section:
        runbook += "\n### 6.1 可直接复制的命令\n\n- 这一段不是告警章节，持续 99 分钟也不该被校验\n"
    if not rule_has_alert:
        rule = "groups:\n  - name: demo\n    rules:\n      - record: demo:rate\n        expr: rate(demo[5m])\n"
    else:
        rule = (
            "groups:\n"
            "  - name: demo\n"
            "    rules:\n"
            "      - alert: {}\n"
            "        expr: demo_metric > 0\n"
            "        for: {}\n".format(heading, rule_for)
        )
    return runbook, rule


def selftest():
    import tempfile
    cases = [
        ("一致", dict(), False),
        ("for 改长、正文没改", dict(rule_for="30m"), True),
        ("for 改短、正文没改", dict(runbook_for="30 分钟", rule_for="5m"), True),
        ("正文没写持续时间要放行", dict(with_duration=False), False),
        ("章节里多处「持续 N」有一处对就放行",
         dict(runbook_for="10 分钟（1 小时内失败 > 0，持续 30 分钟）"), False),
        ("多处「持续 N」一处都不对要报",
         dict(runbook_for="1 小时内失败 > 0，持续 30 分钟", rule_for="10m"), True),
        ("非 Athena 标题跳过", dict(extra_section=True), False),
        ("章节在规则里不存在要跳过（由 [runbook] 判据 1 管）",
         dict(heading="AthenaGoneAlert"), False),
        ("单位换算：6 小时 vs 6h", dict(runbook_for="6 小时", rule_for="6h"), False),
        ("单位换算：1 天 vs 24h", dict(runbook_for="1 天", rule_for="24h"), False),
    ]
    for name, kwargs, should_fail in cases:
        with tempfile.TemporaryDirectory() as tmp:
            os.makedirs(os.path.join(tmp, RULES_DIR))
            os.makedirs(os.path.join(tmp, "docs"))
            runbook, rule = sample(**kwargs)
            with open(os.path.join(tmp, RUNBOOK), "w", encoding="utf-8") as handle:
                handle.write(runbook)
            with open(os.path.join(tmp, RULES_DIR, "demo.yml"), "w", encoding="utf-8") as handle:
                handle.write(rule)
            _, _, _, errors = check(tmp)
        if should_fail and not errors:
            print("[alert-for] FAILED 自测：{} 该报错却没报".format(name))
            return 1
        if not should_fail and errors:
            print("[alert-for] FAILED 自测：{} 不该报错却报了 {}".format(name, errors))
            return 1
    print("[alert-for] 自测 OK（一致 / for 改长 / for 改短 / 没写持续时间放行 / "
          "多处持续 N 一处对即放行 / 多处都不对要报 / 非 Athena 标题跳过 / "
          "章节不在规则里跳过 / 6 小时与 6h 等价 / 1 天与 24h 等价 十种都判对）")
    return 0


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--root", default=".")
    parser.add_argument("--selftest", action="store_true")
    args = parser.parse_args()

    if args.selftest:
        return selftest()

    alerts, sections, described, errors = check(args.root)
    print("[alert-for] 告警 {} 条、手册章节 {} 个，其中 {} 个写了「持续 N」".format(
        len(alerts), len(sections), len(described)))
    if errors:
        for item in errors:
            print("[alert-for] FAILED " + item)
        return 1
    print("[alert-for] OK")
    return 0


if __name__ == "__main__":
    sys.exit(main())
