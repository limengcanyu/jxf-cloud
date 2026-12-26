#!/usr/bin/env python3
"""清单端口 ↔ 服务端口的交叉校验。

为什么要有这条：`scripts/verify.sh` 的 `check_k8s` 已经验过「探针端口在 containerPort
里」，但那是清单**内部**自洽。自洽不等于正确——把 `containerPort` 和三条探针一起
从 8091 改成 9091，探针照样落在 containerPort 里，校验全绿，Pod 却连不上：服务还
在 8091 上监听。

这类漂移的触发方式很普通：改了 `application.yml` 的 `server.port`，忘了改清单；
或者改了清单，忘了改 yml。两边各自都「合法」，只有拿在一起比才看得出来。

对账口径：Deployment 里的镜像名 → 模块目录 → `application.yml` 的 `server.port`，
必须等于 `containerPort`。镜像名就是模块名（`athena/athena-gateway:tag` → `athena-gateway`），
这条规则由 `.github/workflows/maven.yml` 与 `scripts/build-images.sh` 共同维持。

非 `athena/` 前缀的镜像（`mysql:8.4`）跳过：那是外部镜像，仓库里没有对应模块。

用法：
    python3 scripts/check_k8s_ports.py --root .
    python3 scripts/check_k8s_ports.py --root . --selftest
"""

import argparse
import glob
import os
import sys

import yaml


def deployments(root_dir):
    """返回 [(清单文件名, deployment 名, container dict)]。"""
    found = []
    pattern = os.path.join(root_dir, "deploy", "kubernetes", "*.yaml")
    for path in sorted(glob.glob(pattern)):
        with open(path, encoding="utf-8") as handle:
            try:
                docs = list(yaml.safe_load_all(handle))
            except yaml.YAMLError as error:
                found.append((os.path.basename(path), "?", {"__error__": str(error)}))
                continue
        for doc in docs:
            if not doc or doc.get("kind") != "Deployment":
                continue
            spec = (doc.get("spec") or {}).get("template", {}).get("spec", {})
            for container in spec.get("containers") or []:
                found.append((os.path.basename(path), doc["metadata"].get("name", "?"), container))
    return found


def module_of(image):
    """`athena/athena-gateway:1.0.0-SNAPSHOT` → `athena-gateway`；非 athena 镜像返回 None。"""
    if not image or not image.startswith("athena/"):
        return None
    name = image[len("athena/"):]
    return name.split(":", 1)[0]


def server_port(root_dir, module):
    """找模块的 application.yml 并读 server.port。返回 (端口或 None, 问题描述或 None)。"""
    for pattern in ("*/{}/src/main/resources/application.yml".format(module),
                    "*/*/{}/src/main/resources/application.yml".format(module)):
        for path in glob.glob(os.path.join(root_dir, pattern)):
            with open(path, encoding="utf-8") as handle:
                try:
                    config = yaml.safe_load(handle) or {}
                except yaml.YAMLError as error:
                    return None, "{} 解析失败：{}".format(os.path.relpath(path, root_dir), error)
            port = (config.get("server") or {}).get("port")
            if port is None:
                return None, "{} 里没有 server.port".format(os.path.relpath(path, root_dir))
            try:
                return int(port), None
            except (TypeError, ValueError):
                return None, "{} 的 server.port 不是字面量数字（{}），无法静态对账".format(
                    os.path.relpath(path, root_dir), port)
    return None, "仓库里找不到模块 {} 的 application.yml".format(module)


def check(root_dir):
    """返回 (对上的数量, 跳过的数量, 错误列表)。"""
    matched, skipped, errors = 0, 0, []
    for filename, dep, container in deployments(root_dir):
        if "__error__" in container:
            errors.append("{}: YAML 解析失败：{}".format(filename, container["__error__"]))
            continue
        image = container.get("image", "")
        module = module_of(image)
        if module is None:
            skipped += 1
            continue
        ports = [p.get("containerPort") for p in (container.get("ports") or [])
                 if p.get("containerPort")]
        if not ports:
            errors.append("{}: {} 没有声明 containerPort".format(dep, module))
            continue
        port, problem = server_port(root_dir, module)
        if problem:
            errors.append("{}: {}".format(dep, problem))
            continue
        for declared in ports:
            if int(declared) != port:
                errors.append("{}: 清单 containerPort={} 但 {} 的 server.port={}（改了哪边忘了另一边？）"
                              .format(dep, declared, module, port))
            else:
                matched += 1
    return matched, skipped, errors


