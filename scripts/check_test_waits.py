#!/usr/bin/env python3
"""测试里的 `CountDownLatch.await()` 没有上限，前一步失败就变成永远不结束。

第 76 件治的是「等数据库」：48 处测试容器补了 `connectTimeout` / `socketTimeout`。但测试里还有一类
等待和数据库无关、完全由测试自己安排——起跑线（等所有线程就位）、或「让另一个线程持着锁」
（`ReentrantLock` 可重入，同一个线程 `lock` 之后 `tryLock` 仍会成功，必须换线程占锁）。

`await()` 不带参数，语义就是**永远等**。坏就坏在它的 `countDown()` 往往也在测试里：前一步本该失败
的时候，用例不报错，而是永远不结束——

- 测试主线程在等 → 用例永不结束，构建停在这一条；
- 非 daemon 后台线程在等 → 线程永不结束，JVM 不退出，surefire fork 卡住；
- daemon 线程在等 → 主线程结束后 JVM 仍能退出，影响最小。

第 76 件量过「挂住」的代价：容器冻住时 82 秒里日志一行没涨、一条用例都没失败。而第 75 件的自动重跑
是在**构建失败之后**才触发的——挂住的构建永远不失败，也就永远走不到重跑那一步。

改造时全仓 8 处无参 `await()`，同时另有 8 处带 `await(5, TimeUnit.SECONDS)`——同一件事两套写法。
本脚本守的是「以后新写的并发测试照抄一句 `latch.await()` 就又是一处永久等待」，两条判据：

1. `src/test/java` 下的 `.await()` 必须带超时参数——无参写法在语法上完全合法，不会有任何地方报错；
2. 超时值不得超过 60 秒——`await(300, TimeUnit.SECONDS)` 名义上有上限，实际等于没有；口径与第 76 件
   的 `socketTimeout=60000` 一致：超过一分钟就是环境不对，不是用例慢。

用法：
    python3 scripts/check_test_waits.py --root .
    python3 scripts/check_test_waits.py --root . --selftest
"""

import argparse
import os
import re
import sys

MAX_SECONDS = 60

# `.await()` 后面紧跟右括号——无参；`.await(5, TimeUnit.SECONDS)` 不匹配。
BARE = re.compile(r"\.await\(\s*\)")
# `.await(<秒数>, ...)`；秒数不是字面量时单独报。
WITH_ARG = re.compile(r"\.await\(\s*([^,)]+)")

COMMENT_PREFIX = ("//", "*", "/*")


def is_comment(line):
    return line.lstrip().startswith(COMMENT_PREFIX)


def line_of(text, offset):
    return text.count("\n", 0, offset) + 1


def test_java_files(root):
    files = []
    for dirpath, dirnames, filenames in os.walk(root):
        dirnames[:] = [d for d in dirnames if d not in ("target", ".git", "node_modules")]
        parts = dirpath.replace(os.sep, "/").split("/")
        if "test" not in parts or "src" not in parts:
            continue
        for name in filenames:
            if name.endswith(".java"):
                files.append(os.path.join(dirpath, name))
    return sorted(files)


def check(root):
    sites = 0
    files = set()
    errors = []
    for path in test_java_files(root):
        try:
            text = open(path, encoding="utf-8", errors="replace").read()
        except OSError:
            continue
        if ".await(" not in text:
            continue
        rel = os.path.relpath(path, root)
        lines = text.splitlines()
        for idx, line in enumerate(lines):
            if is_comment(line):
                continue
            for _ in BARE.finditer(line):
                sites += 1
                files.add(rel)
                errors.append("{}:{} 的 await() 没有超时（线程会永远等下去）".format(rel, idx + 1))
            for match in WITH_ARG.finditer(line):
                sites += 1
                files.add(rel)
                raw = match.group(1).strip()
                if not raw.isdigit():
                    errors.append("{}:{} 的 await({}) 超时不是字面量，无从检查".format(rel, idx + 1, raw))
                    continue
                if int(raw) > MAX_SECONDS:
                    errors.append("{}:{} 的 await 超时是 {} 秒，约定不超过 {} 秒"
                                  .format(rel, idx + 1, raw, MAX_SECONDS))
    return sites, len(files), errors


def sample(wait="bare", where="src/test/java"):
    body = {
        "bare": "        gate.await();",
        "five": "        gate.await(5, TimeUnit.SECONDS);",
        "long": "        gate.await(300, TimeUnit.SECONDS);",
        "var": "        gate.await(timeout, TimeUnit.SECONDS);",
        "comment": "        // gate.await(); 历史写法",
    }[wait]
    return "class Demo {\n    void run() throws Exception {\n" + body + "\n    }\n}\n", where


def selftest():
    import tempfile
    cases = [
        ("无参", sample("bare"), True),
        ("带 5 秒", sample("five"), False),
        ("300 秒", sample("long"), True),
        ("超时是变量", sample("var"), True),
        ("注释里的无参不算", sample("comment"), False),
        ("主代码不查", sample("bare", "src/main/java"), False),
    ]
    for name, (text, where), should_fail in cases:
        with tempfile.TemporaryDirectory() as tmp:
            target = os.path.join(tmp, *where.split("/"))
            os.makedirs(target)
            with open(os.path.join(target, "Demo.java"), "w", encoding="utf-8") as fh:
                fh.write(text)
            _, _, errors = check(tmp)
        if should_fail and not errors:
            print("[test-waits] FAILED 自测：{} 该报错却没报".format(name))
            return 1
        if not should_fail and errors:
            print("[test-waits] FAILED 自测：{} 不该报错却报了 {}".format(name, errors))
            return 1
    print("[test-waits] 自测 OK（无参 / 带 5 秒 / 300 秒 / 超时是变量 / 注释里的无参不算 / "
          "主代码不查 六种都判对）")
    return 0


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--root", default=".")
    parser.add_argument("--selftest", action="store_true")
    args = parser.parse_args()

    if args.selftest:
        return selftest()

    sites, files, errors = check(args.root)
    print("[test-waits] 测试里 {} 处 await（{} 个文件），约定带超时且不超过 {} 秒"
          .format(sites, files, MAX_SECONDS))
    if errors:
        for item in errors:
            print("[test-waits] FAILED " + item)
        return 1
    print("[test-waits] OK")
    return 0


if __name__ == "__main__":
    sys.exit(main())

