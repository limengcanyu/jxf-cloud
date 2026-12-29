#!/usr/bin/env python3
"""同一个 Kafka topic 名在六处各写一遍，改一处漏一处不会有任何报错。

下单事件的 `order.created` 在仓库里写了 6 遍：order-service 的 `DEFAULT_TOPIC` 常量、
三个服务的 `application.yml`、point 与 alert 两处 `@KafkaListener` 的默认值。六处各自合法，
编译启动测试全绿，但三种失真都是静默的：

1. 改了 yml、忘改注解默认值——`${key:default}` 的默认值只在 key **不存在**时生效，平时看不出来，
   直到某份 yml 没被加载（profile 覆盖、清单漏注一个变量、测试里聚焦配置），消费端静默退回旧 topic；
2. 改了 key 名、忘改注解——默认值顶上，**配置项形同不存在**，改 yml 再也不会生效；
   Spring 对「引用了不存在的占位符」只在**没有默认值**时才抛异常；
3. 生产与消费各写错一个字符——生产发到 A、消费订 B，Kafka 会自动建 A，消息安静地堆在 A，
   消费端 lag 一直是 0（恰恰不会触发消费停摆告警）。

三条判据：

1. 注解里的默认值必须等于同模块 yml 里该 key 的值（拦第 1 种）；
2. 被引用的 key 必须在同模块 yml 里显式配置（拦第 2 种）；
3. 消费侧订阅的 topic 必须有人生产（拦第 3 种）。方向是单向的：允许「生产了没人订」，
   不允许「订了没人发」——后者一定是错的。

用法：
    python3 scripts/check_kafka_topics.py --root .
    python3 scripts/check_kafka_topics.py --root . --selftest
"""

import argparse
import os
import re
import sys

import yaml

# @KafkaListener(topics = "${key:default}")  —— 单行内，topics 紧跟左括号
LISTENER = re.compile(r'@KafkaListener\(\s*topics\s*=\s*"\$\{([^:}]+)(?::([^}]*))?\}"')
# @Value("${key:literal}")  —— 只关心 key 里带 topic 的
VALUE_LITERAL = re.compile(r'@Value\("\$\{([^:}"]+):([^}"]*)\}"\)')
# @Value("${key:" + CONST + "}")
VALUE_CONST = re.compile(r'@Value\("\$\{([^:}"]+):"\s*\+\s*([A-Za-z_][A-Za-z0-9_]*)\s*\+\s*"\}"\)')
# private static final String CONST = "value";
STRING_CONST = re.compile(r'(?:static\s+final\s+String|final\s+static\s+String)\s+([A-Za-z_][A-Za-z0-9_]*)\s*=\s*"([^"]*)"')

# 只看真的部署了的服务，示例组件（extensions/examples）用的是常量引用，不在本判据范围
SCAN_ROOTS = ("services", "monitor")


def java_files(root):
    files = []
    for scope in SCAN_ROOTS:
        base = os.path.join(root, scope)
        if not os.path.isdir(base):
            continue
        for dirpath, dirnames, filenames in os.walk(base):
            dirnames[:] = [d for d in dirnames if d not in ("target", ".git", "node_modules")]
            norm = dirpath.replace(os.sep, "/")
            if "/src/main/java" not in norm + "/":
                continue
            for name in filenames:
                if name.endswith(".java"):
                    files.append(os.path.join(dirpath, name))
    return sorted(files)


def module_root(path):
    """从 `.../模块根/src/main/java/...` 回到模块根。"""
    parts = path.split(os.sep)
    if "src" not in parts:
        return None
    idx = len(parts) - 1 - parts[::-1].index("src")
    return os.sep.join(parts[:idx]) if idx > 0 else None


def load_yml(path):
    if not os.path.isfile(path):
        return None
    with open(path, encoding="utf-8", errors="replace") as fh:
        docs = [d for d in yaml.safe_load_all(fh) if isinstance(d, dict)]
    merged = {}
    for doc in docs:
        merged = deep_merge(merged, doc)
    return merged


def deep_merge(base, extra):
    out = dict(base)
    for key, value in extra.items():
        if isinstance(value, dict) and isinstance(out.get(key), dict):
            out[key] = deep_merge(out[key], value)
        else:
            out[key] = value
    return out


def lookup(tree, dotted):
    node = tree
    for part in dotted.split("."):
        if not isinstance(node, dict) or part not in node:
            return None
        node = node[part]
    return node if isinstance(node, str) else None


def topic_keys(tree, prefix=""):
    """列出所有以 topic 结尾的 key（报错时列出来，省一次翻文件）。"""
    out = []
    if not isinstance(tree, dict):
        return out
    for key, value in tree.items():
        full = "{}.{}".format(prefix, key) if prefix else str(key)
        if isinstance(value, dict):
            out.extend(topic_keys(value, full))
        elif isinstance(value, str) and str(key).endswith("topic"):
            out.append(full)
    return out


def rel(path, root):
    return os.path.relpath(path, root)


