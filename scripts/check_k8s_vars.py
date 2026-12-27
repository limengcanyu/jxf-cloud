#!/usr/bin/env python3
"""服务从环境变量里读的东西，清单得真的给。

第 66 件修的是一处具体的静默失效：`monitor/athena-alert-service` 读 `${DB_USER:root}`，清单只
给了 `DB_USERNAME`——变量名读不到就退回默认值 `root`，而默认值恰好能用，于是它一直拿 root 连库，
健康检查全绿。这类问题的形状是一样的：**服务读一个变量，清单没给，默认值顶上**。默认值顶得住就
没人发现，顶不住才 CrashLoop。所以这里把「读什么」和「给什么」对一次账。

判据：

1. **没有默认值的 `${VAR}` 必须由所在 Deployment 注入**（`envFrom` 引用的 ConfigMap/Secret 的
   key，或它自己的 `env[].name`）。没有默认值又没人给，Spring 解析占位符直接抛
   `IllegalArgumentException`，Pod 起不来——这一类是硬的；
2. **默认值指向本机的**（`localhost` / `127.0.0.1` / `0.0.0.0`）而清单没注入 → 报错。容器里的
   localhost 永远不是任何依赖，这个默认值在集群里是**确定错的**，只是碰巧被开关挡着没炸；
   集群里确实不需要它（比如没有 broker 的 Kafka）就写豁免说明；
3. **同一个 key 不许两处给值**：Deployment 的 `env[].name` 与它 `envFrom` 的 ConfigMap/Secret
   里的同名 key 同时存在时，`env` 生效、ConfigMap 那份对这个 Deployment 静默失效——改清单的人
   改的是那份没生效的。确实需要覆盖就写豁免说明为什么。

只对**清单里真的部署了的服务**做：镜像 `athena/<name>:<tag>` 对应 `<services|monitor|platform>/<name>`
目录，读它的 `application.yml` 与 `application-k8s.yml`（主配置与 k8s 覆盖两份都生效；
`application-dev.yml` 不进集群，不查）。`components/`、`extensions/`、`examples/` 里的配置是组件库
的可选 profile，不在清单里跑，不查。

豁免写在 `deploy/kubernetes/vars-waivers.txt`，一行「Deployment 变量名 原因」，双向校验：豁免的
组合再也没有触发过时报「豁免过期」。

用法：
    python3 scripts/check_k8s_vars.py --root .
    python3 scripts/check_k8s_vars.py --root . --selftest
"""

import argparse
import glob
import os
import re
import shutil
import sys
import tempfile

import yaml

VAR = re.compile(r"\$\{([A-Za-z_][A-Za-z0-9_]*)(?::([^}]*))?\}")
WAIVER_PATH = os.path.join("deploy", "kubernetes", "vars-waivers.txt")
MODULE_ROOTS = ("services", "monitor", "platform")
CONFIGS = ("application.yml", "application-k8s.yml")
# 容器里的这些地址永远不是外部依赖
LOCAL_HOSTS = ("localhost", "127.0.0.1", "0.0.0.0")


def load_manifest(root_dir):
    """返回 (ConfigMap/Secret 的 key, [Deployment 摘要])。"""
    keys, deployments = {}, []
    pattern = os.path.join(root_dir, "deploy", "kubernetes", "*.yaml")
    for path in sorted(glob.glob(pattern)):
        with open(path, encoding="utf-8") as handle:
            docs = list(yaml.safe_load_all(handle))
        for doc in docs:
            if not doc:
                continue
            meta = doc.get("metadata") or {}
            name = meta.get("name", "")
            namespace = meta.get("namespace", "default")
            kind = doc.get("kind")
            if kind == "ConfigMap":
                keys[(namespace, name)] = set((doc.get("data") or {}).keys()) \
                    | set((doc.get("binaryData") or {}).keys())
            elif kind == "Secret":
                keys[(namespace, name)] = set((doc.get("stringData") or {}).keys()) \
                    | set((doc.get("data") or {}).keys())
            elif kind == "Deployment":
                pod = ((doc.get("spec") or {}).get("template") or {}).get("spec") or {}
                for container in pod.get("containers") or []:
                    image = (container.get("image") or "").split(":")[0]
                    module = image.split("/")[-1]
                    injected, refs = set(), []
                    for source in container.get("envFrom") or []:
                        for field, kind_name in (("configMapRef", "ConfigMap"),
                                                 ("secretRef", "Secret")):
                            ref = source.get(field)
                            if not ref:
                                continue
                            refs.append((kind_name, ref.get("name")))
                            injected |= keys.get((namespace, ref.get("name")), set())
                    env_names = set()
                    for entry in container.get("env") or []:
                        env_names.add(entry.get("name"))
                    deployments.append({
                        "file": os.path.basename(path),
                        "name": name,
                        "namespace": namespace,
                        "module": module,
                        "injected": injected | env_names,
                        "env_names": env_names,
                        "refs": refs,
                    })
    return keys, deployments


