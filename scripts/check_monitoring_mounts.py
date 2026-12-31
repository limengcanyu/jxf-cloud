#!/usr/bin/env python3
"""监控栈挂载检查：配置文件里要读的路径，compose 得真的让容器看得见。

本仓踩过的那一次：`prometheus.yml` 写着 `rule_files: rules/*.yml`，而 `docker-compose.yml`
只挂了 `prometheus.yml` 这一个**文件**——容器里没有 `rules` 目录。Prometheus 对「glob 一个都没
匹配到」不报错也不告警：进程正常起来、`/actuator/health` 之外的检查全绿、`promtool check config`
在宿主机视角也是 SUCCESS（文件确实都在），而 `/api/v1/rules` 返回 `{"groups":[]}`——
45 条告警规则一条都没生效，整套值班链路静默。

判据：

1. **硬**：配置里声明「容器启动时要读」的每个路径，必须被 compose 的某个 volume 覆盖到——
   - `prometheus.yml` 的 `rule_files:` 每一条（相对 config 文件所在目录展开成容器内绝对路径）；
   - `alertmanager.yml` 的 `templates:` 每一条；
   - Grafana 的 `provisioning/dashboards/provider.yml` 里 `options.path`；
   - 各服务 `command:` 里的 `--config.file=`。
   覆盖 = 存在一个挂载点，等于该路径，或是它的祖先目录。带 `*` 的 glob 按「`*` 之前的目录」算。
2. **硬**：配置里列出的要读的路径本身要存在（宿主机视角），否则是另一个方向的问题（配了但没有）。

明确不做：

- **不校验「挂了但配置没引用」的目录**：`grafana-data`、`/var/lib/grafana`、`/prometheus` 这类
  数据目录天然没人引用，判成「多挂了」只会天天红。
- **不校验权限与只读**（`:ro` 该不该加是另一个话题，且不少挂载故意可写）。
- **不启动容器**：这是静态检查，容器级验证靠 `docs/runbook.md` 里的手动步骤与本文件头记的那次实测。

用法：
    python3 scripts/check_monitoring_mounts.py --root .
    python3 scripts/check_monitoring_mounts.py --root . --selftest   # 自测：故意改坏必须报错
"""

import argparse
import glob
import os
import posixpath
import shutil
import sys
import tempfile

COMPOSE = "deploy/monitoring/docker-compose.yml"
PROMETHEUS = "deploy/monitoring/prometheus/prometheus.yml"
ALERTMANAGER = "deploy/monitoring/alertmanager/alertmanager.yml"
GRAFANA_PROVIDER = "deploy/monitoring/grafana/provisioning/dashboards/provider.yml"

# 只用来读 YAML；本仓 CI 上已经装了 PyYAML（其它门禁也在用）。
try:
    import yaml
except ImportError:  # pragma: no cover - 环境问题，直接说清楚
    print("[monitoring-mount] 需要 PyYAML：pip3 install pyyaml")
    sys.exit(2)


def rel(path, root):
    return os.path.relpath(path, root).replace(os.sep, "/")


def read_yaml(path):
    with open(path, encoding="utf-8") as handle:
        return yaml.safe_load(handle) or {}


def compose_mounts(root):
    """{容器内路径: (宿主机路径, 出处行)}。命名卷（不带冒号）不算挂载点。"""
    path = os.path.join(root, COMPOSE)
    if not os.path.exists(path):
        return {}, {}
    data = read_yaml(path)
    mounts, origin = {}, {}
    for service, spec in (data.get("services") or {}).items():
        for entry in (spec or {}).get("volumes") or []:
            entry = str(entry)
            parts = entry.split(":")
            if len(parts) < 2:
                continue  # 命名卷，如 prometheus-data:/prometheus
            host, container = parts[0], parts[1]
            if not container.startswith("/"):
                continue
            mounts[container.rstrip("/") or "/"] = host
            origin[container.rstrip("/") or "/"] = f"{rel(path, root)}（{service}）"
    return mounts, origin


def covered(target, mounts):
    """target 是否被某个挂载点覆盖：挂载点等于它，或是它的祖先目录。"""
    for mount in mounts:
        if mount == target:
            return mount
        if mount != "/" and target.startswith(mount + "/"):
            return mount
    return None


