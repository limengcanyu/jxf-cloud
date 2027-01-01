#!/usr/bin/env python3
"""清单里的回填 SQL，与 `docs/sql/*.sql` 的建表语句，是同一份表结构的两个用法。

`deploy/kubernetes/45-point-backfill.yaml` 的 ConfigMap 里存着一段 SQL，直接 INSERT 进
`point_lot`、从 `point_tbl` 取数。列名对不对、NOT NULL 的列有没有漏，**没有任何东西在检**：

- `[k8s]` 只做清单结构校验 + 客户端 dry-run，看不懂 SQL 语义；
- MySQL 只在真正执行时才会报 `Unknown column 'xxx'` / `Field 'xxx' doesn't have a default value`；
- 而这个 Job 是**上线时手动跑一次**的（`backoffLimit: 0`，失败就停），跑的时候没人盯着运维窗口以外的东西。

所以只要有人给 `point_lot` 加一个 NOT NULL 列（`version`、`source`、`lot_no` 之类），回填就会在
集群里炸掉，而 CI 全绿。本仓的 `point_lot` 正是会演进的那张表（第 23 件引入，之后加过
`message_id` 的语义注释与索引）。

判据（对 `deploy/kubernetes/*.yaml` 里所有 SQL 块）：

1. **硬**：`INSERT INTO <表>(…)` 的目标表必须在 `docs/sql/*.sql` 里有 `CREATE TABLE`。
2. **硬**：`INSERT` 列清单里的每个列必须在该表里存在（写错列名 = 运行时 `Unknown column`）。
3. **硬**：该表里「`NOT NULL`、没有 `DEFAULT`、不是 `AUTO_INCREMENT`」的列，必须全部出现在
   `INSERT` 列清单里——漏一个就是 `Field 'x' doesn't have a default value`。
4. **硬**：`<别名>.<列>` 形式引用的列（`FROM point_tbl p` 之后的 `p.count`），必须存在于该别名
   指向的表里。

明确不做：

- **不校验 SQL 的类型匹配与函数**（`CONCAT`、`NOW(3)` 这些是 MySQL 的事，静态判不准）。
- **不校验 `WHERE` 的语义**（「只补没有批次的账户」这类逻辑对不对，只有真跑才知道）。
- **不连库**：这是静态检查；真实执行靠 `docs/runbook.md` 里的手工步骤。
- **不管 `docs/Kubernetes/` 下的历史导出清单**：那是只作参考的旧文件，第 63 件已归入 vendored。

用法：
    python3 scripts/check_backfill_sql.py --root .
    python3 scripts/check_backfill_sql.py --root . --selftest   # 自测：故意改坏必须报错
"""

import argparse
import glob
import os
import re
import shutil
import sys
import tempfile

SQL_DIR = "docs/sql"
MANIFESTS = "deploy/kubernetes"

try:
    import yaml
except ImportError:  # pragma: no cover - 环境问题，直接说清楚
    print("[backfill-sql] 需要 PyYAML：pip3 install pyyaml")
    sys.exit(2)

CREATE = re.compile(r"CREATE\s+TABLE\s+(?:IF\s+NOT\s+EXISTS\s+)?`?(\w+)`?\s*\(", re.I)


def strip_comments(text):
    """去掉 `--` 行注释，保留字符串里的内容（这些 SQL 里没有 `--` 出现在字符串中的情况）。"""
    return "\n".join(line.split("--")[0] for line in text.splitlines())


def parse_tables(root):
    """{表名: {列名: {"not_null": bool, "default": bool, "auto": bool}}}。"""
    tables = {}
    for path in sorted(glob.glob(os.path.join(root, SQL_DIR, "*.sql"))):
        text = strip_comments(open(path, encoding="utf-8").read())
        for match in CREATE.finditer(text):
            name = match.group(1)
            # 从 `(` 起配对括号，取到表定义结束
            depth, pos, start = 1, match.end(), match.end()
            while pos < len(text) and depth:
                if text[pos] == "(":
                    depth += 1
                elif text[pos] == ")":
                    depth -= 1
                pos += 1
            body = text[start:pos - 1]
            columns = {}
            for raw in body.splitlines():
                line = raw.strip().rstrip(",").strip()
                if not line or line.startswith(("PRIMARY", "UNIQUE", "KEY", "INDEX", "CONSTRAINT",
                                                "FOREIGN", "CHECK", "ENGINE")):
                    continue
                col = re.match(r"`?(\w+)`?\s+[A-Za-z]", line)
                if not col:
                    continue
                columns[col.group(1)] = {
                    "not_null": bool(re.search(r"\bNOT\s+NULL\b", line, re.I)),
                    "default": bool(re.search(r"\bDEFAULT\b", line, re.I)),
                    "auto": bool(re.search(r"\bAUTO_INCREMENT\b", line, re.I)),
                }
            tables[name] = columns
    return tables


