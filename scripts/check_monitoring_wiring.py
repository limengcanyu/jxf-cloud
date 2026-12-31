#!/usr/bin/env python3
"""监控栈内部接线：容器内监听的端口与三处地址必须对上。

栈里三个容器互相调，靠的是 compose 的服务名 + **容器内**端口：

| 谁调谁 | 写在哪个文件 |
| --- | --- |
| Prometheus → Alertmanager | `prometheus.yml` 的 `alerting.alertmanagers.targets`（`alertmanager:9093`） |
| Grafana → Prometheus | `grafana/provisioning/datasources/prometheus.yml` 的 `url`（`http://prometheus:9090`） |

容器内端口有两个来源：镜像默认（Prometheus 9090、Alertmanager 9093、Grafana 3000），或者
`command:` 里的 `--web.listen-address=:…` 覆盖。三处地址写的是**容器内**端口，compose 的
`ports:` 左边是宿主机、右边才是容器。

于是这几种改法全都不报错：

- 谁给 Alertmanager 加了 `--web.listen-address=:9094`，`prometheus.yml` 里的
  `alertmanager:9093` 就连不上——Prometheus 只在 `/api/v1/alertmanagers` 里显示 down，
  告警一条都发不出去，而 `[prometheus]`（规则语法）、`[monitoring-mount]`（挂载）、
  `[alertmanager]`（amtool 校验）全是绿的；
- Grafana 的数据源地址指着不存在的服务名或旧端口——看板每一格都是空的，只有 Grafana 日志里有 error；
- `ports:` 的右侧写成别的端口（`9090:9091`），宿主机映射到一个容器根本没在听的端口。

还有一处更隐蔽：`prometheus.yml` 的 7 个 job 全指 `host.docker.internal:<端口>`。这个主机名在
Docker Desktop（macOS/Windows）上天然可用，Linux 上要靠 compose 的 `extra_hosts` 映射
`host.docker.internal:host-gateway`——映射没了，Linux 上 7 个 target 一起 down，
而 macOS 上本地跑一切正常。

判据：

1. **硬**：compose 每个服务的 `ports:` 右侧（容器端口）必须等于它容器内实际监听的端口，
   端口按「`--web.listen-address=:N` 优先，否则镜像默认」推导。
2. **硬**：栈内部地址（host 是 compose 里的服务名）的端口必须等于那个服务的容器内端口。
3. **硬**：栈内部地址的 host 必须是 compose 里存在的服务。
4. **硬**：配置里用了 `host.docker.internal` 时，抓它的那个服务必须有 `extra_hosts` 映射
   `host.docker.internal`。

明确不做：

- 不管 `host.docker.internal:<端口>` 的端口（那是宿主机上各服务的 `server.port`，由
  `[service-names]` 按 job 逐个对账）。
- 不查宿主机映射端口（`ports:` 左侧）是否与别的东西撞车——那是 `docker compose up` 的报错。
- 不查 Grafana 的 uid 与面板 JSON 引用（第 55 件就固定了 uid）。
- 认不出默认端口的镜像（第三方）跳过，不猜。

用法：
    python3 scripts/check_monitoring_wiring.py --root .
    python3 scripts/check_monitoring_wiring.py --root . --selftest
"""

import argparse
import os
import re
import shutil
import sys
import tempfile

import yaml

COMPOSE = "deploy/monitoring/docker-compose.yml"
PROMETHEUS = "deploy/monitoring/prometheus/prometheus.yml"
DATASOURCES = "deploy/monitoring/grafana/provisioning/datasources/prometheus.yml"
HOST_GATEWAY = "host.docker.internal"

# 镜像默认的 web 监听端口；认不出的镜像不猜。
DEFAULT_PORTS = {
    "prom/prometheus": 9090,
    "prom/alertmanager": 9093,
    "grafana/grafana": 3000,
}
LISTEN = re.compile(r"--web\.listen-address=:?(\d+)")


def rel(path, root):
    return os.path.relpath(path, root).replace(os.sep, "/")


def load(path):
    if not os.path.exists(path):
        return None
    with open(path, encoding="utf-8", errors="replace") as handle:
        return yaml.safe_load(handle) or {}


def image_repo(image):
    """`prom/prometheus:v3.5.0` → `prom/prometheus`。"""
    name = str(image or "").split("@", 1)[0]
    return name.rsplit(":", 1)[0] if ":" in name.split("/")[-1] else name


def command_items(command):
    if command is None:
        return []
    if isinstance(command, str):
        return command.split()
    return [str(item) for item in command]


