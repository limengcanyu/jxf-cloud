#!/usr/bin/env python3
"""管理端点的三处事实：代码里的 `@Endpoint`、配置里的 `exposure.include`、手册里的 curl。

一个管理端点要能被 `curl` 到，得同时满足三件事：

1. **代码里装配了**：有一个 `@Endpoint(id = "...")` 的类。
2. **配置里放行了**：该 id 在 `management.endpoints.web.exposure.include` 里。Spring Boot
   只要显式写了 `include`，没列出的端点就**不注册路由**，请求直接 404——不是 403，
   也不是「端点不存在」，两者在手册上看起来一模一样。
3. **手册里说清了前提**：`docs/runbook.md` 让值班敲的命令，读者手上得能复现。

三件事分别由三个文件维护，中间没有编译器。本仓的默认配置（`athena-common-web` 的
`athena-common.yml`，被各服务 `spring.config.import`）只放行
`health,info,metrics,prometheus`；`gateway-routes`、`outbox`、`*-archive`、`point-expiry`
这些端点在默认配置下**全部 404**。`scripts/drill.sh` 是靠自己起服务时传
`MANAGEMENT_ENDPOINTS_WEB_EXPOSURE_INCLUDE=...` 才跑得通的，而手册第 6.1 节写的是
「下面的命令就是 drill.sh 实际执行的命令」——只抄了 curl，没抄那个前提。

实测（网关，2027-01-01）：

* 默认配置起服务：`GET /actuator/gateway-routes` → **404**
* 加 `--management.endpoints.web.exposure.include=health,info,metrics,prometheus,gateway-routes`
  重起：同一路径 → **200**

判据：

1. **硬**：手册里每个 `/actuator/<id>`（id 取自代码里的 `@Endpoint`），要么该 id 已经在
   某份配置的 `exposure.include` 里，要么手册里必须有一行同时写着该 id 和 `exposure`
   （也就是告诉读者「先把它加进去」）。两样都没有就是「照抄一定 404」。
2. **硬**：手册表格里标 `GET/POST` 的端点，6.1 节必须有对应的 POST 示例；反过来 6.1 节
   出现的 POST 端点，表格里必须标了 `GET/POST`。少了示例，值班只会读、不会手动触发；
   多了示例，说明表格漏了写权限。
3. **硬**：手册里 `curl ... -X POST` 必须带 `Content-Type`。Spring Boot 4 下缺了直接 415，
   手册自己也这么写，但这句话管不住下面的代码块。

用法：
    python3 scripts/check_actuator_endpoints.py --root .
    python3 scripts/check_actuator_endpoints.py --root . --selftest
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

import yaml

# 代码侧的声明点：@Endpoint(id = "xxx")
ENDPOINT_ID = re.compile(r'@Endpoint\(\s*id\s*=\s*"([^"]+)"')

# 手册里的引用：/actuator/xxx（只认小写开头的合法 id 形态，避免把正文里的斜杠当路径）
ACTUATOR = re.compile(r"/actuator/([a-z][a-z0-9-]*)")

# 手册表格里声明「支持 POST」的行：| `GET/POST /actuator/xxx` | ...
TABLE_POST = re.compile(r"^\|\s*`GET/POST\s+/actuator/([a-z][a-z0-9-]*)`")

# 手册里的写操作命令：以 curl 开头且带 -X POST
POST_LINE = re.compile(r"^\s*curl\b.*-X\s+POST", re.IGNORECASE)

RUNBOOK = os.path.join("docs", "runbook.md")
SKIP = os.sep + "target" + os.sep


def read(path):
    with open(path, encoding="utf-8") as handle:
        return handle.read()


def endpoint_ids(root):
    """代码里声明过的全部管理端点 id → 声明文件。"""
    found = {}
    for path in glob.glob(os.path.join(root, "**", "*.java"), recursive=True):
        if SKIP in path:
            continue
        text = read(path)
        if "@Endpoint(" not in text:
            continue
        for match in ENDPOINT_ID.finditer(text):
            found[match.group(1)] = os.path.relpath(path, root)
    return found


def exposed_ids(root):
    """所有配置里 `management.endpoints.web.exposure.include` 放行的 id → 出处。

    逐份 yml 找，取并集：只要有一份配置放行过，就算「手册照着那份配也能通」，
    不区分 profile——本判据问的是「这个 id 在仓库里是否可达」，不是「某个环境是否可达」。
    """
    found = {}
    for path in glob.glob(os.path.join(root, "**", "*.yml"), recursive=True):
        if SKIP in path:
            continue
        try:
            docs = list(yaml.safe_load_all(read(path)))
        except Exception:
            # 清单/多文档/占位符写法的 yml 解析不了就跳过，不是本判据的对象
            continue
        for doc in docs:
            node = doc
            for key in ("management", "endpoints", "web", "exposure"):
                node = node.get(key) if isinstance(node, dict) else None
            if not isinstance(node, dict) or "include" not in node:
                continue
            value = node.get("include")
            items = value if isinstance(value, list) else str(value).split(",")
            for item in items:
                item = str(item).strip()
                if item:
                    found.setdefault(item, os.path.relpath(path, root))
    return found


def run(root):
    problems = []
    endpoints = endpoint_ids(root)

    runbook_path = os.path.join(root, RUNBOOK)
    if not os.path.exists(runbook_path):
        print("[actuator-endpoints] 没有 %s，跳过" % RUNBOOK)
        return 0
    text = read(runbook_path)
    lines = text.splitlines()

    exposed = exposed_ids(root)
    wildcard = "*" in exposed

    # 判据 1：手册引用的自定义端点，必须有「默认可达」或「手册告诉你先打开」之一
    refs = sorted({i for i in ACTUATOR.findall(text) if i in endpoints})
    guided = set()
    for line in lines:
        if "exposure" not in line.lower():
            continue
        for endpoint in endpoints:
            if endpoint in line:
                guided.add(endpoint)
    unreachable = []
    for endpoint in refs:
        if wildcard or endpoint in exposed or endpoint in guided:
            continue
        unreachable.append(endpoint)
        problems.append(
            "%s：让敲 /actuator/%s（声明在 %s），但配置的 exposure.include 里没有它，"
            "手册也没说先打开 → 照抄 404，且与「端点不存在」无法区分"
            % (RUNBOOK, endpoint, endpoints[endpoint]))

    # 判据 2：表格声称支持 POST 的端点 ↔ 6.1 节的 POST 示例，双向
    table_post = set()
    for line in lines:
        match = TABLE_POST.match(line)
        if match:
            table_post.add(match.group(1))
    code_post = set()
    for line in lines:
        if not POST_LINE.match(line):
            continue
        for endpoint in ACTUATOR.findall(line):
            if endpoint in endpoints:
                code_post.add(endpoint)
    missing_example = sorted(table_post - code_post)
    for endpoint in missing_example:
        problems.append("%s：表格说 /actuator/%s 支持 POST，第 6.1 节没有可复制的写操作示例"
                        % (RUNBOOK, endpoint))
    missing_row = sorted(code_post - table_post)
    for endpoint in missing_row:
        problems.append("%s：第 6.1 节有 /actuator/%s 的 POST 示例，表格里没标 GET/POST"
                        % (RUNBOOK, endpoint))

    # 判据 3：写操作必须带 Content-Type
    no_content_type = 0
    for number, line in enumerate(lines, 1):
        if not POST_LINE.match(line):
            continue
        if "content-type" in line.lower():
            continue
        no_content_type += 1
        problems.append("%s:%d：POST 缺 Content-Type → Spring Boot 4 直接 415" % (RUNBOOK, number))

    reachable = len(refs) if wildcard else len([i for i in refs if i in exposed])
    print("[actuator-endpoints] 自定义端点 %d 个、手册引用 %d 个、配置里可达 %d 个、"
          "手册给了打开指引 %d 个、未指明前提 %d 个、表格与示例不一致 %d 个、"
          "POST 缺 Content-Type %d 处"
          % (len(endpoints), len(refs), reachable, len([i for i in refs if i in guided]),
             len(unreachable), len(missing_example) + len(missing_row), no_content_type))

    if problems:
        for problem in problems:
            print("FAILED: " + problem)
        return 1
    return 0


FIXTURE_JAVA = """\
package demo;

