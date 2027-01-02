#!/usr/bin/env python3
"""告警通知里的手册链接：分支名是仓库外部的地址空间，仓库里没有一处权威。

每条告警的 `annotations.runbook_url` 是一个**完整 URL**：

    https://github.com/limengcanyu/jxf-cloud/blob/2025.1.x/docs/runbook.md#alert-<小写告警名>

它写死了三件事：仓库（owner/repo）、分支、手册里的锚点。这三件事都在仓库**外面**才成立
（GitHub 上真有这个仓库、真有这条分支、blob 页真能定位到那个锚点），仓库自己无法验证，
所以只能核对「四处写的是同一个值」：

1. 45 条规则的 `annotations.runbook_url`（告警通知正文里直接给出这个链接）；
2. 10 个 promtool 用例文件里 `exp_alerts[].annotations.runbook_url` —— 用例要精确匹配
   annotations，同一份 URL 得再抄一遍（实测 17 处）；
3. `docs/runbook.md` 的 45 个 `<a id="alert-…"></a>` 锚点（链接的落点）；
4. `.github/workflows/maven.yml` 的 `on.push.branches` / `on.pull_request.branches`（决定
   哪条分支上有 CI）与 `README.md` 的 badge `?branch=`。

实测（2026-01-02）：把 62 处 `blob/2025.1.x/` 与 README badge 一起改成 `2025.2.x`（这条
分支在 `git ls-remote --heads origin` 里不存在），promtool 10 个用例文件全部 SUCCESS、
`[metrics]` / `[alert-for]` / `[rule-test-times]` / `[monitoring-images]` /
`[monitoring-mount]` / `[monitoring-wiring]` / `[doc-links]` 七个门禁全部 OK —— 仓库里没有
任何东西会红，而值班点开告警里的链接是 404。反过来「只改规则不改用例」promtool 会红（它守
的是两处一致，不守分支是否存在）：

    exp: runbook_url=".../blob/2025.2.x/...#alert-athenagatewayroutetimeouts"
    got: runbook_url=".../blob/2025.1.x/...#alert-athenagatewayroutetimeouts"

判据：

1. **硬**：每条规则的 `runbook_url` 锚点必须等于 `alert-` + 小写 alertname（复制隔壁那条
   忘改时，值班点进去看到的是另一条告警的处置步骤，比 404 更糟）。
2. **硬**：该锚点必须在 `docs/runbook.md` 里有 `<a id>`；反向——手册里每个 `alert-*` 锚点
   都必须有规则指向它（告警改名后手册留下旧节，下次有人照着它处置）。
3. **硬**：全仓 `github.com/<owner>/<repo>/blob/<branch>/` 必须是同一组 owner/repo/branch
   （62 处，散在 28 个监控文件 + 手册 + 设计文档里）；有 `origin` 远端时 owner/repo 还必须
   等于远端。
4. **硬**：那个 branch 必须出现在 `maven.yml` 的两个触发分支列表里——换开发分支时 CI 不跑
   新分支，推送后没人验证，而本地全绿。
5. **硬**：`on.push.branches` 与 `on.pull_request.branches` 必须是同一个列表（同一份事实抄
   两遍，只改一处时 PR 或 push 静默不跑）。
6. **硬**：README badge 的 `?branch=` 必须等于 blob URL 用的那条（徽章盯的分支和手册链的分支
   必须是同一条，否则徽章绿、而手册链的那条红）。
7. **硬**：promtool 用例里的 `runbook_url` 必须与该 alertname 的规则逐字一致，锚点也对应。

用法：
    python3 scripts/check_runbook_links.py --root .
    python3 scripts/check_runbook_links.py --root . --selftest
"""

import argparse
import glob
import io
import os
import re
import shutil
import subprocess
import sys
import tempfile
from contextlib import redirect_stdout

import yaml

RULES = os.path.join("deploy", "monitoring", "prometheus", "rules", "*.yml")
TESTS = os.path.join("deploy", "monitoring", "prometheus", "tests", "*.yml")
RUNBOOK = os.path.join("docs", "runbook.md")
WORKFLOW = os.path.join(".github", "workflows", "maven.yml")
README = "README.md"
SCAN = ["deploy", "docs", README]
BLOB = re.compile(r"github\.com/([\w.-]+/[\w.-]+)/blob/([^/\s)\"'<>]+)/")
BADGE = re.compile(r"badge\.svg\?branch=([\w.\-/]+)")
ANCHOR = re.compile(r'<a id="(alert-[^"]+)"></a>')


def read(path):
    with open(path, encoding="utf-8", errors="ignore") as handle:
        return handle.read()


