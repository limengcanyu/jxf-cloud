#!/usr/bin/env python3
r"""文档里教人敲的脚本参数，是「命令」；脚本 `case` 里的分支，是「它认什么」。

`docs/design/release-fast-rollback-hint.md` 写着：

```
`scripts/release.sh --selfcheck` 里新增三个剧本（14~16），用桩 curl 按 URL 分发 stats 回执：
```

而 `scripts/release.sh` 的解析里只有 `--self-check) SELF_CHECK=1`，没有 `--selfcheck`。少一个连字符，
落到 `*) die_usage "未知参数：$1"` 上。实测：

```
$ ./scripts/release.sh --selfcheck
未知参数：--selfcheck
用法：./scripts/release.sh --application <名字> [--deploy <deployment>] [--order <地址>] [--dry-run]（详见 --help）
$ echo $?
2
```

**一个剧本都没跑，退出码 2。** 而 `--self-check` 跑的是 35 个剧本、全绿退出码 0。想验证发布脚本的人
敲完文档里那行，得到的是一句「未知参数」——最容易的结论是「脚本坏了」，然后绕过去不验证。

这类错在两边都不会响：文档是散文，脚本是 `case` 分支，中间没有编译器、没有测试、没有 shellcheck
（shellcheck 只看脚本自己的语法，不看文档）。

判据：

1. **硬**：文档里引用的 `scripts/<名字>.sh` / `scripts/<名字>.py` 必须真实存在。
2. **硬**：跟在脚本名后面的每个 `-x` / `--xxx`，必须在该脚本声明的参数里。
   `.sh` 从 `case` 分支读（`-m|--module)` 这种组合按 `|` 拆开）；`.py` 从 `add_argument` 读，
   `-h` / `--help` 按 argparse 的默认行为放行。
3. **硬**：命令行里 `#` 之后是注释，不当作参数（`scripts/verify.sh -m x  # 自动带 -am 一并构建`里的
   `-am` 是注释文字）；行尾 `\` 续行要拼起来再解析。
4. **硬**：同一个脚本在多个文档里被引用时，逐个出处报，不合并。

明确不做：

- **不判反向**（脚本声明了参数、文档没提）：`--skip-silence`、`--force` 这类是给特殊情况留的口子，
  不提是正常的。
- **不判参数值对不对**（`--for 30m` 的 `30m` 是不是合法时长）：脚本自己会校验，`silence.sh` 有
  `MAX_SECONDS` 上限。
- **不判位置参数**（`drill.sh alert-notify`、`silence.sh stop`）：那是子命令，不是 flag，要判就得
  给每个脚本写一份子命令表，收益不抵维护成本。
- **不判 `verify.sh` 透传给 mvn 的参数值**（`-m athena-stock-service` 的模块名存不存在）：`[reactor]`
  管模块清单，这里只判 `-m` 这个 flag 认不认。

用法：
    python3 scripts/check_script_flags.py --root .
    python3 scripts/check_script_flags.py --root . --selftest   # 自测：故意改坏必须报错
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

SCRIPTS = "scripts"

# .sh：case 分支 `-m|--module)` / `--dry-run)`
SH_FLAG = re.compile(r"^\s*([-a-zA-Z][-a-zA-Z0-9|]*)\)", re.M)
# .py：argparse 的 add_argument("--root", ...) / add_argument("-m", "--module")
PY_FLAG = re.compile(r'add_argument\(\s*"(--?[a-zA-Z][\w-]*)"')

# 文档里的脚本引用：scripts/xxx.sh 或 scripts/xxx.py，后面跟到行尾或反引号
DOC_REF = re.compile(r"scripts/([A-Za-z0-9_.-]+\.(?:sh|py))([^\n`]*)")
FLAG = re.compile(r"(?<![\w-])(--?[a-zA-Z][a-zA-Z0-9-]*)")

# argparse 默认带 -h/--help
ARGPARSE_BUILTIN = {"-h", "--help"}


def declared_flags(path):
    """脚本自己声明了哪些参数。"""
    text = open(path, encoding="utf-8", errors="ignore").read()
    if path.endswith(".py"):
        return set(PY_FLAG.findall(text)) | ARGPARSE_BUILTIN
    flags = set()
    for match in SH_FLAG.finditer(text):
        for part in match.group(1).split("|"):
            if part.startswith("-") and part != "-":
                flags.add(part)
    return flags


def script_flags(root):
    """{脚本名: 声明的参数}，只收 scripts/ 下真实存在的 .sh 与 .py。"""
    found = {}
    for path in sorted(glob.glob(os.path.join(root, SCRIPTS, "*.sh"))
                       + glob.glob(os.path.join(root, SCRIPTS, "*.py"))):
        found[os.path.basename(path)] = declared_flags(path)
    return found


def documents(root):
    paths = glob.glob(os.path.join(root, "*.md"))
    paths += glob.glob(os.path.join(root, "docs", "**", "*.md"), recursive=True)
    return sorted(set(paths))


# 可执行片段：内联反引号里的命令，以及 bash/sh/shell/console 或无标记的围栏代码块。
# ```text / ```yaml 这类是「引用」不是「教你敲」，设计文档里演示错误命令正是这种。
INLINE = re.compile(r"`([^`\n]+)`")
FENCE = re.compile(r"^```([A-Za-z]*)\s*$")
SHELL_LANGS = {"", "bash", "sh", "shell", "console"}


def fragments(text):
    """把文档切成「可能是命令」的片段：[(行号, 内容)]。"""
    pieces = []
    inside = None      # 当前围栏语言，None 表示不在围栏里
    for lineno, line in enumerate(text.split("\n"), start=1):
        fence = FENCE.match(line)
        if fence:
            if inside is None:
                inside = fence.group(1).lower()
            else:
                inside = None
            continue
        if inside is not None:
            if inside in SHELL_LANGS:
                pieces.append((lineno, line))
            continue
        for match in INLINE.finditer(line):
            pieces.append((lineno, match.group(1)))
    return pieces


def references(root):
    """[(文档相对路径, 脚本名, [参数...], 原文片段)]"""
    found = []
    for path in documents(root):
        rel = os.path.relpath(path, root)
        text = open(path, encoding="utf-8", errors="ignore").read()
        lines = text.split("\n")
        # 续行先拼：fragments 按行给出，拼的时候带上原始行号
        for lineno, piece in fragments(text):
            merged = piece
            cursor = lineno
            while merged.rstrip().endswith("\\") and cursor < len(lines):
                merged = merged.rstrip()[:-1] + " " + lines[cursor]
                cursor += 1
            for match in DOC_REF.finditer(merged):
                name, rest = match.group(1), match.group(2)
                # `#` 之后是注释，不是参数
                rest = rest.split("#")[0]
                flags = FLAG.findall(rest)
                if flags:
                    found.append((rel, name, flags, merged.strip()[:90]))
    return found


def run(root):
    known = script_flags(root)
    if not known:
        print("[script-flags] %s 下一个脚本都没有，跳过" % SCRIPTS)
        return 0
    refs = references(root)
    if not refs:
        print("[script-flags] 文档里没有带参数的脚本引用，跳过")
        return 0

    errors = []
    used = set()
    for where, name, flags, snippet in refs:
        used |= set(flags)
        if name not in known:
            errors.append("%s：引用了 scripts/%s，可它不存在（%s）" % (where, name, snippet))
            continue
        supported = known[name]
        for flag in flags:
            if flag not in supported:
                near = sorted(f for f in supported if f.startswith(flag[:5]))
                hint = "；支持的是 %s" % "、".join(near) if near else ""
                errors.append("%s：scripts/%s 不认 %s%s" % (where, name, flag, hint))

    print("[script-flags] 脚本 %d 个、文档 %d 份、带参数的引用 %d 处、参数 %d 种、不一致 %d 条"
          % (len(known), len(documents(root)), len(refs), len(used), len(errors)))
    if errors:
        for item in errors:
            print("[script-flags] FAILED " + item)
        return 1
    print("[script-flags] OK")
    return 0


FIXTURE_SH = """\
#!/usr/bin/env bash
while [ $# -gt 0 ]; do
  case "$1" in
    -f|--fast) FAST=1; shift ;;
    --root) ROOT="${2:?}"; shift 2 ;;
    -h|--help) echo usage; exit 0 ;;
    *) echo "未知参数: $1" >&2; exit 2 ;;
  esac
