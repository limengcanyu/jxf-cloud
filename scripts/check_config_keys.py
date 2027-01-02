#!/usr/bin/env python3
"""`application*.yml` 里写的自定义配置键，必须真的有人在读。

Spring Boot 的 `@ConfigurationProperties` 默认 `ignoreUnknownFields = true`：yml 里多出一个
没人认的键，**不报错、不警告**，绑定器直接跳过，字段留着类里的默认值。键名敲错一个字母、
或者重构时改了字段名忘了改 yml，表现都是「这个配置项没生效」，而且启动日志里一个字都没有。

实测（order 的真实 classpath，`Binder` 直接加载它的 `application.yml`，前缀
`athena.order.reconcile` 绑到 `OrderReconcileProperties`）：

    键名对、值 999： batchSize=999 limit=500 maxMismatch=20 interval=PT24H
    键名写成 batchsizee、值 999： batchSize=200 limit=500 maxMismatch=20 interval=PT24H

第二行没有任何输出、没有异常，只有 `batchSize` 悄悄退回类里的 200。

判据两条：

1. `athena.*` 的每个叶子键，必须被下面四种方式之一命中：
   - `@ConfigurationProperties(prefix = "P")` 的类里存在同名字段链（嵌套内部类按字段类型往下走，
     kebab-case 与 camelCase 互认）；
   - `@ConditionalOnProperty(prefix = "P", name = "N")` 组合出的 `P.N`；
   - `@Value("${…}")` 里的键；
   - `Environment.getProperty("…")` / `getRequiredProperty("…")` 里的键。
   四种都算「读点」：本仓的开关类配置大量走 `@ConditionalOnProperty`（高危接口默认不装配），
   只认 `@ConfigurationProperties` 会把它们全判成死配置。
2. `@ConfigurationProperties(prefix = …)` 的前缀必须以 `athena.` 开头。本仓自定义配置全在
   `athena.*` 下，混进一个别的前缀，`grep athena.` 找不到它，环境变量名也跟着变成另一套。

反方向（代码里有字段、yml 没配）不查：字段都带默认值，不配是正常的。

用法：
    python3 scripts/check_config_keys.py --root .
    python3 scripts/check_config_keys.py --root . --selftest
"""

import argparse
import glob
import os
import re
import shutil
import sys
import tempfile

import yaml

SKIP_DIRS = {"target", "node_modules", ".git", "examples"}
PREFIX = "athena"
OWN_PREFIX = "athena."
LOG_TAG = "config-keys"

CLASS_START = re.compile(r"\bclass\s+(\w+)")
FIELD = re.compile(r"private\s+(?:static\s+|final\s+)*([\w<>\[\],.\s]+?)\s+(\w+)\s*[=;]")
CONFIG_PROPS = re.compile(r"@ConfigurationProperties\([^)]*prefix\s*=\s*\"([^\"]+)\"[^)]*\)")
CONDITIONAL = re.compile(r"@ConditionalOnProperty\(([^)]*)\)")
VALUE_KEY = re.compile(r"\$\{([A-Za-z0-9_.\-]+)")
ENV_KEY = re.compile(r"get(?:Required)?Property\(\s*\"([A-Za-z0-9_.\-]+)\"")


def strip_noise(text):
    """把注释与字符串内容替换成空格，保留位置——括号匹配要在代码骨架上做。"""
    out = list(text)
    i, n = 0, len(text)
    while i < n:
        if text.startswith("//", i):
            j = text.find("\n", i)
            j = n if j < 0 else j
            for k in range(i, j):
                out[k] = " "
            i = j
        elif text.startswith("/*", i):
            j = text.find("*/", i + 2)
            j = n if j < 0 else j + 2
            for k in range(i, j):
                if out[k] != "\n":
                    out[k] = " "
            i = j
        elif text[i] == '"':
            j = i + 1
            while j < n and text[j] != '"':
                if text[j] == "\\":
                    j += 1
                j += 1
            for k in range(i + 1, min(j, n)):
                if out[k] != "\n":
                    out[k] = " "
            i = j + 1
        else:
            i += 1
    return "".join(out)


def match_brace(text, start):
    depth = 0
    for i in range(start, len(text)):
        if text[i] == "{":
            depth += 1
        elif text[i] == "}":
            depth -= 1
            if depth == 0:
                return i
    return -1


def parse_classes(text):
    """{类名: [(字段名, 字段类型)]}，包含嵌套的内部类。"""
    clean = strip_noise(text)
    bodies = []
    for matched in CLASS_START.finditer(clean):
        brace = clean.find("{", matched.end())
        if brace < 0:
            continue
        if re.search(r"[;{}]", clean[matched.end():brace]):
            continue
        end = match_brace(clean, brace)
        if end < 0:
            continue
        bodies.append((matched.group(1), brace + 1, end))
    fields = {}
    for name, start, end in bodies:
        for matched in FIELD.finditer(clean, start, end):
            owner = min((body for body in bodies if body[1] <= matched.start() < body[2]),
                        key=lambda body: body[2] - body[1])
            fields.setdefault(owner[0], []).append(
                (matched.group(2), matched.group(1).strip()))
    return {name: fields.get(name, []) for name, _, _ in bodies}


