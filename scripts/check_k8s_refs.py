#!/usr/bin/env python3
"""清单内部的引用完整性与非 Deployment 工作负载约束。

前两件守的是 Deployment 两头：端口对不上（Pod 起不来）、Service 接线不对（流量进不去）。
这一件守的是另外两类，都是「清单自己看起来没问题，apply 上去才知道」：

1. **引用悬空**。`configMapKeyRef` / `secretKeyRef` / `envFrom` / volume 里的名字写错、
   或者 key 被改名，Pod 直接 `CreateContainerConfigError` 起不来。k8s 在 apply 阶段
   不校验这些（ConfigMap 可以先建后改、也可以由别的仓库建），所以只有运行时才炸。
   本地静态能验：名字在清单里存在吗、key 在它的 data 里吗。

2. **Job 没有时长上限**。`backoffLimit` 只限制**重试次数**，不限制**单次运行多久**。
   MySQL 连上了但卡在锁上、或者 DNS 一直解析不出来，这个 Pod 就会一直挂着占资源；
   `ttlSecondsAfterFinished` 只在 finished 之后才生效，救不了正在跑的。所以 Job 必须有
   `activeDeadlineSeconds`。`restartPolicy: Always` 是 Job 的非法值，apply 会被拒。

用法：
    python3 scripts/check_k8s_refs.py --root .
    python3 scripts/check_k8s_refs.py --root . --selftest
"""

import argparse
import glob
import os
import sys

import yaml

# Job 的重试上限：默认值是 6，再往上就是「反复打库」，不如人来看
MAX_BACKOFF_LIMIT = 6


def load(root_dir):
    """返回 (按命名空间索引的 ConfigMap/Secret, 全部对象列表)。"""
    configmaps, secrets, objects = {}, {}, []
    pattern = os.path.join(root_dir, "deploy", "kubernetes", "*.yaml")
    for path in sorted(glob.glob(pattern)):
        with open(path, encoding="utf-8") as handle:
            try:
                docs = list(yaml.safe_load_all(handle))
            except yaml.YAMLError as error:
                objects.append((os.path.basename(path), {"__error__": str(error)}))
                continue
        for doc in docs:
            if not doc:
                continue
            objects.append((os.path.basename(path), doc))
            meta = doc.get("metadata") or {}
            key = (meta.get("namespace", "default"), meta.get("name"))
            if doc.get("kind") == "ConfigMap":
                configmaps[key] = set((doc.get("data") or {}).keys()) | set((doc.get("binaryData") or {}).keys())
            elif doc.get("kind") == "Secret":
                secrets[key] = set((doc.get("stringData") or {}).keys()) | set((doc.get("data") or {}).keys())
    return configmaps, secrets, objects


def refs(node, path=""):
    """递归找出所有引用节点，返回 [(种类, 所在路径, 引用体)]。"""
    found = []
    if isinstance(node, dict):
        for key, value in node.items():
            here = path + "/" + key
            if key in ("configMapKeyRef", "secretKeyRef") and isinstance(value, dict):
                found.append((key, here, value))
            elif key in ("configMapRef", "secretRef") and isinstance(value, dict):
                found.append((key, here, value))
            elif key == "configMap" and isinstance(value, dict) and "name" in value:
                found.append(("configMapVolume", here, value))
            elif key == "secret" and isinstance(value, dict) and "secretName" in value:
                found.append(("secretVolume", here, value))
            found.extend(refs(value, here))
    elif isinstance(node, list):
        for index, value in enumerate(node):
            found.extend(refs(value, path + "[]"))
    return found


def check(root_dir):
    configmaps, secrets, objects = load(root_dir)
    errors, checked = [], 0

    for source, doc in objects:
        if "__error__" in doc:
            errors.append("{}: YAML 解析失败：{}".format(source, doc["__error__"]))
            continue
        kind = doc.get("kind")
        meta = doc.get("metadata") or {}
        owner = "{} {}".format(kind, meta.get("name", "?"))
        namespace = meta.get("namespace", "default")

        for sort, path, body in refs(doc):
            if sort in ("configMapKeyRef", "configMapRef", "configMapVolume"):
                pool, what = configmaps, "ConfigMap"
                name = body.get("name")
            else:
                pool, what = secrets, "Secret"
                name = body.get("name") or body.get("secretName")
            if not name:
                errors.append("{}: {} 没写名字".format(owner, path))
                continue
            if (namespace, name) not in pool:
                errors.append("{}: {} 引用的 {} {} 不在同命名空间（{}）的清单里"
                              .format(owner, path, what, name, namespace))
                continue
            if "key" in body and body["key"] not in pool[(namespace, name)]:
                errors.append("{}: {} 的 key={} 不在 {} {} 的 data 里（现有 {}）"
                              .format(owner, path, body["key"], what, name, sorted(pool[(namespace, name)])))
                continue
            checked += 1

        if kind != "Job":
            continue
        spec = doc.get("spec") or {}
        deadline = spec.get("activeDeadlineSeconds")
        if not isinstance(deadline, int) or deadline <= 0:
            errors.append("{}: 没有 activeDeadlineSeconds——backoffLimit 只限制重试次数，"
                          "卡在锁或 DNS 上会一直占着，ttlSecondsAfterFinished 救不了正在跑的"
                          .format(owner))
        backoff = spec.get("backoffLimit")
        if backoff is not None and (not isinstance(backoff, int) or backoff < 0 or backoff > MAX_BACKOFF_LIMIT):
            errors.append("{}: backoffLimit={} 不合理（0 到 {} 之间）".format(owner, backoff, MAX_BACKOFF_LIMIT))
        policy = (spec.get("template") or {}).get("spec", {}).get("restartPolicy")
        if policy not in ("Never", "OnFailure"):
            errors.append("{}: restartPolicy={} 不是 Job 合法的 Never/OnFailure（apply 会被拒绝）"
                          .format(owner, policy))

    return checked, errors