def sql_blocks(root):
    """清单里所有像 SQL 的文本块：[(文件, 位置, 文本)]。"""
    blocks = []
    for path in sorted(glob.glob(os.path.join(root, MANIFESTS, "*.yaml"))):
        try:
            docs = [doc for doc in yaml.safe_load_all(open(path, encoding="utf-8")) if doc]
        except Exception as exc:  # noqa: BLE001 - 校验脚本，语法错误要原样报出来
            print("[backfill-sql] FAILED %s 解析失败：%s" % (os.path.basename(path), exc))
            continue
        for doc in docs:
            if doc.get("kind") == "ConfigMap":
                for key, value in (doc.get("data") or {}).items():
                    if str(key).endswith(".sql") and isinstance(value, str):
                        blocks.append((path, "ConfigMap %s 的 %s"
                                       % (doc.get("metadata", {}).get("name"), key), value))
            template = (doc.get("spec") or {}).get("template") or {}
            for container in ((template.get("spec") or {}).get("containers") or []):
                pieces = list(container.get("args") or []) + list(container.get("command") or [])
                for piece in pieces:
                    if isinstance(piece, str) and re.search(r"\b(INSERT\s+INTO|SELECT)\b", piece, re.I):
                        blocks.append((path, "容器 %s 的命令" % container.get("name"), piece))
    return blocks


def run(root):
    errors = []
    tables = parse_tables(root)
    blocks = sql_blocks(root)
    inserts = 0
    refs = 0

    for path, where, text in blocks:
        sql = strip_comments(text)
        place = "%s 的 %s" % (os.path.relpath(path, root).replace(os.sep, "/"), where)

        # 别名 → 表名。只认 `FROM <表> <别名>`（叶子查询），够这些回填脚本用
        aliases = {alias: table for table, alias in
                   re.findall(r"\bFROM\s+`?(\w+)`?\s+`?(\w+)`?", sql, re.I)
                   if table in tables}

        # 判据 1、2、3：INSERT 的目标表与列
        for match in re.finditer(r"INSERT\s+INTO\s+`?(\w+)`?\s*\(([^)]*)\)", sql, re.I):
            inserts += 1
            table, raw_columns = match.group(1), match.group(2)
            if table not in tables:
                errors.append("%s 往 `%s` 插数，而 %s/*.sql 里没有这张表的 CREATE TABLE"
                              % (place, table, SQL_DIR))
                continue
            columns = [item.strip().strip("`") for item in raw_columns.split(",") if item.strip()]
            known = tables[table]
            unknown = [column for column in columns if column not in known]
            for column in unknown:
                errors.append("%s 的 INSERT 列 `%s` 在 `%s` 里不存在（运行时 Unknown column）"
                              % (place, column, table))
            # 列清单本身不可信（有拼错的）时不再判「漏了必填列」——那只会把同一条错误说两遍
            required = {name for name, meta in known.items()
                        if meta["not_null"] and not meta["default"] and not meta["auto"]}
            missing = sorted(required - set(columns)) if not unknown else []
            if missing:
                errors.append("%s 的 INSERT 漏了 `%s` 的必填列 %s（NOT NULL 且无 DEFAULT，"
                              "运行时报 Field ... doesn't have a default value）"
                              % (place, table, "、".join("`%s`" % name for name in missing)))

        # 判据 4：别名.列
        for alias, column in re.findall(r"\b(\w+)\.(\w+)\b", sql):
            if alias not in aliases:
                continue
            refs += 1
            table = aliases[alias]
            if column not in tables.get(table, {}):
                errors.append("%s 引用 `%s.%s`，而 `%s` 里没有这一列"
                              % (place, alias, column, table))

    stats = {"blocks": len(blocks), "tables": len(tables), "inserts": inserts, "refs": refs}
    return errors, stats


# ---------------------------------------------------------------- 自测

FIXTURE_SQL = """CREATE TABLE IF NOT EXISTS demo_lot
(
    id         BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
    code       VARCHAR(64)     NOT NULL,
    total      INT             NOT NULL,
    remaining  INT             NOT NULL DEFAULT 0,
    expire_at  DATETIME(3)     NULL,
    created_at DATETIME(3)     NOT NULL,
    PRIMARY KEY (id)
);

CREATE TABLE IF NOT EXISTS demo_account
(
    id    INT UNSIGNED NOT NULL AUTO_INCREMENT,
    code  VARCHAR(64)  NOT NULL,
    count INT          NOT NULL DEFAULT 0,
    PRIMARY KEY (id)
);
"""

