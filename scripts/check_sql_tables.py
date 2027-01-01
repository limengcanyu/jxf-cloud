#!/usr/bin/env python3
"""代码里写死的表名 ↔ `docs/sql/` 里的建表脚本。

同一份事实的两处：运维部署时执行的是 `docs/sql/*.sql`，运行期跑的是 Java 里的 SQL 字面
与 MyBatis 的 `mapper/*.xml`。中间没有编译器，也没有任何一步会把它们放在一起看。

表名写错（或者漏建表）的后果是**延迟触发**：服务正常启动、健康检查全绿、监控面板干净，
直到某个接口第一次走到那条 SQL，才 `Table 'xxx' doesn't exist`。如果这条 SQL 在定时任务
或归档路径里，可能几天都不被调用——那几天里「功能是好的」只是没人试过。

本仓不是假设出来的问题：`athena-component-mybatis-plus` 里曾有一整套第三方示例，
7 条 SQL 全是 `select ... from user`，而建表脚本里只有 `sys_user`（列名也对不上，示例要
`age` / `name`）。MyBatis-Plus 的 `mapper-locations` 默认是 `classpath*:/mapper/**/*.xml`，
所以**每个依赖该组件的服务**都会把那份 XML 加载并解析这些语句。

判据：

1. **硬**：Java 字符串字面里的 `FROM / INTO / UPDATE / JOIN <表名>`，该表名必须在
   `docs/sql/**/*.sql` 的 `CREATE TABLE` 里出现过。
2. **硬**：`mapper/*.xml` 里的同一批关键字同样要建过。
3. **白名单**：`information_schema` 这类系统库、`dual`、以及 `for update skip locked`
   被正则当成表名的词，不算；`docs/sql/sql-table-waivers.txt` 可登记确实不由本仓建的表
   （一行「表名 原因」），双向校验——登记的表后来又建了，报「豁免过期」。

用法：
    python3 scripts/check_sql_tables.py --root .
    python3 scripts/check_sql_tables.py --root . --selftest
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

CREATE = re.compile(r"create\s+table\s+(?:if\s+not\s+exists\s+)?[`\"]?([A-Za-z_]\w*)", re.I)
# 「关键字 + 表名」：只认这些动词后面紧跟的裸标识符，动态拼表名的（"FROM " + t）自然不匹配
TABLE_REF = re.compile(r"\b(?:from|into|update|join)\s+[`\"]?([A-Za-z_]\w*)", re.I)
SQL_HINT = re.compile(r"\b(?:select|insert|update|delete)\b", re.I)
# 被正则误当成表名的词：SQL 关键字、系统库、以及 `for update skip locked` 里的 skip
TABLE_NAME_ANNOTATION = re.compile(r'@TableName\(\s*(?:value\s*=\s*)?"([^"]+)"')
NOT_A_TABLE = {
    "select", "where", "set", "values", "dual", "table", "as", "on", "using",
    "information_schema", "performance_schema", "mysql", "sys", "skip", "nowait",
    "only", "left", "right", "inner", "outer", "cross", "lateral",
}
WAIVERS = os.path.join("docs", "sql", "sql-table-waivers.txt")
SKIP = os.sep + "target" + os.sep


def read(path):
    with open(path, encoding="utf-8", errors="ignore") as handle:
        return handle.read()


def created_tables(root):
    """建表脚本里的表名 → 出处。"""
    found = {}
    for path in glob.glob(os.path.join(root, "docs", "sql", "**", "*.sql"), recursive=True):
        for match in CREATE.finditer(read(path)):
            found[match.group(1).lower()] = os.path.relpath(path, root)
    return found


def string_literals(text):
    """Java 里可能是 SQL 的字符串字面：长度够、含动词，避免把日志文案当 SQL。"""
    for literal in re.findall(r'"([^"\n]{10,600})"', text):
        if SQL_HINT.search(literal):
            yield literal


def referenced_tables(root):
    """代码里写死的表名 → {出处: 次数}。"""
    refs = {}
    for path in glob.glob(os.path.join(root, "**", "*.java"), recursive=True):
        if SKIP in path:
            continue
        text = read(path)
        for literal in string_literals(text):
            for match in TABLE_REF.finditer(literal):
                name = match.group(1).lower()
                if name in NOT_A_TABLE:
                    continue
                refs.setdefault(name, {}).setdefault(os.path.relpath(path, root), 0)
                refs[name][os.path.relpath(path, root)] += 1
        # 实体注解也是表名的一处来源：MyBatis-Plus 用它生成 CRUD，写错同样第一次查才炸
        for match in TABLE_NAME_ANNOTATION.finditer(text):
            name = match.group(1).lower()
            refs.setdefault(name, {}).setdefault(os.path.relpath(path, root), 0)
            refs[name][os.path.relpath(path, root)] += 1
    for path in glob.glob(os.path.join(root, "**", "*.xml"), recursive=True):
        if SKIP in path:
            continue
        text = read(path)
        if "<mapper" not in text:
            continue
        for match in TABLE_REF.finditer(text):
            name = match.group(1).lower()
            if name in NOT_A_TABLE:
                continue
            refs.setdefault(name, {}).setdefault(os.path.relpath(path, root), 0)
            refs[name][os.path.relpath(path, root)] += 1
    return refs


def waivers(root):
    """豁免表名 → 原因。文件不存在就是没有豁免。"""
    path = os.path.join(root, WAIVERS)
    if not os.path.exists(path):
        return {}
    found = {}
    for number, line in enumerate(read(path).splitlines(), 1):
        line = line.strip()
        if not line or line.startswith("#"):
            continue
        parts = line.split(None, 1)
        if len(parts) < 2 or not parts[1].strip():
            raise SystemExit("%s:%d 每行要「表名 原因」两段" % (WAIVERS, number))
        found[parts[0].lower()] = parts[1].strip()
    return found


def run(root):
    problems = []
    tables = created_tables(root)
    refs = referenced_tables(root)
    waived = waivers(root)

    for name in sorted(refs):
        if name in tables or name in waived:
            continue
        where = "、".join(sorted(refs[name]))
        problems.append(
            "表 %s 在代码里被引用（%s），但 docs/sql 下的建表脚本里没有它 —— "
            "启动不报错，第一次走到这条 SQL 才 Table doesn't exist" % (name, where))

    for name in sorted(waived):
        if name in tables:
            problems.append("%s 里登记了 %s，但 docs/sql 里已经建了这张表：豁免过期，删掉这一行"
                            % (WAIVERS, name))

    print("[sql-tables] 建表 %d 张、代码引用 %d 个表名、未建表 %d 个、豁免 %d 条"
          % (len(tables), len(refs), len(problems), len(waived)))
    if problems:
        for problem in problems:
            print("FAILED: " + problem)
        return 1
    return 0


FIXTURE_SQL = """\
CREATE TABLE `order_tbl` (
  `id` BIGINT NOT NULL
);
"""

FIXTURE_JAVA_OK = """\
package demo;

