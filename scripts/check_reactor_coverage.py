#!/usr/bin/env python3
"""默认 reactor 覆盖：有测试的模块必须在默认构建里。

为什么要有这条：第 50 件发现 `extensions/` 里两个带测试的模块（redis 4 条、
circuitbreaker-sentinel 10 条）只在 CI 带 `-Pextensions` 时才执行，本地
`mvn verify` 根本不进这两个模块。于是同一次提交出现两套口径——本地 24 模块
986 条、CI 32 模块 1000 条。改坏了这 14 条，本地全绿、push 上去才红，是一次
单向的假绿。

修完之后留下一个不变量：**任何有 `src/test/java` 下 `.java` 文件的模块，它的
路径必须出现在根 `pom.xml` 的默认 `<modules>` 里**（可以是直接列出，也可以是
被默认 reactor 里某个聚合 pom 递归带到）。

而不变量本身没人守。下次往 `extensions/` 再加一个带测试的组件、只在 profile 里
注册，同样的假绿会原样重现——而且这次连「14 条」这个线索都没有，因为数字早已
习惯性地停在 1000。

所以这条门禁只查一件事：哪些模块有测试、它们在不在默认 reactor。

不算「测试」的：只有 `src/main` 的模块（编译价值，留在 profile 合理）、
以及 `src/test` 下没有 `.java` 的模块（比如只有资源文件）。

用法：
    python3 scripts/check_reactor_coverage.py --root .
    python3 scripts/check_reactor_coverage.py --root . --selftest
"""

import argparse
import os
import sys
import tempfile
import xml.etree.ElementTree as ET

# 扫测试时要跳过的目录：产物、版本库、IDE、前端依赖
SKIP_DIRS = {"target", ".git", ".idea", "node_modules", ".mvn"}


def tag_of(element):
    """去掉命名空间，只留标签名。"""
    return element.tag.split("}")[-1]


def read_modules(pom_file):
    """读一个 pom 的 (默认 modules, profile 里的 modules)。

    只认 `<project>/<modules>` 与 `<project>/<profiles>/<profile>/<modules>` 两处，
    其它位置出现的 module 标签不管。
    """
    default, profiled = [], []
    try:
        root = ET.parse(pom_file).getroot()
    except (ET.ParseError, OSError):
        return default, profiled
    for child in root:
        name = tag_of(child)
        if name == "modules":
            default.extend(read_module_entries(child))
        elif name == "profiles":
            for profile in child:
                if tag_of(profile) != "profile":
                    continue
                for sub in profile:
                    if tag_of(sub) == "modules":
                        profiled.extend(read_module_entries(sub))
    return default, profiled


def read_module_entries(modules_element):
    entries = []
    for item in modules_element:
        if tag_of(item) != "module" or not item.text:
            continue
        text = item.text.strip()
        if text:
            entries.append(text)
    return entries


def expand(base_dir, module_paths, root_dir, collected, visited):
    """把 module 路径展开成模块目录集合；聚合 pom 的默认 modules 递归跟进去。

    `base_dir` 是当前这层 pom 所在目录：根 pom 的 modules 相对仓库根，聚合 pom
    的 modules 相对**它自己**（`examples/pom.xml` 里写 `athena-micro-service1`，
    指的是 `examples/athena-micro-service1`）。按根目录拼会把子模块全部指错。

    只递归「默认 modules」——一个聚合 pom 自己 profile 里的 modules 不算默认，
    否则 `-P` 才生效的模块会被误判成默认构建的一部分。
    """
    for entry in module_paths:
        directory = os.path.normpath(os.path.join(base_dir, entry))
        if directory in visited:
            continue
        visited.add(directory)
        collected.add(os.path.relpath(directory, root_dir))
        pom = os.path.join(directory, "pom.xml")
        if os.path.isfile(pom):
            sub_default, _ = read_modules(pom)
            expand(directory, sub_default, root_dir, collected, visited)


def find_test_modules(root_dir):
    """找出所有含 `src/test/java/**/*.java` 的模块目录（相对 root）。

    测试文件在包目录下面（`src/test/java/com/spring/cloud/...`），所以不能在
    `src/test/java` 这一层数文件——那一层只有包目录，一个 `.java` 都没有。
    要沿整棵子树累计，按 `src/test/java` 之前的那几段还原出模块路径。
    """
    found = {}
    for current, dirs, files in os.walk(root_dir):
        dirs[:] = [name for name in dirs if name not in SKIP_DIRS]
        parts = os.path.relpath(current, root_dir).split(os.sep)
        marker = None
        for index in range(len(parts) - 2):
            if parts[index:index + 3] == ["src", "test", "java"]:
                marker = index
                break
        # marker == 0 说明 src/test/java 就在 root 下，没有归属模块，不当成模块级测试
        if not marker:
            continue
        count = sum(1 for name in files if name.endswith(".java"))
        if not count:
            continue
        module = os.sep.join(parts[:marker])
        found[module] = found.get(module, 0) + count
    return found


