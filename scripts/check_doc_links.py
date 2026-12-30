#!/usr/bin/env python3
"""文档里提到的每个仓库内路径都得能打开。

`docs/sql/alert.sql` 的头注释写着「建库语句见 `docs/sql/README` 或各环境初始化脚本」，而
`docs/sql/` 下从来没有 `README`——这句话从写下的那天起就指着一个不存在的文件。它不会被任何
门禁拦住：`check_doc_numbers.py` 只核对数字，`check_placeholders.py` 只看清单，脚本们只看
源码与清单。文档是唯一没人对账的一类文件，而它恰恰是换人、上线、排障时第一个被打开的东西。

两处维护同一份事实：文件在磁盘上，路径写在文档里。改名、搬目录、删文件都不会有人来通知文档，
所以这里把两件事对一次账。

判据：

1. Markdown 相对链接 `[文字](路径)` 的目标必须存在（文件或目录）；外部链接（`http:` / `https:` /
   `mailto:`）与纯锚点（`#小节`）不管——它们不在本仓库里。` ``` ` 围起来的代码块里出现的
   链接不算链接（多半是示例），行内代码里的路径也不算进判据 1；
2. `**/*.md` 与 `**/*.sql` 里出现的**仓库内路径**必须存在。路径按「顶层目录」识别
   （`docs/` `scripts/` `deploy/` `services/` `monitor/` `common/` `extensions/` `examples/`
   `components/`），跳过三类明显不是路径的写法：含 `...`（省略写法）、含通配符/占位符、
   只有一级且没有扩展名（`deploy/athena-order` 是 kubectl 的资源名，`examples/redisson` 是
   目录名——一级无扩展名的写法太容易与命令、资源名混在一起）。`docs/runbook.md:109` 这种
   「路径 + 行号」里的行号是坐标，不是路径的一部分，剥掉后按文件本身判（行号不校验）；
3. 悬空路径写在 `scripts/doc-links-waivers.txt` 里算豁免（一行一个路径 + 原因），但清单要双向
   对账：豁免的那条路径在全部文档里**再也找不到**时也要报错——说明豁免过期了，该删行。否则
   清单只会越堆越长，最后没人知道哪条还有用。

只管「路径在不在」。文档里写的结论对不对、数字准不准不在这里管（数字有
`check_doc_numbers.py`）。

用法：
    python3 scripts/check_doc_links.py --root .
    python3 scripts/check_doc_links.py --root . --selftest
"""

import argparse
import os
import re
import shutil
import sys
import tempfile

SCAN_SUFFIXES = (".md", ".sql")
SKIP_DIRS = {"target", ".git", ".node_modules", "node_modules", ".idea", "build"}
WAIVER_PATH = os.path.join("scripts", "doc-links-waivers.txt")

# `[文字](路径 "标题")`；路径里允许出现括号之外的任何非空白字符
LINK = re.compile(r"\[[^\]]*\]\(([^)\s]+)(?:\s+\"[^\"]*\")?\)")
EXTERNAL = re.compile(r"^[a-zA-Z][a-zA-Z0-9+.-]*:")
FENCE = "```"

# 顶层目录是白名单：不在这里的（`.mvn/extensions.xml`、`node_modules/...`）不当仓库路径
TOP_DIRS = ("docs", "scripts", "deploy", "services", "monitor", "common", "extensions",
            "examples", "components")
# 路径到哪儿为止。中文行文里「路径——说明」很常见（把报错原文抄进文档时尤其常见），
# 全角破折号、省略号、冒号都不该算进路径，否则会凭空造出一条不存在的路径。
PATH_TOKEN = re.compile(
    r"(?<![\w/.-])((?:%s)/[^\s`)\]，。、；;'\"<>|（(—…：]*)" % "|".join(TOP_DIRS))

# 结尾的标点不是路径的一部分
TAIL = ".,;:、。）)]}!?\"'`"

# `路径:行号` 是「指路坐标」：`docs/runbook.md:109` 的文件名是 `runbook.md`，行号只说去哪一行。
# 旧版把 `:109` 一起当路径，于是「文件明明存在」被报成「路径不存在」，而报错还建议
# 「改成真实路径」——照着改只会越改越乱。只认冒号 + 纯数字（可带范围/逗号列表），
# `docs/a.md:b` 这种不算行号、仍按整体判。行号本身不校验：它是坐标，脚本一改就漂。
LINE_SUFFIX = re.compile(r":\d+(?:[-,]\d+)*$")

# 这些字符说明它不是一条具体路径：省略写法、通配符、占位符、模板变量
NOT_A_PATH = ("...", "*", "{", "}", "$", "<", ">", "%", "?")


def read_lines(path):
    with open(path, encoding="utf-8", errors="replace") as handle:
        return handle.read().splitlines()


