#!/usr/bin/env python3
"""健康组语义与探针路径的一致性。

`/actuator/health/liveness` 与 `/actuator/health/readiness` 看着对称，语义完全相反：

- **liveness** 决定「要不要重启这个 Pod」。它只能看进程自身（`livenessState`）。把 `db`
  （或任何外部依赖）放进去，一次数据库抖动就会让**所有** Pod 同时被判定为死、同时重启，
  故障从「库慢」升级成「整个集群起不来」；
- **readiness** 决定「要不要把这个 Pod 从 Service endpoints 里摘掉」。有数据库的服务必须看
  `db`：库不可用时主动摘流量等人修，而不是留在池子里继续给用户吐 500。

这两件事在 `services/athena-point-service` 里已经有可执行的契约
（`HealthProbeIntegrationTest`：`readiness` 含 `db`、`liveness` 不含 `db`、两条探针都 200）。
但那是**一个服务**的测试，其余 8 个只有 yml 里的约定——约定不会自己守住。

所以这条门禁把同一份契约静态地覆盖到全部服务，四条判据：

1. 有 `spring.datasource` 的模块，`management.endpoint.health.group.readiness.include`
   必须含 `db`；
2. `liveness.include` 不许含数据存储 / 消息类指示器（`db`、`redis`、`mongo`、`kafka`…）；
3. 清单的探针路径必须与组名一致：`livenessProbe` / `startupProbe` 指 `.../liveness`，
   `readinessProbe` 指 `.../readiness`；
4. 探针路径是 `/actuator/health/*` 时，模块的 `management.endpoints.web.exposure.include`
   必须含 `health`，否则端点 404、探针永远失败。

模块配置按「自身 `application.yml` + 它 import 的 `athena-common.yml`」合并后判定，
后者优先级更低，与服务自身覆盖的语义一致。

用法：
    python3 scripts/check_health_groups.py --root .
    python3 scripts/check_health_groups.py --root . --selftest
"""

import argparse
import glob
import os
import sys

import yaml

COMMON_CONFIG = "athena-common.yml"
# 只禁「外部依赖」类指示器。gatewayRoutes 不在此列：网关是唯一入口，下游全挂时必须
# 自己摘流量，那是第 30 件确认过的设计，不在这里翻案。
EXTERNAL_INDICATORS = ("db", "redis", "mongo", "elasticsearch", "kafka", "rabbit", "cassandra",
                       "mail", "liquibase", "flyway")
PROBE_GROUP = {"livenessProbe": "liveness", "startupProbe": "liveness", "readinessProbe": "readiness"}


def deployments(root_dir):
    pattern = os.path.join(root_dir, "deploy", "kubernetes", "*.yaml")
    for path in sorted(glob.glob(pattern)):
        with open(path, encoding="utf-8") as handle:
            for doc in yaml.safe_load_all(handle):
                if not doc or doc.get("kind") != "Deployment":
                    continue
                yield os.path.basename(path), doc["metadata"].get("name", "?"), \
                    doc["spec"]["template"]["spec"].get("containers") or []


def module_of(image):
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


def deep_merge(base, override):
    merged = dict(base)
    for key, value in override.items():
        if isinstance(value, dict) and isinstance(merged.get(key), dict):
            merged[key] = deep_merge(merged[key], value)
        else:
            merged[key] = value
    return merged


def load_config(root_dir, module):
    """返回 (配置, 来源描述)。"""
    path = find_application(root_dir, module)
    if path is None:
        return None, "仓库里找不到模块 {} 的 application.yml".format(module)
    config = yaml.safe_load(open(path, encoding="utf-8")) or {}
    sources = ["application.yml"]
    imports = ((config.get("spring") or {}).get("config") or {}).get("import")
    items = [imports] if isinstance(imports, str) else list(imports or [])
    if any(str(item).endswith(COMMON_CONFIG) for item in items):
        common = find_common_config(root_dir)
        if common is None:
            return None, "模块 {} import 了 {} 但找不到它".format(module, COMMON_CONFIG)
        config = deep_merge(yaml.safe_load(open(common, encoding="utf-8")) or {}, config)
        sources.insert(0, COMMON_CONFIG)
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


