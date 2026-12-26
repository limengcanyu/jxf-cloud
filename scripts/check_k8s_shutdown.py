#!/usr/bin/env python3
"""停机窗口的两侧对账：k8s 的 terminationGracePeriodSeconds ↔ Spring 的 graceful shutdown。

Pod 被删时会收到 SIGTERM，随后 `terminationGracePeriodSeconds` 到点就是 SIGKILL。这段时间里：

- Spring 只有在 `server.shutdown: graceful` 时才会「停止接新请求、等在途请求处理完」；
  默认是 `immediate`，直接断连——此时 `spring.lifecycle.timeout-per-shutdown-phase` 是个
  摆设，写了也没用；
- `timeout-per-shutdown-phase` 是 Spring 自己等待的上限。它大于 k8s 的 grace，SIGKILL 会
  在在途请求处理完之前落下；它远小于 grace，多出来的时间白等；
- 两边都不显式声明时靠的是框架默认值（Spring 30s、k8s 30s），框架升级会静默改变停机窗口。

所以三条判据：

1. `server.shutdown` 必须是 `graceful`（模块自身 `application.yml` 或它 import 的
   `athena-common.yml` 里）；
2. `spring.lifecycle.timeout-per-shutdown-phase` 必须显式声明，不许吃 Spring 默认 30s；
3. 清单的 `terminationGracePeriodSeconds` 必须显式，且 >= timeout + MARGIN（默认 10s，
   留给 endpoint 摘除传播）。

`timeout-per-shutdown-phase` 缺失时按 Spring 默认 30s 参与判据 3，判据 2 仍单独报错。

用法：
    python3 scripts/check_k8s_shutdown.py --root .
    python3 scripts/check_k8s_shutdown.py --root . --selftest
"""

import argparse
import glob
import os
import sys

import yaml

# Spring 的默认值（org.springframework.boot.web.server.WebServerFactoryCustomizer /
# ShutdownProperties）：两者都不显式声明时就是 30s + immediate。
SPRING_DEFAULT_TIMEOUT = 30
K8S_DEFAULT_GRACE = 30
# endpoint 摘除传播给 in-flight 请求留的余量
MARGIN = 10
COMMON_CONFIG = "athena-common.yml"


def deployments(root_dir):
    """yield (清单文件名, deployment 名, pod spec)。"""
    pattern = os.path.join(root_dir, "deploy", "kubernetes", "*.yaml")
    for path in sorted(glob.glob(pattern)):
        with open(path, encoding="utf-8") as handle:
            for doc in yaml.safe_load_all(handle):
                if not doc or doc.get("kind") != "Deployment":
                    continue
                spec = (doc.get("spec") or {}).get("template", {}).get("spec", {})
                yield os.path.basename(path), doc["metadata"].get("name", "?"), spec


def module_of(image):
    """`athena/athena-gateway:1.0.0-SNAPSHOT` → `athena-gateway`；非 athena 镜像返回 None。"""
    if not image or not image.startswith("athena/"):
        return None
    return image[len("athena/"):].split(":", 1)[0]


def find_application(root_dir, module):
    for pattern in ("*/{}/src/main/resources/application.yml".format(module),
                    "*/*/{}/src/main/resources/application.yml".format(module)):
        for path in glob.glob(os.path.join(root_dir, pattern)):
            return path
    return None


def find_common_config(root_dir):
    for path in glob.glob(os.path.join(root_dir, "**", COMMON_CONFIG), recursive=True):
        if os.sep + "target" + os.sep in path:
            continue
        return path
    return None


def read_yaml(path):
    with open(path, encoding="utf-8") as handle:
        return yaml.safe_load(handle) or {}


def deep_merge(base, override):
    """override 覆盖 base（Spring：import 进来的配置优先级更低）。"""
    merged = dict(base)
    for key, value in override.items():
        if isinstance(value, dict) and isinstance(merged.get(key), dict):
            merged[key] = deep_merge(merged[key], value)
        else:
            merged[key] = value
    return merged


