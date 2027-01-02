#!/usr/bin/env python3
"""日志策略不许一半在 yml、一半在自带的 logback.xml 里。

`logging.file.name` 和 classpath 上的 `logback.xml` 是同一份事实的两半：前者说「文件写哪儿」，后者
一旦出现就决定了 root 上挂哪些 appender。Boot 3 以后前者**不会**失效——只要 `logging.file.name` 非空，
`applyLogFile` 照样把 `FILE` 挂上；但自带 XML 通常会 `include` Boot 的 `base.xml`（那份里已经有
`CONSOLE` + `FILE` 的 `<root>`），再声明一个自己的 `<root>`。logback 多次出现的 `<root>` 是**追加**，
于是控制台每行日志写两遍。

实测（order 模块真实 classpath + Boot 4.0.10 的 `LogbackLoggingSystem`，`logging.file.name=/tmp/x/app.log`）：

    有 logback.xml：root = CONSOLE、FILE、grpc-log(GRPCLogClientAppender)、stdout；一条 info → stdout 两行
    无 logback.xml：root = CONSOLE、FILE；                              一条 info → stdout 一行

两侧文件都是 107 字节，所以「翻倍」只在 stdout——那恰好是容器与 k8s 唯一采集的一路。

判据五条：

1. 声明了 `logging.file.name` 的模块，`src/main/resources` 下不得同时有 `logback.xml` / `logback-spring.xml`。
   要自定义就整份接管、把 `logging.file.name` 去掉；不许两边各说一半。
2. `logback*.xml` 里 `<file>` 的值必须含 `${`。硬编码绝对路径绕开 `LOG_PATH`，只读根下就落到临时卷上，
   Pod 一重启日志没了。
3. `<root>` 的 `appender-ref` 必须在同一文件（或 `include` 进来的 Boot `base.xml`）里有同名 `<appender>`。
   logback 对悬空引用只打一行 WARN，服务照起，日志静默丢。
4. 名字里不带点的 `<logger name="…">` 必须被代码里 `LoggerFactory.getLogger("…")` 取用。带点的
   （`org.springframework` 这类）是给 `logging.level` 调级别的，不算死配置。
5. `logging.file.name` 的文件名 stem 必须等于同模块的 `spring.application.name`。值班按服务名去卷里找
   日志，文件名对不上等于白挂一个 `emptyDir`。

不扫 `examples/`：那是教学示例，`docs/SkyWalking/SkyWalking.md` 讲的就是那套 skywalking 配置，示例里
的 `logback.xml` 是有意摆出来的样板，不是参与部署的服务的配置。

用法：
    python3 scripts/check_logback_config.py --root .
    python3 scripts/check_logback_config.py --root . --selftest
"""

import argparse
import glob
import os
import re
import shutil
import sys
import tempfile
import xml.etree.ElementTree as ET

SKIP_DIRS = {"target", "node_modules", ".git", "examples"}
# Boot 的 base.xml 里定义的 appender 名字，自己文件 include 了它才算数
BOOT_BASE_APPENDERS = {"CONSOLE", "FILE"}
LOG_TAG = "logback"


def modules(root):
    """所有 maven 模块根目录（含 src/main/resources 的那一层）。"""
    found = []
    for dirpath, dirnames, _ in os.walk(root):
        dirnames[:] = sorted(d for d in dirnames if d not in SKIP_DIRS)
        if (os.path.basename(dirpath) == "resources"
                and os.path.basename(os.path.dirname(dirpath)) == "main"
                and os.path.basename(os.path.dirname(os.path.dirname(dirpath))) == "src"):
            found.append(os.path.dirname(os.path.dirname(os.path.dirname(dirpath))))
    return sorted(found)


def read_text(path):
    return open(path, encoding="utf-8", errors="replace").read()


def logging_file_name(text):
    """取 `logging.file.name` 的值；没有就返回 None。"""
    in_logging = False
    in_file = False
    for line in text.splitlines():
        if not line.strip():
            continue
        if re.match(r"^logging:\s*$", line):
            in_logging, in_file = True, False
            continue
        if in_logging and not line[:1].isspace():
            in_logging, in_file = False, False
            continue
        if not in_logging:
            continue
        if re.match(r"^\s+file:\s*$", line):
            in_file = True
            continue
        if in_file:
            matched = re.match(r"^\s+name:\s*\"?([^\"\s]+)\"?\s*$", line)
            if matched:
                return matched.group(1)
            in_file = False
    return None


