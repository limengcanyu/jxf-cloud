#!/usr/bin/env python3
"""文档里的用例数，要从构建产物里数出来，不能靠人记。

`TESTING.md` 的基线句写着「**1002 条全绿**——common-core 1 / ... / alert 271」，17 个模块
一个不落。这串数字是上一轮构建的读数，每加一条用例就得手工改 17 个位置里的某一个，再改总数：
改漏了没人知道，改错了更糟——读者拿它判断「这次改动有没有真的跑」，而它其实只是上一轮的回忆。
本项目已经踩过一次：文档写 986、CI 实际 1000（那两个模块的用例只跑在 CI）。

判据：

1. 从 `TESTING.md` 的 `**N 条全绿**——a 1 / b 6 / ...` 里读出总数与逐模块数。句子变了就不管
   （不猜意图），只认这一句。
2. 从 `**/target/surefire-reports/*.txt` 里数每个模块的 `Tests run:`，求和。模块名取 artifactId
   去 `athena-` 前缀、去 `-service` 后缀；文档里的短名按「模块名以它结尾」匹配（`idempotent`
   对 `component-idempotent`、`component-redis` 对 `component-redis`），命中必须唯一。
3. 总数与逐模块数都要对得上。
4. 报告不全就跳过：本地 `-m` 单模块、`--k8s-only`、刚 `clean` 过，都只会有 0~几个模块的报告。
   这种情况打印跳过、返回 0——它的结论只在「全量构建之后」才有意义，用不完整的数据判红是假红。

用法：
    python3 scripts/check_test_cases.py --root .
    python3 scripts/check_test_cases.py --root . --selftest
"""

import argparse
import glob
import os
import re
import shutil
import sys
import tempfile

DOC = "TESTING.md"
BASELINE = re.compile(r"\*\*(\d+) 条全绿\*\*——([^；\n]+)")
PAIR = re.compile(r"([a-z][a-z0-9-]*)\s+(\d+)")
REPORT_GLOB = os.path.join("**", "target", "surefire-reports", "*.txt")
SKIP_DIRS = {"node_modules", ".git"}


def module_of(report_path):
    """.../<module>/target/surefire-reports/X.txt → <module>"""
    return os.path.basename(os.path.dirname(os.path.dirname(os.path.dirname(report_path))))


def short_name(module):
    name = module[len("athena-"):] if module.startswith("athena-") else module
    if name.endswith("-service"):
        name = name[: -len("-service")]
    return name


def reported(root):
    counts = {}
    for path in glob.glob(os.path.join(root, REPORT_GLOB), recursive=True):
        if SKIP_DIRS & set(path.split(os.sep)):
            continue
        with open(path, encoding="utf-8", errors="replace") as handle:
            match = re.search(r"Tests run: (\d+)", handle.read())
        if not match:
            continue
        module = module_of(path)
        counts[module] = counts.get(module, 0) + int(match.group(1))
    return counts


def baseline(root):
    path = os.path.join(root, DOC)
    if not os.path.exists(path):
        return None
    with open(path, encoding="utf-8", errors="replace") as handle:
        match = BASELINE.search(handle.read())
    if not match:
        return None
    total = int(match.group(1))
    pairs = [(name, int(number)) for name, number in PAIR.findall(match.group(2))]
    return total, pairs


