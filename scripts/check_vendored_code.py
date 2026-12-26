#!/usr/bin/env python3
"""仓库里不许有别人的源码：带外来版权头的文件一律报红。

`examples/redisson/` 下 49 个文件是 Redisson 官方 examples 的拷贝，版权头写着
`Copyright (c) 2016-2019 Nikita Koksharov`（Apache-2.0），而 `package` 被改成了本项目的
`com.spring.cloud.common.redis.redisson.example.*`——壳是本项目的，内容是别人的。没有
`pom.xml`、不在任何 reactor 里、从来没编译过；拿 redisson 4.8.0 单独编一次，44 条错误全
落在 `StreamExamples`（`StreamMessageId` 已不存在）与 `GeoExamples` 上。也就是说它从来没
被验证过，只是躺在仓库里。

这类文件的风险不是「多占几 KB」：改包名之后就很难再看出它是第三方代码，将来谁把它当本项目
示例引用，就会照着过时的 API 写代码。所以判据放在「文件头有没有别人的版权声明」这一层——
本仓库自己的 `.java` 没有 license header 惯例（`OrderServiceImpl` 这类文件第一行就是
`package`），因此**任何版权声明都是外来的**，零白名单。

判据：

1. `**/*.java`、`**/*.kt` 的**前 40 行的注释里**出现 `Copyright` / `SPDX-FileCopyrightText` /
   `Licensed under the Apache License` 等外来版权与许可标识 → 报错；
2. 同一条前面加了 `vendored-code-ok: 原因` 的豁免（确实需要内嵌一段带版权头的代码时用，
   比如金样本字符串），没有原因不算豁免；
3. 只在文件头的**注释行**查：正文里出现 `Copyright` 的常量、字符串、断言数据不误报。

用法：
    python3 scripts/check_vendored_code.py --root .
    python3 scripts/check_vendored_code.py --root . --selftest
"""

import argparse
import os
import re
import sys

SUFFIXES = (".java", ".kt")
HEAD_LINES = 40
# 豁免必须带原因：`vendored-code-ok: 为什么必须内嵌`
WAIVER = re.compile(r"vendored-code-ok:\s*\S+")
# 外来版权与许可标识。`Copyright` 一条就够了，其余是别家常用写法
MARKERS = (
    re.compile(r"copyright", re.IGNORECASE),
    re.compile(r"SPDX-FileCopyrightText", re.IGNORECASE),
    re.compile(r"Licensed under the Apache License", re.IGNORECASE),
)
SKIP_DIRS = {"target", ".git", "node_modules", ".idea", "build"}


def sources(root_dir):
    for dirpath, dirnames, filenames in os.walk(root_dir):
        dirnames[:] = [name for name in dirnames if name not in SKIP_DIRS]
        for name in sorted(filenames):
            if name.endswith(SUFFIXES):
                yield os.path.join(dirpath, name)


COMMENT_STARTS = ("//", "/*", "*", "#", "<!--", "--")


def is_comment(line):
    stripped = line.strip()
    return any(stripped.startswith(start) for start in COMMENT_STARTS)


def check_file(path, rel):
    errors = []
    with open(path, encoding="utf-8", errors="replace") as handle:
        lines = [next(handle, "") for _ in range(HEAD_LINES)]
    # 豁免是文件级的：一份版权头里往往既有 Copyright 又有 Licensed under，逐行豁免会剩下第二句
    if any(WAIVER.search(line) for line in lines):
        return errors
    for index, line in enumerate(lines):
        if not is_comment(line):
            continue
        if not any(marker.search(line) for marker in MARKERS):
            continue
        errors.append("{}:{}: 文件头有外来版权/许可声明（{}）——本仓库的源码不带 license header，"
                      "出现它说明这是别人的代码；要内嵌请在文件头加 `vendored-code-ok: 原因`"
                      .format(rel, index + 1, line.strip().lstrip("/*# ")))
        break
    return errors


def check(root_dir):
    errors = []
    count = 0
    for path in sources(root_dir):
        count += 1
        errors.extend(check_file(path, os.path.relpath(path, root_dir)))
    return count, errors


GOOD = """package com.spring.cloud.demo;

public class Clean {
}
"""

VENDORED = """/**
 * Copyright (c) 2016-2019 Nikita Koksharov
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 */
package com.spring.cloud.common.redis.redisson.example.locks;

public class LockExamples {
}
"""

WAIVED = """/*
 * vendored-code-ok: 金样本里必须保留原始的版权头，用于比对许可证识别逻辑
 * Copyright (c) 2016-2019 Nikita Koksharov
 */
package com.spring.cloud.demo;

public class Sample {
}
"""

SPDX = """// SPDX-FileCopyrightText: 2020 Someone Else
package com.spring.cloud.demo;

public class Spdx {
}
"""

LATE = """package com.spring.cloud.demo;

public class Late {
    static final String NOTE = "Copyright 归各自作者所有";
}
"""

APACHE = """/*
 * Licensed under the Apache License, Version 2.0 (the "License");
 */
package com.spring.cloud.demo;

public class Licensed {
}
"""


def selftest():
    import tempfile

    def run(files):
        with tempfile.TemporaryDirectory() as tmp:
            for name, text in files.items():
                path = os.path.join(tmp, name)
                os.makedirs(os.path.dirname(path), exist_ok=True)
                with open(path, "w", encoding="utf-8") as handle:
                    handle.write(text)
            _, errors = check(tmp)
            return errors

    cases = [
        ("干净文件", {"Clean.java": GOOD}, False),
        ("第三方版权头", {"example/LockExamples.java": VENDORED}, True),
        ("有豁免注释", {"Sample.java": WAIVED}, False),
        ("SPDX 头", {"Spdx.java": SPDX}, True),
        ("版权字样只在正文", {"Late.java": LATE}, False),
        ("Apache 许可头", {"Licensed.java": APACHE}, True),
        ("target 目录里的不扫", {"target/gen/X.java": VENDORED}, False),
        ("kotlin 也查", {"X.kt": "// Copyright 2019 Else\npackage a\n"}, True),
    ]
    for name, files, should_fail in cases:
        errors = run(files)
        if should_fail and not errors:
            print("[vendored] FAILED 自测：{} 应该报错却放过了".format(name))
            return 1
        if not should_fail and errors:
            print("[vendored] FAILED 自测：{} 不该报错却报了 {}".format(name, errors))
            return 1
    print("[vendored] 自测 OK（干净 / 第三方版权头 / 有豁免 / SPDX 头 / 正文提到 / "
          "Apache 许可头 / target 不扫 / kotlin 八种都判对）")
    return 0


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--root", default=".")
    parser.add_argument("--selftest", action="store_true")
    args = parser.parse_args()

    if args.selftest:
        return selftest()

    count, errors = check(args.root)
    print("[vendored] {} 个源码文件".format(count))
    if errors:
        for item in errors:
            print("[vendored] FAILED " + item)
        return 1
    print("[vendored] OK")
    return 0


if __name__ == "__main__":
    sys.exit(main())