#!/usr/bin/env python3
"""k8s 里 seata 到底有没有 TC 可连——连不上不是「事务降级」，是 Pod 起不来。

order / point / stock 三个服务靠 seata 的全局事务，`OrderServiceImpl` 上有
`@GlobalTransactional`。它们的 `application.yml` 写的是「通过 Nacos 发现 seata-server」：

    seata:
      registry:
        type: nacos
        nacos:
          server-addr: ${NACOS_ADDR:127.0.0.1:8848}

而 k8s 清单里既没有 Nacos、也没有 seata-server：9 个 Service 全是 `athena-*` 业务服务。
`SPRING_PROFILES_ACTIVE=k8s` 又把 `dev,eureka-client,seata` 三个 profile 一并覆盖掉，于是
k8s 下生效的就是上面这段 nacos 配置。

**实测（第 61 件）**：`globalTransactionScanner` 是启动期 bean，TC 连不上会抛
`BeanCreationException: Error creating bean with name 'globalTransactionScanner'`，
上下文初始化被取消——不是「Pod 起来、事务不可用」，而是**三个 Pod 全部 CrashLoop**。
原来以为「健康检查全绿、日志里只是几句 WARN」，是错的。

所以这份清单必须显式表态：默认关掉分布式事务（清单里没有 TC 就别假装有），要开就同时给
开关和地址。

判据：

1. 凡依赖 `athena-component-seata` 的服务必须有 `application-k8s.yml`，且**显式**写
   `seata.enabled`——省略就是让 Spring 默认 true，然后连不上 TC CrashLoop；
2. 清单的 ConfigMap 必须有 `SEATA_ENABLED`，把这个开关摆到部署面上，而不是藏在 jar 里；
3. `SEATA_ENABLED` 为 true 时，清单必须同时有 `SEATA_SERVER_ADDR`（开关和地址配套）；
4. profile 里 `seata.enabled` 解析为 true 时，才校验 TC 寻址：
   `seata.registry.type` 必须是 `file`（清单里没有注册中心可查）；`tx-service-group` 的
   `vgroup-mapping` 必须给出集群名，且该集群名在 `grouplist` 里有条目（写 `default` 与
   `default2` 对不上时，seata 拿到空列表，一句话都不报）；`grouplist` 的地址剥掉
   `${VAR:默认值}` 后必须是 `host:port`。

用法：
    python3 scripts/check_seata_k8s.py --root .
    python3 scripts/check_seata_k8s.py --root . --selftest
"""

import argparse
import glob
import os
import re
import sys

import yaml

SEATA_DEP = "athena-component-seata"
K8S_PROFILE = "application-k8s.yml"
MAIN_PROFILE = "application.yml"
MANIFEST_DIR = os.path.join("deploy", "kubernetes")
ENABLED_KEY = "SEATA_ENABLED"
ADDR_KEY = "SEATA_SERVER_ADDR"
ALLOWED_REGISTRY_TYPES = ("file",)
TRUE_WORDS = ("true", "1", "yes", "on")
PLACEHOLDER = re.compile(r"\$\{([A-Za-z0-9_.\-]+)(?::([^}]*))?\}")


def services_with_seata(root_dir):
    """依赖 athena-component-seata 的服务目录（相对 root）。"""
    found = []
    for pom in sorted(glob.glob(os.path.join(root_dir, "services", "*", "pom.xml"))):
        with open(pom, encoding="utf-8") as handle:
            if SEATA_DEP in handle.read():
                found.append(os.path.dirname(pom))
    return found


def load_yml(path):
    if not os.path.exists(path):
        return {}
    with open(path, encoding="utf-8") as handle:
        return yaml.safe_load(handle) or {}


def deep_merge(base, over):
    """Spring 的 profile 合并是按属性逐 key 覆盖，所以这里也要深合并。"""
    if not isinstance(base, dict) or not isinstance(over, dict):
        return over
    merged = dict(base)
    for key, value in over.items():
        merged[key] = deep_merge(merged.get(key), value) if key in merged else value
    return merged


def dig(mapping, dotted):
    node = mapping
    for part in dotted.split("."):
        if not isinstance(node, dict) or part not in node:
            return None
        node = node[part]
    return node


def resolve(text):
    """`${SEATA_SERVER_ADDR:athena-seata:8091}` → `athena-seata:8091`；无默认值返回 None。"""
    if not isinstance(text, str):
        return None
    match = PLACEHOLDER.fullmatch(text.strip())
    if match:
        return match.group(2)
    if "${" in text:
        return None
    return text.strip()