def container_port(name, service):
    """容器内监听端口；推导不出来返回 None。"""
    for item in command_items(service.get("command")):
        match = LISTEN.search(item)
        if match:
            return int(match.group(1)), f"{name} 的 command 里 --web.listen-address=:{match.group(1)}"
    default = DEFAULT_PORTS.get(image_repo(service.get("image")))
    if default is None:
        return None, None
    return default, f"{name} 用镜像默认端口 {default}"


def compose_ports(entry):
    """`"9090:9090"` / `"127.0.0.1:9090:9090"` / `"9090"` → 容器端口。"""
    text = str(entry)
    if "/" in text:
        text = text.split("/", 1)[0]
    parts = text.split(":")
    return parts[-1]


def internal_addresses(root):
    """[(地址, host, port, 文件, 说明)]——只收 host 是 compose 服务名的那些。"""
    found = []

    data = load(os.path.join(root, PROMETHEUS)) or {}
    for manager in ((data.get("alerting") or {}).get("alertmanagers") or []):
        for static in manager.get("static_configs") or []:
            for target in static.get("targets") or []:
                found.append((str(target), os.path.join(root, PROMETHEUS), "Prometheus 把告警发给它"))

    data = load(os.path.join(root, DATASOURCES)) or {}
    for source in data.get("datasources") or []:
        url = source.get("url")
        if not url:
            continue
        text = str(url)
        text = re.sub(r"^[a-zA-Z]+://", "", text)
        found.append((text, os.path.join(root, DATASOURCES), f"Grafana 数据源「{source.get('name')}」"))

    result = []
    for address, path, why in found:
        if ":" not in address:
            result.append((address, None, None, path, why))
            continue
        host, port = address.rsplit(":", 1)
        result.append((address, host, port, path, why))
    return result


def host_gateway_refs(root):
    """prometheus.yml 里以 host.docker.internal 为主机的抓取地址个数。只计数，端口归 [service-names]。"""
    data = load(os.path.join(root, PROMETHEUS)) or {}
    count = 0
    for config in data.get("scrape_configs") or []:
        for static in config.get("static_configs") or []:
            for target in static.get("targets") or []:
                if str(target).split(":", 1)[0] == HOST_GATEWAY:
                    count += 1
    return count


def run(root):
    problems = []
    compose = load(os.path.join(root, COMPOSE))
    if compose is None:
        print(f"[monitoring-wiring] 找不到 {COMPOSE}；报出 1 条")
        print(f"FAILED: 仓库里没有 {COMPOSE}，监控栈内部接线无从核对")
        return 1
    services = compose.get("services") or {}
    if not services:
        print(f"[monitoring-wiring] {COMPOSE} 里没有 services；报出 1 条")
        print(f"FAILED: {COMPOSE} 里没有 services")
        return 1

    ports = {}
    for name, service in sorted(services.items()):
        service = service or {}
        port, why = container_port(name, service)
        if port is None:
            continue
        ports[name] = port
        for entry in service.get("ports") or []:
            mapped = compose_ports(entry)
            if mapped != str(port):
                problems.append(
                    f"{COMPOSE} 的 {name} 把宿主机映射到容器 {mapped}，而它容器内监听 {port}（{why}）"
                    f"——宿主机的 {entry} 指向一个没人听的端口"
                )

    addresses = internal_addresses(root)
    host_refs = host_gateway_refs(root)
    for address, host, port, path, why in addresses:
        where = rel(path, root)
        if host is None:
            problems.append(f"{where} 的地址「{address}」没写端口——{why}，端口无从核对")
            continue
        if host not in services:
            problems.append(
                f"{where} 的地址「{address}」指向「{host}」，{COMPOSE} 里没有这个服务"
                f"——{why}，连不上，只有容器日志里一行 error"
            )
            continue
        if host not in ports:
            continue
        if str(port) != str(ports[host]):
            problems.append(
                f"{where} 的地址「{address}」用端口 {port}，而 {host} 容器内监听 {ports[host]}"
                f"——{why}，连不上；Prometheus 侧告警发不出去（/api/v1/alertmanagers 里照样显示 active，"
                f"看不出来），Grafana 侧面板每一格都是空的"
            )

    if host_refs and "prometheus" in services:
        extra = [str(item) for item in ((services.get("prometheus") or {}).get("extra_hosts") or [])]
        if not any(item.split(":")[0] == HOST_GATEWAY for item in extra):
            problems.append(
                f"{COMPOSE} 的 prometheus 没有 extra_hosts 映射 {HOST_GATEWAY}——"
                f"配置里有 {host_refs} 处地址用它，macOS/Windows 的 Docker Desktop 天然能解析，"
                f"Linux 上解析不到，那些 target 一起 down"
            )

    print(
        f"[monitoring-wiring] compose {len(services)} 个服务、容器内端口 {len(ports)} 处、"
        f"栈内地址 {len(addresses)} 处、{HOST_GATEWAY} 引用 {host_refs} 处；报出 {len(problems)} 条"
    )
    for problem in problems:
        print(f"FAILED: {problem}")
    return 1 if problems else 0