def module_config(root_dir, module):
    """返回 (合并后的配置, 说明)。说明用来说清值来自哪些文件。"""
    app = find_application(root_dir, module)
    if app is None:
        return None, "仓库里找不到模块 {} 的 application.yml".format(module)
    config = read_yaml(app)
    sources = [os.path.basename(app)]
    imports = ((config.get("spring") or {}).get("config") or {}).get("import")
    imported = []
    if isinstance(imports, str):
        imported = [imports]
    elif isinstance(imports, list):
        imported = imports
    if any(str(item).endswith(COMMON_CONFIG) for item in imported):
        common = find_common_config(root_dir)
        if common is None:
            return None, "{} import 了 {} 但仓库里找不到它".format(module, COMMON_CONFIG)
        config = deep_merge(read_yaml(common), config)
        sources.insert(0, os.path.relpath(common, root_dir))
    return config, " + ".join(sources)


def dig(config, *keys):
    node = config
    for key in keys:
        if not isinstance(node, dict):
            return None
        node = node.get(key)
        if node is None:
            return None
    return node


def parse_seconds(value):
    """`20s` / `500ms` / `20` → 秒（float）；无法解析返回 None。"""
    if isinstance(value, (int, float)):
        return float(value)
    text = str(value).strip().lower()
    try:
        if text.endswith("ms"):
            return float(text[:-2]) / 1000.0
        if text.endswith("s"):
            return float(text[:-1])
        if text.endswith("m"):
            return float(text[:-1]) * 60.0
        return float(text)
    except ValueError:
        return None


def check(root_dir):
    checked = 0
    errors = []
    for manifest, name, spec in deployments(root_dir):
        grace = spec.get("terminationGracePeriodSeconds")
        for container in spec.get("containers") or []:
            module = module_of(container.get("image"))
            if module is None:
                continue
            checked += 1
            where = "{} 的 {}（{}）".format(manifest, name, module)

            config, source = module_config(root_dir, module)
            if config is None:
                errors.append("{}：{}".format(where, source))
                continue

            # 1) 必须是优雅停机，否则 timeout 写了也不生效
            shutdown = dig(config, "server", "shutdown")
            if shutdown != "graceful":
                errors.append("{}：server.shutdown 是 {!r}（来自 {}），必须 graceful——"
                              "immediate 收到 SIGTERM 直接断连，timeout-per-shutdown-phase 起不到作用"
                              .format(where, shutdown, source))

            # 2) timeout 必须显式
            raw_timeout = dig(config, "spring", "lifecycle", "timeout-per-shutdown-phase")
            timeout = parse_seconds(raw_timeout) if raw_timeout is not None else None
            if raw_timeout is None:
                errors.append("{}：没有显式声明 spring.lifecycle.timeout-per-shutdown-phase"
                              "（来自 {}），会吃 Spring 默认 {}s——框架升级会静默改变停机窗口"
                              .format(where, source, SPRING_DEFAULT_TIMEOUT))
                timeout = float(SPRING_DEFAULT_TIMEOUT)
            elif timeout is None:
                errors.append("{}：timeout-per-shutdown-phase = {!r} 解析不出秒数"
                              .format(where, raw_timeout))
                continue

            # 3) grace 显式且留够余量
            if grace is None:
                errors.append("{}：没有显式声明 terminationGracePeriodSeconds，会吃 k8s 默认 {}s——"
                              "与 {:g}s 的停机窗只差 {:g}s，SIGKILL 可能切在在途请求上"
                              .format(where, K8S_DEFAULT_GRACE, timeout,
                                      K8S_DEFAULT_GRACE - timeout))
                continue
            if grace < timeout + MARGIN:
                errors.append("{}：terminationGracePeriodSeconds={:g} 但 timeout-per-shutdown-phase={:g}s，"
                              "余量只剩 {:g}s（要求至少 {:g}s 留给 endpoint 摘除传播）"
                              .format(where, grace, timeout, grace - timeout, MARGIN))

    return checked, errors


