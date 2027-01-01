#!/usr/bin/env python3
"""演练段名 ↔ 脚本里的 `ALL_DRILLS` ↔ 文档里教人敲的段名。

`scripts/drill.sh` 的段名原本在同一个文件里抄三遍：顶部用法注释、`if [ ${#DRILLS[@]} -eq 0 ]`
后面的默认全跑数组、`case` 分发分支；文档里还有第四处（各设计文档教人敲
`./scripts/drill.sh <段名>`）。四处各自的失效方式不一样，其中最坏的是**默认数组漏段**：

    ./scripts/drill.sh        # 少跑一段，退出码仍是 0

不报错、不提示，人以为「全跑全绿」。参数写错反而会打印「未知参数」并退出 2——所以这是
一类「越错越安静」的问题。

本件的做法是先**把重复消掉**再守文档：

1. 段名只留 `ALL_DRILLS` 一处，默认全跑展开它，`--help` 逐行打印它；
2. `case` 分发整张删掉——段名到函数名是机械映射（连字符换下划线、前缀 `drill_`），
   分发时用 `declare -F` 判函数存在，段名写错仍然是「未知演练」+ 退出 2；
3. 剩下的重复只有文档（必须写给人看），由本脚本盯着。

判据：
1. **硬**：`ALL_DRILLS` 非空、无重复；每个段名都有 `drill_<下划线>()` 函数；两个段名
   映射到同一个函数名（`a-b` 与 `a_b`）要报。
2. **硬**：文档里教人敲的段名必须在 `ALL_DRILLS` 里。只扫「可能是命令」的片段（内联
   反引号、bash/sh/shell/console 与无标记围栏），候选必须形如 `[a-z][a-z0-9-]+`，
   散文里的中文词不参与（`drill.sh 实际执行的命令」` 那种引用不算）。
3. **软**：文档里「当前 N 段」「N 段全跑」这类计数与 `ALL_DRILLS` 长度对上（要实跑
   才能数的断言数不判，见 `[docs]` 的既有边界）。
4. **硬**：脚本头部注释里不许再写死段数——那会成为第四个漂移点。

用法：
    python3 scripts/check_drill_segments.py --root .
    python3 scripts/check_drill_segments.py --root . --selftest
"""

import argparse
import glob
import io
import os
import re
import shutil
import sys
import tempfile
from contextlib import redirect_stdout

SCRIPT = os.path.join("scripts", "drill.sh")
# 段名形态：小写字母开头，后面是小写字母/数字/连字符（订单段名与函数名同形）
SEGMENT = re.compile(r"^[a-z][a-z0-9-]*$")
# 数组定义块：ALL_DRILLS=( ... )，允许跨行
ARRAY_BLOCK = re.compile(r"^ALL_DRILLS=\((.*?)^\)", re.S | re.M)
# 函数定义：drill_xxx() {
FUNCTION_DEF = re.compile(r"^drill_([a-z0-9_]+)\(\)\s*\{", re.M)
# 文档里的一条命令：drill.sh 后面跟段名
COMMAND = re.compile(r"drill\.sh\s+")
# 「当前 9 段」「九段全跑」这类计数
COUNT_ARABIC = re.compile(r"(?:当前|共)\s*(\d+)\s*段")
COUNT_CHINESE = re.compile(r"([一二三四五六七八九十]+)\s*段全跑")
HEADER_COUNT = re.compile(r"(?:\d+|[一二三四五六七八九十]+)\s*段")
CHINESE_DIGITS = {"一": 1, "二": 2, "三": 3, "四": 4, "五": 5,
                  "六": 6, "七": 7, "八": 8, "九": 9, "十": 10}
SKIP_DIRS = ("target", "node_modules", ".git")


def read(path):
    with open(path, encoding="utf-8", errors="ignore") as handle:
        return handle.read()


def strip_comment(line):
    return line.split("#", 1)[0]


def command_fragments(text):
    """只挑「可能是命令」的片段：内联反引号 + bash/sh/shell/console/无标记围栏。

    `text` 围栏与普通叙述是「引用」，设计文档演示错误命令时正是用它们；这里不扫，
    否则会把「drill.sh 实际执行的命令」这种句子当成一条命令。
    """
    fragments = []
    fence = None
    for line in text.split("\n"):
        stripped = line.strip()
        if stripped.startswith("```"):
            if fence is None:
                language = stripped[3:].strip().lower()
                fence = "" if language == "" else language
            else:
                fence = None
            continue
        if fence is not None:
            if fence in ("bash", "sh", "shell", "console", ""):
                fragments.append(stripped)
            continue
        for piece in re.findall(r"`([^`\n]+)`", line):
            fragments.append(piece)
    return fragments


