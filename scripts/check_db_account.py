#!/usr/bin/env python3
"""服务连库用的账号必须从清单里取，且清单里不许是数据库管理员。

`monitor/athena-alert-service/src/main/resources/application.yml` 写的是
`username: ${DB_USER:root}`、`password: ${DB_PASSWORD:root}`，而 `deploy/kubernetes/10-config.yaml`
的 Secret 只提供 `DB_USERNAME` 与 `DB_PASSWORD`。名字差一个字母，后果很具体：

- alert 在 k8s 下永远拿不到注入的用户名，回退 `root`；
- 密码倒是有注入，所以它用 `root` + 真密码连上了库，健康检查全绿；
- 哪天把 Secret 的 `DB_USERNAME` 换成非 root（这正是该做的事），其余四个服务跟着换，
  **只有 alert 还拿 root 连**——换账号这件事在它身上静默不生效。

这是「同一件事两处各写一遍」的又一例：清单说「用户名在这里」，配置说「我读的是另一个名字」。
而且清单里那个值本身是 `root`：`check_placeholders.py` 判的是「占位写法有没有换」，`root`
不是占位写法，它永远绿。

判据：

1. `spring.datasource.username` 必须写成 `${VAR:默认}`，`VAR` 必须是清单 Secret 真提供的
   key（现在是 `DB_USERNAME`）；写死字符串、或读了别的名字，都算「注入对它无效」；
2. Secret 的 `DB_USERNAME` 不许是数据库管理员默认名（`root` / `admin` / `sa` / `postgres` /
   `mysql` / `dba` / `sys` / `administrator`），要留在演示环境时写 `# db-account-ok: 原因`；
3. `DB_USERNAME` 与 `DB_PASSWORD` 必须成对出现在同一个 Secret 里（缺一个就是靠驱动默认值连库），
   且两者不许同值（把密码写进用户名）；
4. `DB_USERNAME` 的值必须在 `docs/sql/account.sql` 里有一条 `CREATE USER`——账号从哪来要能查，
   不许是清单里凭空写的一个名字。

只看 `stringData`：`data:` 是 base64，人在清单里看不出是什么账号，改用 `stringData`。

用法：
    python3 scripts/check_db_account.py --root .
    python3 scripts/check_db_account.py --root . --selftest
"""

import argparse
import glob
import os
import re
import sys

ADMIN_NAMES = {"root", "admin", "sa", "postgres", "mysql", "dba", "sys", "administrator"}
WAIVER = re.compile(r"db-account-ok:\s*\S+")
PLACEHOLDER = re.compile(r"^\$\{(\w+)(?::([^}]*))?\}$")
ACCOUNT_SQL = os.path.join("docs", "sql", "account.sql")
CREATE_USER = re.compile(r"CREATE\s+USER\s+(?:IF\s+NOT\s+EXISTS\s+)?[`'\"]?(\w+)[`'\"]?\s*@", re.IGNORECASE)
APP_YML = os.path.join("*", "*", "src", "main", "resources", "application.yml")


def read_lines(path):
    with open(path, encoding="utf-8", errors="replace") as handle:
        return handle.read().splitlines()


def indent_of(line):
    return len(line) - len(line.lstrip())


def strip_comment(text):
    """去掉行尾注释（不处理引号里的 #，本仓库的配置里没有这种写法）。"""
    index = text.find("#")
    return text if index < 0 else text[:index]


def datasource_creds(path):
    """只收 `datasource:` 块内的 username / password，eureka 下的同名 key 不误报。"""
    found = []
    block = None
    for number, raw in enumerate(read_lines(path), 1):
        text = raw.strip()
        if not text or text.startswith("#"):
            continue
        indent = indent_of(raw)
        if block is not None and indent <= block:
            block = None
        if text.startswith("datasource:"):
            block = indent
            continue
        if block is None:
            continue
        match = re.match(r"^(username|password):\s*(.+?)\s*$", strip_comment(text))
        if match:
            found.append((number, match.group(1), match.group(2).strip().strip("\"'")))
    return found