def application_name(text):
    matched = re.search(r"^\s*application:\s*\n\s+name:\s*([^\s#]+)\s*$", text, re.M)
    return matched.group(1) if matched else None


def logback_files(module):
    paths = []
    for pattern in ("src/main/resources/logback*.xml", "src/test/resources/logback*.xml"):
        paths.extend(glob.glob(os.path.join(module, pattern)))
    return sorted(set(paths))


def java_sources(module):
    found = []
    for dirpath, dirnames, filenames in os.walk(module):
        dirnames[:] = [d for d in dirnames if d not in SKIP_DIRS]
        for name in filenames:
            if name.endswith(".java"):
                found.append(os.path.join(dirpath, name))
    return found


def check_single(module, root, rel, log_name, app_name, java_text):
    """一个模块的判据 ②③④⑤，返回错误列表。"""
    errors = []
    for path in logback_files(module):
        file_rel = os.path.relpath(path, root).replace(os.sep, "/")
        try:
            tree = ET.parse(path)
        except ET.ParseError as exc:
            errors.append("{}: logback 配置解析不了（{}）——服务起来时 logback 只会打一行错，"
                          "然后按默认配置跑".format(file_rel, exc))
            continue
        root = tree.getroot()
        includes_base = any(
            (node.get("resource") or "").endswith("base.xml") for node in root.iter("include"))
        appenders = {node.get("name") for node in root.iter("appender") if node.get("name")}

        # ② <file> 必须走占位符
        for node in root.iter("file"):
            value = (node.text or "").strip()
            if "$" not in value:
                errors.append("{}: <file> 写死成 {}——绕开了 LOG_PATH，只读根下这个路径不在挂载的卷里，"
                              "Pod 一重启日志就没了；用 ${{LOG_PATH}} 之类".format(file_rel, value))

        # ③ root 的引用必须有着落
        allowed = set(appenders)
        if includes_base:
            allowed |= BOOT_BASE_APPENDERS
        for node in root.iter("appender-ref"):
            ref = node.get("ref")
            if ref not in allowed:
                errors.append("{}: <root> 引用了 appender「{}」，但这份文件和 include 的 base.xml 里都没有"
                              "——logback 只打一行 WARN 就继续，这条日志静默丢".format(file_rel, ref))

        # ④ 不带点的 logger 必须有人取用
        for node in root.iter("logger"):
            name = node.get("name") or ""
            if not name or "." in name:
                continue
            if 'getLogger("{}")'.format(name) not in java_text:
                errors.append("{}: 声明了 <logger name=\"{}\">，但模块代码里没有 "
                              "LoggerFactory.getLogger(\"{}\")——一条没人用的死配置".format(
                                  file_rel, name, name))

    # ⑤ 文件名与服务名对得上
    if log_name:
        stem = os.path.basename(log_name)
        stem = stem[:-4] if stem.endswith(".log") else stem
        if not app_name:
            errors.append("{}: 声明了 logging.file.name 但读不到 spring.application.name，"
                          "没法核对文件名与服务名".format(rel))
        elif stem != app_name:
            errors.append("{}: logging.file.name 的文件名是 {}.log，服务名是 {}——值班按服务名去卷里"
                          "找不到这个文件".format(rel, stem, app_name))
    return errors


def check(root):
    module_count = 0
    declared = 0
    configs = 0
    errors = []
    for module in modules(root):
        rel = os.path.relpath(module, root).replace(os.sep, "/")
        main_resources = os.path.join(module, "src", "main", "resources")
        yml_text = "".join(read_text(path)
                           for path in sorted(glob.glob(os.path.join(main_resources, "application*.yml"))))
        if not yml_text:
            continue
        module_count += 1
        log_name = logging_file_name(yml_text)
        app_name = application_name(yml_text)
        files = logback_files(module)
        configs += len(files)
        if log_name:
            declared += 1
            if files:
                errors.append("{}: 声明了 logging.file.name（{}），同时又自带 {}——日志策略一半在 yml、"
                              "一半在 XML；自带的 XML include 了 Boot 的 base.xml 时，控制台上每行日志会写两遍".format(
                                  rel, log_name, os.path.basename(files[0])))
        java_text = "".join(read_text(path) for path in java_sources(module))
        errors.extend(check_single(module, root, rel, log_name, app_name, java_text))
    print("[{}] 模块 {} 个、声明 logging.file.name {} 个、logback 配置 {} 份、报出 {} 条".format(
        LOG_TAG, module_count, declared, configs, len(errors)))
    return errors


