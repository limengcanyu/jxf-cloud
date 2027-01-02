#!/usr/bin/env python3
"""网关把路径转给谁，和下游谁认这个前缀，是同一份事实写两遍。

网关路由的 `Path=/user/**` 写在 yml 里，下游控制器的 `@RequestMapping("/user")` 写在 Java 里。
两边各自都自洽，中间没有任何一步把它们放在一起看——没有编译器、没有测试、没有哪种运行方式会同时
读到这两处。而 Spring Cloud Gateway 默认**不改路径**：`/user/login` 原样转给 user-service。

本仓的口径是「不剥前缀」，`GatewayRouteTableTest` 明确断言每条路由都不许带 `StripPrefix`，因为
order / stock / point 的控制器自己就映射在 `/order`、`/stock`、`/point` 上。于是路由前缀和控制器
前缀必须**逐字对得上**：对不上就是 404，而 404 只在有人真去调的那一刻才出现。

第 111 件修的就是这一处：`user-service` 的 `AuthController` 只有 `@PostMapping("/login")`，没有类级
前缀，网关 `Path=/user/**` 转过去的 `/user/login` 落到一个不存在的映射上——登录，也就是别人接手
这个仓库后做的第一件事，经网关必 404。更麻烦的是它不报错：网关的集成测试下游是桩服务，桩不校验
路径，所以「白名单路径能转发到下游」那条用例是绿的；user-service 自己直连 8041 打 `/login` 也是绿的。

判据：

1. **硬**：每条路由的 `Path=/X/**` 前缀，必须能在目标服务的控制器映射里找到至少一个以 `/X` 开头的
   「类级 + 方法级」拼接路径。目标服务从 `uri: lb://spring-cloud-<name>-service` 反推模块目录。
2. **硬**：路由不许带 `StripPrefix` / `RewritePath`。带了以后下游看到的路径和这里算的不是同一个，
   而本仓四个服务的控制器都自带前缀，剥了必 404。
3. **硬**：路由的 `uri` 必须落到仓库里真实存在的模块目录，且该模块的 `spring.application.name` 与
   `lb://` 里的服务名一致。改名、复制路由留下的孤儿路由在注册中心里永远找不到实例。

不判反向（下游有映射、网关没路由）：actuator 与内部管理端点在设计上就不该经网关暴露。

用法：
    python3 scripts/check_gateway_route_prefix.py --root .
    python3 scripts/check_gateway_route_prefix.py --root . --selftest
"""

import argparse
import os
import re
import shutil
import sys
import tempfile

import yaml

GATEWAY_YML = os.path.join(
    "platform", "athena-gateway", "src", "main", "resources", "application.yml")
GATEWAY_MODULE = "athena-gateway"

# 模块目录所在的顶层目录；examples/ 与 extensions/ 里的不是本仓部署的服务
MODULE_ROOTS = ("services", "platform", "monitor")

MAPPING_RE = re.compile(
    r"@(RequestMapping|GetMapping|PostMapping|PutMapping|DeleteMapping|PatchMapping)\s*\(")
CLASS_RE = re.compile(r"\bclass\s+(\w+)")


def strip_noise(text):
    """去掉注释，保留字符串字面量（映射路径就在字符串里）。"""
    out = []
    i, n = 0, len(text)
    while i < n:
        ch = text[i]
        if ch == "/" and i + 1 < n and text[i + 1] == "/":
            while i < n and text[i] != "\n":
                i += 1
        elif ch == "/" and i + 1 < n and text[i + 1] == "*":
            i += 2
            while i + 1 < n and not (text[i] == "*" and text[i + 1] == "/"):
                i += 1
            i += 2
        elif text.startswith('"""', i):
            out.append('"""')
            i += 3
            while i + 2 < n and not text.startswith('"""', i):
                out.append(text[i])
                i += 1
            out.append('"""')
            i += 3
        elif ch == '"':
            out.append(ch)
            i += 1
            while i < n and text[i] != '"':
                if text[i] == "\\" and i + 1 < n:
                    out.append(text[i])
                    out.append(text[i + 1])
                    i += 2
                    continue
                out.append(text[i])
                i += 1
            out.append('"')
            i += 1
        else:
            out.append(ch)
            i += 1
    return "".join(out)


def read_string_arg(text, start):
    """从 `(` 之后读第一个字符串字面量，没有就返回 None。"""
    i = start
    while i < len(text) and text[i] in " \t\r\n":
        i += 1
    if i >= len(text) or text[i] != '"':
        return None
    i += 1
    buf = []
    while i < len(text) and text[i] != '"':
        if text[i] == "\\" and i + 1 < len(text):
            buf.append(text[i + 1])
            i += 2
            continue
        buf.append(text[i])
        i += 1
    return "".join(buf)


def join_paths(prefix, path):
    prefix = (prefix or "").strip()
    path = (path or "").strip()
    if not prefix:
        return "/" + path.strip("/")
    if not path:
        return "/" + prefix.strip("/")
    return "/" + prefix.strip("/") + "/" + path.strip("/")


