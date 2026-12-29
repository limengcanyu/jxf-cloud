#!/usr/bin/env python3
"""测试连库没有读超时，库不响应时构建就永远不结束。

第 75 件把「容器在测试执行期间被删」钉成了秒级失败（连接被拒，每条用例 0.01～0.08 秒）。
但容器还在、只是不响应的时候，形状完全不同：把容器 `docker pause` 住之后 82 秒里日志一行没涨、
一条用例都没失败，`unpause` 之后 5 秒自己接着跑。这不是慢，是真的在等，而且没有上限。

原因是两层都没有闸门：

- 测试连库用 `DriverManagerDataSource` + `MYSQL.getJdbcUrl()`，而 MySQL 驱动的 `socketTimeout`
  默认是 0——无限等；全仓库原先 `socketTimeout` / `connection-timeout` 0 处；
- 根 `pom.xml` 里也没有 `maven-surefire-plugin` 的 `forkedProcessTimeoutInSeconds`。

于是容器冻结 → 查询挂住 → 用例不结束 → 构建不结束：本地挂到手动 Ctrl+C，CI 挂到 job 的 6 小时
上限。而第 75 件的自动重跑是在「构建失败之后」看日志触发的——挂住的构建永远不会失败，也就永远
走不到那一步。

修法是在 48 处 `new MySQLContainer(...)` 的链上统一补两个 `withUrlParam`，让「无限等」变成
「有限等」，超时抛出的 `Communications link failure ... Read timed out` 正好命中第 75 件已有的
triage 判据，接上自动重跑。

本脚本守的是「以后新写的测试类不会漏这一行」，三条判据：

1. 每个 `new MySQLContainer(...)` 的语句链上必须有 `connectTimeout` 与 `socketTimeout` 两个
   `withUrlParam`——容器构造是复制来的模板，漏一行不会有任何地方报错（默认值合法）；
2. 两个值必须是 5000 / 60000——「我这条查询慢，写 300000」会把兜底废掉；口径一致才谈得上
   「超过这个数就是环境不对，不是代码慢」；
3. 不许 `withUrl("jdbc:mysql://...")` 自己拼 URL 绕过——自己拼的 URL 里带不带超时无从检查，
   等于把判据 1 变成可绕过的。

用法：
    python3 scripts/check_test_timeouts.py --root .
    python3 scripts/check_test_timeouts.py --root . --selftest
"""

import argparse
import glob
import os
import sys

MARKER = "new MySQLContainer("

CONNECT_PARAM = "connectTimeout"
SOCKET_PARAM = "socketTimeout"
CONNECT_VALUE = "5000"
SOCKET_VALUE = "60000"


def statements(text):
    """切出每个 `new MySQLContainer(` 所在的完整语句（链式调用跨行，括号内不切）。"""
    out = []
    start = 0
    while True:
        idx = text.find(MARKER, start)
        if idx < 0:
            return out
        depth = 0
        i = idx
        while i < len(text):
            ch = text[i]
            if ch == "(":
                depth += 1
            elif ch == ")":
                depth -= 1
            elif ch == ";" and depth <= 0:
                break
            i += 1
        out.append((idx, text[idx:i + 1]))
        start = i + 1


def line_of(text, offset):
    return text.count("\n", 0, offset) + 1


def param_value(segment, name):
    """取出 `withUrlParam("name", "value")` 里的 value；没有这个参数返回 None。"""
    needle = 'withUrlParam("{}",'.format(name)
    idx = segment.find(needle)
    if idx < 0:
        return None
    i = idx + len(needle)
    while i < len(segment) and segment[i] in " \t":
        i += 1
    if i >= len(segment) or segment[i] != '"':
        return ""
    j = segment.find('"', i + 1)
    if j < 0:
        return ""
    return segment[i + 1:j]


def java_files(root):
    files = []
    for dirpath, dirnames, filenames in os.walk(root):
        dirnames[:] = [d for d in dirnames if d not in ("target", ".git", "node_modules")]
        for name in filenames:
            if name.endswith(".java"):
                files.append(os.path.join(dirpath, name))
    return sorted(files)