def selftest():
    import tempfile

    with tempfile.TemporaryDirectory() as tmp:
        def write(rel, text):
            path = os.path.join(tmp, rel)
            os.makedirs(os.path.dirname(path), exist_ok=True)
            with open(path, "w", encoding="utf-8") as handle:
                handle.write(text)

        def deployment(name, image, port, extra=""):
            return """apiVersion: apps/v1
kind: Deployment
metadata:
  name: {name}
spec:
  template:
    spec:
      containers:
        - name: {name}
          image: {image}
          ports:
            - containerPort: {port}
              name: http
{extra}""".format(name=name, image=image, port=port, extra=extra)

        write("platform/athena-gateway/src/main/resources/application.yml", "server:\n  port: 8091\n")
        write("services/athena-order-service/src/main/resources/application.yml", "server:\n  port: 8011\n")
        write("services/athena-broken/src/main/resources/application.yml", "spring:\n  application:\n    name: x\n")

        # 1) 一致 + 端口对 → 零错误
        write("deploy/kubernetes/10-ok.yaml", deployment("athena-gateway", "athena/athena-gateway:1.0.0", 8091))
        matched, skipped, errors = check(tmp)
        if errors or matched != 1 or skipped != 0:
            print("[k8s-ports] FAILED 自测：一致时不该报错（matched=%d skipped=%d）%s"
                  % (matched, skipped, errors))
            return 1

        # 2) 端口不一致 → 点名两边
        write("deploy/kubernetes/10-ok.yaml", deployment("athena-gateway", "athena/athena-gateway:1.0.0", 9091))
        _, _, errors = check(tmp)
        if not any("containerPort=9091" in item and "server.port=8091" in item for item in errors):
            print("[k8s-ports] FAILED 自测：端口不一致没被拦下 → %s" % errors)
            return 1

        # 3) 外部镜像跳过
        write("deploy/kubernetes/10-ok.yaml", deployment("athena-gateway", "athena/athena-gateway:1.0.0", 8091))
        write("deploy/kubernetes/20-ext.yaml", deployment("mysql", "mysql:8.4", 3306))
        matched, skipped, errors = check(tmp)
        if errors or skipped != 1:
            print("[k8s-ports] FAILED 自测：外部镜像应跳过（skipped=%d）%s" % (skipped, errors))
            return 1

        # 4) 模块不存在 → 报错
        write("deploy/kubernetes/30-missing.yaml", deployment("athena-ghost", "athena/athena-ghost:1.0", 9999))
        _, _, errors = check(tmp)
        if not any("找不到模块 athena-ghost" in item for item in errors):
            print("[k8s-ports] FAILED 自测：模块缺失没被拦下 → %s" % errors)
            return 1

        # 5) yml 里没有 server.port → 报错
        write("deploy/kubernetes/40-noport.yaml",
              deployment("athena-broken", "athena/athena-broken:1.0", 8000))
        _, _, errors = check(tmp)
        if not any("没有 server.port" in item for item in errors):
            print("[k8s-ports] FAILED 自测：缺 server.port 没被拦下 → %s" % errors)
            return 1

    print("[k8s-ports] 自测 OK（一致 / 不一致 / 外部镜像 / 模块缺失 / 缺 server.port 五种都判对）")
    return 0


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--root", default=".")
    parser.add_argument("--selftest", action="store_true")
    args = parser.parse_args()

    if args.selftest:
        return selftest()

    matched, skipped, errors = check(args.root)
    print("[k8s-ports] 对上 %d 个 containerPort，跳过 %d 个非 athena 镜像" % (matched, skipped))
    if errors:
        for item in errors:
            print("[k8s-ports] FAILED " + item)
        return 1
    print("[k8s-ports] OK")
    return 0


if __name__ == "__main__":
    sys.exit(main())