def as_items(value):
    if value is None:
        return []
    if isinstance(value, str):
        return [item.strip() for item in value.split(",") if item.strip()]
    if isinstance(value, list):
        return [str(item).strip() for item in value]
    return []


def check(root_dir):
    checked = 0
    errors = []
    seen = set()
    for manifest, name, containers in deployments(root_dir):
        for container in containers:
            module = module_of(container.get("image"))
            if module is None:
                continue
            checked += 1
            where = "{} 的 {}（{}）".format(manifest, name, module)

            config, source = load_config(root_dir, module)
            if config is None:
                errors.append("{}：{}".format(where, source))
                continue

            raw_exposure = dig(config, "management", "endpoints", "web", "exposure", "include")
            # 未声明时 Spring Boot 的默认值是 health（只有它），不能因为「没写」就判成 404
            exposure = as_items(raw_exposure) or ["health"]
            liveness = as_items(dig(config, "management", "endpoint", "health", "group", "liveness", "include"))
            readiness = as_items(dig(config, "management", "endpoint", "health", "group", "readiness", "include"))
            has_datasource = dig(config, "spring", "datasource", "url") is not None

            # 1) 有库的服务，readiness 必须看 db
            if has_datasource and "db" not in readiness:
                errors.append("{}：配置了 spring.datasource，但 readiness 组是 {!r}（来自 {}）没含 db——"
                              "库挂了 Pod 仍 Ready，网关继续把请求转给一个必然 500 的实例"
                              .format(where, readiness, source))

            # 2) liveness 不许看外部依赖
            leaked = [item for item in liveness if item in EXTERNAL_INDICATORS]
            if leaked:
                errors.append("{}：liveness 组含 {}（来自 {}）——外部依赖抖一下，所有 Pod 会同时被判定"
                              "为死并一起重启，故障从「库慢」升级成「集群起不来」"
                              .format(where, ",".join(leaked), source))

            # 3) + 4) 探针路径与组名一致、且 health 端点确实暴露
            for probe, group in PROBE_GROUP.items():
                body = container.get(probe)
                if not body:
                    continue
                path = str(((body.get("httpGet") or {}).get("path")) or "")
                if not path.startswith("/actuator/health"):
                    continue
                if raw_exposure is not None and "health" not in exposure:
                    errors.append("{}：{} 探的是 {}，但 management.endpoints.web.exposure.include 是 {!r}"
                                  "（来自 {}）不含 health——端点 404，探针永远失败"
                                  .format(where, probe, path, exposure, source))
                if path != "/actuator/health/" + group:
                    errors.append("{}：{} 探的是 {}，应指向 /actuator/health/{}——"
                                  "liveness 探到 readiness 组，会让「依赖未就绪」变成「Pod 被重启」"
                                  .format(where, probe, path, group))

            seen.add(module)

    return checked, sorted(seen), errors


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
  name: athena-point
spec:
  template:
    spec:
      containers:
        - name: app
          image: athena/athena-point-service:1.0.0-SNAPSHOT
          ports:
            - containerPort: 8021
          startupProbe:
            httpGet:
              path: {startup}
              port: 8021
          livenessProbe:
            httpGet:
              path: {liveness}
              port: 8021
          readinessProbe:
            httpGet:
              path: {readiness}
              port: 8021
