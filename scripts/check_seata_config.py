#!/usr/bin/env python3
"""seata 的配置只有一份事实：dev 和 k8s 两侧不许各写一套。

第 61 件把 k8s 侧的 seata 地址定死了（`file` 注册 + 直连），但 dev 侧还留着原来那段
「通过 Nacos 发现 seata-server」。实测那段是死路：nacos 客户端根本不在 classpath 里
（`spring-cloud-starter-alibaba-seata` 排除了 `io.seata` 的 starter 换成 `org.apache.seata`，
nacos 客户端从来不是它的传递依赖），`registry.type: nacos` 一起就抛
`NoClassDefFoundError: com/alibaba/nacos/api/NacosFactory`，而 seata 的
`globalTransactionScanner` 是启动期 bean，于是**服务根本起不来**。三个服务能跑，是因为
`drill.sh` 和全部 IT 都加了 `--seata.enabled=false`。

这一件把 dev 侧也收成同一套：显式开关 + `file` 注册 + 直连，并且 retire 掉那个从来没被
真正用上的 `seata` profile。

判据：

1. 依赖 `athena-component-seata` 的服务，`application.yml` 必须有 seata 段，且**显式**写
   `seata.enabled`——省略就是让 Spring 默认 true，连不上 TC 时服务起不来；
2. `seata.registry.type` 必须是 `file`，且 seata 段里不许出现 `nacos`；
3. `tx-service-group` 的 `vgroup-mapping` 必须给出集群名，该集群名在 `grouplist` 里有条目，
   地址剥掉 `${VAR:默认值}` 后必须是 `host:port`；
4. `application-k8s.yml` 的 seata 段只允许覆盖 `enabled` 与 `service.grouplist`——地址这类
   「同一个事实」不能两个文件各写一遍，否则改一处忘一处；
5. 三个服务的 `application.yml` 里的 seata 段必须逐键相同（现在是手工复制的三份）；
6. `spring.profiles.active` 不许再激活 `seata` profile（`application-seata.yml` 已删除）；
7. 清单的 ConfigMap 必须有 `SEATA_ENABLED`；它为 true 时必须同时有 `SEATA_SERVER_ADDR`。

用法：
    python3 scripts/check_seata_config.py --root .
    python3 scripts/check_seata_config.py --root . --selftest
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
SEATA_PROFILE = "application-seata.yml"
MANIFEST_DIR = os.path.join("deploy", "kubernetes")
ENABLED_KEY = "SEATA_ENABLED"
ADDR_KEY = "SEATA_SERVER_ADDR"
ALLOWED_REGISTRY_TYPES = ("file",)
# k8s profile 允许覆盖的键（其余都不许，避免同一个事实两处维护）
K8S_OVERLAY_ALLOWED = ("enabled", "service.grouplist")
TRUE_WORDS = ("true", "1", "yes", "on")
PLACEHOLDER = re.compile(r"\$\{([A-Za-z0-9_.\-]+)(?::([^}]*))?\}")


def services_with_seata(root_dir):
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
    if isinstance(value, bool):
        return value
    text = resolve(value) if isinstance(value, str) else None
    if text is None:
        return None
    return str(text).strip().lower() in TRUE_WORDS


def key_paths(mapping, prefix=""):
    """把嵌套 dict 摊平成 ['a.b', 'a.b.c', ...]。"""
    paths = []
    if isinstance(mapping, dict):
        for key, value in mapping.items():
            path = prefix + "." + str(key) if prefix else str(key)
            paths.append(path)
            paths.extend(key_paths(value, path))
    return paths


def check_structure(rel, seata):
    """结构事实，和开关无关：写了 nacos 就是错的，哪怕开关是关的。"""
    errors = []
    dumped = yaml.safe_dump(seata, allow_unicode=True)
    if "nacos" in dumped:
        errors.append("{}: seata 段里出现了 nacos——nacos 客户端不在 classpath 里，"
                      "写了就是 NoClassDefFoundError: com/alibaba/nacos/api/NacosFactory"
                      .format(rel))
    registry_type = (seata.get("registry") or {}).get("type")
    if registry_type is not None and registry_type not in ALLOWED_REGISTRY_TYPES:
        errors.append("{}: seata.registry.type = {!r}，只允许 {}（file 是 seata 自带的，"
                      "不需要额外客户端）"
                      .format(rel, registry_type, " / ".join(ALLOWED_REGISTRY_TYPES)))
    return errors


def check_address(rel, merged):
    errors = []
    tx_group = dig(merged, "seata.tx-service-group")
    if not tx_group:
        errors.append("{}: 缺 seata.tx-service-group".format(rel))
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
        errors.append("{}: service.grouplist.{} 不是字面量地址（{!r}）"
                      .format(rel, cluster, grouplist.get(cluster)))
    elif address.count(":") != 1 or not address.rsplit(":", 1)[1].isdigit():
        errors.append("{}: service.grouplist.{} = {!r}，要写成 host:port"
                      .format(rel, cluster, address))
    return errors


def check_service(service_dir, rel):
    resources = os.path.join(service_dir, "src", "main", "resources")
    main = load_yml(os.path.join(resources, MAIN_PROFILE))
    errors = []

    profiles = (main.get("spring") or {}).get("profiles") or {}
    active = profiles.get("active")
    if isinstance(active, str) and "seata" in [item.strip() for item in active.split(",")]:
        errors.append("{}: spring.profiles.active 还激活 seata profile——{} 已删除"
                      .format(rel, SEATA_PROFILE))

    seata = main.get("seata") or {}
    if not seata:
        return errors + ["{}: {} 里没有 seata 段".format(rel, MAIN_PROFILE)]
    if "enabled" not in seata:
        return errors + ["{}: seata 段没有显式写 enabled；省略就是让 Spring 默认 true，"
                         "连不上 TC 时服务起不来".format(rel)]

    errors.extend(check_structure(rel, seata))

    on = enabled_of(seata.get("enabled"))
    if on is None:
        return errors + ["{}: seata.enabled = {!r} 不是可解析的布尔值"
                         .format(rel, seata.get("enabled"))]
    if on:
        errors.extend(check_address(rel, main))

    k8s_path = os.path.join(resources, K8S_PROFILE)
    if os.path.exists(k8s_path):
        overlay = (load_yml(k8s_path).get("seata") or {})
        for path in key_paths(overlay):
            # 本身在白名单里，或者是白名单项的前缀（`service` → `service.grouplist`）
            if path in K8S_OVERLAY_ALLOWED:
                continue
            if any(item.startswith(path + ".") for item in K8S_OVERLAY_ALLOWED):
                continue
            if any(path.startswith(item + ".") for item in K8S_OVERLAY_ALLOWED):
                continue
            errors.append("{}: {} 的 seata.{} 不该覆盖——同一个事实不要两个文件各写一遍"
                          .format(rel, K8S_PROFILE, path))
    return errors


def manifests(root_dir):
    for path in sorted(glob.glob(os.path.join(root_dir, MANIFEST_DIR, "*.yaml"))):
        with open(path, encoding="utf-8") as handle:
            for doc in yaml.safe_load_all(handle):
                if doc:
                    yield os.path.basename(path), doc


def check_manifest(root_dir):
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


def check_consistency(blocks):
    """三个服务的 seata 段必须逐键相同——现在是手工复制的三份，最容易漂移。"""
    errors = []
    if len(blocks) < 2:
        return errors
    names = sorted(blocks)
    first = names[0]
    for name in names[1:]:
        if blocks[name] != blocks[first]:
            diff = sorted(set(key_paths(blocks[name])) ^ set(key_paths(blocks[first])))
            if diff:
                errors.append("{}.seata 与 {}.seata 的键不一致：{}"
                              .format(name, first, ", ".join(diff)))
            else:
                errors.append("{}.seata 与 {}.seata 结构相同但取值不同，统一成一份"
                              .format(name, first))
    return errors


def check(root_dir):
    services = services_with_seata(root_dir)
    errors = []
    blocks = {}
    for service_dir in services:
        rel = os.path.relpath(service_dir, root_dir)
        errors.extend(check_service(service_dir, rel))
        main = load_yml(os.path.join(service_dir, "src", "main", "resources", MAIN_PROFILE))
        blocks[os.path.basename(service_dir)] = main.get("seata") or {}
    errors.extend(check_consistency(blocks))
    errors.extend(check_manifest(root_dir))
    return services, errors


MAIN_TMPL = """spring:
  profiles:
    active: {active}