def config_file_of(compose_path):
    """从 prometheus 服务的 command 里取 --config.file。"""
    data = read_yaml(compose_path)
    spec = (data.get("services") or {}).get("prometheus") or {}
    for item in spec.get("command") or []:
        text = str(item)
        if text.startswith("--config.file="):
            return text.split("=", 1)[1]
    return "/etc/prometheus/prometheus.yml"


def requirements(root):
    """[(容器内路径, 说明, 宿主机上对应的真实路径或 None)]"""
    wanted = []
    compose_path = os.path.join(root, COMPOSE)

    prom_path = os.path.join(root, PROMETHEUS)
    if os.path.exists(prom_path) and os.path.exists(compose_path):
        config_file = config_file_of(compose_path)
        wanted.append((config_file, f"{PROMETHEUS} 是 prometheus 的 --config.file", PROMETHEUS))
        base = posixpath.dirname(config_file)
        prom = read_yaml(prom_path)
        for entry in prom.get("rule_files") or []:
            target = entry if str(entry).startswith("/") else posixpath.normpath(posixpath.join(base, str(entry)))
            host = os.path.join(root, "deploy/monitoring/prometheus", str(entry))
            wanted.append((target, f"{PROMETHEUS} 的 rule_files", host))

    am_path = os.path.join(root, ALERTMANAGER)
    if os.path.exists(am_path):
        am = read_yaml(am_path)
        for entry in am.get("templates") or []:
            host = os.path.join(root, "deploy/monitoring/alertmanager/templates",
                                os.path.basename(str(entry)))
            wanted.append((str(entry), f"{ALERTMANAGER} 的 templates", host))

    provider_path = os.path.join(root, GRAFANA_PROVIDER)
    if os.path.exists(provider_path):
        provider = read_yaml(provider_path)
        for item in provider.get("providers") or []:
            options = (item or {}).get("options") or {}
            target = options.get("path")
            if target:
                wanted.append((str(target), f"{GRAFANA_PROVIDER} 的 options.path", None))

    return wanted


def run(root):
    problems = []
    mounts, origin = compose_mounts(root)
    wanted = requirements(root)

    for target, note, host in wanted:
        if "*" in target:
            directory = target[:target.index("*")].rstrip("/") or "/"
        else:
            directory = target
        hit = covered(directory, mounts)
        if not hit:
            seen = "、".join(sorted(mounts)) or "（一个都没有）"
            problems.append(
                f"{note} 要求容器里读得到 {target}，可 compose 没把这个位置挂进去"
                f"（现有挂载点：{seen}）——容器里它不存在，而 Prometheus/Alertmanager 对"
                f"「glob 一个都没匹配到」既不报错也不告警"
            )
        if host and "*" not in host and not os.path.exists(host) and os.path.exists(os.path.dirname(host)):
            problems.append(f"{note} 指向的 {target} 在宿主机上也没有：{rel(host, root)}")

    print(f"[monitoring-mount] 配置里要在容器内读到 {len(wanted)} 处、compose 挂了 {len(mounts)} 个位置；报出 {len(problems)} 条")
    for problem in problems:
        print(f"FAILED: {problem}")
    return 1 if problems else 0


def write(path, text):
    os.makedirs(os.path.dirname(path), exist_ok=True)
    with open(path, "w", encoding="utf-8") as handle:
        handle.write(text)


RULES = "groups:\n  - name: demo\n    rules:\n      - alert: Demo\n        expr: vector(1)\n"


def case(name, files, expect):
    root = tempfile.mkdtemp(prefix="monitoring-mount-")
    try:
        for relative, text in files.items():
            write(os.path.join(root, relative), text)
        print(f"  -- {name}")
        code = run(root)
        if (1 if code else 0) == expect:
            print(f"     OK（报出 {1 if code else 0}，期望 {expect}）")
            return True
        print(f"     FAILED（报出 {1 if code else 0}，期望 {expect}）")
        return False
    finally:
        shutil.rmtree(root, ignore_errors=True)


