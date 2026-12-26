#!/usr/bin/env python3
"""配置里的主机名 ↔ 清单里到底有没有这个 Service。

`kubectl apply` 不检查跨对象引用：ConfigMap 里写 `DB_HOST: athena-mysql`，而清单里根本没有
`athena-mysql` 这个 Service，apply 照样全绿、Pod 照样 Running——只是每个 Pod 连库都连不上，
readiness 因为 `db` 一直是 DOWN，于是 9 个 Pod 一起 NotReady。这类「名字指向的东西不存在」
只能在静态阶段对账。

第 54 件对的是 Service ↔ Deployment 的接线，第 55 件对的是 ConfigMap/Secret 的 key 引用，
这一件补最后一段：**配置值里的主机名 ↔ 清单里的 Service 名**。

判据：

1. ConfigMap `data` / Secret `stringData` 里「地址类」的值（key 含 HOST/ADDR/URL/URI/
   ENDPOINT/ZONE/SERVER，或值含 `://`、或形如 `host:port`）提取出主机名；
2. 主机名是单段标签（不带点、不是 localhost）时，必须在清单里有同名 Service；
3. 清单里确实没有的（数据库、消息队列这类由环境提供的东西），登记在
   `deploy/kubernetes/external-services.txt`，一行一个并写清原因；
4. 反向：登记了的名字如果清单里已经有同名 Service，就是登记悬空，报错删掉那一行。

带点的主机名（`mysql.prod.example.com`）直接跳过：那是集群外的域名，k8s 无法判断。

用法：
    python3 scripts/check_k8s_endpoints.py --root .
    python3 scripts/check_k8s_endpoints.py --root . --selftest
"""

import argparse
import glob
import os
import sys
from urllib.parse import urlsplit

import yaml

REGISTRY = os.path.join("deploy", "kubernetes", "external-services.txt")
# ENDPOINT / ZONE 不放进来：`MANAGEMENT_ENDPOINT_HEALTH_PROBES_ENABLED=true` 这类 key 会
# 被误判成地址，而它跟主机名毫无关系（第一版就栽在这里）。
ADDRESS_WORDS = ("HOST", "ADDR", "URL", "URI", "SERVER")
NOT_HOSTS = ("localhost", "127.0.0.1", "0.0.0.0")
NOT_VALUES = ("true", "false", "yes", "no", "on", "off", "null", "none")


def manifests(root_dir):
    for path in sorted(glob.glob(os.path.join(root_dir, "deploy", "kubernetes", "*.yaml"))):
        with open(path, encoding="utf-8") as handle:
            for doc in yaml.safe_load_all(handle):
                if doc:
                    yield os.path.basename(path), doc


def service_names(root_dir):
    names = set()
    for _, doc in manifests(root_dir):
        if doc.get("kind") == "Service":
            names.add(doc["metadata"].get("name"))
    return names


def address_entries(root_dir):
    """yield (来源, key, value)——只挑「看起来是地址」的项。"""
    for name, doc in manifests(root_dir):
        kind = doc.get("kind")
        if kind == "ConfigMap":
            data = doc.get("data") or {}
        elif kind == "Secret":
            data = doc.get("stringData") or {}
        else:
            continue
        for key, value in (data or {}).items():
            if value is None:
                continue
            text = str(value).strip()
            if text.lower() in NOT_VALUES:
                continue
            upper = str(key).upper()
            looks_like_address = ("://" in text
                                  or any(word in upper for word in ADDRESS_WORDS)
                                  or (text.count(":") == 1 and text.rsplit(":", 1)[1].isdigit()))
            if looks_like_address:
                yield "{}/{}".format(kind, doc["metadata"].get("name")), key, text


def host_of(text):
    """从 `http://h:8761/eureka/` / `h:3306` / `h` 里取出 h；取不出返回 None。"""
    raw = text.strip()
    if not raw:
        return None
    if "://" in raw:
        return urlsplit(raw).hostname
    if raw.count(":") == 1 and raw.rsplit(":", 1)[1].isdigit():
        return raw.rsplit(":", 1)[0]
    # 路径、带空格的东西都不是主机名（`/app/logs`、`Asia/Shanghai`）
    if "/" in raw or " " in raw:
        return None
    return raw


def read_registry(root_dir):
    path = os.path.join(root_dir, REGISTRY)
    if not os.path.exists(path):
        return set(), []
    entries, errors = set(), []
    with open(path, encoding="utf-8") as handle:
        for number, line in enumerate(handle, 1):
            text = line.split("#", 1)[0].strip()
            if not text:
                continue
            if "/" in text or " " in text:
                errors.append("{}:{}: 一行只写一个主机名，实际是 {!r}".format(REGISTRY, number, text))
                continue
            entries.add(text)
    return entries, errors