def rules(root):
    """→ {alertname: (相对路径, runbook_url)}"""
    found = {}
    for path in sorted(glob.glob(os.path.join(root, RULES))):
        relative = os.path.relpath(path, root)
        document = yaml.safe_load(read(path)) or {}
        for group in document.get("groups") or []:
            for rule in group.get("rules") or []:
                name = rule.get("alert")
                if not name:
                    continue
                url = ((rule.get("annotations") or {}).get("runbook_url") or "")
                found[name] = (relative, url)
    return found


def test_urls(root):
    """→ [(相对路径, alertname, runbook_url)]，用例里抄的那一份。"""
    found = []
    for path in sorted(glob.glob(os.path.join(root, TESTS))):
        relative = os.path.relpath(path, root)
        for case in yaml.safe_load_all(read(path)):
            if not case:
                continue
            for test in case.get("tests") or []:
                for expectation in test.get("alert_rule_test") or []:
                    # 告警名在 alert_rule_test 这一层（promtool 用它挑规则），
                    # exp_labels 里只有额外标签；两处都认
                    expected_name = expectation.get("alertname")
                    for alert in expectation.get("exp_alerts") or []:
                        # 用例里这两个键叫 exp_labels / exp_annotations；
                        # 规则文件里叫 labels / annotations，两种都认
                        labels = alert.get("exp_labels") or alert.get("labels") or {}
                        annotations = alert.get("exp_annotations") or alert.get("annotations") or {}
                        name = expected_name or labels.get("alertname")
                        url = annotations.get("runbook_url") or ""
                        if name and url:
                            found.append((relative, name, url))
    return found


def anchors(root):
    path = os.path.join(root, RUNBOOK)
    if not os.path.exists(path):
        return set()
    return set(ANCHOR.findall(read(path)))


def blob_refs(root):
    """→ [(相对路径, "owner/repo", branch)]"""
    found = []
    for entry in SCAN:
        target = os.path.join(root, entry)
        paths = []
        if os.path.isfile(target):
            paths = [target]
        elif os.path.isdir(target):
            for pattern in ("**/*.md", "**/*.yml", "**/*.yaml"):
                paths += glob.glob(os.path.join(target, pattern), recursive=True)
        for path in sorted(set(paths)):
            text = read(path)
            relative = os.path.relpath(path, root)
            for match in BLOB.finditer(text):
                found.append((relative, match.group(1), match.group(2)))
    return found


def workflow_branches(root):
    """→ (push 列表, pull_request 列表)，缺失时为空列表。"""
    path = os.path.join(root, WORKFLOW)
    if not os.path.exists(path):
        return [], []
    document = yaml.safe_load(read(path)) or {}
    # GitHub Actions 的 key 是 `on`，PyYAML 按 YAML 1.1 会把它解析成布尔 True
    triggers = document.get("on") or document.get(True) or {}
    if not isinstance(triggers, dict):
        return [], []

    def branches_of(name):
        block = triggers.get(name) or {}
        if not isinstance(block, dict):
            return []
        value = block.get("branches") or []
        return [str(item) for item in value]

    return branches_of("push"), branches_of("pull_request")


def badge_branch(root):
    path = os.path.join(root, README)
    if not os.path.exists(path):
        return None
    match = BADGE.search(read(path))
    return match.group(1) if match else None


def origin_repo(root):
    """`origin` 远端 → owner/repo；读不到时 None（沙箱/打包目录里没有 .git）。"""
    try:
        url = subprocess.run(["git", "-C", root, "config", "--get", "remote.origin.url"],
                             capture_output=True, text=True, timeout=10).stdout.strip()
    except (OSError, subprocess.SubprocessError):
        return None
    if not url:
        return None
    match = re.search(r"[:/]([\w.-]+/[\w.-]+?)(?:\.git)?$", url)
    return match.group(1) if match else None


def anchor_of(url):
    return url.rsplit("#", 1)[-1] if "#" in url else ""