def check(root):
    containers = 0
    files = set()
    errors = []
    for path in java_files(root):
        try:
            text = open(path, encoding="utf-8", errors="replace").read()
        except OSError:
            continue
        if MARKER not in text:
            continue
        rel = os.path.relpath(path, root)
        for offset, segment in statements(text):
            containers += 1
            files.add(rel)
            where = "{}:{}".format(rel, line_of(text, offset))
            if "withUrl(" in segment:
                errors.append("{} 用 withUrl 自己拼了 JDBC URL，超时参数无从检查".format(where))
                continue
            connect = param_value(segment, CONNECT_PARAM)
            socket = param_value(segment, SOCKET_PARAM)
            if connect is None:
                errors.append("{} 没有 {}（容器不响应时会无限等在建连上）".format(where, CONNECT_PARAM))
            elif connect != CONNECT_VALUE:
                errors.append("{} 的 {} 是 {}，约定是 {}".format(where, CONNECT_PARAM, connect or "空", CONNECT_VALUE))
            if socket is None:
                errors.append("{} 没有 {}（查询挂住时不会超时，构建永远不结束）".format(where, SOCKET_PARAM))
            elif socket != SOCKET_VALUE:
                errors.append("{} 的 {} 是 {}，约定是 {}".format(where, SOCKET_PARAM, socket or "空", SOCKET_VALUE))
    return containers, len(files), errors


def sample(with_url=False, connect=CONNECT_VALUE, socket=SOCKET_VALUE, kind="mysql"):
    if kind == "mysql":
        parts = ["    private static final MySQLContainer MYSQL = ",
                 '            new MySQLContainer(DockerImageName.parse("mysql:8.4"))',
                 '            .withLabel("io.jxf.project", "jxf-cloud")',
                 '            .withDatabaseName("seata_stock")']
        if with_url:
            parts.append('            .withUrl("jdbc:mysql://localhost:3306/seata_stock")')
        else:
            if connect is not None:
                parts.append('            .withUrlParam("{}", "{}")'.format(CONNECT_PARAM, connect))
            if socket is not None:
                parts.append('            .withUrlParam("{}", "{}")'.format(SOCKET_PARAM, socket))
        parts.append("            ;")
        body = "\n".join(parts)
    else:
        body = ('    private static final RedisContainer REDIS = '
                'new RedisContainer(DockerImageName.parse("redis:7.4"));')
    return "class Demo {\n" + body + "\n}\n"


def selftest():
    import tempfile
    cases = [
        ("齐全", sample(), False),
        ("缺 socketTimeout", sample(socket=None), True),
        ("缺 connectTimeout", sample(connect=None), True),
        ("值被改大", sample(socket="300000"), True),
        ("自己拼 URL", sample(with_url=True), True),
        ("非 MySQL 容器不要求", sample(kind="redis"), False),
    ]
    for name, text, should_fail in cases:
        with tempfile.TemporaryDirectory() as tmp:
            os.makedirs(os.path.join(tmp, "src", "test", "java"))
            with open(os.path.join(tmp, "src", "test", "java", "Demo.java"), "w", encoding="utf-8") as fh:
                fh.write(text)
            _, _, errors = check(tmp)
        if should_fail and not errors:
            print("[test-timeouts] FAILED 自测：{} 该报错却没报".format(name))
            return 1
        if not should_fail and errors:
            print("[test-timeouts] FAILED 自测：{} 不该报错却报了 {}".format(name, errors))
            return 1
    print("[test-timeouts] 自测 OK（齐全 / 缺 socketTimeout / 缺 connectTimeout / 值被改大 / "
          "自己拼 URL / 非 MySQL 容器不要求 六种都判对）")
    return 0


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--root", default=".")
    parser.add_argument("--selftest", action="store_true")
    args = parser.parse_args()

    if args.selftest:
        return selftest()

    containers, files, errors = check(args.root)
    print("[test-timeouts] {} 个 MySQL 容器（{} 个文件），约定 {}/{}{}、{}/{}{}"
          .format(containers, files,
                  CONNECT_PARAM, CONNECT_VALUE, " ms",
                  SOCKET_PARAM, SOCKET_VALUE, " ms"))
    if errors:
        for item in errors:
            print("[test-timeouts] FAILED " + item)
        return 1
    print("[test-timeouts] OK")
    return 0


if __name__ == "__main__":
    sys.exit(main())