def write(path, text):
    os.makedirs(os.path.dirname(path), exist_ok=True)
    with open(path, "w", encoding="utf-8") as handle:
        handle.write(text)


def fixture(prometheus_target="alertmanager:9093", grafana_url="http://prometheus:9090",
            prometheus_command=None, alertmanager_command=None, prometheus_ports='"9090:9090"',
            alertmanager_ports='"9093:9093"', extra_hosts=True):
    def command_line(command):
        if not command:
            return ""
        return "    command:\n" + "".join(f"      - {item}\n" for item in command)

    hosts = "    extra_hosts:\n      - \"host.docker.internal:host-gateway\"\n" if extra_hosts else ""
    return {
        COMPOSE: (
            "services:\n"
            "  prometheus:\n"
            "    image: prom/prometheus:v3.5.0\n"
            f"{command_line(prometheus_command)}"
            "    ports:\n"
            f"      - {prometheus_ports}\n"
            f"{hosts}"
            "  alertmanager:\n"
            "    image: prom/alertmanager:v0.28.1\n"
            f"{command_line(alertmanager_command)}"
            "    ports:\n"
            f"      - {alertmanager_ports}\n"
            "  grafana:\n"
            "    image: grafana/grafana:11.6.0\n"
            "    ports:\n"
            "      - \"3000:3000\"\n"
        ),
        PROMETHEUS: (
            "alerting:\n"
            "  alertmanagers:\n"
            "    - static_configs:\n"
            f"        - targets: [\"{prometheus_target}\"]\n"
            "scrape_configs:\n"
            "  - job_name: order-service\n"
            "    static_configs:\n"
            "      - targets: [\"host.docker.internal:8011\"]\n"
        ),
        DATASOURCES: (
            "apiVersion: 1\n"
            "datasources:\n"
            "  - name: Prometheus\n"
            "    type: prometheus\n"
            f"    url: {grafana_url}\n"
        ),
    }


def case(name, files, expect):
    root = tempfile.mkdtemp(prefix="monitoring-wiring-")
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


def selftest():
    print("[monitoring-wiring] 自测")
    ok = True
    ok &= case("默认端口，两处地址都对上", fixture(), 0)
    ok &= case("Alertmanager 加 --web.listen-address=:9094，prometheus 仍指 9093",
               fixture(alertmanager_command=["--web.listen-address=:9094"]), 1)
    ok &= case("Alertmanager 换端口，prometheus 地址与 ports 映射都跟着改",
               fixture(prometheus_target="alertmanager:9094",
                       alertmanager_command=["--web.listen-address=:9094"],
                       alertmanager_ports='"9094:9094"'), 0)
    ok &= case("Grafana 数据源指向不存在的服务", fixture(grafana_url="http://prom:9090"), 1)
    ok &= case("Grafana 数据源端口旧了", fixture(grafana_url="http://prometheus:9091"), 1)
    ok &= case("compose 的 ports 右侧写错（9090:9091）", fixture(prometheus_ports='"9090:9091"'), 1)
    ok &= case("缺 extra_hosts（Linux 上 7 个 target 一起 down）", fixture(extra_hosts=False), 1)
    ok &= case("只有 host.docker.internal 的抓取，没有栈内地址", {
        COMPOSE: (
            "services:\n"
            "  prometheus:\n"
            "    image: prom/prometheus:v3.5.0\n"
            "    ports:\n"
            "      - \"9090:9090\"\n"
        ),
        PROMETHEUS: (
            "scrape_configs:\n"
            "  - job_name: order-service\n"
            "    static_configs:\n"
            "      - targets: [\"host.docker.internal:8011\"]\n"
        ),
    }, 1)
    print("[monitoring-wiring] 自测通过" if ok else "[monitoring-wiring] 自测失败")
    return 0 if ok else 1


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--root", default=".")
    parser.add_argument("--selftest", action="store_true")
    args = parser.parse_args()
    root = os.path.abspath(args.root)
    if args.selftest:
        sys.exit(selftest())
    sys.exit(run(root))


if __name__ == "__main__":
    main()