def check(root_dir):
    """返回 (默认数, profile 数, 带测试数, 违规列表, 测试类总数)。"""
    pom = os.path.join(root_dir, "pom.xml")
    if not os.path.isfile(pom):
        return 0, 0, 0, ["根目录没有 pom.xml：%s" % pom], 0

    default_modules, profile_modules = read_modules(pom)

    default_set, visited = set(), set()
    expand(root_dir, default_modules, root_dir, default_set, visited)

    profile_set, visited_profile = set(), set()
    expand(root_dir, profile_modules, root_dir, profile_set, visited_profile)
    # profile 里被默认 reactor 已经覆盖的，不算「只在 profile」
    profile_only = profile_set - default_set

    test_modules = find_test_modules(root_dir)
    violations = []
    for module in sorted(test_modules):
        if module in default_set:
            continue
        where = "只在 profile 里" if module in profile_only else "既不在默认也不在 profile 里"
        violations.append("%s 有 %d 个测试文件，但%s（进不了 mvn verify）"
                          % (module, test_modules[module], where))

    return (len(default_set), len(profile_only), len(test_modules), violations,
            sum(test_modules.values()))


def selftest():
    with tempfile.TemporaryDirectory() as tmp:
        def write(rel, text=""):
            path = os.path.join(tmp, rel)
            os.makedirs(os.path.dirname(path), exist_ok=True)
            with open(path, "w", encoding="utf-8") as handle:
                handle.write(text)

        # 默认 reactor：直接列 m-in，以及一个聚合 pom m-agg（子模块递归带入）
        write("pom.xml", """<?xml version="1.0" encoding="UTF-8"?>
<project>
    <modules>
        <module>m-in</module>
        <module>m-agg</module>
    </modules>
    <profiles>
        <profile>
            <id>extras</id>
            <modules>
                <module>p-agg</module>
            </modules>
        </profile>
    </profiles>
</project>
""")
        write("m-in/pom.xml", "<project/>")
        write("m-in/src/test/java/A.java", "class A {}\n")
        write("m-agg/pom.xml", """<project>
    <modules>
        <module>m-child</module>
    </modules>
</project>
""")
        write("m-agg/m-child/src/test/java/com/demo/D.java", "class D {}\n")
        write("p-agg/pom.xml", """<project>
    <modules>
        <module>p-sub-test</module>
        <module>p-sub-main</module>
    </modules>
</project>
""")
        # 只在 profile、但有测试 → 必须报红
        write("p-agg/p-sub-test/src/test/java/B.java", "class B {}\n")
        # 只在 profile、且没有测试 → 不该报
        write("p-agg/p-sub-main/src/main/java/C.java", "class C {}\n")
        # 不在任何 reactor 里但有测试 → 也要报
        write("orphan/src/test/java/E.java", "class E {}\n")

        default_count, profile_count, test_count, violations, files = check(tmp)
        expected = {"p-agg/p-sub-test", "orphan"}
        hit = {item.split(" ")[0] for item in violations}
        if hit != expected:
            print("[reactor] FAILED 自测：应报 %s，实际 %s" % (sorted(expected), sorted(hit)))
            return 1
        if default_count != 3:
            print("[reactor] FAILED 自测：默认 reactor 应展开为 3 个目录（m-in / m-agg / m-child），"
                  "实际 %d" % default_count)
            return 1
        if profile_count != 3:
            print("[reactor] FAILED 自测：profile 侧应剩 3 个目录（p-agg / p-sub-test / p-sub-main），"
                  "实际 %d" % profile_count)
            return 1
        if test_count != 4 or files != 4:
            print("[reactor] FAILED 自测：应认出 4 个带测试模块 / 4 个文件（m-in / m-child / "
                  "p-sub-test / orphan），实际 %d / %d" % (test_count, files))
            return 1

        # 把违规那个挂进默认，必须立刻转绿
        with open(os.path.join(tmp, "pom.xml"), "w", encoding="utf-8") as handle:
            handle.write("""<project>
    <modules>
        <module>m-in</module>
        <module>m-agg</module>
        <module>p-agg/p-sub-test</module>
    </modules>
</project>
""")
        _, _, _, violations, _ = check(tmp)
        hit = {item.split(" ")[0] for item in violations}
        if hit != {"orphan"}:
            print("[reactor] FAILED 自测：把模块挂进默认后应只剩 orphan 一条，实际 %s" % sorted(hit))
            return 1

    print("[reactor] 自测 OK（只在 profile 里 / 完全游离 / 聚合递归 三种情形都判对）")
    return 0


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--root", default=".")
    parser.add_argument("--selftest", action="store_true")
    args = parser.parse_args()

    if args.selftest:
        return selftest()

    default_count, profile_count, test_count, violations, files = check(args.root)
    print("[reactor] 默认 %d 个模块、profile 另 %d 个；%d 个模块带测试（%d 个测试文件）"
          % (default_count, profile_count, test_count, files))
    if violations:
        for item in violations:
            print("[reactor] FAILED " + item)
        print("[reactor] 提示：把带测试的模块路径写进根 pom.xml 的默认 <modules>，"
              "并从聚合 profile pom 里移除，避免同一个模块两个入口。")
        return 1
    print("[reactor] OK")
    return 0


if __name__ == "__main__":
    sys.exit(main())