def read_waivers(root_dir):
    path = os.path.join(root_dir, WAIVER_PATH)
    waivers = {}
    if not os.path.exists(path):
        return waivers
    with open(path, encoding="utf-8") as handle:
        for line in handle:
            stripped = line.strip()
            if not stripped or stripped.startswith("#"):
                continue
            parts = stripped.split(None, 2)
            if len(parts) >= 2:
                waivers[(parts[0], parts[1])] = parts[2] if len(parts) > 2 else ""
    return waivers


def module_dir(root_dir, module):
    for top in MODULE_ROOTS:
        path = os.path.join(root_dir, top, module)
        if os.path.isdir(path):
            return path
    return None


def service_vars(directory):
    """返回 [(文件名, 变量名, 默认值或 None)]。"""
    found = []
    for name in CONFIGS:
        path = os.path.join(directory, "src", "main", "resources", name)
        if not os.path.exists(path):
            continue
        with open(path, encoding="utf-8") as handle:
            text = handle.read()
        for match in VAR.finditer(text):
            found.append((name, match.group(1), match.group(2)))
    return found


def check(root_dir):
    errors = []
    keys, deployments = load_manifest(root_dir)
    waivers = read_waivers(root_dir)
    triggered = set()
    references = defaulted = 0

    for deployment in deployments:
        module = deployment["module"]
        directory = module_dir(root_dir, module)
        if directory is None:
            errors.append("{}: Deployment {} 的镜像 {} 找不到对应模块目录（services|monitor|platform/"
                          "{}）——镜像名与目录名必须一致，否则这个服务的配置没人查".format(
                              deployment["file"], deployment["name"], module, module))
            continue
        # 判据 3：同一个 key 两处给值
        shared_keys = set()
        for kind, ref in deployment["refs"]:
            shared_keys |= keys.get((deployment["namespace"], ref), set())
        for name in sorted(deployment["env_names"] & shared_keys):
            if (deployment["name"], name) in waivers:
                triggered.add((deployment["name"], name))
                continue
            errors.append("{}: Deployment {} 的 env 里写了 {}，而它 envFrom 的 ConfigMap/Secret 里"
                          "也有这个 key——env 生效、共享的那份对这个 Deployment 静默失效；"
                          "要么从 env 里删掉，要么写进 {} 说明为什么必须覆盖".format(
                              deployment["file"], deployment["name"], name, WAIVER_PATH))
        # 判据 1、2
        for config, name, default in service_vars(directory):
            references += 1
            if name in deployment["injected"]:
                continue
            if default is None:
                if (deployment["name"], name) in waivers:
                    triggered.add((deployment["name"], name))
                    continue
                errors.append("{}: {}/{} 读 ${{{}}} 却没有默认值，清单也没给——Pod 起不来；"
                              "清单补一个 key，或给个默认值".format(
                                  module, config, name, name))
                continue
            defaulted += 1
            if not any(host in default for host in LOCAL_HOSTS):
                continue
            if (deployment["name"], name) in waivers:
                triggered.add((deployment["name"], name))
                continue
            errors.append("{}: {}/{} 的默认值是 {}，而清单没给这个变量——容器里的 localhost 永远"
                          "不是任何依赖，它在集群里是确定错的（现在只是碰巧被开关挡着）；"
                          "集群里不需要就写进 {} 说明为什么".format(
                              module, config, name, default, WAIVER_PATH))

    for combo, reason in sorted(waivers.items()):
        if combo not in triggered:
            errors.append("{}: 豁免了 {} 的 {}（{}），但这个组合现在没触发任何判据——"
                          "豁免过期了，删掉这一行".format(
                              WAIVER_PATH, combo[0], combo[1], reason or "没有原因"))

    print("[k8s-vars] {} 个 Deployment、{} 处变量引用（{} 处靠默认值）、{} 条豁免".format(
        len(deployments), references, defaulted, len(waivers)))
    return errors


def write_yaml(path, docs):
    os.makedirs(os.path.dirname(path), exist_ok=True)
    with open(path, "w", encoding="utf-8") as handle:
        yaml.safe_dump_all([d for d in docs if d], handle, allow_unicode=True)


