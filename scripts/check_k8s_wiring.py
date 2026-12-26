#!/usr/bin/env python3
"""Service ↔ Deployment 接线校验。

第 53 件校验的是「清单端口与模块配置对不上」，那是 Pod **起不起得来**。这一件管的是
另一头：Pod 起来了、探针也过了，但流量**送不进去**。

两类经典原因，本地静态就能看出来，却都要等真正打请求才暴露：

1. **Service 的 selector 选不到 Pod**。改 Deployment 的 `template.metadata.labels` 时
   只改了标签没改 selector（或者反过来），Service 就永远没有 Endpoints。Pod 是
   Ready 的、`kubectl get pod` 一片绿，网关打过来 503。
2. **Service 的 targetPort 指到不存在的容器端口**。改 `containerPort` 忘了改
   `targetPort`，Endpoints 里有 IP，连接被拒。探针用的是 containerPort，所以还是绿。

还有一条 k8s 会直接拒绝、但只有 apply 到集群才报的：Deployment 的
`spec.selector.matchLabels` 必须是 `template.metadata.labels` 的子集。没装 kubectl
的机器上永远发现不了。

用法：
    python3 scripts/check_k8s_wiring.py --root .
    python3 scripts/check_k8s_wiring.py --root . --selftest
"""

import argparse
import glob
import os
import sys

import yaml


def objects(root_dir):
    """返回 (deployments, services)，每项是 (来源文件, namespace, doc)。"""
    deployments, services = [], []
    pattern = os.path.join(root_dir, "deploy", "kubernetes", "*.yaml")
    for path in sorted(glob.glob(pattern)):
        with open(path, encoding="utf-8") as handle:
            try:
                docs = list(yaml.safe_load_all(handle))
            except yaml.YAMLError as error:
                deployments.append((os.path.basename(path), None, {"__error__": str(error)}))
                continue
        for doc in docs:
            if not doc:
                continue
            source = os.path.basename(path)
            namespace = (doc.get("metadata") or {}).get("namespace", "default")
            if doc.get("kind") == "Deployment":
                deployments.append((source, namespace, doc))
            elif doc.get("kind") == "Service":
                services.append((source, namespace, doc))
    return deployments, services


def template_labels(dep):
    return ((dep.get("spec") or {}).get("template") or {}).get("metadata", {}).get("labels") or {}


def container_ports(dep):
    """返回 (端口号集合, 端口名集合)。"""
    numbers, names = set(), set()
    spec = (dep.get("spec") or {}).get("template", {}).get("spec", {})
    for container in spec.get("containers") or []:
        for port in container.get("ports") or []:
            if port.get("containerPort"):
                numbers.add(int(port["containerPort"]))
            if port.get("name"):
                names.add(port["name"])
    return numbers, names


def selected(labels, selector):
    """selector 的每个键值都出现在 labels 里才算选中。"""
    return all(labels.get(key) == value for key, value in selector.items())


def check(root_dir):
    deployments, services = objects(root_dir)
    errors, matched = [], 0

    for source, _, dep in deployments:
        if "__error__" in dep:
            errors.append("{}: YAML 解析失败：{}".format(source, dep["__error__"]))
            continue
        name = (dep.get("metadata") or {}).get("name", "?")
        labels = template_labels(dep)
        selector = (dep.get("spec") or {}).get("selector", {}).get("matchLabels") or {}
        if not selector:
            errors.append("{}: Deployment {} 没有 spec.selector.matchLabels".format(name, name))
            continue
        missing = {k: v for k, v in selector.items() if labels.get(k) != v}
        if missing:
            errors.append("{}: spec.selector.matchLabels {} 不在 template.metadata.labels 里"
                          "（apply 会被 API Server 拒绝）".format(name, missing))

    node_ports = {}
    for source, namespace, svc in services:
        name = (svc.get("metadata") or {}).get("name", "?")
        selector = (svc.get("spec") or {}).get("selector") or {}
        if not selector:
            continue
        candidates = [dep for _, ns, dep in deployments
                      if ns == namespace and selected(template_labels(dep), selector)]
        if not candidates:
            errors.append("{}: Service {} 的 selector {} 选不到同命名空间（{}）的任何 Pod"
                          "——没有 Endpoints，打进来就是 503".format(name, name, selector, namespace))
            continue
        numbers, names = set(), set()
        for dep in candidates:
            dep_numbers, dep_names = container_ports(dep)
            numbers |= dep_numbers
            names |= dep_names
        for port in (svc.get("spec") or {}).get("ports") or []:
            target = port.get("targetPort")
            if target is None:
                continue
            if isinstance(target, int):
                if numbers and target not in numbers:
                    errors.append("{}: Service {} 的 targetPort={} 不在 {} 的容器端口 {} 里"
                                  "（Pod 在监听别的端口，连接会被拒）"
                                  .format(name, name, target, candidates[0]["metadata"]["name"], sorted(numbers)))
                else:
                    matched += 1
            elif isinstance(target, str):
                if names and target not in names:
                    errors.append("{}: Service {} 的 targetPort={} 不是 {} 的端口名 {}"
                                  .format(name, name, target, candidates[0]["metadata"]["name"], sorted(names)))
                else:
                    matched += 1
            node_port = port.get("nodePort")
            if node_port:
                if node_port in node_ports:
                    errors.append("{}: nodePort {} 与 Service {} 重复（apply 会被拒绝）"
                                  .format(name, node_port, node_ports[node_port]))
                node_ports[node_port] = name

    return len(services), matched, errors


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
  name: {dep}
  namespace: athena