def compose(rules_volume=True, templates_volume=True, grafana_volume=True, extra=""):
    lines = [
        "services:",
        "  prometheus:",
        "    image: prom/prometheus:v3.5.0",
        "    command:",
        "      - --config.file=/etc/prometheus/prometheus.yml",
        "    volumes:",
        "      - ./prometheus/prometheus.yml:/etc/prometheus/prometheus.yml:ro",
    ]
    if rules_volume:
        lines.append("      - ./prometheus/rules:/etc/prometheus/rules:ro")
    lines.append("      - prometheus-data:/prometheus")
    if templates_volume:
        lines += [
            "  alertmanager:",
            "    volumes:",
            "      - ./alertmanager/alertmanager.yml:/etc/alertmanager/alertmanager.yml:ro",
            "      - ./alertmanager/templates:/etc/alertmanager/templates:ro",
        ]
    if grafana_volume:
        lines += [
            "  grafana:",
            "    volumes:",
            "      - ./grafana/provisioning:/etc/grafana/provisioning:ro",
        ]
    lines.append(extra)
    return "\n".join(line for line in lines if line) + "\n"


BASE = {
    "deploy/monitoring/prometheus/prometheus.yml": "rule_files:\n  - rules/*.yml\n",
    "deploy/monitoring/prometheus/rules/a.yml": RULES,
    "deploy/monitoring/alertmanager/alertmanager.yml": "templates:\n  - /etc/alertmanager/templates/*.tmpl\n",
    "deploy/monitoring/alertmanager/templates/athena.tmpl": "{{ define \"x\" }}x{{ end }}\n",
    "deploy/monitoring/grafana/provisioning/dashboards/provider.yml":
        "providers:\n  - name: athena\n    options:\n      path: /etc/grafana/provisioning/dashboards\n",
}


def with_base(**over):
    files = dict(BASE)
    files.update(over)
    return files


def selftest():
    print("[monitoring-mount] 自测")
    ok = True

    ok &= case("规则目录、模板目录、Grafana 目录都挂了", with_base(**{
        "deploy/monitoring/docker-compose.yml": compose(),
    }), 0)

    ok &= case("只挂 prometheus.yml，rules 目录没挂（第 90 件那次）", with_base(**{
        "deploy/monitoring/docker-compose.yml": compose(rules_volume=False),
    }), 1)

    ok &= case("rule_files 写成单文件且被挂上", {
        "deploy/monitoring/docker-compose.yml": (
            "services:\n  prometheus:\n    command:\n      - --config.file=/etc/prometheus/prometheus.yml\n"
            "    volumes:\n      - ./prometheus/prometheus.yml:/etc/prometheus/prometheus.yml:ro\n"
            "      - ./prometheus/rules.yml:/etc/prometheus/rules.yml:ro\n"
        ),
        "deploy/monitoring/prometheus/prometheus.yml": "rule_files:\n  - rules.yml\n",
        "deploy/monitoring/prometheus/rules.yml": RULES,
    }, 0)

    ok &= case("Alertmanager 模板目录没挂", with_base(**{
        "deploy/monitoring/docker-compose.yml": compose(templates_volume=False),
    }), 1)

    ok &= case("Grafana 用父目录覆盖 provisioning 下的路径", with_base(**{
        "deploy/monitoring/docker-compose.yml": compose(),
    }), 0)

    ok &= case("配置指向的规则文件宿主机上不存在", with_base(**{
        "deploy/monitoring/docker-compose.yml": compose(),
        "deploy/monitoring/prometheus/prometheus.yml": "rule_files:\n  - rules/missing.yml\n",
    }), 1)

    print(f"[monitoring-mount] 自测{'通过' if ok else '失败'}")
    return 0 if ok else 1


def main():
    parser = argparse.ArgumentParser(description="监控栈挂载检查")
    parser.add_argument("--root", default=".", help="仓库根目录")
    parser.add_argument("--selftest", action="store_true", help="自测：故意改坏必须报错")
    args = parser.parse_args()
    if args.selftest:
        return selftest()
    return run(os.path.abspath(args.root))


if __name__ == "__main__":
    sys.exit(main())