def selftest():
    cases = []

    def case(name, files, app, waivers, expect):
        cases.append((name, files, app, waivers, expect))

    def manifest(env=None, env_from=("athena-env", "athena-secret"), shared=None, image="athena/athena-demo"):
        shared = shared if shared is not None else {
            "SPRING_PROFILES_ACTIVE": "k8s", "DB_HOST": "mysql", "DB_PORT": "3306"}
        secret = {"DB_USERNAME": "athena", "DB_PASSWORD": "change-me"}
        docs = [
            {"apiVersion": "v1", "kind": "ConfigMap",
             "metadata": {"name": "athena-env", "namespace": "athena"}, "data": shared},
            {"apiVersion": "v1", "kind": "Secret",
             "metadata": {"name": "athena-secret", "namespace": "athena"},
             "stringData": secret},
        ]
        container = {"name": "app", "image": image + ":1.0.0-SNAPSHOT"}
        if env:
            container["env"] = [{"name": k, "value": v} for k, v in env.items()]
        if env_from:
            container["envFrom"] = []
            for ref in env_from:
                container["envFrom"].append({"configMapRef": {"name": ref}} if ref == "athena-env"
                                            else {"secretRef": {"name": ref}})
        docs.append({"apiVersion": "apps/v1", "kind": "Deployment",
                     "metadata": {"name": "athena-demo", "namespace": "athena"},
                     "spec": {"template": {"spec": {"containers": [container]}}}})
        return docs

    def app_yml(body):
        return {"application.yml": body}

    full = app_yml("db: ${DB_HOST}:${DB_PORT}\nuser: ${DB_USERNAME}\n")
    case("一致", manifest(), full, {}, 0)
    case("没有默认值又没人给", manifest(), app_yml("x: ${MISSING_VAR}\n"), {}, 1)
    case("清单给了就放行", manifest(env={"MISSING_VAR": "1"}), app_yml("x: ${MISSING_VAR}\n"), {}, 0)
    case("localhost 默认值", manifest(), app_yml("kafka: ${KAFKA_BOOTSTRAP_SERVERS:localhost:9092}\n"),
         {}, 1)
    case("localhost 默认值带豁免", manifest(),
         app_yml("kafka: ${KAFKA_BOOTSTRAP_SERVERS:localhost:9092}\n"),
         {("athena-demo", "KAFKA_BOOTSTRAP_SERVERS"): "集群里没有 broker，开关默认关"}, 0)
    case("普通默认值不报", manifest(), app_yml("batch: ${ORDER_BATCH:200}\n"), {}, 0)
    case("env 覆盖共享 key", manifest(env={"SPRING_PROFILES_ACTIVE": "k8s,custom"}),
         full, {}, 1)
    case("覆盖带豁免", manifest(env={"SPRING_PROFILES_ACTIVE": "k8s,custom"}),
         full, {("athena-demo", "SPRING_PROFILES_ACTIVE"): "这个 Deployment 要多一个 profile"}, 0)
    case("镜像找不到模块目录", manifest(image="athena/athena-nope"), full, {}, 1)
    case("豁免过期", manifest(), full,
         {("athena-demo", "GONE_VAR"): "这个变量已经没人读了"}, 1)

    failed = 0
    for name, docs, app, waivers, expect in cases:
        root = tempfile.mkdtemp(prefix="k8s-vars-")
        try:
            write_yaml(os.path.join(root, "deploy", "kubernetes", "10-config.yaml"), docs)
            for rel, body in app.items():
                path = os.path.join(root, "services", "athena-demo", "src", "main", "resources", rel)
                os.makedirs(os.path.dirname(path), exist_ok=True)
                with open(path, "w", encoding="utf-8") as handle:
                    handle.write(body)
            if waivers:
                path = os.path.join(root, WAIVER_PATH)
                os.makedirs(os.path.dirname(path), exist_ok=True)
                with open(path, "w", encoding="utf-8") as handle:
                    for combo, reason in waivers.items():
                        handle.write("{} {} {}\n".format(combo[0], combo[1], reason))
            got = len(check(root))
            if got != expect:
                print("  [自测失败] {}：期望 {} 条，实际 {} 条".format(name, expect, got))
                failed += 1
        finally:
            shutil.rmtree(root, ignore_errors=True)
    if failed:
        print("自测 {} 种里失败 {} 种".format(len(cases), failed))
        return 1
    print("自测 OK（{} 种都判对）".format("、".join(case[0] for case in cases)))
    return 0


def main():
    parser = argparse.ArgumentParser(description="服务读的环境变量必须由清单提供")
    parser.add_argument("--root", default=".")
    parser.add_argument("--selftest", action="store_true")
    args = parser.parse_args()
    if args.selftest:
        return selftest()
    errors = check(os.path.abspath(args.root))
    if errors:
        for error in errors:
            print("FAILED: " + error)
        return 1
    print("OK")
    return 0


if __name__ == "__main__":
    sys.exit(main())