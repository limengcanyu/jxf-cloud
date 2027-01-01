#!/usr/bin/env python3
"""手册里写的端点与方法，是「值班凌晨照着敲」的那份事实；代码里的映射是另一份。

`docs/runbook.md` 里给每条告警都写了「第一眼看什么」，写法有两种：

```
- **第一眼看**：`GET /alert/notify/retries?status=pending`
curl -s -X POST 'http://127.0.0.1:8085/alert/notify/retries/12/replay'
```

两边各自都自洽：手册是一段散文里的反引号，代码是一个 `@PostMapping`。没有编译器、没有测试、
没有任何一步会把它们放在一起看。写错的后果是实的——值班的人凌晨三点照着敲，`405` 或 `404`
回来，而他此刻最不该做的事就是去想「是手册过时了还是服务挂了」。

同一个坑有三个方向，都要判：

1. **路径不存在**：手册写 `/release/latest`，代码里只有 `/release/last`。
2. **方法不对**：手册写 `GET /alert/ack`，代码是 `@PostMapping`。浏览器里直接开 URL 是 GET，
   这是最容易踩的一种。
3. **端口不对**：手册写 `http://127.0.0.1:8031/alert/ack`，`/alert/*` 其实在 8085 的 alert-service。
   端口和路径各自都对，拼起来 404。

判据：

1. **硬**：手册里每个业务端点（`/actuator/*` 之外的），都必须在某个 Controller 的「类级 + 方法级」
   拼接路径里存在。`{id}` 这类路径变量匹配任意单段。
2. **硬**：手册写的 HTTP 方法必须和映射一致。`curl` 没有 `-X` 就是 GET；`@RequestMapping` 不带
   `method` 属性视为不限方法，跳过这一条（本仓只有 `AlertController` 一处）。
3. **硬**：手册里带端口的端点，路径必须落在**该端口对应模块**里。用 `application.yml` 的
   `server.port` 反推模块；路径在别的模块里也算错——那说明端口写错了。
4. **硬**：`/actuator/<id>` 的方法由 `@ReadOperation` / `@WriteOperation` / `@DeleteOperation`
   决定，手册写的 GET/POST 要对得上。第 `[runbook]` 只判了「这个 id 有 `@Endpoint`」，没判方法。

明确不做：

- **不判反向**（代码里有、手册没写）：端点是不是值得写进手册是人的判断，本仓 66 条映射里
  大部分是业务主链路，不属于应急手册的范围。
- **不判手册里的参数名**（`?status=pending` 的 `status`）：那要解析 `@RequestParam`，而参数名
  写错在 Spring 里是**静默忽略**（`required = false` 时），判出来的东西不如人工 review 划算。
- **不判外部系统的地址**（`$ALERTMANAGER_URL/api/v2/status`）：Alertmanager 的 `/api/v2/*`
  不在本仓代码里。
- **不判 `curl` 的 `-d` 内容与 DTO 字段**：那是契约测试的范围，本仓 alert 侧已有真跑用例。

用法：
    python3 scripts/check_runbook_methods.py --root .
    python3 scripts/check_runbook_methods.py --root . --selftest   # 自测：故意改坏必须报错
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

RUNBOOK = os.path.join("docs", "runbook.md")

# 类级/方法级映射。只认字面量路径，`@GetMapping(SomeConst.PATH)` 这类认不出——本仓没有。
MAPPING = re.compile(
    r'@(RequestMapping|GetMapping|PostMapping|PutMapping|DeleteMapping|PatchMapping)'
    r'\b[^;{]*?"([^"]*)"')
CLASS_DECL = re.compile(r'\bclass\s+\w+')
METHOD_OF = {
    "GetMapping": "GET",
    "PostMapping": "POST",
    "PutMapping": "PUT",
    "DeleteMapping": "DELETE",
    "PatchMapping": "PATCH",
}

# actuator 端点：id → 支持的方法集合
ENDPOINT_ID = re.compile(r'@Endpoint\s*\(\s*id\s*=\s*"([^"]+)"')
OPERATIONS = (("ReadOperation", "GET"), ("WriteOperation", "POST"), ("DeleteOperation", "DELETE"))

# 手册里的变量定义：`BASE=http://localhost:8085`
BASE_DEF = re.compile(r'^\s*([A-Z][A-Z0-9_]*)\s*=\s*https?://[\w.]+:(\d+)\s*$', re.M)
# 「方法 + 路径」的反引号写法
DOC_CALL = re.compile(r'`(GET|POST|PUT|DELETE|PATCH)\s+(/[^`?\s]*)')
# curl 行
CURL_LINE = re.compile(r'curl\b[^\n]*')
CURL_METHOD = re.compile(r'(?:-X|--request)\s+([A-Z]+)')
# 路径只认 URL 里合法的字符：手册的 curl 后面常紧跟反引号或中文说明，
# 放开了会把「——不带参数读的是最近一轮调度记录」当成路径的一部分。
CURL_URL = re.compile(r'(https?://[\w.]+(?::(\d+))?|\$\{?(\w+)\}?)'
                      r'(/[A-Za-z0-9_\-./{}%?=&,:+]*)')

# Spring Boot 自带端点：没有 @Endpoint 注解，方法也是框架定的。手册里出现要单独认。
BUILTIN_ENDPOINTS = {
    "health": {"GET"},
    "info": {"GET"},
    "metrics": {"GET"},
    "prometheus": {"GET"},
    "env": {"GET"},
    "loggers": {"GET", "POST"},
    "threaddump": {"GET"},
    "heapdump": {"GET"},
    "caches": {"GET"},
    "conditions": {"GET"},
    "configprops": {"GET"},
    "beans": {"GET"},
    "mappings": {"GET"},
    "scheduledtasks": {"GET"},
}

# 外部系统的地址变量，不属于本仓代码
EXTERNAL_VARS = {"ALERTMANAGER_URL"}


def normalize(path):
    """`/stock/reconciler?live=true` → `/stock/reconciler`；`{id}` → `*`。"""
    path = path.split("?")[0].split("#")[0]
    path = re.sub(r"\{[^}]*\}", "*", path)
    return "/" + path.strip("/")


def server_port(text):
    """`server:` 块下的 `port:`，别的 `port:`（redis 之类）不算。"""
    match = re.search(r"^server:\s*\n((?:[ \t]+.*\n|\s*\n)*)", text, re.M)
    if not match:
        return None
    found = re.search(r"^\s+port:\s*(\d+)\s*$", match.group(1), re.M)
    return found.group(1) if found else None


def port_modules(root):
    """server.port → 模块目录（`services/athena-stock-service` 这种相对路径）。"""
    modules = {}
    pattern = os.path.join(root, "**", "src", "main", "resources", "application.yml")
    for path in glob.glob(pattern, recursive=True):
        text = open(path, encoding="utf-8", errors="ignore").read()
        port = server_port(text)
        if port:
            modules[port] = os.path.dirname(os.path.dirname(os.path.dirname(
                os.path.dirname(os.path.relpath(path, root)))))
    return modules


def module_of(path, root):
    """java 文件属于哪个模块目录（相对 root）。"""
    rel = os.path.relpath(path, root)
    head, _, _ = rel.partition(os.sep + "src" + os.sep)
    return head or "."


def mappings(root):
    """[(方法, 归一化路径, 模块)]，来自 @RestController/@Controller 类。"""
    found = []
    pattern = os.path.join(root, "**", "src", "main", "java", "**", "*.java")
    for path in glob.glob(pattern, recursive=True):
        text = open(path, encoding="utf-8", errors="ignore").read()
        if "@RestController" not in text and "@Controller" not in text:
            continue
        module = module_of(path, root)
        decl = CLASS_DECL.search(text)
        decl_at = decl.start() if decl else len(text)
        prefix = ""
        for match in MAPPING.finditer(text):
            kind, value = match.group(1), match.group(2)
            if match.start() < decl_at and kind == "RequestMapping" and not prefix:
                prefix = value
                continue
            method = METHOD_OF.get(kind, "ANY")
            found.append((method, normalize("/".join(
                part for part in (prefix.strip("/"), value.strip("/")) if part)), module))
    return found


def mapping_patterns(root):
    """[(方法, 路径正则, 原路径, 模块)]。"""
    return [(method, pattern_of(path), path, module) for method, path, module in mappings(root)]


def endpoints(root):
    """[(方法, `/actuator/<id>`)]，来自 @Endpoint 类的操作注解。"""
    found = []
    pattern = os.path.join(root, "**", "src", "main", "java", "**", "*.java")
    for path in glob.glob(pattern, recursive=True):
        text = open(path, encoding="utf-8", errors="ignore").read()
        match = ENDPOINT_ID.search(text)
        if not match:
            continue
        for annotation, method in OPERATIONS:
            if "@" + annotation in text:
                found.append((method, "/actuator/" + match.group(1)))
    return found


def doc_calls(root):
    """手册里的端点：[(方法, 归一化路径, 端口或 None, 出处)]。"""
    path = os.path.join(root, RUNBOOK)
    if not os.path.exists(path):
        return []
    text = open(path, encoding="utf-8").read()
    bases = {name: port for name, port in BASE_DEF.findall(text)}
    calls = []

    for lineno, line in enumerate(text.splitlines(), start=1):
        for method, raw in DOC_CALL.findall(line):
            calls.append((method, normalize(raw), None, "第 %d 行 `%s %s`" % (lineno, method, raw)))

        for command in CURL_LINE.findall(line):
            found = CURL_METHOD.search(command)
            method = found.group(1) if found else "GET"
            # 去掉引号再找地址，单引号双引号都出现过
            plain = command.replace("'", "").replace('"', "")
            for match in CURL_URL.finditer(plain):
                port = match.group(2)
                variable = match.group(3)
                raw = match.group(4)
                if variable and variable in EXTERNAL_VARS:
                    continue
                if variable:
                    port = bases.get(variable)
                calls.append((method, normalize(raw), port,
                              "第 %d 行 curl %s" % (lineno, normalize(raw))))
    return calls


def pattern_of(path):
    """把代码里的路径编译成正则：`{id}` 已归一成 `*`，匹配任意单段。"""
    parts = ["[^/]+" if part == "*" else re.escape(part) for part in path.split("/")]
    return re.compile("^" + "/".join(parts) + "$")


def describe(hit):
    return "、".join("%s %s" % (method, path) for method, path, _ in sorted(hit)) or "（无）"


def run(root):
    port_of = port_modules(root)
    maps = mapping_patterns(root)
    if not maps:
        print("[runbook-methods] 没有读到任何 Controller 映射，跳过")
        return 0
    acts = endpoints(root)
    calls = doc_calls(root)
    if not calls:
        print("[runbook-methods] 没有 %s，跳过" % RUNBOOK)
        return 0

    errors = []
    business = actuator = 0
    unique = set()
    for method, path, port, where in calls:
        unique.add((method, path, port))
        if path.startswith("/actuator/"):
            actuator += 1
            name = path[len("/actuator/"):]
            if name in BUILTIN_ENDPOINTS:
                hit = BUILTIN_ENDPOINTS[name]
            else:
                hit = {m for m, p in acts if p == path}
                if not hit:
                    errors.append("%s：代码里没有这个端点（既不是 Spring Boot 自带，也没有 %s 的 @Endpoint）"
                                  % (where, name))
                    continue
            if method not in hit:
                errors.append("%s：方法不符，代码里 %s 只有 %s"
                              % (where, path, "/".join(sorted(hit))))
            continue

        business += 1
        hit = [item for item in maps if item[1].match(path)]
        if not hit:
            errors.append("%s：代码里没有这个路径（最近的是 %s）"
                          % (where, nearest(path, {item[2] for item in maps})))
            continue
        methods = {m for m, _, _, _ in hit}
        if "ANY" not in methods and method not in methods:
            errors.append("%s：方法不符，代码里 %s 只有 %s"
                          % (where, path, "/".join(sorted(methods))))
            continue
        if port and port in port_of:
            owners = {mod for _, _, _, mod in hit}
            if port_of[port] not in owners:
                errors.append("%s：端口 %s 对应 %s，但这个路径在 %s"
                              % (where, port, port_of[port],
                                 "、".join(sorted(owners))))

    print("[runbook-methods] 手册端点 %d 处（业务 %d / actuator %d、去重 %d 条）、"
          "映射 %d 条、actuator 端点 %d 条、不一致 %d 条"
          % (len(calls), business, actuator, len(unique), len(maps), len(acts), len(errors)))
    if errors:
        for item in errors:
            print("[runbook-methods] FAILED " + item)
        return 1
    print("[runbook-methods] OK")
    return 0


def nearest(path, by_path):
    """给个含糊的「最近的是谁」，写错路径的人一眼能看出差在哪。"""
    head = path.rsplit("/", 1)[0]
    near = sorted(p for p in by_path if p.startswith(head))
    return "、".join(near[:4]) if near else "无同前缀路径"


FIXTURE_RUNBOOK = """\
# 值班手册