def camel(word):
    parts = word.split("-")
    return parts[0] + "".join(part.capitalize() for part in parts[1:])


def top_class(text):
    clean = strip_noise(text)
    matched = re.search(r"public\s+class\s+(\w+)", clean)
    return matched.group(1) if matched else None


def yml_files(root):
    return [path for path in sorted(glob.glob(
        os.path.join(root, "**", "src", "main", "resources", "application*.yml"), recursive=True))
        if not any("/" + skip + "/" in path for skip in SKIP_DIRS)]


def flatten(node, prefix=""):
    keys = []
    if isinstance(node, dict):
        for key, value in node.items():
            path = prefix + str(key)
            if isinstance(value, dict):
                keys.extend(flatten(value, path + "."))
            else:
                keys.append(path)
    return keys


def collect(root):
    keys = {}
    parse_errors = []
    for path in yml_files(root):
        rel = os.path.relpath(path, root).replace(os.sep, "/")
        try:
            data = yaml.safe_load(open(path, encoding="utf-8", errors="replace"))
        except yaml.YAMLError as exc:
            parse_errors.append("{}: yaml 解析不了（{}）".format(rel, exc))
            continue
        if isinstance(data, dict) and PREFIX in data:
            for key in flatten(data[PREFIX], PREFIX + "."):
                keys.setdefault(key, rel)

    class_map = {}
    conditional = {}
    values = {}
    envs = {}
    prefixes = {}
    for path in glob.glob(os.path.join(root, "**", "*.java"), recursive=True):
        if any("/" + skip + "/" in path for skip in SKIP_DIRS) or "/src/test/" in path:
            continue
        rel = os.path.relpath(path, root).replace(os.sep, "/")
        text = open(path, encoding="utf-8", errors="replace").read()
        for matched in CONFIG_PROPS.finditer(text):
            prefixes.setdefault(matched.group(1), rel)
            classes = parse_classes(text)
            top = top_class(text)
            if top is None:
                parse_errors.append("{}: 有 @ConfigurationProperties 却找不到 public class".format(rel))
                continue
            class_map[matched.group(1)] = {"classes": classes, "top": top, "file": rel}
        for matched in CONDITIONAL.finditer(text):
            body = matched.group(1)
            prefix_m = re.search(r"prefix\s*=\s*\"([^\"]+)\"", body)
            name_m = re.search(r"name\s*=\s*\"([^\"]+)\"", body)
            if prefix_m and name_m:
                for name in [item.strip() for item in name_m.group(1).split(",") if item.strip()]:
                    conditional.setdefault(prefix_m.group(1) + "." + name, rel)
        for matched in VALUE_KEY.finditer(text):
            values.setdefault(matched.group(1), rel)
        for matched in ENV_KEY.finditer(text):
            envs.setdefault(matched.group(1), rel)
    return {"keys": keys, "class_map": class_map, "conditional": conditional,
            "values": values, "envs": envs, "prefixes": prefixes,
            "parse_errors": parse_errors}


def resolve_path(path, entry):
    current = entry["top"]
    segments = path.split(".")
    for index, segment in enumerate(segments):
        target = camel(segment)
        matched_type = None
        for name, field_type in entry["classes"].get(current, []):
            if name == target:
                matched_type = field_type
                break
        if matched_type is None:
            return False, "{} 里没有字段「{}」".format(current, target)
        base = matched_type.split("<")[0].strip()
        if base in entry["classes"]:
            current = base
        elif index != len(segments) - 1:
            return False, "「{}」是 {}，不是配置对象，不能再往里走".format(target, base)
    return True, None


def owner_of(key, data):
    """返回 (命中的方式, 说明)；没命中就 (None, 为什么找不着)。"""
    if key in data["conditional"]:
        return "cond", "@ConditionalOnProperty（{}）".format(data["conditional"][key])
    if key in data["values"]:
        return "value", "@Value（{}）".format(data["values"][key])
    if key in data["envs"]:
        return "env", "Environment.getProperty（{}）".format(data["envs"][key])
    candidates = [prefix for prefix in data["class_map"]
                  if key == prefix or key.startswith(prefix + ".")]
    reasons = []
    for prefix in sorted(candidates, key=len, reverse=True):
        entry = data["class_map"][prefix]
        path = "" if key == prefix else key[len(prefix) + 1:]
        if not path:
            return "props", "@ConfigurationProperties（{}）".format(entry["file"])
        ok, why = resolve_path(path, entry)
        if ok:
            return "props", "@ConfigurationProperties（{}）".format(entry["file"])
        reasons.append("{}：{}".format(prefix, why))
    if reasons:
        return None, "；".join(reasons)
    return None, "没有任何 @ConfigurationProperties / @ConditionalOnProperty / @Value / Environment 读它"


