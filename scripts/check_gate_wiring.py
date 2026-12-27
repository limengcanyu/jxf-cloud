#!/usr/bin/env python3
"""门禁脚本写出来了，两个入口都得真的调用它。

仓库里 `scripts/` 下有一批 `check_*.py`，它们的作用全在「有没有人跑到它」——脚本写对写错，
只要没人调用，和没写过是一样的。而调用它的地方有两处，各自演化：

- 本地 `scripts/verify.sh`：改动者推之前跑的；
- CI `.github/workflows/maven.yml`：唯一会在一台干净机器上重跑的地方。

实测两者的调用集合是不一样的：`verify.sh` 调了全部 19 个，`maven.yml` 只调 15 个——
`check_doc_numbers`（文档里的数字与代码实际数量）、`check_metrics_consistency`（指标名在 Java、
看板、告警规则三处一致）、`check_release_params`（发布脚本收了位置参数却没用）、
`check_release_reads`（发布读口是否按环境筛）这四件，CI 上从来没查过。这四件检查的东西
恰恰都是「本地改完看不出来、只有对着干净仓库才能验证」的一类，却偏偏是本地独占。
于是「CI 全绿」这件事对它们没有任何保证力。

反过来也一样：新增一个门禁时，人容易只接自己习惯的那一处。

判据：

1. 每个 `scripts/check_*.py` 必须在 `scripts/verify.sh` 里被调用——本地漏接，改动者自己不会跑到它；
2. 每个 `scripts/check_*.py` 必须在 `.github/workflows/maven.yml` 里被调用，除非在
   `scripts/ci-skip.txt` 里写明「为什么 CI 上跑不了或不该跑」；
3. 两处出现的 `scripts/check_*.py` 名字必须真实存在——脚本改名、删掉之后留下的引用要清；
4. `scripts/ci-skip.txt` 双向校验：登记的要真实存在、要真的没在 CI 跑（后来接上了就报
   「豁免过期」）、每行必须给理由（只写脚本名等于没表态）。

注释里提到脚本名不算调用（`verify.sh` 的说明文字、`maven.yml` 的注释里都提到过），
所以按行内 `#` 之后的正文剥掉再匹配。

用法：
    python3 scripts/check_gate_wiring.py --root .
    python3 scripts/check_gate_wiring.py --root . --selftest
"""

import argparse
import glob
import os
import re
import sys

VERIFY = os.path.join("scripts", "verify.sh")
WORKFLOW = os.path.join(".github", "workflows", "maven.yml")
SKIP = os.path.join("scripts", "ci-skip.txt")
GATE_GLOB = os.path.join("scripts", "check_*.py")
REF = re.compile(r"scripts/(check_[a-z0-9_]+\.py)")
NAME = re.compile(r"check_[a-z0-9_]+\.py")


def code_part(line):
    """去掉行尾注释。本仓库的 bash 与 yaml 里 `#` 不出现在行内字符串里，够用。"""
    index = line.find("#")
    return line if index < 0 else line[:index]


def gates(root):
    return sorted(os.path.basename(path) for path in glob.glob(os.path.join(root, GATE_GLOB)))


def referenced(path):
    """该文件里被当作脚本调用的 check_*.py 名字（跳过注释）。"""
    names = set()
    if not os.path.exists(path):
        return names
    with open(path, encoding="utf-8", errors="replace") as handle:
        for raw in handle:
            for match in REF.finditer(code_part(raw)):
                names.add(match.group(1))
    return names


def read_skip(path):
    """返回 ({脚本名: 理由}, [格式错误])。"""
    entries = {}
    problems = []
    if not os.path.exists(path):
        return entries, problems
    with open(path, encoding="utf-8", errors="replace") as handle:
        for number, raw in enumerate(handle, 1):
            text = raw.strip()
            if not text or text.startswith("#"):
                continue
            parts = text.split(None, 1)
            name = parts[0]
            if not NAME.fullmatch(name):
                problems.append("{}:{}: `{}` 不是 check_*.py 的脚本名".format(SKIP, number, name))
                continue
            if len(parts) < 2 or not parts[1].strip():
                problems.append("{}:{}: `{}` 没写理由——只写脚本名等于没表态"
                                .format(SKIP, number, name))
                continue
            if name in entries:
                problems.append("{}:{}: `{}` 重复登记".format(SKIP, number, name))
                continue
            entries[name] = parts[1].strip()
    return entries, problems