def check(root):
    doc = baseline(root)
    counts = reported(root)
    if doc is None:
        print("[test-cases] TESTING.md 里没有「N 条全绿——」基线句，跳过")
        return []
    total, pairs = doc
    if len(counts) < len(pairs):
        print("[test-cases] 只找到 {} 个模块的 surefire 报告（文档列了 {} 个），"
              "构建不全，跳过".format(len(counts), len(pairs)))
        return []
    errors = []
    short = {module: short_name(module) for module in counts}
    used = set()
    actual_total = 0
    for name, number in pairs:
        hits = [module for module, alias in short.items() if alias == name or alias.endswith("-" + name)]
        if not hits:
            errors.append("{} 里写着 {} {} 条，但 surefire 报告里没有匹配的模块".format(DOC, name, number))
            continue
        if len(hits) > 1:
            errors.append("{} 指向多个模块（{}），分不清是哪一个".format(name, "、".join(sorted(hits))))
            continue
        module = hits[0]
        used.add(module)
        actual_total += counts[module]
        if counts[module] != number:
            errors.append("{} 写着 {} 条，{} 的 surefire 报告是 {} 条——加删用例后没同步文档".format(
                name, number, module, counts[module]))
    if actual_total != total:
        errors.append("{} 写着合计 {} 条，列出的模块加起来是 {} 条".format(DOC, total, actual_total))
    if counts and set(counts) - used:
        extra = "、".join(sorted(set(counts) - used))
        errors.append("这些模块有用例、但基线句里没有它们：{}".format(extra))
    print("[test-cases] 文档基线 {} 条 / {} 个模块；surefire 报告 {} 个模块、合计 {} 条；报出 {} 条".format(
        total, len(pairs), len(counts), sum(counts.values()), len(errors)))
    return errors


def selftest():
    cases = []

    def case(name, files, expect):
        cases.append((name, files, expect))

    def report(module, count):
        return {"{}/target/surefire-reports/T.txt".format(module): "Tests run: {}, Failures: 0\n".format(count)}

    def baseline_doc(total, pairs):
        return {"TESTING.md": "x、**{} 条全绿**——{}；后面的话\n".format(total, " / ".join(pairs))}

    ok = dict(baseline_doc(8, ["common-core 1", "idempotent 7"]))
    ok.update(report("athena-common-core", 1))
    ok.update(report("athena-component-idempotent", 7))
    case("逐模块与总数都对", ok, 0)

    bad = dict(baseline_doc(9, ["common-core 1", "idempotent 7"]))
    bad.update(report("athena-common-core", 1))
    bad.update(report("athena-component-idempotent", 7))
    case("合计对不上", bad, 1)

    bad2 = dict(baseline_doc(8, ["common-core 1", "idempotent 6"]))
    bad2.update(report("athena-common-core", 1))
    bad2.update(report("athena-component-idempotent", 7))
    case("单模块数与报告不符", bad2, 1)

    partial = dict(baseline_doc(8, ["common-core 1", "idempotent 7"]))
    partial.update(report("athena-common-core", 1))
    case("报告不全时跳过", partial, 0)
    case("没有报告时跳过", baseline_doc(8, ["common-core 1"]), 0)
    case("没有基线句时跳过", {"TESTING.md": "什么都没写\n"}, 0)

    extra = dict(baseline_doc(8, ["common-core 1", "idempotent 7"]))
    extra.update(report("athena-common-core", 1))
    extra.update(report("athena-component-idempotent", 7))
    extra.update(report("athena-stock-service", 3))
    case("报告里有、基线句里没有", extra, 1)

    ambiguous = dict(baseline_doc(4, ["message 2", "common-core 1"]))
    ambiguous.update(report("athena-component-message", 2))
    ambiguous.update(report("athena-component-message-bridge", 2))
    ambiguous.update(report("athena-common-core", 1))
    case("短名指向多个模块", ambiguous, 2)

    failed = 0
    for name, files, expect in cases:
        root = tempfile.mkdtemp(prefix="test-cases-")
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
    print("自测 OK（{} 种都判对）：{}".format(len(cases), "、".join(item[0] for item in cases)))
    return 0


def main():
    parser = argparse.ArgumentParser(description="文档里的用例数要与 surefire 报告一致")
    parser.add_argument("--root", default=".")
    parser.add_argument("--selftest", action="store_true")
    args = parser.parse_args()
    if args.selftest:
        return selftest()
    errors = check(os.path.abspath(args.root))
    if errors:
        for error in errors:
            print("FAILED: " + error)
        return 1
    print("OK")
    return 0


if __name__ == "__main__":
    sys.exit(main())