def write(path, body):
    os.makedirs(os.path.dirname(path) or ".", exist_ok=True)
    with open(path, "w", encoding="utf-8") as handle:
        handle.write(body)


CLEAN_YML = """server:
  port: 8011
spring:
  application:
    name: spring-cloud-order-service
logging:
  file:
    name: "${LOG_PATH:./logs}/spring-cloud-order-service.log"
  level:
    io.seata: debug
"""

LOGBACK_OK = """<configuration>
    <include resource="org/springframework/boot/logging/logback/base.xml" />
    <appender name="stdout" class="ch.qos.logback.core.ConsoleAppender">
        <encoder><pattern>%msg%n</pattern></encoder>
    </appender>
    <root level="INFO">
        <appender-ref ref="stdout"/>
    </root>
</configuration>
"""


def selftest():
    cases = []

    def case(name, files, expect):
        cases.append((name, files, expect))

    mod = "services/athena-order-service"
    resources = mod + "/src/main/resources"
    case("只有 logging.file.name，没有 logback", {resources + "/application.yml": CLEAN_YML}, 0)
    case("声明了文件名又自带 logback.xml 要报", {
        resources + "/application.yml": CLEAN_YML,
        resources + "/logback.xml": LOGBACK_OK}, 1)
    case("<file> 写死绝对路径要报", {
        resources + "/application.yml": CLEAN_YML.replace(
            'name: "${LOG_PATH:./logs}/spring-cloud-order-service.log"', "level:\n    root: INFO"),
        resources + "/logback.xml": LOGBACK_OK.replace(
            "</configuration>", """    <appender name="f" class="ch.qos.logback.core.FileAppender">
        <file>/tmp/skywalking-logs/logback/e2e-service-provider.log</file>
    </appender>
</configuration>""")}, 1)
    case("root 引用不存在的 appender 要报", {
        resources + "/application.yml": CLEAN_YML,
        resources + "/logback.xml": LOGBACK_OK.replace(
            '<appender-ref ref="stdout"/>', '<appender-ref ref="stdout"/><appender-ref ref="syslog"/>')}, 2)
    case("自定义 logger 没人取用要报", {
        resources + "/application.yml": CLEAN_YML,
        resources + "/logback.xml": LOGBACK_OK.replace(
            "</configuration>", """    <logger name="fileLogger" level="INFO"/>
</configuration>""")}, 2)
    case("自定义 logger 有人取用就放行", {
        resources + "/application.yml": CLEAN_YML,
        resources + "/logback.xml": LOGBACK_OK.replace(
            "</configuration>", """    <logger name="fileLogger" level="INFO"/>
</configuration>"""),
        mod + "/src/main/java/Demo.java": 'LoggerFactory.getLogger("fileLogger")'}, 1)
    case("文件名与服务名对不上要报", {
        resources + "/application.yml": CLEAN_YML.replace("spring-cloud-order-service.log", "athena-order.log")}, 1)
    case("自己整份接管（不声明 logging.file.name）时 logback 合法就放行", {
        resources + "/application.yml": CLEAN_YML.replace(
            '  file:\n    name: "${LOG_PATH:./logs}/spring-cloud-order-service.log"\n', ""),
        resources + "/logback.xml": LOGBACK_OK}, 0)
    case("examples 下的模块不参与", {
        "examples/athena-micro-service2/src/main/resources/application.yml": CLEAN_YML.replace(
            "spring-cloud-order-service", "spring-cloud-micro-service2"),
        "examples/athena-micro-service2/src/main/resources/logback.xml": LOGBACK_OK}, 0)
    case("没有 application.yml 的模块跳过", {
        "deploy/kubernetes/10-config.yaml": "kind: ConfigMap\n"}, 0)

    failed = 0
    for name, files, expect in cases:
        root = tempfile.mkdtemp(prefix="logback-config-")
        try:
            for rel, body in files.items():
                write(os.path.join(root, rel), body)
            got = len(check(root))
            if got != expect:
                print("  [自测失败] {}：期望 {} 条，实际 {} 条".format(name, expect, got))
                failed += 1
        finally:
            shutil.rmtree(root, ignore_errors=True)
    if failed:
        print("自测 {} 种里失败 {} 种".format(len(cases), failed))
        return 1
    print("自测 OK（{} 种都判对）：{}".format(len(cases), "、".join(item[0] for item in cases)))
    return 0


def main():
    parser = argparse.ArgumentParser(description="日志策略不许一半在 yml、一半在自带 logback.xml 里")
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