def enabled_of(value):
    """True / False；解析不出来返回 None。"""
    if isinstance(value, bool):
        return value
    text = resolve(value) if isinstance(value, str) else None
    if text is None:
        return None
    return str(text).strip().lower() in TRUE_WORDS


def check_tc_address(rel, merged):
    """enabled 为 true 时，TC 寻址必须能静态核对到底。"""
    errors = []
    registry_type = dig(merged, "seata.registry.type")
    if registry_type not in ALLOWED_REGISTRY_TYPES:
        errors.append("{}: seata 开着，但 seata.registry.type = {!r}；k8s 清单里没有注册中心"
                      "这种东西，只允许 {}".format(rel, registry_type,
                                                  " / ".join(ALLOWED_REGISTRY_TYPES)))

    tx_group = dig(merged, "seata.tx-service-group")
    if not tx_group:
        errors.append("{}: seata 开着，却缺 seata.tx-service-group，不知道该用哪个事务分组"
                      .format(rel))
        return errors

    cluster = dig(merged, "seata.service.vgroup-mapping." + tx_group)
    if not cluster:
        errors.append("{}: seata.tx-service-group = {!r}，但 service.vgroup-mapping 里没有它"
                      .format(rel, tx_group))
        return errors

    grouplist = dig(merged, "seata.service.grouplist") or {}
    if cluster not in grouplist:
        errors.append("{}: vgroup-mapping 指向集群 {!r}，而 service.grouplist 里没有这个键"
                      "（现有：{}）——seata 会拿到空列表然后一句话都不报"
                      .format(rel, cluster, ", ".join(sorted(grouplist)) or "无"))
        return errors

    address = resolve(grouplist.get(cluster))
    if not address:
        errors.append("{}: service.grouplist.{} 不是字面量地址（{!r}），无法静态核对"
                      .format(rel, cluster, grouplist.get(cluster)))
    elif address.count(":") != 1 or not address.rsplit(":", 1)[1].isdigit():
        errors.append("{}: service.grouplist.{} = {!r}，要写成 host:port"
                      .format(rel, cluster, address))
    return errors


def check_service(service_dir, rel):
    resources = os.path.join(service_dir, "src", "main", "resources")
    k8s_path = os.path.join(resources, K8S_PROFILE)
    if not os.path.exists(k8s_path):
        return ["{}: 依赖 {} 却没有 {}，k8s 下沿用 application.yml 的 nacos 注册中心，"
                "而清单里没有 Nacos，启动时会 CrashLoop".format(rel, SEATA_DEP, K8S_PROFILE)]

    merged = deep_merge(load_yml(os.path.join(resources, MAIN_PROFILE)), load_yml(k8s_path))
    seata = merged.get("seata") or {}
    if "enabled" not in seata:
        return ["{}: {} 里没有显式写 seata.enabled；省略就是让 Spring 默认 true，"
                "连不上 TC 时 Pod 起不来".format(rel, K8S_PROFILE)]

    on = enabled_of(seata.get("enabled"))
    if on is None:
        return ["{}: seata.enabled = {!r} 不是可解析的布尔值".format(rel, seata.get("enabled"))]
    if not on:
        return []
    return check_tc_address(rel, merged)


def manifests(root_dir):
    for path in sorted(glob.glob(os.path.join(root_dir, MANIFEST_DIR, "*.yaml"))):
        with open(path, encoding="utf-8") as handle:
            for doc in yaml.safe_load_all(handle):
                if doc:
                    yield os.path.basename(path), doc


def check_manifest(root_dir):
    """清单上必须能看见这个开关，且开关与地址配套。"""
    errors = []
    found = False
    for _, doc in manifests(root_dir):
        if doc.get("kind") != "ConfigMap":
            continue
        data = doc.get("data") or {}
        if ENABLED_KEY not in data:
            continue
        found = True
        if enabled_of(data.get(ENABLED_KEY)) and ADDR_KEY not in data:
            errors.append("{}: ConfigMap {} 里 {} 为 true，却没有 {}——只开开关不给地址，"
                          "Pod 会 CrashLoop".format(MANIFEST_DIR, doc["metadata"].get("name"),
                                                    ENABLED_KEY, ADDR_KEY))
    if not found:
        errors.append("{}: 清单里没有 {}，分布式事务到底开不开在部署面上看不出来"
                      .format(MANIFEST_DIR, ENABLED_KEY))
    return errors


def check(root_dir):
    services = services_with_seata(root_dir)
    errors = []
    for service_dir in services:
        errors.extend(check_service(service_dir, os.path.relpath(service_dir, root_dir)))
    errors.extend(check_manifest(root_dir))
    return services, errors


