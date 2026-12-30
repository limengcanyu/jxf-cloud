#!/usr/bin/env python3
"""`docs/design/` 下的每份设计文档都要在索引里挂上。

`docs/design/README.md` 是一长串链接，每加一份设计文档就得回去补一次。这一步最容易漏，
漏了也没人喊：`check_doc_links.py` 只管「索引里的链接能不能打开」，方向是索引 → 磁盘；
反过来「磁盘上的文档有没有被人挂上」它一句不问。一份没挂索引的设计文档，等于在目录里埋了
个暗格——搜得到的人能看，按索引翻的人永远不知道它存在。

判据一条：`docs/design/` 下每个 `.md`（不含 README 自身）都要在 README 里以链接形式出现。
只认 `](路径.md)`，不认正文提到；带锚点算挂上；递归扫子目录，按相对 design 目录比。

反方向（索引里有、磁盘没有）不在这里做：`check_doc_links.py` 的判据 1 已经管着，且它
能指出是哪一行哪个链接。两个门禁各守一半。

用法：
    python3 scripts/check_design_index.py --root .
    python3 scripts/check_design_index.py --root . --selftest
"""

import argparse
import os
import re
import shutil
import sys
import tempfile

DESIGN_DIR = os.path.join("docs", "design")
INDEX_NAME = "README.md"
SKIP_DIRS = {"target", ".git", "node_modules", ".idea", "build"}

# `[文字](路径.md)` 或 `[文字](路径.md#锚点)`
LINK = re.compile(r"\]\(([^)\s#]+\.md)(?:#[^)]*)?\)")


def read(path):
    with open(path, encoding="utf-8", errors="replace") as handle:
        return handle.read()


def design_documents(root):
    """docs/design 下除 README 外的所有 .md，返回相对 design 目录的 posix 路径。"""
    base = os.path.join(root, DESIGN_DIR)
    found = []
    for dirpath, dirnames, filenames in os.walk(base):
        dirnames[:] = sorted(name for name in dirnames if name not in SKIP_DIRS)
        for name in sorted(filenames):
            if not name.endswith(".md"):
                continue
            rel = os.path.relpath(os.path.join(dirpath, name), base).replace(os.sep, "/")
            if rel == INDEX_NAME:
                continue
            found.append(rel)
    return sorted(found)


def indexed(root):
    """索引里挂上的路径集合（相对 design 目录）。"""
    path = os.path.join(root, DESIGN_DIR, INDEX_NAME)
    if not os.path.exists(path):
        return None
    names = set()
    for target in LINK.findall(read(path)):
        names.add(os.path.normpath(target).replace(os.sep, "/"))
    return names


def check(root):
    if not os.path.isdir(os.path.join(root, DESIGN_DIR)):
        return []
    docs = design_documents(root)
    linked = indexed(root)
    if linked is None:
        return ["{}: 索引文件不存在，设计文档没有任何入口".format(
            os.path.join(DESIGN_DIR, INDEX_NAME))]
    missing = [name for name in docs if name not in linked]
    errors = ["{}: 设计文档 {} 没挂进 {}——读的人在索引里翻不到它；"
              "把它挂上（含一句它解决什么），或确认它该不该留在仓库里".format(
                  os.path.join(DESIGN_DIR, INDEX_NAME), name, INDEX_NAME) for name in missing]
    print("[design-index] 磁盘上 {} 份设计文档、索引挂上 {} 份、漏 {} 份".format(
        len(docs), len(docs) - len(missing), len(missing)))
    return errors


def selftest():
    cases = []

    def case(name, files, expect):
        cases.append((name, files, expect))

    case("全都挂了", {"README.md": "[甲](a.md)、[乙](b.md)\n",
                     "a.md": "# 甲\n", "b.md": "# 乙\n"}, 0)
    case("漏一份要报", {"README.md": "[甲](a.md)\n", "a.md": "# 甲\n", "b.md": "# 乙\n"}, 1)
    case("README 自身不需要挂", {"README.md": "[甲](a.md)\n", "a.md": "# 甲\n"}, 0)
    case("链接带锚点算挂上", {"README.md": "[甲](a.md#第-2-节)\n", "a.md": "# 甲\n"}, 0)
    case("只在正文提到不算挂", {"README.md": "见 a.md 与 b.md\n", "a.md": "# 甲\n",
                                 "b.md": "# 乙\n"}, 2)
    case("子目录里的文档也要挂", {"README.md": "[甲](a.md)\n", "a.md": "# 甲\n",
                                  "sub/c.md": "# 丙\n"}, 1)

    failed = 0
    for name, files, expect in cases:
        root = tempfile.mkdtemp(prefix="design-index-")
        try:
            design = os.path.join(root, DESIGN_DIR)
            os.makedirs(design, exist_ok=True)
            for rel, body in files.items():
                full = os.path.join(design, rel)
                os.makedirs(os.path.dirname(full) or design, exist_ok=True)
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
    parser = argparse.ArgumentParser(description="设计文档都要挂进索引")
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