spec:
  selector:
    matchLabels:
      app: {sel}
  template:
    metadata:
      labels:
        app: {label}
    spec:
      containers:
        - name: {dep}
          image: athena/athena-{dep}:1.0.0
          ports:
            - containerPort: {port}
              name: http
---
apiVersion: v1
kind: Service
metadata:
  name: {dep}
  namespace: athena
spec:
  selector:
    app: {svc_sel}
  ports:
    - name: http
      port: {port}
      targetPort: {target}
"""

        def case(dep, sel, label, port, svc_sel, target):
            return manifest.format(dep=dep, sel=sel, label=label, port=port,
                                   svc_sel=svc_sel, target=target)

        # 1) 全对 → 零错误
        write("deploy/kubernetes/10-ok.yaml", case("a-good", "a-good", "a-good", 8080, "a-good", 8080))
        services, matched, errors = check(tmp)
        if errors or services != 1 or matched != 1:
            print("[k8s-wiring] FAILED 自测：全对时不该报错（services=%d matched=%d）%s"
                  % (services, matched, errors))
            return 1

        # 2) targetPort 指到不存在的容器端口
        write("deploy/kubernetes/10-ok.yaml", case("a-bad-target", "a-bad-target", "a-bad-target", 8080, "a-bad-target", 9999))
        _, _, errors = check(tmp)
        if not any("targetPort=9999 不在" in item for item in errors):
            print("[k8s-wiring] FAILED 自测：targetPort 错没被拦下 → %s" % errors)
            return 1

        # 3) Service selector 选不到 Pod
        write("deploy/kubernetes/10-ok.yaml", case("a-no-pod", "a-no-pod", "a-no-pod", 8080, "a-no-pod-x", 8080))
        _, _, errors = check(tmp)
        if not any("选不到同命名空间" in item for item in errors):
            print("[k8s-wiring] FAILED 自测：selector 选不到 Pod 没被拦下 → %s" % errors)
            return 1

        # 4) Deployment 的 selector 与 template labels 不一致
        write("deploy/kubernetes/10-ok.yaml", case("a-label-drift", "a-label-drift", "a-label-drift-x", 8080, "a-label-drift-x", 8080))
        _, _, errors = check(tmp)
        if not any("不在 template.metadata.labels 里" in item for item in errors):
            print("[k8s-wiring] FAILED 自测：selector/labels 漂移没被拦下 → %s" % errors)
            return 1

        # 5) targetPort 用端口名
        write("deploy/kubernetes/10-ok.yaml", case("a-by-name", "a-by-name", "a-by-name", 8080, "a-by-name", "http"))
        _, matched, errors = check(tmp)
        if errors or matched != 1:
            print("[k8s-wiring] FAILED 自测：targetPort 用端口名应当通过 %s" % errors)
            return 1

    print("[k8s-wiring] 自测 OK（全对 / targetPort 错 / 选不到 Pod / labels 漂移 / 用端口名 五种都判对）")
    return 0


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--root", default=".")
    parser.add_argument("--selftest", action="store_true")
    args = parser.parse_args()

    if args.selftest:
        return selftest()

    services, matched, errors = check(args.root)
    print("[k8s-wiring] %d 个 Service，%d 条 targetPort 接线对上" % (services, matched))
    if errors:
        for item in errors:
            print("[k8s-wiring] FAILED " + item)
        return 1
    print("[k8s-wiring] OK")
    return 0


if __name__ == "__main__":
    sys.exit(main())