@Endpoint(id = "demo-jobs")
public class DemoEndpoint {
}
"""

FIXTURE_COMMON = """\
management:
  endpoints:
    web:
      exposure:
        include: health,info,metrics,prometheus
"""

FIXTURE_RUNBOOK = """\
## 6. 管理端点速查

端点默认都不暴露，需要两把锁都开：装配开关 + `management.endpoints.web.exposure.include` 里加端点 id。

| 端点 | 两把锁 |
| --- | --- |
| `GET/POST /actuator/demo-jobs` | `athena.demo.admin.enabled` + exposure 里加 `demo-jobs` |

### 6.1 可直接复制的命令

```bash
curl -s "http://127.0.0.1:${PORT}/actuator/demo-jobs"
```

```bash
curl -s -X POST -H 'Content-Type: application/json' "http://127.0.0.1:${PORT}/actuator/demo-jobs"
```
"""


def write_fixture(root, java=None, common=None, runbook=None):
    os.makedirs(os.path.join(root, "src"), exist_ok=True)
    os.makedirs(os.path.join(root, "common"), exist_ok=True)
    os.makedirs(os.path.join(root, "docs"), exist_ok=True)
    with open(os.path.join(root, "src", "DemoEndpoint.java"), "w", encoding="utf-8") as handle:
        handle.write(FIXTURE_JAVA if java is None else java)
    with open(os.path.join(root, "common", "athena-common.yml"), "w", encoding="utf-8") as handle:
        handle.write(FIXTURE_COMMON if common is None else common)
    with open(os.path.join(root, RUNBOOK), "w", encoding="utf-8") as handle:
        handle.write(FIXTURE_RUNBOOK if runbook is None else runbook)


def case(title, expect, **kwargs):
    tmp = tempfile.mkdtemp(prefix="actuator-endpoints-")
    try:
        write_fixture(tmp, **kwargs)
        buffer = io.StringIO()
        with redirect_stdout(buffer):
            code = run(tmp)
        text = buffer.getvalue()
        fired = text.count("FAILED")
        if (code != 0) != (expect > 0) or fired != expect:
            print("[actuator-endpoints] 自测「%s」→ 期望报 %d 条，实际 %d 条（exit=%d）"
                  % (title, expect, fired, code))
            print(text)
            return False
        print("[actuator-endpoints] 自测「%s」→ %d 条，符合预期" % (title, fired))
        return True
    finally:
        shutil.rmtree(tmp, ignore_errors=True)


def selftest():
    ok = True
    ok &= case("手册给了打开指引", 0)

    # 手册只说「让敲」，不说前提：读者照抄 404
    ok &= case("表格没写 exposure 要求", 1,
               runbook=FIXTURE_RUNBOOK.replace(
                   "`athena.demo.admin.enabled` + exposure 里加 `demo-jobs`",
                   "`athena.demo.admin.enabled`"))

    # 表格说有 POST，6.1 只给了读的例子
    ok &= case("缺 POST 示例", 1,
               runbook=FIXTURE_RUNBOOK.replace(
                   "```bash\ncurl -s -X POST -H 'Content-Type: application/json' "
                   "\"http://127.0.0.1:${PORT}/actuator/demo-jobs\"\n```\n", ""))

    # 写操作漏了 Content-Type：手册上一句刚说「缺了直接 415」，下面自己漏了
    ok &= case("POST 缺 Content-Type", 1,
               runbook=FIXTURE_RUNBOOK.replace(
                   "-H 'Content-Type: application/json' ", ""))

    # id 已经在配置里放行，手册就不必再教怎么打开
    ok &= case("配置里已放行", 0,
               common=FIXTURE_COMMON.replace(
                   "health,info,metrics,prometheus",
                   "health,info,metrics,prometheus,demo-jobs"),
               runbook=FIXTURE_RUNBOOK.replace(
                   "`athena.demo.admin.enabled` + exposure 里加 `demo-jobs`",
                   "`athena.demo.admin.enabled`"))

    if ok:
        print("[actuator-endpoints] 自测通过")
        return 0
    return 1


def main():
    parser = argparse.ArgumentParser(
        description="手册里的 /actuator 端点 ↔ 代码 @Endpoint ↔ 配置 exposure.include")
    parser.add_argument("--root", default=".")
    parser.add_argument("--selftest", action="store_true", help="用临时 fixture 故意改坏，必须报错")
    args = parser.parse_args()
    if args.selftest:
        sys.exit(selftest())
    sys.exit(run(os.path.abspath(args.root)))


if __name__ == "__main__":
    main()