class A {
    static final String SQL = "select id from order_tbl where id = ?";
}
"""

FIXTURE_JAVA_BAD = """\
package demo;

class B {
    static final String SQL = "select id from ghost_tbl where id = ?";
}
"""

FIXTURE_XML_BAD = """\
<?xml version="1.0" encoding="UTF-8" ?>
<mapper namespace="demo.GhostMapper">
    <select id="one">select id from ghost2_tbl where id = #{id}</select>
</mapper>
"""


def write_fixture(root, sql=None, java_ok=None, java_bad=None, xml_bad=None, waiver=None):
    os.makedirs(os.path.join(root, "docs", "sql"), exist_ok=True)
    os.makedirs(os.path.join(root, "src"), exist_ok=True)
    os.makedirs(os.path.join(root, "mapper"), exist_ok=True)
    with open(os.path.join(root, "docs", "sql", "order.sql"), "w", encoding="utf-8") as handle:
        handle.write(FIXTURE_SQL if sql is None else sql)
    with open(os.path.join(root, "src", "A.java"), "w", encoding="utf-8") as handle:
        handle.write(FIXTURE_JAVA_OK if java_ok is None else java_ok)
    with open(os.path.join(root, "src", "B.java"), "w", encoding="utf-8") as handle:
        handle.write(FIXTURE_JAVA_BAD if java_bad is None else java_bad)
    with open(os.path.join(root, "mapper", "GhostMapper.xml"), "w", encoding="utf-8") as handle:
        handle.write(FIXTURE_XML_BAD if xml_bad is None else xml_bad)
    if waiver is not None:
        with open(os.path.join(root, WAIVERS), "w", encoding="utf-8") as handle:
            handle.write(waiver)


def case(title, expect, **kwargs):
    tmp = tempfile.mkdtemp(prefix="sql-tables-")
    try:
        write_fixture(tmp, **kwargs)
        buffer = io.StringIO()
        with redirect_stdout(buffer):
            code = run(tmp)
        text = buffer.getvalue()
        fired = text.count("FAILED")
        if (code != 0) != (expect > 0) or fired != expect:
            print("[sql-tables] 自测「%s」→ 期望报 %d 条，实际 %d 条（exit=%d）"
                  % (title, expect, fired, code))
            print(text)
            return False
        print("[sql-tables] 自测「%s」→ %d 条，符合预期" % (title, fired))
        return True
    finally:
        shutil.rmtree(tmp, ignore_errors=True)


def selftest():
    ok = True

    # 基线：Java 指向已建的表，另有一处 Java 与一处 XML 指向没建的表
    ok &= case("两处未建表", 2)

    # 只留 Java 那条
    ok &= case("XML 也指向已建表", 1,
               xml_bad=FIXTURE_XML_BAD.replace("ghost2_tbl", "order_tbl"))

    # 豁免生效
    ok &= case("豁免登记了 ghost_tbl", 1, waiver="ghost_tbl 外部库的表，不在本仓建\n")

    # 豁免过期：表已经建了，还登记着（ghost2_tbl 仍未建，所以共 2 条）
    ok &= case("豁免过期", 2,
               sql=FIXTURE_SQL + "CREATE TABLE `ghost_tbl` (`id` BIGINT);\n",
               waiver="ghost_tbl 外部库的表，不在本仓建\n")

    # for update skip locked 不该被当成表名 skip：仍是基线那 2 条，多一条就是误判
    ok &= case("skip locked 不算表名", 2,
               java_ok=FIXTURE_JAVA_OK.replace(
                   "select id from order_tbl where id = ?",
                   "select id from order_tbl where id = ? for update skip locked"))

    # 日志文案里的 from 不是 SQL：没有动词的字符串不参与，仍是基线那 2 条
    ok &= case("日志文案不算 SQL", 2,
               java_ok=FIXTURE_JAVA_OK.replace(
                   "select id from order_tbl where id = ?",
                   "订单从 ghost3_tbl 里取，按 id"))

    # 实体注解也是表名的一处来源：@TableName 指向未建表，同样是 2 + 1 条
    ok &= case("@TableName 指向未建表", 3,
               java_ok=FIXTURE_JAVA_OK.replace(
                   "class A {",
                   '@TableName("ghost4_tbl")\nclass A {'))

    if ok:
        print("[sql-tables] 自测通过")
        return 0
    return 1


def main():
    parser = argparse.ArgumentParser(description="代码里写死的表名 ↔ docs/sql 建表脚本")
    parser.add_argument("--root", default=".")
    parser.add_argument("--selftest", action="store_true", help="用临时 fixture 故意改坏，必须报错")
    args = parser.parse_args()
    if args.selftest:
        sys.exit(selftest())
    sys.exit(run(os.path.abspath(args.root)))


if __name__ == "__main__":
    main()
