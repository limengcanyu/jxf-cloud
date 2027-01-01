#!/usr/bin/env python3
"""代码期望的 schema 对象 ↔ 基线建表脚本 ↔ `docs/sql/upgrade/` 升级脚本。

同一份 DDL 在三处：基线脚本（新库建表即有）、升级脚本（老库补一次）、代码里的结构体检
（`StockSchemaCheck` / `ReleaseSchemaCheck` / `OrderKindAudit`，启动时查、缺了就打印 SQL
让值班手抄）。基线这一侧齐不齐，`[sql-tables]` 只判表名，不判约束与索引；升级这一侧此前
没有任何判据——`docs/sql/upgrade/` 只有一份脚本，覆盖 8 个期望对象里的 3 个，剩下 5 个
老库只能靠抄日志。

失效方式：

1. **代码期望、基线没有**：新库建完就缺，体检组件一直报 MISSING，值班按提示补一条本来
   就该在建表脚本里的 DDL。
2. **代码期望、升级脚本没有**：老库没有任何可执行路径。抄日志时把 `(image_tag, kind)`
   抄成 `(kind, image_tag)`，体检仍报 MISSING，库里多一条半残索引（`ReleaseSchemaCheck`
   专门比列顺序，说明这坑真实踩过）。
3. **升级脚本有、代码不检查**：一条没人验证的野 DDL，跑完也不知道对不对。
4. **升级脚本不幂等**：MySQL 8 不支持 `ADD INDEX IF NOT EXISTS`，重跑直接 1061
   （Duplicate key name），发布窗口跑第二遍就红。

判据：

1. **硬**：`src/main/java` 里每条 `ALTER TABLE <表> ADD CONSTRAINT|KEY|INDEX <名字>` 都在
   基线脚本里建过。
2. **硬**：同一条也在 `docs/sql/upgrade/*.sql` 里出现，且 `ADD` 之后的原文一致（列顺序、
   表达式逐字比，`(image_tag, kind)` 与 `(kind, image_tag)` 不算同一条）。
3. **硬**：反向——`upgrade/*.sql` 里每条 `ALTER TABLE ... ADD ...` 都是代码检查过的对象。
4. **硬**：`upgrade/*.sql` 里每条 `ALTER TABLE` 都有 `SET @exists` 判存外壳，条数不少于
   ALTER 条数。

Java 侧先剥注释再合并 `"..." + "..."` 拼接：`OrderKindAudit` 与 `chk_ledger_delta` 都是
两段拼的，而 `ReleaseSchemaCheck` 的 javadoc 里有一句 `{@code ALTER TABLE ... ADD KEY}`，
不剥注释会被当成一条期望。

用法：
    python3 scripts/check_upgrade_sql.py --root .
    python3 scripts/check_upgrade_sql.py --root . --selftest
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

ALTER = re.compile(
    r"ALTER\s+TABLE\s+`?(\w+)`?\s+ADD\s+"
    r"(?:CONSTRAINT\s+`?(\w+)`?|(?:UNIQUE\s+)?(?:KEY|INDEX)\s+`?(\w+)`?)",
    re.I)
CREATE = re.compile(r"CREATE\s+TABLE\s+(?:IF\s+NOT\s+EXISTS\s+)?`?(\w+)`?\s*\(", re.I)
CONSTRAINT_DEF = re.compile(r"\bCONSTRAINT\s+`?(\w+)`?", re.I)
KEY_DEF = re.compile(r"\b(?:UNIQUE\s+)?(?:KEY|INDEX)\s+`?(\w+)`?\s*\(", re.I)
SQL_COMMENT = re.compile(r"--[^\n]*")
IDEMPOTENT = re.compile(r"SET\s+@exists\s*:=", re.I)
SKIP = os.sep + "target" + os.sep
BASE_DIR = os.path.join("docs", "sql")
UPGRADE_DIR = os.path.join("docs", "sql", "upgrade")


def read(path):
    with open(path, encoding="utf-8", errors="ignore") as handle:
        return handle.read()


def normalize(sql):
    """`ADD` 之后的原文：压空白、去尾分号、忽略大小写。"""
    return re.sub(r"\s+", " ", sql).strip().rstrip(";").strip().lower()


def java_literals(text):
    """剥注释 + 合并 `"a" + "b"`：一份字面量列表。

    手写状态机而不是两条正则：`"http://x"` 里的 `//` 不是注释，`"\\""` 里的转义引号
    也断不了串，正则做这两件事都会误判。
    """
    out = []
    last_end = -1
    index, size = 0, len(text)
    while index < size:
        char = text[index]
        if char == "/" and index + 1 < size and text[index + 1] == "/":
            newline = text.find("\n", index)
            index = size if newline < 0 else newline + 1
        elif char == "/" and index + 1 < size and text[index + 1] == "*":
            close = text.find("*/", index + 2)
            index = size if close < 0 else close + 2
        elif char == '"':
            cursor = index + 1
            buffer = []
            while cursor < size:
                if text[cursor] == "\\" and cursor + 1 < size:
                    buffer.append(text[cursor:cursor + 2])
                    cursor += 2
                    continue
                if text[cursor] == '"':
                    break
                buffer.append(text[cursor])
                cursor += 1
            literal = "".join(buffer)
            gap = text[last_end:index] if last_end >= 0 else ""
            if last_end >= 0 and re.fullmatch(r"\s*\+\s*", gap):
                out[-1] += literal
            else:
                out.append(literal)
            last_end = cursor + 1
            index = cursor + 1
        else:
            index += 1
    return out


def alter_objects(sql):
    """一条 SQL 里的 `ALTER TABLE ... ADD ...` → [(表, 种类, 名字, 原文尾巴)]。"""
    found = []
    for match in ALTER.finditer(sql):
        table = match.group(1).lower()
        if match.group(2):
            kind, name = "constraint", match.group(2)
        else:
            kind, name = "index", match.group(3)
        # 尾巴只取 `ADD` 之后第一个配对括号：`CHECK (...)` 的表达式、`KEY x (...)` 的列。
        # 不按 `;` 截断——升级脚本里那条语句是在单引号里的字符串（`IF(@exists = 0,
        # 'ALTER TABLE … (created_at)', 'DO 0')`），按分号截会把 `', 'DO 0')` 一起吃进来。
        rest = sql[match.end():]
        open_at = rest.find("(")
        if open_at < 0:
            tail = ""
        else:
            depth, cursor = 0, open_at
            while cursor < len(rest):
                if rest[cursor] == "(":
                    depth += 1
                elif rest[cursor] == ")":
                    depth -= 1
                    if depth == 0:
                        cursor += 1
                        break
                cursor += 1
            tail = rest[open_at:cursor]
        found.append((table, kind, name.lower(), normalize(tail)))
    return found


def expected(root):
    """代码里期望的对象 → {(表, 种类, 名字): {"tail": 原文, "file": 出处}}。"""
    found = {}
    for path in glob.glob(os.path.join(root, "**", "**", "src", "main", "java", "**", "*.java"),
                           recursive=True):
        if SKIP in path:
            continue
        relative = os.path.relpath(path, root)
        for literal in java_literals(read(path)):
            if "ALTER TABLE" not in literal.upper():
                continue
            for table, kind, name, tail in alter_objects(literal):
                found.setdefault((table, kind, name),
                                 {"tail": tail, "file": relative})
    return found


def baseline(root):
    """基线建表脚本里已建的对象 → {(表, 种类, 名字): 文件}。"""
    found = {}
    for path in sorted(glob.glob(os.path.join(root, BASE_DIR, "*.sql"))):
        text = SQL_COMMENT.sub("", read(path))
        relative = os.path.relpath(path, root)
        for match in CREATE.finditer(text):
            table = match.group(1).lower()
            depth, cursor = 1, match.end()
            while cursor < len(text) and depth:
                if text[cursor] == "(":
                    depth += 1
                elif text[cursor] == ")":
                    depth -= 1
                cursor += 1
            body = text[match.end():cursor]
            for definition in CONSTRAINT_DEF.finditer(body):
                found.setdefault((table, "constraint", definition.group(1).lower()), relative)
            for definition in KEY_DEF.finditer(body):
                found.setdefault((table, "index", definition.group(1).lower()), relative)
    return found


def upgrades(root):
    """升级脚本里的对象 → {(表, 种类, 名字): {"tail": 原文, "file": 出处}}。"""
    found = {}
    for path in sorted(glob.glob(os.path.join(root, UPGRADE_DIR, "*.sql"))):
        relative = os.path.relpath(path, root)
        text = SQL_COMMENT.sub("", read(path))
        for table, kind, name, tail in alter_objects(text):
            # 升级脚本里的 DDL 是 `PREPARE` 的字符串，`CHECK (... 'OUT' ...)` 里的单引号
            # 在字符串里写成两个，比对前先还原成一个，否则每条带字面量的 CHECK 都会假红。
            found.setdefault((table, kind, name),
                             {"tail": tail.replace("''", "'"), "file": relative})
    return found


def idempotency(root):
    """每个升级脚本里 (ALTER 条数, SET @exists 条数)。"""
    shapes = {}
    for path in sorted(glob.glob(os.path.join(root, UPGRADE_DIR, "*.sql"))):
        text = SQL_COMMENT.sub("", read(path))
        shapes[os.path.relpath(path, root)] = (len(ALTER.findall(text)),
                                               len(IDEMPOTENT.findall(text)))
    return shapes


def describe(key):
    table, kind, name = key
    return "%s.%s（%s）" % (table, name, "约束" if kind == "constraint" else "索引")


def run(root):
    problems = []
    expected_objects = expected(root)
    baseline_objects = baseline(root)
    upgrade_objects = upgrades(root)

    for key in sorted(expected_objects):
        item = expected_objects[key]
        if key not in baseline_objects:
            problems.append(
                "%s 在代码里被期望（%s），但基线建表脚本里没有它 —— 新库建完就缺，"
                "体检组件会一直报" % (describe(key), item["file"]))
        if key not in upgrade_objects:
            problems.append(
                "%s 在代码里被期望（%s），但 docs/sql/upgrade 下没有脚本建它 —— "
                "老库没有可执行路径，只能抄日志" % (describe(key), item["file"]))
        elif upgrade_objects[key]["tail"] != item["tail"]:
            problems.append(
                "%s 的升级语句与代码期望不一致（%s）：代码期望 `%s`，脚本里是 `%s`"
                % (describe(key), upgrade_objects[key]["file"],
                   item["tail"], upgrade_objects[key]["tail"]))

    for key in sorted(upgrade_objects):
        if key not in expected_objects:
            problems.append(
                "%s 被 %s 建出来，但代码里没有体检它 —— 野脚本，没人验证过跑没跑对"
                % (describe(key), upgrade_objects[key]["file"]))

    shapes = idempotency(root)
    for relative in sorted(shapes):
        alters, guards = shapes[relative]
        if alters > guards:
            problems.append(
                "%s 有 %d 条 ALTER 但只有 %d 处 SET @exists 判存 —— 重跑会撞 1061，"
                "发布窗口第二遍就红" % (relative, alters, guards))

    print("[upgrade-sql] 期望对象 %d 个、基线 %d 个、升级脚本 %d 个、"
          "升级脚本文件 %d 份、报出 %d 条"
          % (len(expected_objects), len(baseline_objects), len(upgrade_objects),
             len(shapes), len(problems)))
    if problems:
        for problem in problems:
            print("FAILED: " + problem)
        return 1
    return 0


FIXTURE_JAVA = """\
package demo;