def secrets(root):
    """返回 ({(file, key): (value, line, waivered)}, errors)。"""
    entries = {}
    errors = []
    for path in sorted(glob.glob(os.path.join(root, "deploy", "kubernetes", "*.yaml"))):
        rel = os.path.relpath(path, root)
        lines = read_lines(path)
        is_secret = False
        block = None
        for number, raw in enumerate(lines, 1):
            text = raw.strip()
            if text.startswith("kind: Secret"):
                is_secret = True
                continue
            if not is_secret:
                continue
            if text.startswith("data:") and not text.startswith("stringData:"):
                errors.append("{}:{}: Secret 用的是 `data:`（base64），人在清单里看不出是哪个账号"
                              "——改用 `stringData:`".format(rel, number))
                block = None
                continue
            indent = indent_of(raw)
            if block is not None and text and indent <= block:
                block = None
            if text.startswith("stringData:"):
                block = indent
                continue
            if block is None or not text or text.startswith("#"):
                continue
            match = re.match(r"^(\w+):\s*(.*?)\s*$", strip_comment(text))
            if not match:
                continue
            key, value = match.group(1), match.group(2).strip().strip("\"'")
            entries[(rel, key)] = (value, number, bool(WAIVER.search(raw)))
    return entries, errors


def check(root):
    errors = []
    entries, secret_errors = secrets(root)
    errors.extend(secret_errors)

    user_keys = {key for (_, key) in entries if key.endswith("USERNAME") or key.endswith("_USER")}
    if not user_keys:
        errors.append("deploy/kubernetes: 没有找到任何一个用户名 key（DB_USERNAME）——判据会全部空转")
        user_keys = {"DB_USERNAME"}

    # 判据 1：datasource.username 必须从清单真提供的 key 取
    # `*/*/...` 已经覆盖 services/<svc> 与 monitor/<svc> 两层，去重一次防止重复报同一处
    ymls = sorted(set(glob.glob(os.path.join(root, APP_YML))))
    counted = 0
    for path in ymls:
        rel = os.path.relpath(path, root)
        for number, key, value in datasource_creds(path):
            if key != "username":
                continue
            counted += 1
            match = PLACEHOLDER.match(value)
            if not match:
                errors.append("{}:{}: 用户名写死成 `{}`——清单换账号时它不会跟着变，写 `${}:默认值`"
                              .format(rel, number, value, sorted(user_keys)[0]))
                continue
            if match.group(1) not in user_keys:
                errors.append("{}:{}: 读的是 `${{{}}}`，而清单 Secret 提供的是 {}"
                              "——名字差一个字母，注入在它身上永远不生效"
                              .format(rel, number, match.group(1), " / ".join(sorted(user_keys))))
    if not counted:
        errors.append("没有找到任何 spring.datasource.username——判据会全部空转")

    user_entry = None
    for (path, key), (value, line, waived) in entries.items():
        if key in user_keys:
            user_entry = (path, key, value, line, waived)
            break
    if user_entry is None:
        errors.append("deploy/kubernetes: Secret 里没有读得到的用户名 key——判据 2/3/4 无从判断")
        return counted, "", 0, errors
    rel, key, user_value, user_line, user_waived = user_entry

    # 判据 2：Secret 里的用户名不许是管理员默认名
    if user_value.strip().lower() in ADMIN_NAMES and not user_waived:
        errors.append("{}:{}: `{}: {}` 是数据库管理员账号——业务服务不该拿它连库；"
                      "建一个业务账号（见 docs/sql/account.sql），演示环境要留着就写 `# db-account-ok: 原因`"
                      .format(rel, user_line, key, user_value))

    # 判据 3：成对、且不同值
    password_keys = [k for (_, k) in entries if k == "DB_PASSWORD"]
    if not password_keys:
        errors.append("{}: Secret 里没有 DB_PASSWORD——用户名有了、密码没有，就会靠驱动默认值连库"
                      .format(rel))
    else:
        for (path, pkey), (pvalue, pline, _) in entries.items():
            if pkey == "DB_PASSWORD" and pvalue and pvalue == user_value:
                errors.append("{}:{}: DB_PASSWORD 与 DB_USERNAME 同值（`{}`）——密码写进了用户名"
                              .format(path, pline, pvalue))

    # 判据 4：账号必须在 docs/sql/account.sql 里建过（豁免了管理员账号时不必有出处——
    # 管理员是库自带的，没有「建账号」这一步）
    account_path = os.path.join(root, ACCOUNT_SQL)
    created = set()
    if os.path.exists(account_path):
        created = {m.group(1) for m in (CREATE_USER.search(line) for line in read_lines(account_path)) if m}
    if user_waived:
        pass
    elif not os.path.exists(account_path):
        errors.append("{}: 不存在——清单里的账号 `{}` 没有建账号的出处".format(ACCOUNT_SQL, user_value))
    elif user_value and user_value not in created:
        errors.append("{}: 清单用 `{}` 连库，但这里没有它的 CREATE USER（现有：{}）"
                      .format(ACCOUNT_SQL, user_value, " / ".join(sorted(created)) or "无"))
    return counted, user_value, len(created), errors


