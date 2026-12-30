#!/usr/bin/env python3
"""`scripts/check_*.py` 的每个门禁都要在 `README.md` 里被认出来。

门禁写了、`verify.sh` 与 CI 都接了、红了会拦构建——但仓库的门面文档里一句不提它。新人接手
时先读 README，某个门禁红了再回去找，找不到只能翻脚本 docstring。文档写了门禁没实现是「假的
承诺」，门禁实现了文档没写是「没人知道它在守什么」，后者更贵：没人理解的红色构建，最常见的
处置是加豁免或绕开。

判据一条：每个 `check_*.py` 的文件名都要在 `README.md` 里出现至少一次。只认「出现」——
文案长短、写得准不准没法判，能判的是读者搜不搜得到这个名字。只认 `check_*.py`：
`verify.sh`、`smoke.sh`、`lib` 下的东西不是「一个门禁一条判据」的形状。

反方向（README 提到、脚本不存在）不在这里做：`check_doc_links.py` 管路径打不开，
`[gate-wiring]` 管脚本没被两个入口调用。

用法：
    python3 scripts/check_gate_docs.py --root .
    python3 scripts/check_gate_docs.py --root . --selftest
"""

import argparse
import glob
import os
import shutil
import sys
import tempfile

SCRIPTS_DIR = "scripts"
README = "README.md"
PATTERN = "check_*.py"


def gate_scripts(root):
    return sorted(os.path.basename(path) for path in glob.glob(os.path.join(root, SCRIPTS_DIR, PATTERN)))


def check(root):
    scripts = gate_scripts(root)
    readme = os.path.join(root, README)
    if not os.path.exists(readme):
        if not scripts:
            print("[gate-docs] 没有门禁脚本，也没有 README")
            return []
        return ["{}: 不存在——{} 个门禁脚本没有任何一处给读者解释它们管什么".format(README, len(scripts))]
    text = open(readme, encoding="utf-8", errors="replace").read()
    missing = [name for name in scripts if name not in text]
    errors = ["{}: 门禁 {} 没在这里出现过——它会在验证与 CI 里拦人，"
              "但读 README 的人不知道它管什么；补一段说明".format(README, name) for name in missing]
    print("[gate-docs] 门禁脚本 {} 个，README 里认得出 {} 个，缺 {} 个".format(
        len(scripts), len(scripts) - len(missing), len(missing)))
    return errors


def selftest():
    cases = []

    def case(name, files, expect):
        cases.append((name, files, expect))

    case("全都写了", {"README.md": "跑 `scripts/check_a.py`\n", "scripts/check_a.py": ""}, 0)
    case("漏一个要报", {"README.md": "跑 `scripts/check_a.py`\n", "scripts/check_a.py": "",
                        "scripts/check_b.py": ""}, 1)
    case("README 不存在要报", {"scripts/check_a.py": ""}, 1)
    case("非门禁脚本不要求", {"README.md": "跑 `scripts/check_a.py`\n", "scripts/check_a.py": "",
                              "scripts/verify.sh": "", "scripts/smoke.sh": ""}, 0)
    # 同目录下不带 check_ 前缀的 .py（工具、lib）也不要求——判据只对「门禁」成立
    case("同目录的非门禁 py 不要求", {"README.md": "跑 `scripts/check_a.py`\n", "scripts/check_a.py": "",
                                      "scripts/hotfix.py": ""}, 0)
    case("出现多次不算错", {"README.md": "`check_a.py` … 又说一次 `check_a.py`\n",
                            "scripts/check_a.py": ""}, 0)
    case("没有门禁脚本时放行", {"README.md": "什么都没有\n"}, 0)

    failed = 0
    for name, files, expect in cases:
        root = tempfile.mkdtemp(prefix="gate-docs-")
        try:
            for rel, body in files.items():
                full = os.path.join(root, rel)
                os.makedirs(os.path.dirname(full) or root, exist_ok=True)
                with open(full, "w", encoding="utf-8") as handle:
                    handle.write(body)
            got = len(check(root))
            if got != expect:
                print("  [自测失败] {}：期望 {} 条，实际 {} 条".format(name, expect, got))
                failed += 1
        finally:
            shutil.rmtree(root, ignore_errors=True)
    if failed:
        print("自测 {} 种里失败 {} 种".format(len(cases), failed))
        return 1
    print("自测 OK（{} 种都判对）".format("、".join(item[0] for item in cases)))
    return 0


def main():
    parser = argparse.ArgumentParser(description="每个门禁都要在 README 里被认出来")
    parser.add_argument("--root", default=".")
    parser.add_argument("--selftest", action="store_true")
    args = parser.parse_args()
    if args.selftest:
        return selftest()
    root = os.path.abspath(args.root)
    errors = check(root)
    if errors:
        for error in errors:
            print("FAILED: " + error)
        return 1
    print("OK")
    return 0


if __name__ == "__main__":
    sys.exit(main())