done
"""

FIXTURE_PY = """\
import argparse

parser = argparse.ArgumentParser()
parser.add_argument("--root", default=".")
parser.add_argument("--selftest", action="store_true")
"""

FIXTURE_DOC = """\
# 演练

- 快跑一遍：`./scripts/demo.sh --fast`
- 指定根目录：`python3 scripts/tool.py --root .`
- 只看帮助：`./scripts/demo.sh --help`
- 组合写法：`./scripts/demo.sh -f --root /tmp`

```bash
./scripts/demo.sh --fast \\
  --root /tmp
```
"""


def write_fixture(root, doc=None, sh=None, py=None):
    os.makedirs(os.path.join(root, SCRIPTS), exist_ok=True)
    os.makedirs(os.path.join(root, "docs"), exist_ok=True)
    open(os.path.join(root, SCRIPTS, "demo.sh"), "w", encoding="utf-8").write(
        FIXTURE_SH if sh is None else sh)
    open(os.path.join(root, SCRIPTS, "tool.py"), "w", encoding="utf-8").write(
        FIXTURE_PY if py is None else py)
    open(os.path.join(root, "docs", "guide.md"), "w", encoding="utf-8").write(
        FIXTURE_DOC if doc is None else doc)


def case(title, expect, **kwargs):
    tmp = tempfile.mkdtemp(prefix="script-flags-")
    try:
        write_fixture(tmp, **kwargs)
        buffer = io.StringIO()
        with redirect_stdout(buffer):
            code = run(tmp)
        text = buffer.getvalue()
        fired = text.count("FAILED")
        if (code != 0) != (expect > 0) or fired != expect:
            print("[script-flags] 自测「%s」→ 期望报 %d 条，实际 %d 条（exit=%d）"
                  % (title, expect, fired, code))
            print(text)
            return False
        print("[script-flags] 自测「%s」→ %d 条，符合预期" % (title, fired))
        return True
    finally:
        shutil.rmtree(tmp, ignore_errors=True)


def selftest():
    ok = True
    ok &= case("文档与脚本一致", 0)

    # 少一个连字符，与第 100 件发现的那处同形
    ok &= case("参数名少个连字符", 1,
               doc=FIXTURE_DOC.replace("--fast`", "--fastt`", 1))

    # 脚本删掉分支，文档还在教：三处出处各报一条，不合并
    ok &= case("脚本删了 --fast 分支", 3,
               sh=FIXTURE_SH.replace("    -f|--fast) FAST=1; shift ;;\n", ""))

    # py 脚本没声明 --root
    ok &= case("py 脚本没声明参数", 1,
               py=FIXTURE_PY.replace('parser.add_argument("--root", default=".")\n', ""))

    # 文档引用一个不存在的脚本
    ok &= case("引用了不存在的脚本", 1,
               doc=FIXTURE_DOC + "\n- `./scripts/nope.sh --whatever`\n")

    # 注释里的参数不算
    ok &= case("注释里的参数不算", 0,
               doc=FIXTURE_DOC + "\n- `./scripts/demo.sh --fast    # 自动带 --commented 一起跑`\n")

    # 没有文档：跳过，不报错
    ok &= case("没有文档", 0, doc="")

    if ok:
        print("[script-flags] 自测通过")
        return 0
    return 1


def main():
    parser = argparse.ArgumentParser(
        description="文档里引用的脚本参数 ↔ 脚本 `case` / `add_argument` 声明的参数")
    parser.add_argument("--root", default=".")
    parser.add_argument("--selftest", action="store_true", help="用临时 fixture 故意改坏，必须报错")
    args = parser.parse_args()
    if args.selftest:
        sys.exit(selftest())
    sys.exit(run(os.path.abspath(args.root)))


if __name__ == "__main__":
    main()