def check(root):
    consumers = []   # (where, key, default)
    producers = []   # (where, key, default)
    modules = set()
    errors = []

    for path in java_files(root):
        try:
            text = open(path, encoding="utf-8", errors="replace").read()
        except OSError:
            continue
        where = rel(path, root)
        mroot = module_root(path)
        if mroot:
            modules.add(mroot)
        consts = dict(STRING_CONST.findall(text))

        for match in LISTENER.finditer(text):
            key, default = match.group(1), match.group(2)
            if default is None:
                errors.append("{} 的 @KafkaListener 引用了 ${{{}}} 却没有默认值——占位符缺失会让上下文起不来".format(where, key))
                continue
            consumers.append((where, key, default, mroot))

        for match in VALUE_LITERAL.finditer(text):
            key, default = match.group(1), match.group(2)
            if "topic" in key:
                producers.append((where, key, default, mroot))

        for match in VALUE_CONST.finditer(text):
            key, const = match.group(1), match.group(2)
            if "topic" in key:
                if const not in consts:
                    errors.append("{} 的 @Value 引用了常量 {}，但在本文件里找不到它的字符串值".format(where, const))
                    continue
                producers.append((where, key, consts[const], mroot))

    # 判据 ①②：默认值与同模块 yml 的值一致，且 key 真的被配置了
    for where, key, default, mroot in consumers + producers:
        if not mroot:
            continue
        yml_path = os.path.join(mroot, "src", "main", "resources", "application.yml")
        tree = load_yml(yml_path)
        if tree is None:
            errors.append("{} 引用了 ${{{}}}，但 {} 不存在——判据无从校验".format(
                where, key, rel(yml_path, root)))
            continue
        actual = lookup(tree, key)
        if actual is None:
            errors.append("{} 引用的 ${{{}}} 在同模块 application.yml 里没有配置，"
                          "默认值会静默顶上（改 yml 再也不会生效）；该文件里以 topic 结尾的 key：{}".format(
                              where, key, ", ".join(topic_keys(tree)) or "（没有）"))
        elif actual != default:
            errors.append("{} 的默认值是 {}，同模块 application.yml 里 {} 是 {}——改了一处漏了另一处".format(
                where, default, key, actual))

    # 判据 ③：订了没人发
    produced = {default for _, _, default, _ in producers}
    for where, key, default, _ in consumers:
        if produced and default not in produced:
            errors.append("{} 订阅的 topic {} 没有任何生产者在发（生产侧：{}）——"
                          "消息会堆在别的主题上，消费端 lag 一直是 0".format(
                              where, default, ", ".join(sorted(produced))))

    return consumers, producers, len(modules), errors


def sample(yml_value="order.created", listener_default="order.created",
           producer=True, constant_listener=False, yml_missing=False):
    yml = "" if yml_missing else (
        "demo:\n  order-consumer:\n    topic: {}\n".format(yml_value)
        if yml_value is not None else "demo:\n  order-consumer:\n    enabled: true\n")
    if producer:
        yml += "athena:\n  order:\n    event:\n      topic: order.created\n"
    consumer_java = (
        "class Demo {\n"
        "    @KafkaListener(topics = \"${demo.order-consumer.topic:TAIL}\")\n"
        "    void onMessage() {}\n}\n"
    )
    if constant_listener:
        consumer_java = (
            "class Demo {\n"
            "    @KafkaListener(topics = Demo.TOPIC + \":x\")\n"
            "    void onMessage() {}\n}\n"
        )
    consumer_java = consumer_java.replace("TAIL", listener_default)
    producer_java = (
        "class Demo {\n"
        "    static final String DEFAULT_TOPIC = \"order.created\";\n"
        "    Demo(@Value(\"${athena.order.event.topic:\" + DEFAULT_TOPIC + \"}\") String topic) {}\n}\n"
        if producer else "class Demo {\n}\n"
    )
    return yml, consumer_java, producer_java


def selftest():
    import tempfile
    cases = [
        ("三处一致", dict(), False),
        ("yml 与默认值不一致", dict(yml_value="order_created"), True),
        ("key 在 yml 里不存在", dict(yml_value=None), True),
        ("yml 整个缺失", dict(yml_missing=True), True),
        ("订了没人发（两侧一起改成 order_created）", dict(listener_default="order_created"), True),
        ("生产了没人订", dict(producer=True), False),
        ("@KafkaListener 用常量而非占位符", dict(constant_listener=True), False),
    ]
    for name, kwargs, should_fail in cases:
        with tempfile.TemporaryDirectory() as tmp:
            module = os.path.join(tmp, "services", "demo-service")
            res = os.path.join(module, "src", "main", "resources")
            java = os.path.join(module, "src", "main", "java", "demo")
            os.makedirs(res)
            os.makedirs(java)
            yml, consumer_java, producer_java = sample(**kwargs)
            with open(os.path.join(res, "application.yml"), "w", encoding="utf-8") as fh:
                fh.write(yml)
            with open(os.path.join(java, "Demo.java"), "w", encoding="utf-8") as fh:
                fh.write(consumer_java + "\n" + producer_java)
            _, _, _, errors = check(tmp)
        if should_fail and not errors:
            print("[kafka-topics] FAILED 自测：{} 该报错却没报".format(name))
            return 1
        if not should_fail and errors:
            print("[kafka-topics] FAILED 自测：{} 不该报错却报了 {}".format(name, errors))
            return 1
    print("[kafka-topics] 自测 OK（三处一致 / yml 与默认值不一致 / key 不在 yml / yml 缺失 / "
          "订了没人发 / 生产了没人订 / 常量引用不算 七种都判对）")
    return 0


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--root", default=".")
    parser.add_argument("--selftest", action="store_true")
    args = parser.parse_args()

    if args.selftest:
        return selftest()

    consumers, producers, modules, errors = check(args.root)
    print("[kafka-topics] {} 个模块，topic 引用 生产 {} 处 / 消费 {} 处".format(
        modules, len(producers), len(consumers)))
    if errors:
        for item in errors:
            print("[kafka-topics] FAILED " + item)
        return 1
    print("[kafka-topics] OK")
    return 0


if __name__ == "__main__":
    sys.exit(main())

