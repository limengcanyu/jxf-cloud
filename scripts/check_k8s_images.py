#!/usr/bin/env python3
"""镜像 tag 与拉取策略的配对校验。

`image: athena/athena-gateway:1.0.0-SNAPSHOT` 配 `imagePullPolicy: IfNotPresent`，两个字符串
单独都对，配在一起就是静默失效：kubelet 只用 tag 字符串判断「本地有没有」，不看 digest。
重新 build 并 push 同一个 `1.0.0-SNAPSHOT` 之后，Pod 重建时不会重新拉取，于是发布一路
成功、Pod 全 Running，实际跑的仍是上一版代码。`kubectl rollout restart` 也救不回来。

三条判据：

1. 每个容器的 `image` 必须有显式 tag（裸名字等价 `:latest`，不可复现）；
2. `athena/` 镜像的 tag 必须等于根 `pom.xml` 的版本——清单里 9 处硬编码版本号，
   升版本漏改就部署了不存在的镜像（ImagePullBackOff，CI 之前完全不知道）；
3. 可变 tag（`latest`、`*-SNAPSHOT`）显式写了 `IfNotPresent` / `Never` 就报错。

判据 3 只在显式写了的时候报：不写 `imagePullPolicy` 时 k8s 自己按 tag 可变性取默认值
（可变 → Always，固定 → IfNotPresent），本来就对，不该因为少写一行就刷红。

用法：
    python3 scripts/check_k8s_images.py --root .
    python3 scripts/check_k8s_images.py --root . --selftest
"""

import argparse
import glob
import os
import sys
import xml.etree.ElementTree as ET

import yaml

MANIFEST_DIR = os.path.join("deploy", "kubernetes")
POD_TEMPLATE_KINDS = ("Deployment", "StatefulSet", "DaemonSet", "ReplicaSet", "Job")
MUTABLE_TAGS = ("latest",)
POLICY_IF_NOT_PRESENT = ("IfNotPresent", "Never")


def read_pom_version(root_dir):
    """根 pom.xml 的 <project><version>，即本仓库各模块的版本基线。"""
    path = os.path.join(root_dir, "pom.xml")
    if not os.path.exists(path):
        return None
    project = ET.parse(path).getroot()
    for child in project:
        tag = child.tag.rsplit("}", 1)[-1]
        if tag == "version" and child.text:
            return child.text.strip()
    return None


def pod_spec(doc):
    """取各类工作负载里的 Pod spec，取不到返回 None。"""
    kind = doc.get("kind")
    spec = doc.get("spec") or {}
    if kind == "Pod":
        return spec
    if kind == "CronJob":
        job = (spec.get("jobTemplate") or {}).get("spec") or {}
        return ((job.get("template") or {}).get("spec"))
    if kind in POD_TEMPLATE_KINDS:
        return ((spec.get("template") or {}).get("spec"))
    return None


def split_image(image):
    """返回 (name, tag, digest)。digest 引用视为不可变，tag 为 None。"""
    text = str(image).strip()
    if "@" in text:
        name, digest = text.split("@", 1)
        return name, None, digest
    slash = text.rfind("/")
    colon = text.rfind(":")
    if colon > slash:
        return text[:colon], text[colon + 1:], None
    return text, None, None


def is_mutable(tag):
    return tag is not None and (tag in MUTABLE_TAGS or tag.endswith("-SNAPSHOT"))


def containers(root_dir):
    """yield (kind, namespace, name, container_name, image, pull_policy)。"""
    for path in sorted(glob.glob(os.path.join(root_dir, MANIFEST_DIR, "*.yaml"))):
        with open(path, encoding="utf-8") as handle:
            for doc in yaml.safe_load_all(handle):
                if not doc:
                    continue
                spec = pod_spec(doc)
                if not spec:
                    continue
                meta = doc.get("metadata") or {}
                for container in spec.get("containers") or []:
                    yield (doc.get("kind"), meta.get("namespace", "default"), meta.get("name"),
                           container.get("name"), container.get("image"),
                           container.get("imagePullPolicy"))