def controller_paths(module_dir):
    """模块里所有「类级 + 方法级」拼接后的路径。"""
    paths = []
    src = os.path.join(module_dir, "src", "main", "java")
    for base, _, files in os.walk(src):
        for name in files:
            if not name.endswith(".java"):
                continue
            text = strip_noise(open(os.path.join(base, name), encoding="utf-8").read())
            class_prefix = None
            for m in MAPPING_RE.finditer(text):
                kind = m.group(1)
                arg = read_string_arg(text, m.end())
                if kind == "RequestMapping":
                    # 类级：注解出现在 class 关键字之前
                    cls = CLASS_RE.search(text, m.end())
                    if cls and "class" not in text[m.end():cls.start()]:
                        class_prefix = arg
                        continue
                paths.append(join_paths(class_prefix, arg))
    return paths


def module_of_service(service_name, root):
    """`spring-cloud-order-service` → services/athena-order-service 目录。"""
    short = service_name
    if short.startswith("spring-cloud-"):
        short = short[len("spring-cloud-"):]
    if short.endswith("-service"):
        short = short[: -len("-service")]
    candidates = []
    for top in MODULE_ROOTS:
        directory = os.path.join(root, top)
        if not os.path.isdir(directory):
            continue
        for name in sorted(os.listdir(directory)):
            if name.endswith("-" + short + "-service") or name.endswith("-" + short):
                candidates.append(os.path.join(directory, name))
    return candidates


def app_name(module_dir):
    yml = os.path.join(module_dir, "src", "main", "resources", "application.yml")
    if not os.path.exists(yml):
        return None
    try:
        data = yaml.safe_load(open(yml, encoding="utf-8")) or {}
    except yaml.YAMLError:
        return None
    return ((data.get("spring") or {}).get("application") or {}).get("name")


def routes_of(gateway_yml):
    data = yaml.safe_load(open(gateway_yml, encoding="utf-8")) or {}
    gateway = ((data.get("spring") or {}).get("cloud") or {}).get("gateway") or {}
    routes = ((gateway.get("server") or {}).get("webflux") or {}).get("routes")
    if routes is None:
        routes = gateway.get("routes")
    return routes or []


def route_prefix_filters(route):
    found = []
    for item in route.get("filters") or []:
        text = str(item)
        if "StripPrefix" in text or "RewritePath" in text:
            found.append(text)
    return found


def check(root):
    errors = []
    gateway_yml = os.path.join(root, GATEWAY_YML)
    if not os.path.exists(gateway_yml):
        return errors
    routes = routes_of(gateway_yml)
    if not routes:
        return errors
    for route in routes:
        rid = route.get("id", "?")
        prefix = None
        for pred in route.get("predicates") or []:
            text = str(pred)
            m = re.match(r"Path=(/[^/]+)/\*\*$", text.strip())
            if m:
                prefix = m.group(1).lstrip("/")
        why = os.path.join(GATEWAY_YML)
        if not prefix:
            errors.append("{}: 路由「{}」的 Path 谓词不是 `Path=/X/**` 形状——前缀推不出来，"
                          "这条路由到底转给下游哪一段路径说不清".format(why, rid))
            continue
        filters = route_prefix_filters(route)
        if filters:
            errors.append("{}: 路由「{}」带了 {}——下游控制器自己就映射在 /{} 上，剥前缀/改路径会让"
                          "下游收到另一条路径，必 404".format(why, rid, "、".join(filters), prefix))
        uri = str(route.get("uri", ""))
        if not uri.startswith("lb://"):
            errors.append("{}: 路由「{}」的 uri 是「{}」，本仓一律走 lb:// 服务发现".format(why, rid, uri))
            continue
        service = uri[len("lb://"):]
        modules = module_of_service(service, root)
        if not modules:
            errors.append("{}: 路由「{}」指向「{}」，仓库里找不到这个服务的模块目录——改名后留下的"
                          "孤儿路由，注册中心里永远没有实例".format(why, rid, service))
            continue
        module = modules[0]
        name = app_name(module)
        if name and name != service:
            errors.append("{}: 路由「{}」指向「{}」，而 {} 的 spring.application.name 是「{}」".format(
                why, rid, service, os.path.relpath(module, root), name))
            continue
        paths = controller_paths(module)
        if not paths:
            errors.append("{}: 路由「{}」转给 {}，但这个模块里一个控制器映射都没有".format(
                why, rid, os.path.relpath(module, root)))
            continue
        if not any(p == "/" + prefix or p.startswith("/" + prefix + "/") for p in paths):
            errors.append("{}: 路由「{}」的 `Path=/{}/**` 转发到 {} 后没有处理器——该模块的控制器"
                          "映射是 {}，没有一个以 /{} 开头（网关不剥前缀，路径原样转给下游）".format(
                              why, rid, prefix, os.path.relpath(module, root),
                              "、".join(sorted(set(paths))[:4]), prefix))
    return errors