def strip_code_blocks(lines):
    """把 ``` 围起来的行换成空行（行号保持不变）。"""
    out = []
    fenced = False
    for line in lines:
        if line.strip().startswith(FENCE):
            fenced = not fenced
            out.append("")
            continue
        out.append("" if fenced else line)
    return out


def strip_inline_code(line):
    return re.sub(r"`[^`]*`", "", line)


def normalize(token):
    """去掉锚点、查询串、行号后缀与结尾的斜杠/标点，得到真正要比对的路径。"""
    token = token.split("#", 1)[0].split("?", 1)[0]
    # 先剥结尾标点再剥行号，最后再剥一次标点。抄报错原文时写的是
    # `docs/runbook.md:109: ...`（`文件:行号: 说明` 是 grep 与编译器的标准格式），
    # 结尾那个冒号如果不先去掉，`:\d+$` 就匹配不上行号。
    token = token.rstrip("/" + TAIL)
    token = LINE_SUFFIX.sub("", token)
    return token.rstrip("/" + TAIL)


def is_path_like(token):
    if any(bad in token for bad in NOT_A_PATH):
        return False
    # 构建产物：`target/` 下的文件只在构建之后才有，文档里写它是在说「跑完会在哪」，
    # 不能要求 checkout 下来就存在（CI 上就没有）
    if token.startswith("target/") or "/target/" in token:
        return False
    parts = token.count("/")
    if parts == 1 and "." not in token.rsplit("/", 1)[-1]:
        # 一级 + 无扩展名：kubectl 的资源名（deploy/athena-order）、目录名（examples/redisson）
        return False
    return True


def resolve(root, base, target):
    target = target.split("#", 1)[0].split("?", 1)[0]
    if not target:
        return None
    return os.path.normpath(os.path.join(root, base, target))


def read_waivers(root):
    path = os.path.join(root, WAIVER_PATH)
    waivers = {}
    if not os.path.exists(path):
        return waivers
    for index, line in enumerate(read_lines(path), 1):
        stripped = line.strip()
        if not stripped or stripped.startswith("#"):
            continue
        parts = stripped.split(None, 1)
        waivers[parts[0]] = parts[1] if len(parts) > 1 else ""
    return waivers


def documents(root):
    for dirpath, dirnames, filenames in os.walk(root):
        dirnames[:] = sorted(name for name in dirnames if name not in SKIP_DIRS)
        for name in sorted(filenames):
            if name.endswith(SCAN_SUFFIXES):
                full = os.path.join(dirpath, name)
                yield full, os.path.relpath(full, root)


def check(root):
    errors = []
    waivers = read_waivers(root)
    links = tokens = 0
    seen_paths = set()
    reported = set()

    def fail(rel, index, kind, target, where):
        key = (rel, index, target)
        if key in reported:
            return
        reported.add(key)
        errors.append("{}:{}: {} {} 不存在（{}）——改成真实路径，"
                      "或把这条路径写进 {} 并说明为什么它不该被检查".format(
                          rel, index, kind, target, where, WAIVER_PATH))

    for full, rel in documents(root):
        base = os.path.dirname(rel)
        raw = read_lines(full)
        visible = strip_code_blocks(raw) if rel.endswith(".md") else raw
        for index, line in enumerate(visible, 1):
            for match in LINK.finditer(strip_inline_code(line) if rel.endswith(".md") else ""):
                url = match.group(1)
                if EXTERNAL.match(url) or url.startswith("#"):
                    continue
                target = url.split("#", 1)[0].split("?", 1)[0]
                if not target:
                    continue
                links += 1
                if not os.path.exists(resolve(root, base, url)):
                    fail(rel, index, "链接", url, "相对 {} 解析".format(base or "."))
            # 判据 2：正文里的仓库路径（行内代码也算，代码块也算）
            for match in PATH_TOKEN.finditer(raw[index - 1]):
                token = normalize(match.group(1))
                if not token or not is_path_like(token):
                    continue
                tokens += 1
                seen_paths.add(token)
                if os.path.exists(os.path.join(root, token)):
                    continue
                if token in waivers:
                    continue
                fail(rel, index, "路径", token, "按仓库根解析")

    for token, reason in sorted(waivers.items()):
        if token not in seen_paths:
            errors.append("{}: 豁免了 {}（{}），但全部文档里已经找不到这个路径——"
                          "豁免过期了，删掉这一行".format(WAIVER_PATH, token, reason or "没有原因"))
    print("[doc-links] {} 条相对链接、{} 处仓库路径引用、{} 条豁免".format(
        links, tokens, len(waivers)))
    return errors