def check(root_dir):
    version = read_pom_version(root_dir)
    if not version:
        return 0, ["根 pom.xml 读不到 <version>，无法比对镜像 tag"]

    count = 0
    errors = []
    for kind, namespace, name, container_name, image, policy in containers(root_dir):
        where = "{}/{}/{}".format(kind, namespace, name)
        if not image:
            errors.append("{} 的容器 {} 没有写 image".format(where, container_name))
            continue
        image_name, tag, digest = split_image(image)
        count += 1

        if tag is None and digest is None:
            errors.append("{} 的镜像 {} 没有显式 tag——等价于 :latest，滚动更新后无法知道跑的是"
                          "哪一版（{}）".format(where, image, container_name))
            continue

        if image_name.startswith("athena/") and tag is not None and tag != version:
            errors.append("{} 的镜像 tag 是 {}，但根 pom.xml 的版本是 {}——升版本时漏改了清单，"
                          "部署会 ImagePullBackOff".format(where, tag, version))

        if is_mutable(tag) and policy in POLICY_IF_NOT_PRESENT:
            errors.append("{} 的镜像 tag {} 是可变的，却写了 imagePullPolicy: {}——"
                          "重新 push 同一 tag 后 Pod 重建仍用节点上的旧镜像，发布不会真正生效"
                          .format(where, tag, policy))

    return count, errors


def selftest():
    import tempfile

    with tempfile.TemporaryDirectory() as tmp:
        def write(rel, text):
            path = os.path.join(tmp, rel)
            os.makedirs(os.path.dirname(path), exist_ok=True)
            with open(path, "w", encoding="utf-8") as handle:
                handle.write(text)

        template = """apiVersion: apps/v1
kind: Deployment
metadata:
  name: athena-gateway
  namespace: athena
spec:
  template:
    spec:
      containers:
        - name: app
          image: {image}
{policy}"""

        def manifest(image, policy=""):
            return template.format(image=image, policy=policy)

        write("pom.xml", "<project><modelVersion>4.0.0</modelVersion>"
                         "<artifactId>athena-cloud</artifactId>"
                         "<version>1.0.0-SNAPSHOT</version></project>")

        # 1) 可变 tag + Always → 零错误
        write("deploy/kubernetes/30-gateway.yaml",
              manifest("athena/athena-gateway:1.0.0-SNAPSHOT", "          imagePullPolicy: Always"))
        count, errors = check(tmp)
        if errors or count != 1:
            print("[k8s-images] FAILED 自测：可变 tag 配 Always 不该报错（count=%d）%s" % (count, errors))
            return 1

        # 2) 可变 tag + IfNotPresent（今天仓库里就是这个组合）
        write("deploy/kubernetes/30-gateway.yaml",
              manifest("athena/athena-gateway:1.0.0-SNAPSHOT", "          imagePullPolicy: IfNotPresent"))
        _, errors = check(tmp)
        if not any("发布不会真正生效" in item for item in errors):
            print("[k8s-images] FAILED 自测：可变 tag 配 IfNotPresent 没被拦下 → %s" % errors)
            return 1

        # 3) tag 与 pom 版本不一致
        write("deploy/kubernetes/30-gateway.yaml",
              manifest("athena/athena-gateway:1.0.0", "          imagePullPolicy: IfNotPresent"))
        _, errors = check(tmp)
        if not any("升版本时漏改了清单" in item for item in errors):
            print("[k8s-images] FAILED 自测：版本不一致没被拦下 → %s" % errors)
            return 1

        # 4) 没有显式 tag
        write("deploy/kubernetes/30-gateway.yaml", manifest("athena/athena-gateway"))
        _, errors = check(tmp)
        if not any("没有显式 tag" in item for item in errors):
            print("[k8s-images] FAILED 自测：裸镜像名没被拦下 → %s" % errors)
            return 1

        # 5) 缺 imagePullPolicy 时按 k8s 默认语义，放行
        write("deploy/kubernetes/30-gateway.yaml", manifest("athena/athena-gateway:1.0.0-SNAPSHOT"))
        count, errors = check(tmp)
        if errors or count != 1:
            print("[k8s-images] FAILED 自测：缺 imagePullPolicy 不该报错 %s" % errors)
            return 1

        # 6) 第三方镜像不比对版本
        write("deploy/kubernetes/30-gateway.yaml",
              manifest("mysql:8.4", "          imagePullPolicy: IfNotPresent"))
        count, errors = check(tmp)
        if errors or count != 1:
            print("[k8s-images] FAILED 自测：第三方镜像不该比对版本 %s" % errors)
            return 1

    print("[k8s-images] 自测 OK（可变 tag 配 Always / 配 IfNotPresent / 版本不符 / 无 tag / "
          "缺 policy / 第三方镜像 六种都判对）")
    return 0


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--root", default=".")
    parser.add_argument("--selftest", action="store_true")
    args = parser.parse_args()

    if args.selftest:
        return selftest()

    version = read_pom_version(args.root)
    count, errors = check(args.root)
    print("[k8s-images] %d 个容器，版本基线 %s" % (count, version))
    if errors:
        for item in errors:
            print("[k8s-images] FAILED " + item)
        return 1
    print("[k8s-images] OK")
    return 0


if __name__ == "__main__":
    sys.exit(main())