def selftest():
    import tempfile

    with tempfile.TemporaryDirectory() as tmp:
        def write(rel, text):
            path = os.path.join(tmp, rel)
            os.makedirs(os.path.dirname(path), exist_ok=True)
            with open(path, "w", encoding="utf-8") as handle:
                handle.write(text)

        manifest = """apiVersion: apps/v1
kind: Deployment
metadata:
  name: athena-gateway
spec:
  template:
    spec:
{grace}      containers:
        - name: app
          image: athena/athena-gateway:1.0.0-SNAPSHOT
"""

        def deploy(grace="      terminationGracePeriodSeconds: 40\n"):
            return manifest.format(grace=grace)

        def app(shutdown="graceful", timeout="20s", layer2=True):
            text = "server:\n  port: 8091\n"
            if shutdown is not None:
                text += "  shutdown: {}\n".format(shutdown)
            text += "spring:\n"
            if timeout is not None:
                text += "  lifecycle:\n    timeout-per-shutdown-phase: {}\n".format(timeout)
            if layer2:
                text += "  config:\n    import: classpath:athena-common.yml\n"
            return text

        write("deploy/kubernetes/30-gateway.yaml", deploy())
        write("platform/athena-gateway/src/main/resources/application.yml", app(layer2=False))

        # 1) 全对
        checked, errors = check(tmp)
        if errors or checked != 1:
            print("[k8s-shutdown] FAILED 自测：全对时不该报错（checked=%d）%s" % (checked, errors))
            return 1

        # 2) 缺 timeout（gateway 今天的真实状态：只写了 server.shutdown）
        write("platform/athena-gateway/src/main/resources/application.yml",
              app(timeout=None, layer2=False))
        _, errors = check(tmp)
        if not any("Spring 默认 30s" in item for item in errors):
            print("[k8s-shutdown] FAILED 自测：缺 timeout 没被拦下 → %s" % errors)
            return 1

        # 3) shutdown 不是 graceful
        write("platform/athena-gateway/src/main/resources/application.yml",
              app(shutdown="immediate", layer2=False))
        _, errors = check(tmp)
        if not any("必须 graceful" in item for item in errors):
            print("[k8s-shutdown] FAILED 自测：immediate 没被拦下 → %s" % errors)
            return 1

        # 4) 余量不足
        write("platform/athena-gateway/src/main/resources/application.yml", app(layer2=False))
        write("deploy/kubernetes/30-gateway.yaml", deploy("      terminationGracePeriodSeconds: 25\n"))
        _, errors = check(tmp)
        if not any("余量只剩 5" in item for item in errors):
            print("[k8s-shutdown] FAILED 自测：余量不足没被拦下 → %s" % errors)
            return 1

        # 5) 缺 grace
        write("deploy/kubernetes/30-gateway.yaml", deploy(""))
        _, errors = check(tmp)
        if not any("k8s 默认 30s" in item for item in errors):
            print("[k8s-shutdown] FAILED 自测：缺 grace 没被拦下 → %s" % errors)
            return 1

        # 6) 从 athena-common.yml 继承 timeout（服务自己只写 server.shutdown）
        write("deploy/kubernetes/30-gateway.yaml", deploy())
        write("platform/athena-gateway/src/main/resources/application.yml",
              app(timeout=None, layer2=True))
        write("common/athena-common-web/src/main/resources/athena-common.yml",
              "server:\n  shutdown: graceful\nspring:\n  lifecycle:\n"
              "    timeout-per-shutdown-phase: 20s\n")
        checked, errors = check(tmp)
        if errors or checked != 1:
            print("[k8s-shutdown] FAILED 自测：import 继承的 timeout 没被认出来 %s" % errors)
            return 1

    print("[k8s-shutdown] 自测 OK（全对 / 缺 timeout / 非 graceful / 余量不足 / 缺 grace / "
          "import 继承 六种都判对）")
    return 0


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--root", default=".")
    parser.add_argument("--selftest", action="store_true")
    args = parser.parse_args()

    if args.selftest:
        return selftest()

    checked, errors = check(args.root)
    print("[k8s-shutdown] %d 个服务的停机窗口两侧对账" % checked)
    if errors:
        for item in errors:
            print("[k8s-shutdown] FAILED " + item)
        return 1
    print("[k8s-shutdown] OK")
    return 0


if __name__ == "__main__":
    sys.exit(main())