def run(root):
    problems = []
    found_rules = rules(root)
    if not found_rules:
        print("[runbook-links] 没读到调度规则（deploy/monitoring/prometheus/rules/*.yml）")
        return 1
    found_anchors = anchors(root)
    if not found_anchors:
        problems.append("docs/runbook.md 里一个 alert-* 锚点都没有 —— 告警里的链接没有落点")

    # 判据 1、2：锚点 ↔ 告警名 ↔ 手册
    pointed = set()
    for name, (relative, url) in sorted(found_rules.items()):
        want = "alert-" + name.lower()
        fragment = anchor_of(url)
        pointed.add(want)
        if fragment != want:
            problems.append(
                "%s 的 %s：runbook_url 锚点是 %r，按告警名应当是 %r —— 复制隔壁那条忘改时，值班"
                "点进去看到的是另一条告警的处置步骤" % (relative, name, fragment, want))
        elif fragment not in found_anchors:
            problems.append(
                "%s 的 %s：锚点 %s 在 docs/runbook.md 里没有（链接能打开，但停在文件顶部）"
                % (relative, name, fragment))
    for orphan in sorted(found_anchors - pointed):
        problems.append(
            "docs/runbook.md 的锚点 %s 没有任何告警指向它 —— 告警改名后留下的旧节，"
            "下次有人照着它处置" % orphan)

    # 判据 3：blob URL 的 owner/repo/branch 必须是一组
    refs = blob_refs(root)
    combos = {}
    for relative, repo, branch in refs:
        combos.setdefault((repo, branch), set()).add(relative)
    for (repo, branch), where in sorted(combos.items()):
        if len(combos) > 1:
            problems.append(
                "%s 里写的是 %s/blob/%s/ —— 全仓 %d 处 blob 链接必须指向同一条分支，否则"
                "其中一半是 404" % ("、".join(sorted(where)[:3]), repo, branch, len(refs)))
    remote = origin_repo(root)
    if remote:
        for repo, branch in sorted(combos):
            if repo != remote:
                problems.append(
                    "blob 链接里的仓库是 %s，而 origin 远端是 %s —— 仓库改名/迁移后 46 条告警"
                    "里的链接一起失效" % (repo, remote))

    # 判据 4、5：分支必须在 CI 触发列表里，两个列表必须相同
    push, pull = workflow_branches(root)
    if not push or not pull:
        problems.append(
            "%s 的 on.push.branches / on.pull_request.branches 读不全 —— 无从判断手册链接指的"
            "分支上到底有没有 CI" % WORKFLOW)
    elif push != pull:
        problems.append(
            "%s 的 push 分支 %s 与 pull_request 分支 %s 不是同一个列表 —— 只改一处时，PR 或"
            " push 会静默不跑" % (WORKFLOW, push, pull))
    used = {branch for (_, branch) in combos}
    for branch in sorted(used):
        if push and branch not in push:
            problems.append(
                "手册链接用的分支 %s 不在 %s 的触发分支 %s 里 —— 换开发分支后 CI 不在新分支上"
                "跑，推送后没人验证" % (branch, WORKFLOW, push))

    # 判据 6：badge 盯的分支与链接指的分支
    badge = badge_branch(root)
    if badge is None:
        problems.append("%s 里没有 build badge（?branch=…）—— 无从核对它盯的是哪条分支" % README)
    elif used and badge not in used:
        problems.append(
            "README badge 盯的是分支 %s，而手册链接指向 %s —— 徽章绿的那条与手册链的那条不是"
            "同一条" % (badge, "、".join(sorted(used))))

    # 判据 7：用例里抄的 URL 必须与规则逐字一致
    copies = test_urls(root)
    for relative, name, url in copies:
        want = "alert-" + name.lower()
        if anchor_of(url) != want:
            problems.append(
                "%s 的用例 %s：runbook_url 锚点是 %r，按告警名应当是 %r"
                % (relative, name, anchor_of(url), want))
            continue
        if name not in found_rules:
            problems.append("%s 的用例写了告警 %s 的 URL，但规则文件里没有这条告警"
                            % (relative, name))
            continue
        expected = found_rules[name][1]
        if url != expected:
            problems.append(
                "%s 的用例 %s：URL 与规则里那份不一致 ——\n  用例 %s\n  规则 %s"
                % (relative, name, url, expected))

    print("[runbook-links] 告警 %d 条、手册锚点 %d 个、blob 链接 %d 处（%d 组 owner/repo/分支）、"
          "用例副本 %d 处、触发分支 push %s / pull_request %s、badge %s，报出 %d 条"
          % (len(found_rules), len(found_anchors), len(refs), len(combos), len(copies),
             push, pull, badge, len(problems)))
    if problems:
        for problem in problems:
            print("FAILED: " + problem)
        return 1
    return 0


FIXTURE_RULES = """\
groups:
  - name: demo
    rules:
      - alert: AthenaFoo
        expr: up == 0
        for: 5m
        labels:
          severity: warning
        annotations:
          summary: "foo 挂了"
          runbook_url: "https://github.com/acme/demo/blob/2025.1.x/docs/runbook.md#alert-athenafoo"
"""

FIXTURE_TESTS = """\
rule_files:
  - ../rules/demo.yml
tests:
  - interval: 1m
    input_series:
      - series: 'up{job="demo"}'
        values: '0x10'
    alert_rule_test:
      - eval_time: 10m
        alertname: AthenaFoo
        exp_alerts:
          - exp_labels:
              severity: warning
            exp_annotations:
              summary: "foo 挂了"
              runbook_url: "https://github.com/acme/demo/blob/2025.1.x/docs/runbook.md#alert-athenafoo"
"""

FIXTURE_RUNBOOK = """\
# 值班手册

### AthenaFoo（foo 挂了） <a id="alert-athenafoo"></a>

先看 foo 的日志。
"""