FIXTURE_MANIFEST = """apiVersion: v1
kind: ConfigMap
metadata:
  name: demo-backfill
data:
  backfill.sql: |
    INSERT INTO demo_lot(code, total, expire_at, created_at)
    SELECT a.code, a.count, NULL, NOW(3) FROM demo_account a
    WHERE a.count > 0;
---
apiVersion: batch/v1
kind: Job
metadata:
  name: demo
spec:
  template:
    spec:
      containers:
        - name: backfill
          args:
            - |
              SELECT COUNT(*) FROM demo_account a WHERE a.count > 0;
"""


def write_fixture(root, sql=FIXTURE_SQL, manifest=FIXTURE_MANIFEST):
    for rel_path, body in ((os.path.join(SQL_DIR, "demo.sql"), sql),
                           (os.path.join(MANIFESTS, "demo.yaml"), manifest)):
        path = os.path.join(root, rel_path)
        os.makedirs(os.path.dirname(path), exist_ok=True)
        with open(path, "w", encoding="utf-8") as handle:
            handle.write(body)


def case(title, expected, **kwargs):
    tmp = tempfile.mkdtemp(prefix="backfill-sql-")
    try:
        write_fixture(tmp, **kwargs)
        errors, _ = run(tmp)
        if len(errors) != expected:
            print("[backfill-sql] FAILED 自测「%s」：期望 %d 条，实际 %d 条"
                  % (title, expected, len(errors)))
            for line in errors:
                print("    " + line)
            return False
        print("[backfill-sql] 自测「%s」→ %d 条，符合预期" % (title, len(errors)))
        return True
    finally:
        shutil.rmtree(tmp, ignore_errors=True)


def selftest():
    ok = True
    ok &= case("全对", 0)
    # 给表加一个 NOT NULL 列但 INSERT 没补 → 1 条
    ok &= case("表加了必填列", 1, sql=FIXTURE_SQL.replace(
        "    remaining  INT             NOT NULL DEFAULT 0,",
        "    remaining  INT             NOT NULL DEFAULT 0,\n"
        "    lot_no     VARCHAR(32)     NOT NULL,"))
    # INSERT 列名写错 → 1 条
    ok &= case("INSERT 列名写错", 1, manifest=FIXTURE_MANIFEST.replace(
        "INSERT INTO demo_lot(code, total", "INSERT INTO demo_lot(code, totl"))
    # INSERT 漏掉必填列 → 1 条
    ok &= case("INSERT 漏必填列", 1, manifest=FIXTURE_MANIFEST.replace(
        "code, total, expire_at", "code, expire_at"))
    # 别名引用了不存在的列 → 1 条
    ok &= case("别名引用不存在的列", 1, manifest=FIXTURE_MANIFEST.replace(
        "SELECT a.code, a.count", "SELECT a.code, a.balanc"))
    # 目标表不存在 → 1 条
    ok &= case("目标表不存在", 1, manifest=FIXTURE_MANIFEST.replace(
        "INSERT INTO demo_lot(", "INSERT INTO demo_lots("))
    # 可空列 / 有默认值的列不写也不报
    ok &= case("可空与带默认的列可以不写", 0, manifest=FIXTURE_MANIFEST.replace(
        "code, total, expire_at, created_at", "code, total, created_at"))
    # 注释里的 INSERT 不算
    ok &= case("注释里的 INSERT 不算", 0, manifest=FIXTURE_MANIFEST.replace(
        "  backfill.sql: |", "  backfill.sql: |\n    -- INSERT INTO demo_lot(nope) SELECT 1;"))
    if ok:
        print("[backfill-sql] 自测通过")
        return 0
    print("[backfill-sql] 自测未通过")
    return 1


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--root", default=".")
    parser.add_argument("--selftest", action="store_true")
    args = parser.parse_args()
    root = os.path.abspath(args.root)
    if args.selftest:
        return selftest()

    errors, stats = run(root)
    for line in errors:
        print("[backfill-sql] FAILED %s" % line)
    print("[backfill-sql] SQL 块 %d 个、建表 %d 张、INSERT %d 条、列引用 %d 处；报出 %d 条"
          % (stats["blocks"], stats["tables"], stats["inserts"], stats["refs"], len(errors)))
    return 1 if errors else 0


if __name__ == "__main__":
    sys.exit(main())