def selftest():
    import tempfile

    with tempfile.TemporaryDirectory() as tmp:
        def write(rel, text):
            path = os.path.join(tmp, rel)
            os.makedirs(os.path.dirname(path), exist_ok=True)
            with open(path, "w", encoding="utf-8") as handle:
                handle.write(text)

        base = """apiVersion: v1
kind: ConfigMap
metadata:
  name: env
  namespace: athena
data:
  A: "1"
---
apiVersion: v1
kind: Secret
metadata:
  name: sec
  namespace: athena
stringData:
  P: x
---
apiVersion: batch/v1
kind: Job
metadata:
  name: job1
  namespace: athena
spec:
  backoffLimit: 0
  {deadline}
  template:
    spec:
      restartPolicy: {policy}
      containers:
        - name: c
          image: busybox
          env:
            - name: A
              valueFrom:
                configMapKeyRef:
                  name: env
                  key: {cm_key}
            - name: P
              valueFrom:
                secretKeyRef:
                  name: {sec_name}
                  key: P
          envFrom:
            - configMapRef:
                name: {envfrom}
          volumeMounts:
            - name: v
              mountPath: /v
      volumes:
        - name: v
          configMap:
            name: {volume}
"""

        def case(deadline="activeDeadlineSeconds: 600", policy="Never", cm_key="A",
                 sec_name="sec", envfrom="env", volume="env"):
            return base.format(deadline=deadline, policy=policy, cm_key=cm_key,
                               sec_name=sec_name, envfrom=envfrom, volume=volume)

        # 1) 全对
        write("deploy/kubernetes/10.yaml", case())
        checked, errors = check(tmp)
        if errors or checked != 4:
            print("[k8s-refs] FAILED 自测：全对时不该报错（checked=%d）%s" % (checked, errors))
            return 1

        # 2) keyRef 的 key 被改名
        write("deploy/kubernetes/10.yaml", case(cm_key="A2"))
        _, errors = check(tmp)
        if not any("key=A2 不在 ConfigMap env 的 data 里" in item for item in errors):
            print("[k8s-refs] FAILED 自测：key 悬空没被拦下 → %s" % errors)
            return 1

        # 3) envFrom 指向不存在的 ConfigMap
        write("deploy/kubernetes/10.yaml", case(envfrom="nope"))
        _, errors = check(tmp)
        if not any("ConfigMap nope 不在同命名空间" in item for item in errors):
            print("[k8s-refs] FAILED 自测：envFrom 悬空没被拦下 → %s" % errors)
            return 1

        # 4) volume 指向不存在的 ConfigMap
        write("deploy/kubernetes/10.yaml", case(volume="missing"))
        _, errors = check(tmp)
        if not any("ConfigMap missing 不在同命名空间" in item for item in errors):
            print("[k8s-refs] FAILED 自测：volume 悬空没被拦下 → %s" % errors)
            return 1

        # 5) Job 没有 activeDeadlineSeconds
        write("deploy/kubernetes/10.yaml", case(deadline=""))
        _, errors = check(tmp)
        if not any("没有 activeDeadlineSeconds" in item for item in errors):
            print("[k8s-refs] FAILED 自测：缺 activeDeadlineSeconds 没被拦下 → %s" % errors)
            return 1

        # 6) Job 的 restartPolicy 写错
        write("deploy/kubernetes/10.yaml", case(policy="Always"))
        _, errors = check(tmp)
        if not any("restartPolicy=Always" in item for item in errors):
            print("[k8s-refs] FAILED 自测：restartPolicy 非法没被拦下 → %s" % errors)
            return 1

    print("[k8s-refs] 自测 OK（全对 / key 悬空 / envFrom 悬空 / volume 悬空 / 缺 deadline / restartPolicy 非法 六种都判对）")
    return 0


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--root", default=".")
    parser.add_argument("--selftest", action="store_true")
    args = parser.parse_args()

    if args.selftest:
        return selftest()

    checked, errors = check(args.root)
    print("[k8s-refs] %d 条引用指向的 ConfigMap/Secret 与 key 都在" % checked)
    if errors:
        for item in errors:
            print("[k8s-refs] FAILED " + item)
        return 1
    print("[k8s-refs] OK")
    return 0


if __name__ == "__main__":
    sys.exit(main())