MAIN_TMPL = """spring:
  profiles:
    active: dev,eureka-client,seata
seata:
  tx-service-group: default_tx_group
  service:
    vgroup-mapping:
      default_tx_group: default
  registry:
    type: nacos
    nacos:
      server-addr: ${NACOS_ADDR:127.0.0.1:8848}
"""

ON_TMPL = """seata:
  enabled: ${SEATA_ENABLED:false}
  registry:
    type: file
  service:
    grouplist:
      default: ${SEATA_SERVER_ADDR:athena-seata:8091}
"""

POM_TMPL = """<project><dependencies>
    <dependency><artifactId>athena-component-seata</artifactId></dependency>
</dependencies></project>
"""

CONFIG_TMPL = """apiVersion: v1
kind: ConfigMap
metadata:
  name: athena-env
data:
  SEATA_ENABLED: "{enabled}"
  SEATA_SERVER_ADDR: athena-seata:8091
"""


def selftest():
    import tempfile

    def on(enabled="false", body=None):
        return ON_TMPL.replace("${SEATA_ENABLED:false}", "${SEATA_ENABLED:%s}" % enabled) \
            if body is None else body

    def run(k8s, config):
        with tempfile.TemporaryDirectory() as tmp:
            svc = os.path.join(tmp, "services", "athena-order-service")
            res = os.path.join(svc, "src", "main", "resources")
            os.makedirs(res, exist_ok=True)
            os.makedirs(os.path.join(tmp, MANIFEST_DIR), exist_ok=True)
            with open(os.path.join(svc, "pom.xml"), "w", encoding="utf-8") as handle:
                handle.write(POM_TMPL)
            with open(os.path.join(res, MAIN_PROFILE), "w", encoding="utf-8") as handle:
                handle.write(MAIN_TMPL)
            if k8s is not None:
                with open(os.path.join(res, K8S_PROFILE), "w", encoding="utf-8") as handle:
                    handle.write(k8s)
            if config is not None:
                with open(os.path.join(tmp, MANIFEST_DIR, "10-config.yaml"), "w",
                          encoding="utf-8") as handle:
                    handle.write(config)
            _, errors = check(tmp)
            return errors

    cases = [
        ("齐全（默认关）", on(), CONFIG_TMPL.format(enabled="false"), False),
        ("没有 k8s profile", None, CONFIG_TMPL.format(enabled="false"), True),
        ("省略 seata.enabled", "seata:\n  registry:\n    type: file\n",
         CONFIG_TMPL.format(enabled="false"), True),
        ("开开关却还是 nacos", on("true").replace("type: file", "type: nacos"),
         CONFIG_TMPL.format(enabled="true"), True),
        ("开开关却没 grouplist",
         "seata:\n  enabled: true\n  registry:\n    type: file\n",
         CONFIG_TMPL.format(enabled="true"), True),
        ("集群名对不上", on("true").replace("      default:", "      default2:"),
         CONFIG_TMPL.format(enabled="true"), True),
        ("地址没端口", on("true").replace("athena-seata:8091", "athena-seata"),
         CONFIG_TMPL.format(enabled="true"), True),
        ("清单缺 SEATA_ENABLED", on(),
         "apiVersion: v1\nkind: ConfigMap\nmetadata:\n  name: athena-env\ndata:\n"
         "  DB_HOST: athena-mysql\n", True),
        ("清单开开关却没地址", on("true"),
         "apiVersion: v1\nkind: ConfigMap\nmetadata:\n  name: athena-env\ndata:\n"
         '  SEATA_ENABLED: "true"\n', True),
    ]
    for name, k8s, config, should_fail in cases:
        errors = run(k8s, config)
        if should_fail and not errors:
            print("[seata-k8s] FAILED 自测：{} 应该报错却放过了".format(name))
            return 1
        if not should_fail and errors:
            print("[seata-k8s] FAILED 自测：{} 不该报错却报了 {}".format(name, errors))
            return 1

    print("[seata-k8s] 自测 OK（齐全 / 缺 k8s profile / 省略 enabled / 开开关却是 nacos / "
          "缺 grouplist / 集群名对不上 / 地址没端口 / 清单缺开关 / 清单开关无地址 九种都判对）")
    return 0


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--root", default=".")
    parser.add_argument("--selftest", action="store_true")
    args = parser.parse_args()

    if args.selftest:
        return selftest()

    services, errors = check(args.root)
    names = ", ".join(os.path.basename(item) for item in services) or "无"
    print("[seata-k8s] {} 个服务依赖 seata（{}）".format(len(services), names))
    if errors:
        for item in errors:
            print("[seata-k8s] FAILED " + item)
        return 1
    print("[seata-k8s] OK")
    return 0


if __name__ == "__main__":
    sys.exit(main())