/**
 * javadoc 里的 {@code ALTER TABLE ghost_tbl ADD KEY idx_doc (x)} 不算期望。
 */
class Schema {
    // 行注释里的 ALTER TABLE ghost2_tbl ADD KEY idx_line (x) 也不算
    static final String CONCAT = "ALTER TABLE t1 ADD KEY k1" + " (id);";
    static final String CHECK = "ALTER TABLE t1 ADD CONSTRAINT c1 CHECK (id > 0);";
}
"""

FIXTURE_JAVA_GHOST_INDEX = """\
package demo;

class Schema {
    static final String SQL = "ALTER TABLE t1 ADD KEY idx_ghost (id);";
}
"""

FIXTURE_JAVA_RENAMED = """\
package demo;

class Schema {
    static final String SQL = "ALTER TABLE t1 ADD CONSTRAINT c1 CHECK (id > 0);";
    static final String OTHER = "ALTER TABLE t1 ADD KEY idx_renamed (id);";
}
"""

FIXTURE_BASE = """\
CREATE TABLE IF NOT EXISTS `t1` (
  `id` INT NOT NULL,
  PRIMARY KEY (`id`),
  KEY k1 (id),
  CONSTRAINT c1 CHECK (id > 0)
);
"""

FIXTURE_BASE_MISSING = """\
CREATE TABLE IF NOT EXISTS `t1` (
  `id` INT NOT NULL,
  PRIMARY KEY (`id`)
);
"""

FIXTURE_UPGRADE = """\
SET @exists := (SELECT COUNT(*) FROM information_schema.STATISTICS
                WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 't1'
                  AND INDEX_NAME = 'k1');