def check(root_dir):
    services = service_names(root_dir)
    registered, errors = read_registry(root_dir)
    found = 0

    for source, key, value in address_entries(root_dir):
        host = host_of(value)
        if not host:
            continue
        if host in NOT_HOSTS:
            continue
        if "." in host:
            # 带点的是集群外域名，k8s 判断不了，也不是本门禁的范围
            continue
        found += 1
        if host in services:
            continue
        if host in registered:
            continue
        errors.append("{}.{} = {!r} 指向 {}，但清单里没有这个 Service，也没登记在 {}——"
                      "apply 不会报错，Pod 会一直连不上它".format(source, key, value, host, REGISTRY))

    for host in sorted(registered):
        if host in services:
            errors.append("登记表里的 {} 在清单里已经有同名 Service——登记悬空，删掉那一行"
                          .format(host))

    return found, sorted(services), errors


def selftest():
    import tempfile

    with tempfile.TemporaryDirectory() as tmp:
        def write(rel, text):
            path = os.path.join(tmp, rel)
            os.makedirs(os.path.dirname(path), exist_ok=True)
            with open(path, "w", encoding="utf-8") as handle:
                handle.write(text)

        config = """apiVersion: v1
kind: ConfigMap
metadata:
  name: athena-env
  namespace: athena
data:
  SPRING_PROFILES_ACTIVE: k8s
  LOG_PATH: /app/logs
  DB_PORT: "3306"
  MANAGEMENT_ENDPOINT_HEALTH_PROBES_ENABLED: "true"
  EUREKA_CLIENT_SERVICEURL_DEFAULTZONE: http://athena-eureka:8761/eureka/
  DB_HOST: {db_host}
  SEATA_SERVER_ADDR: {seata}
---
apiVersion: v1
kind: Service
metadata:
  name: athena-eureka
  namespace: athena
spec:
  selector:
    app: athena-eureka
  ports:
    - port: 8761
"""

        def manifest(db_host="athena-mysql", seata="athena-seata:8091"):
            return config.format(db_host=db_host, seata=seata)

        # 1) 全部登记 → 零错误（3 个主机名：eureka 在清单里，mysql/seata 在登记表）
        write("deploy/kubernetes/10-config.yaml", manifest())
        write("deploy/kubernetes/external-services.txt",
              "# 集群外提供\nathena-mysql   # 数据库\nathena-seata   # TC 地址\n")
        found, _, errors = check(tmp)
        if errors or found != 3:
            print("[k8s-endpoints] FAILED 自测：登记齐全时不该报错（found=%d）%s" % (found, errors))
            return 1

        # 2) 未登记的外部主机名
        write("deploy/kubernetes/external-services.txt", "athena-seata   # TC 地址\n")
        _, _, errors = check(tmp)
        if not any("athena-mysql" in item and "没有这个 Service" in item for item in errors):
            print("[k8s-endpoints] FAILED 自测：未登记的 host 没被拦下 → %s" % errors)
            return 1

        # 3) 指向写的 Service 名拼错（eureka 少一个字母）
        write("deploy/kubernetes/external-services.txt",
              "athena-mysql\nathena-seata\n")
        write("deploy/kubernetes/10-config.yaml",
              manifest(seata="http://athena-eurek:8761/eureka/"))
        _, _, errors = check(tmp)
        if not any("athena-eurek" in item for item in errors):
            print("[k8s-endpoints] FAILED 自测：拼错的服务名没被拦下 → %s" % errors)
            return 1

        # 4) 登记悬空：登记了清单里已有的 Service
        write("deploy/kubernetes/10-config.yaml", manifest())
        write("deploy/kubernetes/external-services.txt",
              "athena-mysql\nathena-seata\nathena-eureka\n")
        _, _, errors = check(tmp)
        if not any("登记悬空" in item for item in errors):
            print("[k8s-endpoints] FAILED 自测：登记悬空没被拦下 → %s" % errors)
            return 1

        # 5) 集群外域名与 profile 名不该被当成主机名
        write("deploy/kubernetes/external-services.txt", "athena-seata\n")
        write("deploy/kubernetes/10-config.yaml",
              manifest(db_host="mysql.prod.example.com"))
        found, _, errors = check(tmp)
        if errors:
            print("[k8s-endpoints] FAILED 自测：带点域名被误报 → %s" % errors)
            return 1
        if found != 2:
            print("[k8s-endpoints] FAILED 自测：非地址项被当成主机名（found=%d）" % found)
            return 1

    print("[k8s-endpoints] 自测 OK（登记齐全 / 未登记 / 服务名拼错 / 登记悬空 / "
          "域名与 profile 不误报 五种都判对）")
    return 0


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--root", default=".")
    parser.add_argument("--selftest", action="store_true")
    args = parser.parse_args()

    if args.selftest:
        return selftest()

    found, services, errors = check(args.root)
    print("[k8s-endpoints] %d 个地址类配置项，清单里 %d 个 Service" % (found, len(services)))
    if errors:
        for item in errors:
            print("[k8s-endpoints] FAILED " + item)
        return 1
    print("[k8s-endpoints] OK")
    return 0


if __name__ == "__main__":
    sys.exit(main())