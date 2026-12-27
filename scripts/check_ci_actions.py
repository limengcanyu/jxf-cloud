#!/usr/bin/env python3
"""CI 里用的 action 版本必须在审查过的清单里，且两处一致。

`.github/workflows/maven.yml` 里 `actions/checkout@v4` 与 `actions/setup-java@v4` 从引入那天
起就没动过，而这两个 action 早已分别发到 v7 与 v6：v5 起换成 node 24 运行时（要 runner
≥ 2.327.1）、v6 起 checkout 把凭据落进单独文件、setup-java 整体迁到 ESM 并把 Maven cache
key 接上 `.mvn/extensions.xml`。版本号只写在 yml 里一处，仓库里没有任何东西看着它——
写回 v4 不会红，随手写个 `@main` 也不会红，而 CI 是唯一替人验证「能跑」的地方。

所以把「审查过的版本」单独落一份事实（`scripts/ci-actions.txt`），yml 里每一处 `uses:`
都要在两个维度上跟它对齐。判据：

1. workflow 里出现的每个 action 必须登记在 `scripts/ci-actions.txt`——没审过的不许用；
2. yml 里的主版本必须等于清单里的主版本（清单 v7、yml 写 v4 就是漂移）；
3. ref 必须是 `vN` 或 `vN.M.P`：分支名、`latest`、`HEAD`、无 ref、`${{ }}` 表达式一律不许，
   它们今天指向什么、明天指向什么是上游说了算；
4. 清单里的每一条都必须真被用到：删掉一段 CI 之后留下的条目是另一半腐坏——清单说我们在用
   v7，yml 里根本没有它；
5. 清单每条的核对日期必须能解析、且不超过 365 天——不联网的静态门禁看不到上游发了新版，
   只能要求「一年内有人去上游看过一眼」。

`./xxx` 是仓库内的本地 action，不受本门禁约束（它跟着本仓库的提交走）；`docker://` 不在
这个模型里，真要用时扩展清单格式。

用法：
    python3 scripts/check_ci_actions.py --root .
    python3 scripts/check_ci_actions.py --root . --selftest
"""

import argparse
import datetime
import glob
import os
import re
import sys

WORKFLOW_DIRS = (os.path.join(".github", "workflows"),)
LIST_PATH = os.path.join("scripts", "ci-actions.txt")
STALE_DAYS = 365
# `- uses: actions/checkout@v7` / `uses: "actions/setup-java@v6"` / `uses: org/repo/sub@v1`
USES = re.compile(r"^\s*(?:-\s*)?uses:\s*(.+?)\s*$")
REF = re.compile(r"^v(\d+)(?:\.\d+\.\d+)?$")
DATE = re.compile(r"^\d{4}-\d{2}-\d{2}$")


def read_list(root):
    """返回 ({action: (major, checked, note)}, errors)。"""
    path = os.path.join(root, LIST_PATH)
    if not os.path.exists(path):
        return {}, ["{}: 清单不存在——CI 用到的 action 没有审查过的版本".format(LIST_PATH)]
    entries = {}
    errors = []
    with open(path, encoding="utf-8") as handle:
        for number, line in enumerate(handle, 1):
            text = line.split("#", 1)[0].strip()
            if not text:
                continue
            parts = text.split()
            if len(parts) < 3:
                errors.append("{}:{}: 每行要写 `<action> <主版本> <核对日期> [备注]`，实际是 `{}`"
                              .format(LIST_PATH, number, line.strip()))
                continue
            name, major, checked = parts[0], parts[1], parts[2]
            if not REF.match(major):
                errors.append("{}:{}: 主版本 `{}` 不是 vN 形式".format(LIST_PATH, number, major))
                continue
            if "/" not in name:
                errors.append("{}:{}: `{}` 不是 owner/repo 形式".format(LIST_PATH, number, name))
                continue
            if not DATE.match(checked):
                errors.append("{}:{}: 核对日期 `{}` 不是 YYYY-MM-DD".format(LIST_PATH, number, checked))
                continue
            if name in entries:
                errors.append("{}:{}: `{}` 登记了两次".format(LIST_PATH, number, name))
                continue
            entries[name] = ("v" + REF.match(major).group(1), checked, " ".join(parts[3:]))
    return entries, errors


def workflows(root):
    found = []
    for directory in WORKFLOW_DIRS:
        for pattern in ("*.yml", "*.yaml"):
            found.extend(sorted(glob.glob(os.path.join(root, directory, pattern))))
    return found


def uses_of(path):
    """从 workflow 里挖出 (行号, 原文) 的 uses 列表。"""
    out = []
    with open(path, encoding="utf-8") as handle:
        for number, line in enumerate(handle, 1):
            match = USES.match(line)
            if not match:
                continue
            value = match.group(1).strip().strip("\"'").strip()
            out.append((number, value))
    return out