FIXTURE_WORKFLOW = """\
name: build

on:
  push:
    branches: [main, 2025.1.x]
  pull_request:
    branches: [main, 2025.1.x]

jobs:
  build:
    runs-on: ubuntu-latest
    steps:
      - run: echo ok
"""

FIXTURE_README = """\
# demo

![build](https://github.com/acme/demo/actions/workflows/maven.yml/badge.svg?branch=2025.1.x)
"""

RULES_PATH = os.path.join("deploy", "monitoring", "prometheus", "rules", "demo.yml")
TESTS_PATH = os.path.join("deploy", "monitoring", "prometheus", "tests", "demo.test.yml")


def write_fixture(root, files):
    for relative, content in files.items():
        path = os.path.join(root, relative)
        os.makedirs(os.path.dirname(path) or root, exist_ok=True)
        with open(path, "w", encoding="utf-8") as handle:
            handle.write(content)


def selftest():
    base = {
        RULES_PATH: FIXTURE_RULES,
        TESTS_PATH: FIXTURE_TESTS,
        RUNBOOK: FIXTURE_RUNBOOK,
        WORKFLOW: FIXTURE_WORKFLOW,
        README: FIXTURE_README,
    }

    def variant(**overrides):
        files = dict(base)
        files.update(overrides)
        return files

    cases = [
        ("锚点、分支、badge、用例四处一致", base, 0, "报出 0 条"),
        ("规则锚点与告警名不符",
         variant(**{RULES_PATH: FIXTURE_RULES.replace("#alert-athenafoo", "#alert-athenabar")}),
         1, "按告警名应当是 'alert-athenafoo'"),
        ("规则锚点在手册里没有",
         variant(**{RUNBOOK: FIXTURE_RUNBOOK.replace('alert-athenafoo', 'alert-other')}),
         1, "在 docs/runbook.md 里没有"),
        ("手册里留下孤儿锚点",
         variant(**{RUNBOOK: FIXTURE_RUNBOOK + '\n### 旧告警 <a id="alert-athenaold"></a>\n'}),
         1, "没有任何告警指向它"),
        ("两处 blob 分支不同",
         variant(**{TESTS_PATH: FIXTURE_TESTS.replace("blob/2025.1.x", "blob/2025.2.x")}),
         1, "必须指向同一条分支"),
        ("手册链接的分支不在 CI 触发列表",
         variant(**{RULES_PATH: FIXTURE_RULES.replace("blob/2025.1.x", "blob/2025.2.x"),
                   TESTS_PATH: FIXTURE_TESTS.replace("blob/2025.1.x", "blob/2025.2.x"),
                   README: FIXTURE_README.replace("branch=2025.1.x", "branch=2025.2.x")}),
         1, "不在 .github/workflows/maven.yml 的触发分支"),
        ("push 与 pull_request 列表不同",
         variant(**{WORKFLOW: FIXTURE_WORKFLOW.replace(
             "  pull_request:\n    branches: [main, 2025.1.x]",
             "  pull_request:\n    branches: [main]")}),
         1, "不是同一个列表"),
        ("badge 盯的分支与链接不同",
         variant(**{README: FIXTURE_README.replace("branch=2025.1.x", "branch=main")}),
         1, "徽章绿的那条与手册链的那条不是同一条"),
        ("用例抄错了 URL",
         variant(**{TESTS_PATH: FIXTURE_TESTS.replace("blob/2025.1.x", "blob/2025.1.x")
                    .replace("#alert-athenafoo", "#alert-athenabar")}),
         1, "用例 AthenaFoo：runbook_url 锚点"),
    ]

    failures = 0
    for name, files, expect_code, expect_text in cases:
        root = tempfile.mkdtemp(prefix="runbook-links-")
        try:
            write_fixture(root, files)
            buffer = io.StringIO()
            with redirect_stdout(buffer):
                code = run(root)
            output = buffer.getvalue()
        finally:
            shutil.rmtree(root, ignore_errors=True)
        hit = expect_text in output
        ok = code == expect_code and hit
        print("%s selftest: %s（退出 %d，%s）"
              % ("[OK]" if ok else "[FAIL]", name, code,
                 "命中预期" if hit else "没找到「%s」" % expect_text))
        if not ok:
            failures += 1
            print(output)
            print("期望退出码 %d" % expect_code)

    print("[runbook-links] selftest %d 种，失败 %d 种" % (len(cases), failures))
    return 1 if failures else 0


def main():
    parser = argparse.ArgumentParser(add_help=True)
    parser.add_argument("--root", default=".")
    parser.add_argument("--selftest", action="store_true")
    args = parser.parse_args()
    if args.selftest:
        return selftest()
    return run(args.root)


if __name__ == "__main__":
    sys.exit(main())