def segments_in(fragment):
    """一条命令里的段名：drill.sh 后面连续的段名形态 token，遇到别的就停。"""
    match = COMMAND.search(fragment)
    if not match:
        return []
    found = []
    for token in fragment[match.end():].split():
        token = token.strip("`\"'，。；、")
        if not token:
            continue
        if token.startswith("-"):
            # 选项归 check_script_flags.py 管，这里跳过继续看后面的段名
            continue
        if not SEGMENT.match(token):
            break
        found.append(token)
    return found


def script_segments(root):
    """脚本里的段名、函数名、头部注释计数。"""
    text = read(os.path.join(root, SCRIPT))
    block = ARRAY_BLOCK.search(text)
    if not block:
        return None, None, None
    segments = [item.strip().strip("\"'") for item in block.group(1).split()
                if item.strip() and not item.strip().startswith("#")]
    segments = [item for item in segments if item]
    functions = FUNCTION_DEF.findall(text)
    header = []
    for line in text.split("\n"):
        if not line.startswith("#"):
            if header:
                break
            continue
        header.append(line)
    return segments, functions, header


def run(root):
    problems = []
    segments, functions, header = script_segments(root)
    if segments is None:
        print("FAILED: %s 里找不到 ALL_DRILLS=( ... ) 数组——段名必须只有这一处名单" % SCRIPT)
        return 1
    if not segments:
        print("FAILED: %s 的 ALL_DRILLS 是空的" % SCRIPT)
        return 1

    seen = {}
    for name in segments:
        if not SEGMENT.match(name):
            problems.append("%s 里的段名「%s」不像段名（应是小写字母、数字、连字符）" % (SCRIPT, name))
        if name in seen:
            problems.append("段名「%s」在 ALL_DRILLS 里出现了不止一次" % name)
        seen[name] = True

    # 段名 → 函数名是机械映射，映射不出函数的段名等于「永远跑不到」
    mapped = {}
    for name in segments:
        function = name.replace("-", "_")
        if function in mapped:
            problems.append("段名「%s」与「%s」映射到同一个函数 drill_%s——分发时只能跑到一个"
                            % (mapped[function], name, function))
        mapped[function] = name
        if function not in functions:
            problems.append("段名「%s」没有对应的函数 drill_%s()——分发时会被当成未知演练"
                            % (name, function))

    # 头部注释里不许再写死段数：那会成为名单之外的第四个漂移点
    for line in header:
        if "ALL_DRILLS" in line or "--help" in line:
            continue
        match = HEADER_COUNT.search(line)
        if match:
            problems.append("%s 的注释里写死了段数「%s」——段数由 ALL_DRILLS 决定，注释里再写一遍就会漂移"
                            % (SCRIPT, match.group(0).strip()))
            break

    documents = 0
    hits = 0
    for path in glob.glob(os.path.join(root, "**", "*.md"), recursive=True):
        if any(part in SKIP_DIRS for part in path.split(os.sep)):
            continue
        relative = os.path.relpath(path, root)
        text = read(path)
        documents += 1
        for fragment in command_fragments(text):
            for name in segments_in(fragment):
                hits += 1
                if name not in seen:
                    problems.append("%s：`drill.sh %s` 里的段名不在 ALL_DRILLS 里（现有：%s）"
                                    % (relative, name, " ".join(segments)))
        # 段数计数：只判「当前 N 段」「N 段全跑」两种明确句式
        for match in COUNT_ARABIC.finditer(text):
            if int(match.group(1)) != len(segments):
                problems.append("%s：写「当前 %s 段」，而 ALL_DRILLS 里是 %d 段"
                                % (relative, match.group(1), len(segments)))
        for match in COUNT_CHINESE.finditer(text):
            digits = CHINESE_DIGITS.get(match.group(1))
            if digits is None:
                continue
            if digits != len(segments):
                problems.append("%s：写「%s 段全跑」，而 ALL_DRILLS 里是 %d 段"
                                % (relative, match.group(1), len(segments)))

    if problems:
        print("[drill-segments] 段名 %d 个、函数 %d 个、文档 %d 份、引用 %d 处，报出 %d 条"
              % (len(segments), len(functions), documents, hits, len(problems)))
        for problem in problems:
            print("FAILED: " + problem)
        return 1
    print("[drill-segments] 段名 %d 个、对应函数 %d 个、文档 %d 份、引用 %d 处，报出 0 条"
          % (len(segments), len(functions), documents, hits))
    print("[drill-segments] OK")
    return 0