"""

        def deploy(startup="/actuator/health/liveness", liveness="/actuator/health/liveness",
                   readiness="/actuator/health/readiness"):
            return manifest.format(startup=startup, liveness=liveness, readiness=readiness)

        def app(exposure="health,info,metrics,prometheus", live="livenessState",
                ready="readinessState,db", datasource=True):
            text = "spring:\n"
            if datasource:
                text += "  datasource:\n    url: jdbc:mysql://localhost/x\n"
            text += "management:\n  endpoints:\n    web:\n      exposure:\n        include: {}\n" \
                    "  endpoint:\n    health:\n      group:\n        liveness:\n          include: {}\n" \
                    "        readiness:\n          include: {}\n".format(exposure, live, ready)
            return text

        write("deploy/kubernetes/40-business-services.yaml", deploy())
        write("services/athena-point-service/src/main/resources/application.yml", app())

        # 1) 全对
        checked, modules, errors = check(tmp)
        if errors or checked != 1 or modules != ["athena-point-service"]:
            print("[health-groups] FAILED 自测：全对时不该报错 %s" % errors)
            return 1

        # 2) readiness 漏了 db
        write("services/athena-point-service/src/main/resources/application.yml",
              app(ready="readinessState"))
        _, _, errors = check(tmp)
        if not any("没含 db" in item for item in errors):
            print("[health-groups] FAILED 自测：readiness 漏 db 没被拦下 → %s" % errors)
            return 1

        # 3) liveness 混进 db
        write("services/athena-point-service/src/main/resources/application.yml",
              app(live="livenessState,db"))
        _, _, errors = check(tmp)
        if not any("集群起不来" in item for item in errors):
            print("[health-groups] FAILED 自测：liveness 含 db 没被拦下 → %s" % errors)
            return 1

        # 4) 探针路径指错组
        write("services/athena-point-service/src/main/resources/application.yml", app())
        write("deploy/kubernetes/40-business-services.yaml",
              deploy(liveness="/actuator/health/readiness"))
        _, _, errors = check(tmp)
        if not any("Pod 被重启" in item for item in errors):
            print("[health-groups] FAILED 自测：liveness 指向 readiness 没被拦下 → %s" % errors)
            return 1

        # 5) health 端点没暴露
        write("deploy/kubernetes/40-business-services.yaml", deploy())
        write("services/athena-point-service/src/main/resources/application.yml",
              app(exposure="info,metrics"))
        _, _, errors = check(tmp)
        if not any("端点 404" in item for item in errors):
            print("[health-groups] FAILED 自测：health 未暴露没被拦下 → %s" % errors)
            return 1

        # 6) 无 datasource 的模块不该被要求 db
        write("services/athena-point-service/src/main/resources/application.yml",
              app(ready="readinessState", datasource=False))
        _, _, errors = check(tmp)
        if errors:
            print("[health-groups] FAILED 自测：无 datasource 的模块被误报 → %s" % errors)
            return 1

        # 7) 从 athena-common.yml 继承的组也算数
        write("services/athena-point-service/src/main/resources/application.yml",
              "spring:\n  datasource:\n    url: jdbc:mysql://localhost/x\n"
              "  config:\n    import: classpath:athena-common.yml\n"
              "management:\n  endpoints:\n    web:\n      exposure:\n        include: health\n")
        write("common/athena-common-web/src/main/resources/athena-common.yml",
              "management:\n  endpoint:\n    health:\n      group:\n        liveness:\n"
              "          include: livenessState\n        readiness:\n"
              "          include: readinessState,db\n")
        _, _, errors = check(tmp)
        if errors:
            print("[health-groups] FAILED 自测：import 继承的组没被认出来 → %s" % errors)
            return 1

        # 8) 没写 exposure 时按 Spring 默认（只有 health）放行——eureka 就是这种
        write("services/athena-point-service/src/main/resources/application.yml",
              "spring:\n  datasource:\n    url: jdbc:mysql://localhost/x\n"
              "management:\n  endpoint:\n    health:\n      group:\n        liveness:\n"
              "          include: livenessState\n        readiness:\n"
              "          include: readinessState,db\n")
        _, _, errors = check(tmp)
        if errors:
            print("[health-groups] FAILED 自测：未声明 exposure 被误报 → %s" % errors)
            return 1


    print("[health-groups] 自测 OK（全对 / readiness 漏 db / liveness 含 db / 探针指错组 / "
          "health 未暴露 / 无库不强求 / import 继承 / exposure 未声明 八种都判对）")
    return 0


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--root", default=".")
    parser.add_argument("--selftest", action="store_true")
    args = parser.parse_args()

    if args.selftest:
        return selftest()

    checked, modules, errors = check(args.root)
    print("[health-groups] %d 个服务、%d 个模块的健康组语义" % (checked, len(modules)))
    if errors:
        for item in errors:
            print("[health-groups] FAILED " + item)
        return 1
    print("[health-groups] OK")
    return 0


if __name__ == "__main__":
    sys.exit(main())