def check(root, today=None):
    today = today or datetime.date.today()
    entries, errors = read_list(root)
    files = workflows(root)
    if not files:
        errors.append("没找到任何 workflow（{}）——判据会全部空转".format(WORKFLOW_DIRS[0]))
        return 0, [], errors

    used = {}
    count = 0
    for path in files:
        rel = os.path.relpath(path, root)
        for number, value in uses_of(path):
            count += 1
            where = "{}:{}".format(rel, number)
            if value.startswith("./"):
                continue
            if value.startswith("docker://"):
                errors.append("{}: `{}` 是 docker 引用，不在本门禁模型里".format(where, value))
                continue
            if "${{" in value:
                errors.append("{}: `{}` 用了表达式，静态拿不到版本".format(where, value))
                continue
            if "@" not in value:
                errors.append("{}: `{}` 没写 @版本——落到上游默认分支，今天和明天跑的不是同一份"
                              .format(where, value))
                continue
            name, ref = value.rsplit("@", 1)
            match = REF.match(ref)
            if not match:
                errors.append("{}: `{}` 的 ref `{}` 不是 vN / vN.M.P——分支名与 latest 不可复现"
                              .format(where, name, ref))
                continue
            major = "v" + match.group(1)
            if name not in entries:
                errors.append("{}: `{}` 没登记在 {}——先审一遍它的 release notes，再写进清单"
                              .format(where, name, LIST_PATH))
                continue
            # 只要名字在 yml 里出现过就算「被用到」：版本对不对是另一条判据，不然一次漂移会
            # 顺带报「清单里有残留」，真正的原因被埋在后半句里。
            used.setdefault(name, []).append("{}@{}".format(name, ref))
            want = entries[name][0]
            if major != want:
                errors.append("{}: `{}@{}` 与清单里审过的 `{}` 不一致——升了就两处一起改"
                              .format(where, name, ref, want))
                continue

    for name in sorted(entries):
        if name not in used:
            errors.append("{}: 登记了 `{}` 但没有任何 workflow 用它——删掉它，或者把用它的那段加回来"
                          .format(LIST_PATH, name))
    for name, (major, checked, _) in sorted(entries.items()):
        day = datetime.date(*[int(x) for x in checked.split("-")])
        age = (today - day).days
        if age < 0:
            errors.append("{}: `{}` 的核对日期 {} 在未来".format(LIST_PATH, name, checked))
        elif age > STALE_DAYS:
            errors.append("{}: `{}` 上次核对是 {}（{} 天前）——去上游看一眼有没有新主版本"
                          .format(LIST_PATH, name, checked, age))
    return count, sorted(sum(used.values(), [])), errors


LIST_OK = """# action 主版本 核对日期
actions/checkout v7 2026-12-27
actions/setup-java v6 2026-12-27
"""

WF_OK = """jobs:
  verify:
    steps:
      - uses: actions/checkout@v7
      - uses: actions/setup-java@v6
        with:
          java-version: '25'
"""


def selftest():
    import tempfile

    today = datetime.date(2026, 12, 27)

    def run(wf, listing=LIST_OK, extra=None, use_today=today):
        with tempfile.TemporaryDirectory() as tmp:
            path = os.path.join(tmp, ".github", "workflows")
            os.makedirs(path, exist_ok=True)
            for name, text in (wf or {}).items():
                with open(os.path.join(path, name), "w", encoding="utf-8") as handle:
                    handle.write(text)
            if listing is not None:
                os.makedirs(os.path.join(tmp, "scripts"), exist_ok=True)
                with open(os.path.join(tmp, LIST_PATH), "w", encoding="utf-8") as handle:
                    handle.write(listing)
            for name, text in (extra or {}).items():
                with open(os.path.join(tmp, name), "w", encoding="utf-8") as handle:
                    handle.write(text)
            return check(tmp, today=use_today)[2]

    cases = [
        ("一致", {"maven.yml": WF_OK}, False),
        ("清单 v7、yml 写 v4", {"maven.yml": WF_OK.replace("@v7", "@v4")}, True),
        ("主版本差大版本", {"maven.yml": WF_OK.replace("@v6", "@v5")}, True),
        ("用了没登记的 action", {"maven.yml": WF_OK + "      - uses: actions/cache@v6\n"}, True),
        ("ref 是 main", {"maven.yml": WF_OK.replace("@v7", "@main")}, True),
        ("没有 ref", {"maven.yml": WF_OK.replace("@v7", "")}, True),
        ("完整版本号", {"maven.yml": WF_OK.replace("@v7", "@v7.0.1")}, False),
        ("本地 action", {"maven.yml": WF_OK + "      - uses: ./.github/actions/local\n"}, False),
        ("docker 引用", {"maven.yml": WF_OK + "      - uses: docker://alpine:3\n"}, True),
        ("清单有残留条目", {"maven.yml": WF_OK.replace("      - uses: actions/setup-java@v6\n"
                                                     "        with:\n"
                                                     "          java-version: '25'\n", "")}, True),
        ("清单日期过期", {"maven.yml": WF_OK},
         True, LIST_OK.replace("2026-12-27", "2024-01-01")),
        ("清单缺失", {"maven.yml": WF_OK}, True, None),
        ("没有 workflow", {}, True),
    ]
    for case in cases:
        name = case[0]
        wf = case[1]
        should_fail = case[2]
        listing = case[3] if len(case) > 3 else LIST_OK
        errors = run(wf, listing)
        if should_fail and not errors:
            print("[ci-actions] FAILED 自测：{} 应该报错却放过了".format(name))
            return 1
        if not should_fail and errors:
            print("[ci-actions] FAILED 自测：{} 不该报错却报了 {}".format(name, errors))
            return 1
    print("[ci-actions] 自测 OK（一致 / yml 落后 / 版本差大版本 / 没登记 / main / 无 ref / "
          "完整版本号 / 本地 action / docker 引用 / 清单残留 / 日期过期 / 清单缺失 / "
          "没有 workflow 十三种都判对）")
    return 0


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--root", default=".")
    parser.add_argument("--selftest", action="store_true")
    args = parser.parse_args()

    if args.selftest:
        return selftest()

    count, used, errors = check(args.root)
    print("[ci-actions] {} 处 uses：{}".format(count, "、".join(used) if used else "（无）"))
    if errors:
        for item in errors:
            print("[ci-actions] FAILED " + item)
        return 1
    print("[ci-actions] OK")
    return 0


if __name__ == "__main__":
    sys.exit(main())