- **第一眼看**：`GET /alert/pending`
- **处置**：处理完 `POST /alert/ack` 认领。

```bash
curl -s -X POST 'http://127.0.0.1:8085/alert/ack' -H 'Content-Type: application/json'
curl -s 'http://127.0.0.1:8085/alert/pending?limit=10'
curl -s "$BASE/alert/pending"
curl -s 'http://127.0.0.1:8085/actuator/outbox'
curl -s -X POST 'http://127.0.0.1:8085/actuator/outbox'
```

BASE=http://localhost:8085
"""

FIXTURE_CONTROLLER = """\
package fixture;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class AckController {

    @PostMapping(path = "/alert/ack")
    public String ack() {
        return "ok";
    }

    @GetMapping(path = "/alert/pending")
    public String pending() {
        return "ok";
    }
}
"""

FIXTURE_ENDPOINT = """\
package fixture;

@Endpoint(id = "outbox")
public class OutboxEndpoint {

    @ReadOperation
    public String read() {
        return "ok";
    }

    @WriteOperation
    public String write() {
        return "ok";
    }
}
"""

FIXTURE_APP = "server:\n  port: 8085\n"

# 第二个服务：只为「端口写错」那条用例提供另一个真实端口
FIXTURE_ORDER = """\
package fixture;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class OrderController {

    @GetMapping(path = "/order/reconciler")
    public String reconciler() {
        return "ok";
    }
}
"""


def write_fixture(root, runbook=None, controller=None, endpoint=None, port=None):
    module = os.path.join(root, "svc-alert")
    java = os.path.join(module, "src", "main", "java", "fixture")
    os.makedirs(java, exist_ok=True)
    os.makedirs(os.path.join(root, "docs"), exist_ok=True)
    resources = os.path.join(module, "src", "main", "resources")
    os.makedirs(resources, exist_ok=True)
    open(os.path.join(root, RUNBOOK), "w", encoding="utf-8").write(
        FIXTURE_RUNBOOK if runbook is None else runbook)
    open(os.path.join(java, "AckController.java"), "w", encoding="utf-8").write(
        FIXTURE_CONTROLLER if controller is None else controller)
    open(os.path.join(java, "OutboxEndpoint.java"), "w", encoding="utf-8").write(
        FIXTURE_ENDPOINT if endpoint is None else endpoint)
    open(os.path.join(resources, "application.yml"), "w", encoding="utf-8").write(
        FIXTURE_APP if port is None else "server:\n  port: %s\n" % port)

    order = os.path.join(root, "svc-order", "src", "main")
    os.makedirs(os.path.join(order, "java", "fixture"), exist_ok=True)
    os.makedirs(os.path.join(order, "resources"), exist_ok=True)
    open(os.path.join(order, "java", "fixture", "OrderController.java"), "w",
         encoding="utf-8").write(FIXTURE_ORDER)
    open(os.path.join(order, "resources", "application.yml"), "w", encoding="utf-8").write(
        "server:\n  port: 8011\n")


def case(title, expect, **kwargs):
    tmp = tempfile.mkdtemp(prefix="runbook-methods-")
    try:
        write_fixture(tmp, **kwargs)
        buffer = io.StringIO()
        with redirect_stdout(buffer):
            code = run(tmp)
        text = buffer.getvalue()
        fired = text.count("FAILED")
        if (code != 0) != (expect > 0) or fired != expect:
            print("[runbook-methods] 自测「%s」→ 期望报 %d 条，实际 %d 条（exit=%d）"
                  % (title, expect, fired, code))
            print(text)
            return False
        print("[runbook-methods] 自测「%s」→ %d 条，符合预期" % (title, fired))
        return True
    finally:
        shutil.rmtree(tmp, ignore_errors=True)


def selftest():
    ok = True
    ok &= case("手册与映射一致", 0)

    # 1. 方法不对：反引号写法把 POST 写成 GET
    ok &= case("反引号写法方法错", 1,
               runbook=FIXTURE_RUNBOOK.replace("`POST /alert/ack`", "`GET /alert/ack`"))

    # 2. 方法不对：curl 的 -X 与映射不符
    ok &= case("curl 方法错", 1,
               runbook=FIXTURE_RUNBOOK.replace("-X POST 'http://127.0.0.1:8085/alert/ack'",
                                               "'http://127.0.0.1:8085/alert/ack'"))

    # 3. 路径不存在
    ok &= case("路径写错", 1,
               runbook=FIXTURE_RUNBOOK.replace("/alert/pending?limit=10", "/alert/pendings?limit=10"))

    # 4. 端口不对：路径在 svc-alert，手册指到 8011
    ok &= case("端口不对", 1,
               runbook=FIXTURE_RUNBOOK.replace("127.0.0.1:8085/alert/pending",
                                               "127.0.0.1:8011/alert/pending"),
               port=None)

    # 5. actuator 方法不对：把手写操作删掉，手册的 POST 就没处落
    ok &= case("actuator 方法不符", 1,
               endpoint=FIXTURE_ENDPOINT.replace("    @WriteOperation\n"
                                                "    public String write() {\n"
                                                "        return \"ok\";\n"
                                                "    }\n", ""))

    # 6. 控制器把 POST 改成 GET
    # 同一个端点手册写了两处（反引号 + curl），两处都要报，别只报一处
    ok &= case("控制器改成 GET", 2,
               controller=FIXTURE_CONTROLLER.replace("@PostMapping(path = \"/alert/ack\")",
                                                     "@GetMapping(path = \"/alert/ack\")"))

    # 7. 没有手册：跳过，不报错
    ok &= case("没有手册", 0, runbook="")

    if ok:
        print("[runbook-methods] 自测通过")
        return 0
    return 1


def main():
    parser = argparse.ArgumentParser(
        description="手册里的端点与 HTTP 方法 ↔ 代码里的映射")
    parser.add_argument("--root", default=".")
    parser.add_argument("--selftest", action="store_true", help="用临时 fixture 故意改坏，必须报错")
    args = parser.parse_args()
    if args.selftest:
        sys.exit(selftest())
    sys.exit(run(os.path.abspath(args.root)))


if __name__ == "__main__":
    main()
