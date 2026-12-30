#!/usr/bin/env python3
"""文档里点名的测试类，必须真的在仓库里。否则读者照着跑 `-Dtest=XxxTest` 只会拿到
"No tests were executed"，而文档还在说「这件事由 XxxTest 保证」。

设计文档的「验证计划」段写下的是**当时**的打算，落地时类名常常变了：拆成两个、抽成 IntegrationTest、
并进相邻的类。计划那一段是历史记录、没人回头改，于是文档里躺着一批不存在的类名。本轮盘查
`docs/`（含 `TESTING.md`）里 130 多个测试类名，**9 个在仓库里找不到**：

* 7 个是本仓改了名——`AlertNotifyPropertiesTest` 的能力并进了 `AlertWebhookNotifierTest`、
  `AlertReceiptNotifyTest` 落在 `AlertNotifyIntegrationTest`、`StockLedgerSchemaTest` 的断言
  其实在 `StockLedgerIntegrationTest` 里；
* 2 个是别的仓库的类，写在「同一台机器上还有谁在跑测试」那类说明里，本仓没有也不该有。

判据：

1. 文档里出现的每个测试类名（`XxxTest` / `XxxTests`）都要能在 `src/test/java` 下找到同名 `.java`。
2. 例外写进 `docs/test-class-waivers.txt`（一行「类名 理由」），双向校验——豁免的组合再也没
   出现过时报「豁免过期」，没有理由也报。
3. 不认注解（`@SpringBootTest`）与命令行参数（`-DskipTests`）：前一个字符是 `@` 或 `-` 的不算类名。

不做反方向（文档不必列出全部测试类），也不校验文档里描述的行为真的在那个类里断言——那要靠人读。

用法：
    python3 scripts/check_test_class_names.py --root .
    python3 scripts/check_test_class_names.py --root . --selftest
"""

import argparse
import glob
import os
import re
import shutil
import sys
import tempfile

DOC_ROOTS = ["docs", "README.md", "TESTING.md"]
WAIVERS = os.path.join("docs", "test-class-waivers.txt")
TEST_GLOB = os.path.join("**", "src", "test", "java", "**", "*.java")
TOKEN = re.compile(r"(?<![-@\w])([A-Z][A-Za-z0-9]*Tests?)\b")
# 「抽成 IntegrationTest」这种写法指的是构词后缀，不是某个类。这几个词单独出现时不算类名。
SUFFIXES = {"Test", "Tests", "IntegrationTest"}
SKIP_DIRS = {"target", ".git", "node_modules", ".idea", "build"}


def doc_files(root):
    found = []
    for entry in DOC_ROOTS:
        full = os.path.join(root, entry)
        if os.path.isdir(full):
            for path in glob.glob(os.path.join(full, "**", "*.md"), recursive=True):
                if not SKIP_DIRS & set(path.split(os.sep)):
                    found.append(path)
        elif os.path.exists(full):
            found.append(full)
    return sorted(found)


def test_classes(root):
    return {os.path.basename(path)[:-5] for path in glob.glob(os.path.join(root, TEST_GLOB), recursive=True)
            if not SKIP_DIRS & set(path.split(os.sep))}


def waivers(root):
    path = os.path.join(root, WAIVERS)
    allowed = {}
    if not os.path.exists(path):
        return allowed
    with open(path, encoding="utf-8") as handle:
        for line in handle:
            line = line.strip()
            if not line or line.startswith("#"):
                continue
            parts = line.split(None, 1)
            allowed[parts[0]] = parts[1].strip() if len(parts) > 1 else ""
    return allowed


def check(root):
    classes = test_classes(root)
    allowed = waivers(root)
    errors = []
    seen = {}
    hits = 0
    for path in doc_files(root):
        text = open(path, encoding="utf-8", errors="replace").read()
        rel = os.path.relpath(path, root)
        for match in TOKEN.finditer(text):
            name = match.group(1)
            if name in SUFFIXES:
                continue
            if name in classes:
                hits += 1
                continue
            seen.setdefault(name, []).append(rel)
    for name, places in sorted(seen.items()):
        if name not in allowed:
            errors.append("{} 里点名了测试类 {}，但 src/test/java 下没有这个类——照着跑只会是"
                          "「No tests were executed」".format("、".join(sorted(set(places))), name))
    for name, reason in sorted(allowed.items()):
        if not reason:
            errors.append("{}: 豁免 {} 没写理由——为什么它不该被检查".format(WAIVERS, name))
        elif name not in seen:
            errors.append("{}: 豁免 {} 已经没用了（{}）——文档里不再提到它，删掉这一行".format(
                WAIVERS, name, reason))
    misses = sum(len(places) for places in seen.values())
    waived = [name for name in seen if name in allowed]
    print("[test-classes] 文档提到测试类 {} 处、{} 处在仓库里、{} 处找不到（分布在 {} 个名字上，其中 {} 个走了豁免）、报出 {} 条".format(
        hits + misses, hits, misses, len(seen), len(waived), len(errors)))
    return errors


def selftest():
    ok_test = "package x;\nclass StockLedgerIntegrationTest {}\n"
    cases = []

    def case(name, files, expect):
        cases.append((name, files, expect))

    doc_ok = {"docs/a.md": "由 `StockLedgerIntegrationTest` 保证\n",
              "src/test/java/x/StockLedgerIntegrationTest.java": ok_test}
    case("类名真实存在", doc_ok, 0)
    case("点名的类不存在", {"docs/a.md": "由 `StockLedgerSchemaTest` 保证\n",
                            "src/test/java/x/StockLedgerIntegrationTest.java": ok_test}, 1)
    case("豁免后放行", {"docs/a.md": "外仓在跑 `FlashSaleServiceTest`\n",
                        "src/test/java/x/StockLedgerIntegrationTest.java": ok_test,
                        WAIVERS: "FlashSaleServiceTest 别的仓库的类\n"}, 0)
    case("豁免过期要报", {"docs/a.md": "由 `StockLedgerIntegrationTest` 保证\n",
                          "src/test/java/x/StockLedgerIntegrationTest.java": ok_test,
                          WAIVERS: "GoneTest 早就删了\n"}, 1)
    case("豁免缺理由要报", {"docs/a.md": "外仓在跑 `FlashSaleServiceTest`\n",
                            "src/test/java/x/StockLedgerIntegrationTest.java": ok_test,
                            WAIVERS: "FlashSaleServiceTest\n"}, 1)
    case("命令行参数不算类名", {"docs/a.md": "跑 `mvn -DskipTests` 也行\n",
                                "src/test/java/x/StockLedgerIntegrationTest.java": ok_test}, 0)
    case("后缀词不算类名", {"docs/a.md": "落地时抽成了 `IntegrationTest`\n",
                            "src/test/java/x/StockLedgerIntegrationTest.java": ok_test}, 0)
    case("注解不算类名", {"docs/a.md": "标 `@SpringBootTest` 才起容器\n",
                          "src/test/java/x/StockLedgerIntegrationTest.java": ok_test}, 0)

    failed = 0
    for name, files, expect in cases:
        root = tempfile.mkdtemp(prefix="test-classes-")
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
    parser = argparse.ArgumentParser(description="文档里点名的测试类必须存在")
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