def check(root):
    errors = []
    files = gates(root)
    if not files:
        errors.append("scripts/ 下没有任何 check_*.py——判据会全部空转")
        return 0, 0, 0, 0, errors
    known = set(files)
    local = referenced(os.path.join(root, VERIFY))
    ci = referenced(os.path.join(root, WORKFLOW))
    skip, problems = read_skip(os.path.join(root, SKIP))
    errors.extend(problems)

    # 判据 1：本地入口
    for name in files:
        if name not in local:
            errors.append("{}: `{}` 没被调用——写在 scripts/ 里，本地谁也不会跑到它"
                          .format(VERIFY, name))

    # 判据 2：CI 入口（或显式写明为什么不接）
    for name in files:
        if name in ci or name in skip:
            continue
        errors.append("{}: `{}` 没被调用，也没登记在 {}——CI 上这一条从来没查过"
                      .format(WORKFLOW, name, SKIP))

    # 判据 3：引用必须落在真实文件上
    for name in sorted(local - known):
        errors.append("{}: 引用了 `{}`，但 scripts/ 下没有这个文件".format(VERIFY, name))
    for name in sorted(ci - known):
        errors.append("{}: 引用了 `{}`，但 scripts/ 下没有这个文件".format(WORKFLOW, name))

    # 判据 4：豁免双向
    for name in sorted(set(skip) - known):
        errors.append("{}: 登记了 `{}`，但 scripts/ 下没有这个文件".format(SKIP, name))
    for name in sorted(set(skip) & ci):
        errors.append("{}: `{}` 已经接进 CI，登记过期——删掉这一行".format(SKIP, name))

    return len(files), len(local), len(ci), len(skip), errors


VERIFY_OK = ('python3 "$ROOT_DIR/scripts/check_a.py" --root "$ROOT_DIR"\n'
             'python3 "$ROOT_DIR/scripts/check_b.py" --root "$ROOT_DIR"\n')

CI_OK = ("      - name: A\n"
         "        run: python3 scripts/check_a.py --root .\n"
         "      - name: B\n"
         "        run: python3 scripts/check_b.py --root .\n")

SKIP_COMMENT = "# 登记的脚本得真实存在，且真的没在 CI 跑\n"

CI_WITHOUT_B = CI_OK.replace("      - name: B\n        run: python3 scripts/check_b.py --root .\n", "")


def selftest():
    import tempfile

    def run(files):
        with tempfile.TemporaryDirectory() as tmp:
            for name, text in files.items():
                path = os.path.join(tmp, name)
                parent = os.path.dirname(path)
                if parent:
                    os.makedirs(parent, exist_ok=True)
                with open(path, "w", encoding="utf-8") as handle:
                    handle.write(text)
            return check(tmp)[4]

    base = {
        "scripts/check_a.py": "",
        "scripts/check_b.py": "",
        VERIFY: VERIFY_OK,
        WORKFLOW: CI_OK,
        SKIP: SKIP_COMMENT,
    }

    def variant(name, text):
        files = dict(base)
        files[name] = text
        return files

    def drop(name):
        return {key: text for key, text in base.items() if key != name}

    cases = [
        ("一致", base, False),
        ("本地漏接", variant(VERIFY, VERIFY_OK.replace(
            'python3 "$ROOT_DIR/scripts/check_b.py" --root "$ROOT_DIR"\n', "")), True),
        ("CI 漏接", variant(WORKFLOW, CI_WITHOUT_B), True),
        ("CI 漏接但登记了", dict(base, **{WORKFLOW: CI_WITHOUT_B,
                                          SKIP: SKIP_COMMENT + "check_b.py CI 上要起 docker，这一步只查 shell 脚本\n"}),
         False),
        ("登记了又接进 CI", variant(SKIP, SKIP_COMMENT + "check_b.py CI 上要起 docker\n"), True),
        ("登记没写理由", variant(SKIP, SKIP_COMMENT + "check_b.py\n"), True),
        ("登记了不存在的脚本", variant(SKIP, SKIP_COMMENT + "check_c.py 不存在\n"), True),
        ("本地引用拼错", variant(VERIFY, VERIFY_OK + 'python3 "$ROOT_DIR/scripts/check_zzz.py"\n'), True),
        ("CI 引用拼错", variant(WORKFLOW, CI_OK + "        run: python3 scripts/check_zzz.py --root .\n"), True),
        ("注释里提到不算调用", variant(VERIFY, VERIFY_OK.replace(
            'python3 "$ROOT_DIR/scripts/check_b.py" --root "$ROOT_DIR"\n',
            '# python3 "$ROOT_DIR/scripts/check_b.py" --root "$ROOT_DIR"\n')), True),
        ("一个门禁都没有", {VERIFY: "", WORKFLOW: "", SKIP: ""}, True),
    ]
    for name, files, should_fail in cases:
        errors = run(files)
        if should_fail and not errors:
            print("[gate-wiring] FAILED 自测：{} 应该报错却放过了".format(name))
            return 1
        if not should_fail and errors:
            print("[gate-wiring] FAILED 自测：{} 不该报错却报了 {}".format(name, errors))
            return 1
    print("[gate-wiring] 自测 OK（一致 / 本地漏接 / CI 漏接 / 登记放行 / 登记过期 / 缺理由 / "
          "登记不存在 / 本地拼错 / CI 拼错 / 注释不算调用 / 零门禁 十一种都判对）")
    return 0


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--root", default=".")
    parser.add_argument("--selftest", action="store_true")
    args = parser.parse_args()

    if args.selftest:
        return selftest()

    counted, local, ci, skip, errors = check(args.root)
    print("[gate-wiring] 门禁脚本 {} 个：{} 调用 {} 个、{} 调用 {} 个、{} 登记 {} 条"
          .format(counted, VERIFY, local, WORKFLOW, ci, SKIP, skip))
    if errors:
        for item in errors:
            print("[gate-wiring] FAILED " + item)
        return 1
    print("[gate-wiring] OK")
    return 0


if __name__ == "__main__":
    sys.exit(main())