SET @sql := IF(@exists = 0, 'ALTER TABLE t1 ADD KEY k1 (id)', 'DO 0');
PREPARE stmt FROM @sql;
EXECUTE stmt;
DEALLOCATE PREPARE stmt;

SET @exists := (SELECT COUNT(*) FROM information_schema.TABLE_CONSTRAINTS
                WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 't1'
                  AND CONSTRAINT_NAME = 'c1');
SET @sql := IF(@exists = 0, 'ALTER TABLE t1 ADD CONSTRAINT c1 CHECK (id > 0)', 'DO 0');
PREPARE stmt FROM @sql;
EXECUTE stmt;
DEALLOCATE PREPARE stmt;
"""

FIXTURE_UPGRADE_MISSING = """\
SET @exists := (SELECT COUNT(*) FROM information_schema.STATISTICS
                WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 't1'
                  AND INDEX_NAME = 'k1');
SET @sql := IF(@exists = 0, 'ALTER TABLE t1 ADD KEY k1 (id)', 'DO 0');
PREPARE stmt FROM @sql;
EXECUTE stmt;
DEALLOCATE PREPARE stmt;
"""

FIXTURE_UPGRADE_REORDERED = """\
SET @exists := (SELECT COUNT(*) FROM information_schema.TABLE_CONSTRAINTS
                WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 't1'
                  AND CONSTRAINT_NAME = 'c1');