def write(path, body):
    os.makedirs(os.path.dirname(path), exist_ok=True)
    with open(path, "w", encoding="utf-8") as fh:
        fh.write(body)


GATEWAY = """spring:
  cloud:
    gateway:
      server:
        webflux:
          routes:
            - id: order-service
              uri: lb://spring-cloud-order-service
              predicates:
                - Path=/order/**
            - id: user-service
              uri: lb://spring-cloud-user-service
              predicates:
                - Path=/user/**
"""

ORDER = """@RestController
@RequestMapping("order")
public class OrderController {
    @PostMapping("/placeOrder")
    public Object place() { return null; }
}
"""

USER = """@RestController
@RequestMapping("/user")
public class AuthController {
    @PostMapping("/login")
    public Object login() { return null; }
}
"""


def make_root(files):
    root = tempfile.mkdtemp(prefix="gateway-route-prefix-")
    for rel, body in files.items():
        write(os.path.join(root, rel), body)
    return root


def base_files(gateway=None, order=None, user=None):
    return {
        GATEWAY_YML: GATEWAY if gateway is None else gateway,
        "services/athena-order-service/src/main/resources/application.yml":
            "server:\n  port: 8011\nspring:\n  application:\n    name: spring-cloud-order-service\n",
        "services/athena-order-service/src/main/java/a/OrderController.java":
            ORDER if order is None else order,
        "services/athena-user-service/src/main/resources/application.yml":
            "server:\n  port: 8041\nspring:\n  application:\n    name: spring-cloud-user-service\n",
        "services/athena-user-service/src/main/java/a/AuthController.java":
            USER if user is None else user,
    }


def selftest():
    cases = []

    def case(name, files, expect):
        cases.append((name, files, expect))

    case("前缀都对得上", base_files(), 0)
    case("下游控制器没有类级前缀要报", base_files(
        user=USER.replace('@RequestMapping("/user")\n', "")), 1)
    case("路由前缀改成下游没有的", base_files(
        gateway=GATEWAY.replace("Path=/user/**", "Path=/users/**")), 1)
    case("路由带 StripPrefix 要报", base_files(
        gateway=GATEWAY.replace(
            "                - Path=/user/**",
            "                - Path=/user/**\n              filters:\n                - StripPrefix=1")), 1)
    case("路由带 RewritePath 要报", base_files(
        gateway=GATEWAY.replace(
            "                - Path=/user/**",
            "                - Path=/user/**\n              filters:\n                - RewritePath=/user/(?<s>.*), /$\\{s}")), 1)
    case("服务名拼错要报", base_files(
        gateway=GATEWAY.replace("lb://spring-cloud-user-service", "lb://spring-cloud-user-servcie")), 1)
    case("孤儿路由要报", base_files(
        gateway=GATEWAY + """            - id: report-service
              uri: lb://spring-cloud-report-service
              predicates:
                - Path=/report/**
"""), 1)
    case("服务名与 application.name 不一致要报", {
        **base_files(),
        "services/athena-user-service/src/main/resources/application.yml":
            "spring:\n  application:\n    name: spring-cloud-users-service\n"}, 1)
    case("Path 谓词不是 /X/** 形状要报", base_files(
        gateway=GATEWAY.replace("Path=/user/**", "Path=/user/login")), 1)
    case("模块里没有控制器要报", {
        k: v for k, v in base_files().items()
        if "AuthController" not in k}, 1)

    failed = 0
    for name, files, expect in cases:
        root = make_root(files)
        try:
            got = len(check(root))
            if got != expect:
                print("  [自测失败] {}：期望 {} 条，实际 {} 条".format(name, expect, got))
                failed += 1
        finally:
            shutil.rmtree(root, ignore_errors=True)
    if failed:
        print("自测 {} 种里失败 {} 种".format(len(cases), failed))
        return 1
    print("自测 OK（{} 种都判对）：{}".format(len(cases), "、".join(c[0] for c in cases)))
    return 0


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--root", default=".")
    parser.add_argument("--selftest", action="store_true")
    args = parser.parse_args()
    root = os.path.abspath(args.root)
    if args.selftest:
        return selftest()
    gateway_yml = os.path.join(root, GATEWAY_YML)
    if not os.path.exists(gateway_yml):
        print("[gateway-route-prefix] 没有读到网关配置，跳过")
        return 0
    routes = routes_of(gateway_yml)
    errors = check(root)
    services = [str(r.get("uri", "")) for r in routes]
    print("[gateway-route-prefix] 路由 {} 条、下游服务 {} 个；报出 {} 条".format(
        len(routes), len(set(services)), len(errors)))
    for item in errors:
        print("FAILED: " + item)
    return 1 if errors else 0


if __name__ == "__main__":
    sys.exit(main())