FIXTURE_SCRIPT = """\
#!/usr/bin/env bash
#
# 用法：
#   ./scripts/drill.sh                      # 全部段依次跑
#   ./scripts/drill.sh <段名>
#
# 退出码：0 / 1。

set -uo pipefail

ALL_DRILLS=(
  first-seg
  second-seg
)

usage() {
  echo "演练段名（${#ALL_DRILLS[@]} 段）："
}

drill_first_seg() {
  echo one
}

drill_second_seg() {
  echo two
}
"""

FIXTURE_DOC = """\
# 演示

跑一段：

```bash
./scripts/drill.sh first-seg
```

引用（不是命令）：`drill.sh 实际执行的命令」` 只抄了 curl。

当前 2 段，全跑。
"""


def write_fixture(root, script=None, doc=None, extra_doc=None):
    os.makedirs(os.path.join(root, "scripts"), exist_ok=True)
    with open(os.path.join(root, SCRIPT), "w", encoding="utf-8") as handle:
        handle.write(FIXTURE_SCRIPT if script is None else script)
    with open(os.path.join(root, "docs.md"), "w", encoding="utf-8") as handle:
        handle.write(FIXTURE_DOC if doc is None else doc)
    if extra_doc:
        with open(os.path.join(root, "more.md"), "w", encoding="utf-8") as handle:
            handle.write(extra_doc)


def case(title, expect, **kwargs):
    tmp = tempfile.mkdtemp(prefix="drill-segments-")
    try:
        write_fixture(tmp, **kwargs)
        buffer = io.StringIO()
        with redirect_stdout(buffer):
            code = run(tmp)
        text = buffer.getvalue()
        fired = text.count("FAILED")
        if (code != 0) != (expect > 0) or fired != expect:
            print("[drill-segments] 自测「%s」→ 期望报 %d 条，实际 %d 条（exit=%d）"
                  % (title, expect, fired, code))
            print(text)
            return False
        print("[drill-segments] 自测「%s」→ %d 条，符合预期" % (title, fired))
        return True
    finally:
        shutil.rmtree(tmp, ignore_errors=True)


def selftest():
    ok = True

    # 基线：文档里点名的段名都在，段数也对
    ok &= case("一致", 0)

    # 文档里点了一个不存在的段名
    ok &= case("文档里的段名不在名单里", 1,
               extra_doc="跑 `./scripts/drill.sh third-seg`\n")

    # 段名没有对应函数：分发时会被当成未知演练
    ok &= case("段名没有对应函数", 1,
               script=FIXTURE_SCRIPT.replace("drill_second_seg() {",
                                             "drill_other_seg() {"))

    # 两个段名映射到同一个函数：下划线本身也不是合法段名，所以两条一起报
    ok &= case("段名带下划线，与连字符版撞函数", 2,
               script=FIXTURE_SCRIPT.replace("  second-seg\n", "  first_seg\n")
                                     .replace("drill_second_seg() {", "drill_first_seg_2() {"))

    # 段数计数与名单不符
    ok &= case("文档里的段数不对", 1,
               doc=FIXTURE_DOC.replace("当前 2 段", "当前 3 段"))

    # 头部注释里又写死段数（第四处漂移点）
    ok &= case("注释里写死了段数", 1,
               script=FIXTURE_SCRIPT.replace("#   ./scripts/drill.sh                      # 全部段依次跑",
                                             "#   ./scripts/drill.sh                      # 三段全跑"))

    # 散文里的引用不算命令
    ok &= case("散文引用不误报", 0,
               doc="# 演示\n\n手册写着「`drill.sh 实际执行的命令」这些字」，只抄了 curl。\n\n当前 2 段。\n")

    # `text` 围栏是引用，里面的旧段名不该报
    ok &= case("text 围栏是引用", 0,
               doc="# 演示\n\n```text\n./scripts/drill.sh old-seg\n```\n\n当前 2 段。\n")

    # 没有 ALL_DRILLS 数组
    ok &= case("没有段名名单", 1,
               script=FIXTURE_SCRIPT.replace("ALL_DRILLS=(\n  first-seg\n  second-seg\n)\n", ""))

    if ok:
        print("[drill-segments] 自测通过")
        return 0
    return 1


def main():
    parser = argparse.ArgumentParser(description="演练段名 ↔ ALL_DRILLS ↔ 文档")
    parser.add_argument("--root", default=".")
    parser.add_argument("--selftest", action="store_true", help="用临时 fixture 故意改坏，必须报错")
    args = parser.parse_args()
    if args.selftest:
        sys.exit(selftest())
    sys.exit(run(os.path.abspath(args.root)))


if __name__ == "__main__":
    main()