GOOD_YML = """spring:
  datasource:
    url: jdbc:mysql://${DB_HOST:localhost}:3306/db
    username: ${DB_USERNAME:root}
    password: ${DB_PASSWORD:}
  cloud:
    eureka:
      client:
        username: nobody
"""

SECRET_OK = """apiVersion: v1
kind: Secret
metadata:
  name: athena-secret
type: Opaque
stringData:
  DB_USERNAME: athena
  DB_PASSWORD: change-me
"""

ACCOUNT_OK = """CREATE USER IF NOT EXISTS 'athena'@'%' IDENTIFIED BY 'x';
GRANT SELECT ON db.* TO 'athena'@'%';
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
            return check(tmp)[3]

    base = {
        "services/x/src/main/resources/application.yml": GOOD_YML,
        "deploy/kubernetes/10-config.yaml": SECRET_OK,
        ACCOUNT_SQL: ACCOUNT_OK,
    }

    def variant(name, text):
        files = dict(base)
        files[name] = text
        return files

    cases = [
        ("一致", base, False),
        ("读的是 DB_USER", variant("monitor/athena-alert/src/main/resources/application.yml",
                                   GOOD_YML.replace("DB_USERNAME", "DB_USER")), True),
        ("用户名写死", variant("services/x/src/main/resources/application.yml",
                              GOOD_YML.replace("${DB_USERNAME:root}", "root")), True),
        ("Secret 是 root", variant("deploy/kubernetes/10-config.yaml",
                                   SECRET_OK.replace("DB_USERNAME: athena", "DB_USERNAME: root")), True),
        ("root 但写了豁免", variant("deploy/kubernetes/10-config.yaml",
                                 SECRET_OK.replace("DB_USERNAME: athena", "DB_USERNAME: root  # db-account-ok: 演示环境")),
         False),
        ("缺 DB_PASSWORD", variant("deploy/kubernetes/10-config.yaml",
                                   "apiVersion: v1\nkind: Secret\nstringData:\n  DB_USERNAME: athena\n"), True),
        ("密码与用户名同值", variant("deploy/kubernetes/10-config.yaml",
                                 SECRET_OK.replace("DB_PASSWORD: change-me", "DB_PASSWORD: athena")), True),
        ("account.sql 里没有这个账号", variant(ACCOUNT_SQL, "CREATE USER 'other'@'%';\n"), True),
        ("account.sql 不存在", base, True),
        ("Secret 用 data:", variant("deploy/kubernetes/10-config.yaml",
                                    "apiVersion: v1\nkind: Secret\ndata:\n  DB_USERNAME: YXRoZW5h\n"), True),
        ("eureka 下的 username 不误报", variant("services/x/src/main/resources/application.yml",
                                          GOOD_YML.replace("username: nobody", "username: root")), False),
    ]
    for case in cases:
        name, files, should_fail = case
        if name == "account.sql 不存在":
            files = {k: v for k, v in files.items() if k != ACCOUNT_SQL}
        errors = run(files)
        if should_fail and not errors:
            print("[db-account] FAILED 自测：{} 应该报错却放过了".format(name))
            return 1
        if not should_fail and errors:
            print("[db-account] FAILED 自测：{} 不该报错却报了 {}".format(name, errors))
            return 1
    print("[db-account] 自测 OK（一致 / DB_USER / 写死用户名 / root / root 带豁免 / 缺密码 / "
          "密码同值 / 账号无出处 / account.sql 缺失 / data: 写法 / eureka 不误报 十一种都判对）")
    return 0


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--root", default=".")
    parser.add_argument("--selftest", action="store_true")
    args = parser.parse_args()

    if args.selftest:
        return selftest()

    counted, user_value, created, errors = check(args.root)
    print("[db-account] {} 处 datasource.username，清单账号 `{}`，account.sql 里 {} 个账号"
          .format(counted, user_value, created))
    if errors:
        for item in errors:
            print("[db-account] FAILED " + item)
        return 1
    print("[db-account] OK")
    return 0


if __name__ == "__main__":
    sys.exit(main())