SET @sql := IF(@exists = 0, 'ALTER TABLE t1 ADD CONSTRAINT c1 CHECK (0 < id)', 'DO 0');
PREPARE stmt FROM @sql;
EXECUTE stmt;
DEALLOCATE PREPARE stmt;

SET @exists := (SELECT COUNT(*) FROM information_schema.STATISTICS
                WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 't1'
                  AND INDEX_NAME = 'k1');
SET @sql := IF(@exists = 0, 'ALTER TABLE t1 ADD KEY k1 (id)', 'DO 0');
PREPARE stmt FROM @sql;
EXECUTE stmt;
DEALLOCATE PREPARE stmt;
"""

FIXTURE_UPGRADE_WILD = FIXTURE_UPGRADE + """
SET @exists := (SELECT COUNT(*) FROM information_schema.STATISTICS
                WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'ghost_tbl'
                  AND INDEX_NAME = 'idx_ghost');
SET @sql := IF(@exists = 0, 'ALTER TABLE ghost_tbl ADD KEY idx_ghost (x)', 'DO 0');
PREPARE stmt FROM @sql;
EXECUTE stmt;
DEALLOCATE PREPARE stmt;
"""

FIXTURE_UPGRADE_NO_GUARD = FIXTURE_UPGRADE + """
ALTER TABLE t1 ADD KEY k2 (id);
"""


def write_fixture(root, files):
    for relative, content in files.items():
        path = os.path.join(root, relative)
        os.makedirs(os.path.dirname(path), exist_ok=True)
        with open(path, "w", encoding="utf-8") as handle:
            handle.write(content)


def selftest():
    cases = []

    def case(name, files, expect_code, expect_text):
        cases.append((name, files, expect_code, expect_text))

    base_files = {
        os.path.join("docs", "sql", "base.sql"): FIXTURE_BASE,
        os.path.join("docs", "sql", "upgrade", "u1.sql"): FIXTURE_UPGRADE,
        os.path.join("svc", "src", "main", "java", "demo", "Schema.java"): FIXTURE_JAVA,
    }
    case("两侧齐，拼接与注释都能正确处理", base_files, 0, "报出 0 条")

    broken = dict(base_files)
    broken[os.path.join("docs", "sql", "upgrade", "u1.sql")] = FIXTURE_UPGRADE_MISSING
    case("升级脚本漏一条约束", broken, 1, "t1.c1（约束）")

    missing_base = dict(base_files)
    missing_base[os.path.join("docs", "sql", "base.sql")] = FIXTURE_BASE_MISSING
    case("基线脚本缺约束", missing_base, 1, "基线建表脚本里没有它")

    reordered = dict(base_files)
    reordered[os.path.join("docs", "sql", "upgrade", "u1.sql")] = FIXTURE_UPGRADE_REORDERED
    case("表达式换了写法", reordered, 1, "升级语句与代码期望不一致")

    renamed = dict(base_files)
    renamed[os.path.join("svc", "src", "main", "java", "demo", "Schema.java")] = FIXTURE_JAVA_RENAMED
    case("代码里的索引改名", renamed, 1, "t1.idx_renamed（索引）")

    wild = dict(base_files)
    wild[os.path.join("docs", "sql", "upgrade", "u1.sql")] = FIXTURE_UPGRADE_WILD
    case("升级脚本里有野 DDL", wild, 1, "野脚本")

    no_guard = dict(base_files)
    no_guard[os.path.join("docs", "sql", "upgrade", "u1.sql")] = FIXTURE_UPGRADE_NO_GUARD
    case("升级脚本缺判存外壳", no_guard, 1, "重跑会撞 1061")

    ghost = dict(base_files)
    ghost[os.path.join("svc", "src", "main", "java", "demo", "Schema.java")] = FIXTURE_JAVA_GHOST_INDEX
    case("代码里多一条索引，两侧都缺", ghost, 1, "idx_ghost")

    failures = 0
    for name, files, expect_code, expect_text in cases:
        root = tempfile.mkdtemp(prefix="upgrade-sql-")
        try:
            write_fixture(root, files)
            buffer = io.StringIO()
            with redirect_stdout(buffer):
                code = run(root)
            output = buffer.getvalue()
        finally:
            shutil.rmtree(root, ignore_errors=True)
        ok = code == expect_code and expect_text in output
        print("%s selftest: %s（退出 %d，%s）"
              % ("[OK]" if ok else "[FAIL]", name, code,
                 "命中预期" if expect_text in output else "没找到「%s」" % expect_text))
        if not ok:
            failures += 1
            print(output)

    print("[upgrade-sql] selftest %d 种，失败 %d 种" % (len(cases), failures))
    return 1 if failures else 0


def main():
    parser = argparse.ArgumentParser(add_help=True)
    parser.add_argument("--root", default=".")
    parser.add_argument("--selftest", action="store_true")
    args = parser.parse_args()
    if args.selftest:
        return selftest()
    return run(args.root)


if __name__ == "__main__":
    sys.exit(main())