def check(root):
    data = collect(root)
    errors = list(data["parse_errors"])
    for key, rel in sorted(data["keys"].items()):
        reader, detail = owner_of(key, data)
        if reader is None:
            errors.append("{}: 配置键「{}」没有任何读点——{}；Spring Boot 会静默忽略它，"
                          "该配置项不生效、字段留着默认值，启动日志里一个字都没有".format(rel, key, detail))
    for prefix, rel in sorted(data["prefixes"].items()):
        if not prefix.startswith(OWN_PREFIX):
            errors.append("{}: @ConfigurationProperties 的前缀是「{}」，本仓自定义配置统一在 "
                          "「{}*」下——换个人 grep 就找不到它，环境变量名也跟着变成另一套".format(
                              rel, prefix, OWN_PREFIX))
    print("[{}] 读点：Properties 前缀 {} 个、@ConditionalOnProperty {} 个、@Value {} 个、"
          "Environment {} 个；yml 里 {} 键，报出 {} 条".format(
              LOG_TAG, len(data["prefixes"]), len(data["conditional"]), len(data["values"]),
              len(data["envs"]), len(data["keys"]), len(errors)))
    return errors


def write(path, body):
    os.makedirs(os.path.dirname(path) or ".", exist_ok=True)
    with open(path, "w", encoding="utf-8") as handle:
        handle.write(body)


YML = """spring:
  application:
    name: demo
athena:
  order:
    reconcile:
      enabled: true
      batch-size: 200
"""

PROPS = """package demo;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "athena.order.reconcile")
public class OrderProperties {

    private boolean enabled = false;

    private int batchSize = 200;

    private Archive archive = new Archive();

    public static class Archive {
        private int maxBatches = 10;
    }
}
"""

MOD = "services/demo"
RES = MOD + "/src/main/resources"
PROPS_PATH = MOD + "/src/main/java/demo/OrderProperties.java"


def selftest():
    cases = []

    def case(name, files, expect):
        cases.append((name, files, expect))

    case("键都能对上字段", {RES + "/application.yml": YML, PROPS_PATH: PROPS}, 0)
    case("yml 多一个没人读的键要报", {
        RES + "/application.yml": YML.replace("batch-size: 200", "batch-size: 200\n      batchsizee: 900"),
        PROPS_PATH: PROPS}, 1)
    case("嵌套内部类的字段也算读点", {
        RES + "/application.yml": YML.replace(
            "batch-size: 200", "batch-size: 200\n      archive:\n        max-batches: 3"),
        PROPS_PATH: PROPS}, 0)
    case("路径多一层就报", {
        RES + "/application.yml": YML.replace(
            "batch-size: 200", "batch-size: 200\n      archive:\n        wrong:\n          max-batches: 3"),
        PROPS_PATH: PROPS}, 1)
    case("@ConditionalOnProperty 算读点", {
        RES + "/application.yml":
            "athena:\n  order:\n    adjust:\n      enabled: true\n"
            "    reconcile:\n      enabled: true\n      batch-size: 200\n",
        PROPS_PATH: PROPS,
        MOD + "/src/main/java/demo/AdjustController.java":
            "@ConditionalOnProperty(prefix = \"athena.order.adjust\", name = \"enabled\", havingValue = \"true\")\n"
            "public class AdjustController {}\n"}, 0)
    case("@Value 算读点", {
        RES + "/application.yml": YML.replace("      enabled: true", "      enabled: true\n      topic: a.b"),
        PROPS_PATH: PROPS,
        MOD + "/src/main/java/demo/Pub.java":
            "public class Pub {\n    Pub(@Value(\"${athena.order.reconcile.topic:x}\") String topic) {}\n}\n"}, 0)
    case("Environment.getProperty 算读点", {
        RES + "/application.yml": YML.replace("      enabled: true", "      enabled: true\n      topic: a.b"),
        PROPS_PATH: PROPS,
        MOD + "/src/main/java/demo/Reader.java":
            "public class Reader {\n    Reader(Environment env) { env.getProperty(\"athena.order.reconcile.topic\"); }\n}\n"}, 0)
    # 前缀换了，原来那两个键就没人读了：3 条 = 1 条前缀 + 2 条失去读点
    case("前缀不是 athena. 要报", {
        RES + "/application.yml": YML, PROPS_PATH: PROPS.replace(
            'prefix = "athena.order.reconcile"', 'prefix = "order.reconcile"')}, 3)
    case("examples 下的模块不参与", {
        "examples/demo/src/main/resources/application.yml": YML.replace("batch-size: 200", "batch-size: 200\n      nobody: 1"),
        "examples/demo/src/main/java/demo/OrderProperties.java": PROPS}, 0)
    case("yaml 写坏了要报", {RES + "/application.yml": "athena: [unclosed\n"}, 1)

    failed = 0
    for name, files, expect in cases:
        root = tempfile.mkdtemp(prefix="config-keys-")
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
    parser = argparse.ArgumentParser(description="yml 里写的自定义配置键必须真的有读点")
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