seata:
  enabled: ${{SEATA_ENABLED:{enabled}}}
  tx-service-group: default_tx_group
  service:
    vgroup-mapping:
      default_tx_group: default
    grouplist:
      default: ${{SEATA_SERVER_ADDR:{addr}}}
  registry:
    type: {registry}
"""

K8S_TMPL = """eureka:
  client:
    serviceUrl:
      defaultZone: http://athena-eureka:8761/eureka/
seata:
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

    def main(active="dev,eureka-client", enabled="false", addr="127.0.0.1:8091",
             registry="file"):
        return MAIN_TMPL.format(active=active, enabled=enabled, addr=addr, registry=registry)

    def run(services, config):
        """services: {名字: (application.yml, application-k8s.yml 或 None)}"""
        with tempfile.TemporaryDirectory() as tmp:
            for name, (main_text, k8s_text) in services.items():
                svc = os.path.join(tmp, "services", name)
                res = os.path.join(svc, "src", "main", "resources")
                os.makedirs(res, exist_ok=True)
                with open(os.path.join(svc, "pom.xml"), "w", encoding="utf-8") as handle:
                    handle.write(POM_TMPL)
                with open(os.path.join(res, MAIN_PROFILE), "w", encoding="utf-8") as handle:
                    handle.write(main_text)
                if k8s_text is not None:
                    with open(os.path.join(res, K8S_PROFILE), "w", encoding="utf-8") as handle:
                        handle.write(k8s_text)
            if config is not None:
                os.makedirs(os.path.join(tmp, MANIFEST_DIR), exist_ok=True)
                with open(os.path.join(tmp, MANIFEST_DIR, "10-config.yaml"), "w",
                          encoding="utf-8") as handle:
                    handle.write(config)
            _, errors = check(tmp)
            return errors

    GOOD_CFG = CONFIG_TMPL.format(enabled="false")
    good = {"athena-order-service": (main(), K8S_TMPL),
            "athena-stock-service": (main(), K8S_TMPL)}

    cases = [
        ("齐全（默认关）", good, GOOD_CFG, False),
        ("application.yml 没有 seata 段",
         {"athena-order-service": ("spring:\n  profiles:\n    active: dev\n", K8S_TMPL)},
         GOOD_CFG, True),
        ("省略 seata.enabled",
         {"athena-order-service": (main().replace("  enabled: ${SEATA_ENABLED:false}\n", ""),
                                   K8S_TMPL)}, GOOD_CFG, True),
        ("registry 还是 nacos",
         {"athena-order-service": (main(enabled="true", registry="nacos"), K8S_TMPL)},
         CONFIG_TMPL.format(enabled="true"), True),
        ("开关是关的、却还写着 nacos",
         {"athena-order-service": (main(registry="nacos"), K8S_TMPL)}, GOOD_CFG, True),
        ("集群名对不上",
         {"athena-order-service": (main(enabled="true",
                                        addr="athena-seata:8091").replace(
                                            "      default: ${SEATA_SERVER_ADDR",
                                            "      default2: ${SEATA_SERVER_ADDR"), K8S_TMPL)},
         CONFIG_TMPL.format(enabled="true"), True),
        ("地址没端口",
         {"athena-order-service": (main(enabled="true", addr="127.0.0.1"), K8S_TMPL)},
         CONFIG_TMPL.format(enabled="true"), True),
        ("k8s profile 重复写 registry",
         {"athena-order-service": (main(), K8S_TMPL + "  registry:\n    type: file\n")},
         GOOD_CFG, True),
        ("三份 seata 段不一致",
         {"athena-order-service": (main(), K8S_TMPL),
          "athena-stock-service": (main(addr="127.0.0.1:8099"), K8S_TMPL)},
         GOOD_CFG, True),
        ("profile 还激活 seata",
         {"athena-order-service": (main(active="dev,eureka-client,seata"), K8S_TMPL)},
         GOOD_CFG, True),
        ("清单缺 SEATA_ENABLED", good,
         "apiVersion: v1\nkind: ConfigMap\nmetadata:\n  name: athena-env\ndata:\n"
         "  DB_HOST: athena-mysql\n", True),
        ("清单开开关却没地址",
         {"athena-order-service": (main(enabled="true", addr="athena-seata:8091"), K8S_TMPL)},
         "apiVersion: v1\nkind: ConfigMap\nmetadata:\n  name: athena-env\ndata:\n"
         '  SEATA_ENABLED: "true"\n', True),
    ]
    for name, services, config, should_fail in cases:
        errors = run(services, config)
        if should_fail and not errors:
            print("[seata-config] FAILED 自测：{} 应该报错却放过了".format(name))
            return 1
        if not should_fail and errors:
            print("[seata-config] FAILED 自测：{} 不该报错却报了 {}".format(name, errors))
            return 1

    print("[seata-config] 自测 OK（齐全 / 缺 seata 段 / 省略 enabled / 还是 nacos / "
          "开关关着却写 nacos / 集群名对不上 / 地址没端口 / k8s 重复写 / 三份不一致 / "
          "还激活 seata profile / 清单缺开关 / 清单开关无地址 十二种都判对）")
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
    print("[seata-config] {} 个服务依赖 seata（{}）".format(len(services), names))
    if errors:
        for item in errors:
            print("[seata-config] FAILED " + item)
        return 1
    print("[seata-config] OK")
    return 0


if __name__ == "__main__":
    sys.exit(main())