def selftest():
    cases = []

    def case(name, files, waivers, expect_errors):
        cases.append((name, files, waivers, expect_errors))

    case("一致", {"README.md": "[设计](docs/design/a.md)\n见 `scripts/run.sh`\n",
                 "docs/design/a.md": "# a\n", "scripts/run.sh": "#!/bin/sh\n"}, None, 0)
    case("链接指向不存在的文件", {"README.md": "[设计](docs/design/missing.md)\n"}, None, 1)
    case("链接指向目录算存在", {"README.md": "[目录](docs/design)\n", "docs/design/a.md": "# a\n"},
         None, 0)
    case("外部链接与纯锚点不管", {"README.md": "[外](https://example.com/x) [锚](#usage)\n"}, None, 0)
    # 代码块里的 `[x](y)` 不当链接（示例），但里面出现的仓库路径照样要查——命令示例最常写在这里
    case("代码块里的路径仍然要查", {"README.md": "```\n[设计](docs/missing.md)\n```\n"}, None, 1)
    case("代码块里的外部链接不管", {"README.md": "```\n[外](https://example.com/a)\n```\n"}, None, 0)
    case("行内代码里的路径要查", {"README.md": "跑 `python3 scripts/missing.py`\n"}, None, 1)
    case("省略写法不报", {"README.md": "`services/x/src/main/resources/.../application.yml`\n"},
         None, 0)
    case("一级目录名不报", {"README.md": "kubectl rollout restart deploy/athena-order\n"}, None, 0)
    case("构建产物不报", {"README.md": "跑完在 `services/a/target/a-1.0.0-execute.jar`\n"}, None, 0)
    case("豁免清单放行", {"README.md": "旧的 `scripts/renamed.py` 已经改名\n"},
         {"scripts/renamed.py": "第 62 件改名前"}, 0)
    case("豁免过期要报", {"README.md": "什么也没提\n"},
         {"scripts/renamed.py": "第 62 件改名前"}, 1)
    case("sql 注释里的路径要查", {"docs/sql/a.sql": "-- 见 docs/sql/NOPE.md\nSELECT 1;\n"}, None, 1)
    case("sql 注释里的路径存在就放行", {"docs/sql/a.sql": "-- 见 docs/sql/README.md\nSELECT 1;\n",
                                       "docs/sql/README.md": "# sql\n"}, None, 0)
    # 中文行文里「路径——说明」是常态（把报错原文抄进文档时更是），破折号不算路径的一部分
    case("路径后面紧跟破折号", {"README.md": "入口是 `scripts/run.sh——改动者推之前跑的`\n",
                                "scripts/run.sh": "#!/bin/sh\n"}, None, 0)
    # `路径:行号` 里的行号是坐标不是路径（第 79 件抄报错原文时被误判成「路径不存在」）
    case("路径带行号不报", {"README.md": "见 `docs/runbook.md:109`\n", "docs/runbook.md": "# 手册\n"},
         None, 0)
    case("路径带行号范围不报", {"README.md": "见 scripts/verify.sh:340-350\n",
                                "scripts/verify.sh": "#!/bin/sh\n"}, None, 0)
    case("路径带行号列表不报", {"README.md": "见 docs/a.md:12,18 与 docs/a.md:12-18,40\n",
                                "docs/a.md": "# a\n"}, None, 0)
    case("路径带行号但文件不存在仍要报", {"README.md": "见 docs/NOPE.md:12\n"}, None, 1)
    # 抄报错原文是 `文件:行号: 说明`，行号后面还跟一个冒号
    case("抄报错原文带行号也剥", {"README.md": "FAILED: docs/runbook.md:109: 某条判据没过\n",
                                  "docs/runbook.md": "# 手册\n"}, None, 0)

    failed = 0
    for name, files, waivers, expect in cases:
        root = tempfile.mkdtemp(prefix="doc-links-")
        try:
            for rel, body in files.items():
                full = os.path.join(root, rel)
                os.makedirs(os.path.dirname(full) or root, exist_ok=True)
                with open(full, "w", encoding="utf-8") as handle:
                    handle.write(body)
            if waivers:
                path = os.path.join(root, WAIVER_PATH)
                os.makedirs(os.path.dirname(path), exist_ok=True)
                with open(path, "w", encoding="utf-8") as handle:
                    for token, reason in waivers.items():
                        handle.write("{} {}\n".format(token, reason))
            got = len(check(root))
            if got != expect:
                print("  [自测失败] {}：期望 {} 条，实际 {} 条".format(name, expect, got))
                failed += 1
        finally:
            shutil.rmtree(root, ignore_errors=True)
    if failed:
        print("自测 {} 种里失败 {} 种".format(len(cases), failed))
        return 1
    print("自测 OK（{} 种都判对）".format("、".join(case[0] for case in cases)))
    return 0


def main():
    parser = argparse.ArgumentParser(description="文档里提到的仓库内路径必须存在")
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