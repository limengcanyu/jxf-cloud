#!/usr/bin/env python3
"""服务名一条链：`spring.application.name`、`application` 指标标签、prometheus 的 `job` 三处必须同一个词。

一个服务在本仓有四个名字，改一处另外三处都不报错：

1. `spring.application.name`（各模块 `application.yml`）——注册中心里的名字，也是 gateway
   `uri: lb://<名字>` 要找的那个名字；
2. `application` 指标标签——第 89 件加的 `AthenaMetricsAutoConfiguration` 把 (1) 去掉
   `spring-cloud-` 前缀当标签值（`order-service`），告警规则 `sum by (application)` 与
   Alertmanager 的 `group_by` 都按它分组；
3. prometheus 的 `job_name`——`prometheus.yml` 里手写，规则里 `job="order-service"` 这种过滤
   用的就是它；
4. 规则、看板、promtool 用例里的字面值——`job="…"`、`application="…"`。

把 (1) 改个名（或改前缀），(2) 跟着变、(3) 不变：看板按 job 筛还有数，告警按 application 分组
落到另一个词上，两边指的不是同一个服务，没有任何一步会报错。把 `job_name` 拼错，规则里
`job="order-service"` 的过滤永远空——告警永不触发，而 promtool 用例里写的是同一个拼错的名字，
或者根本不筛 job，用例照样绿。

判据：

1. **硬**：`AthenaMetricsAutoConfiguration` 里读得到 `SERVICE_NAME_PREFIX`——前缀是本检查剥名字的依据，
   读不到就不知道真机标签长什么样。
2. **硬**：`prometheus.yml` 每个 `job_name` 必须是某个模块 `spring.application.name` 去前缀后的值。
3. **硬**：每个 job 的 target 端口必须是那个模块自己的 `server.port`——端口写错，抓取直接失败，
   而规则语法、挂载、告警全都正常，只有 target 是 down。
4. **硬**：规则/看板里每一处 `job="X"` 的 X 必须是某个 `job_name`，否则过滤永远空。
5. **硬**：规则/看板/`*.test.yml` 里每一处 `application="X"` 的 X 必须是去前缀后的服务名之一。
   第 89 件之后真机标签是 `order-service`，用例里写 `spring-cloud-order-service` 等于拿一个真机
   永远不会出现的值去证明规则能触发。

明确不做：

- 不查 gateway 的 `lb://`（那是注册名，(1) 与它同源，改一边另一边立刻 503，运行期就炸，不用静态管）。
- 不要求每个服务都被抓（`admin-server`、`api-docs` 不依赖监控组件，本来就不该有 job）。
- 不做正则求值：`application=~"…"` 这类表达式不求值，只看等值字面量。
- 不查 `job` 是否真的在 label 里（那是 prometheus 自己的事）。

用法：
    python3 scripts/check_service_names.py --root .
    python3 scripts/check_service_names.py --root . --selftest
"""

import argparse
import glob
import os
import re
import shutil
import sys
import tempfile

import yaml

PROMETHEUS = "deploy/monitoring/prometheus/prometheus.yml"
AUTOCONFIG = "AthenaMetricsAutoConfiguration.java"
MONITORING_DIR = "deploy/monitoring"
SKIP_PARTS = ("/target/", "/.git/", "/node_modules/", "/.idea/", "/target")
LITERAL = re.compile(r'(job|application)="([^"]*)"')


def rel(path, root):
    return os.path.relpath(path, root).replace(os.sep, "/")


def service_prefix(root):
    """从实现里读 `SERVICE_NAME_PREFIX = "…"`；读不到返回 None。"""
    for path in glob.glob(os.path.join(root, "**", AUTOCONFIG), recursive=True):
        if any(part in path.replace(os.sep, "/") for part in SKIP_PARTS):
            continue
        with open(path, encoding="utf-8", errors="replace") as handle:
            text = handle.read()
        match = re.search(r'SERVICE_NAME_PREFIX\s*=\s*"([^"]*)"', text)
        if match:
            return match.group(1), path
    return None, None


def modules(root):
    """{去前缀后的名字: (name, port, 文件)}，扫各模块 src/main/resources/application.yml。"""
    prefix, _ = service_prefix(root)
    if prefix is None:
        return {}
    found = {}
    for path in glob.glob(os.path.join(root, "**/src/main/resources/application.yml"), recursive=True):
        normalized = path.replace(os.sep, "/")
        if any(part in normalized for part in SKIP_PARTS):
            continue
        with open(path, encoding="utf-8", errors="replace") as handle:
            data = yaml.safe_load(handle) or {}
        name = ((data.get("spring") or {}).get("application") or {}).get("name")
        if not isinstance(name, str) or not name.strip():
            continue
        name = name.strip()
        port = (data.get("server") or {}).get("port")
        short = name[len(prefix):] if name.startswith(prefix) else name
        found[short] = (name, port, path)
    return found


def jobs(root):
    """[(job_name, [端口…], 行号)]。"""
    path = os.path.join(root, PROMETHEUS)
    if not os.path.exists(path):
        return None
    with open(path, encoding="utf-8", errors="replace") as handle:
        text = handle.read()
    data = yaml.safe_load(text) or {}
    result = []
    for config in data.get("scrape_configs") or []:
        name = config.get("job_name")
        ports = []
        for static in config.get("static_configs") or []:
            for target in static.get("targets") or []:
                target = str(target)
                if ":" in target:
                    ports.append(target.rsplit(":", 1)[1])
        result.append((name, ports))
    return result


def literals(root):
    """[(kind, value, 文件, 行号)]，规则 / 看板 / promtool 用例里的 job= 与 application= 字面值。"""
    found = []
    for pattern in ("**/*.yml", "**/*.yaml", "**/*.json"):
        for path in glob.glob(os.path.join(root, MONITORING_DIR, pattern), recursive=True):
            if not os.path.isfile(path):
                continue
            with open(path, encoding="utf-8", errors="replace") as handle:
                text = handle.read()
            for match in LITERAL.finditer(text):
                line = text.count("\n", 0, match.start()) + 1
                found.append((match.group(1), match.group(2), path, line))
    return found


def run(root):
    problems = []

    prefix, impl = service_prefix(root)
    if prefix is None:
        print(f"[service-names] 找不到 {AUTOCONFIG} 里的 SERVICE_NAME_PREFIX；报出 1 条")
        print(f"FAILED: {AUTOCONFIG} 里读不到 SERVICE_NAME_PREFIX——"
              f"它是「真机 application 标签长什么样」的唯一依据，读不到就无法核对")
        return 1

    known = modules(root)
    if not known:
        print("[service-names] 一个 spring.application.name 都没读到；报出 1 条")
        print("FAILED: 各模块 src/main/resources/application.yml 里没有读到一个 spring.application.name")
        return 1

    job_list = jobs(root)
    if job_list is None:
        print(f"[service-names] 找不到 {PROMETHEUS}；报出 1 条")
        print(f"FAILED: 仓库里没有 {PROMETHEUS}，job 名无从对账")
        return 1

    job_names = set()
    for name, ports in job_list:
        if not name:
            problems.append(f"{PROMETHEUS} 里有一个 scrape_config 没写 job_name")
            continue
        job_names.add(name)
        if name not in known:
            problems.append(
                f"{PROMETHEUS} 的 job_name「{name}」不是任何模块 {prefix}xxx 去掉前缀后的名字"
                f"——看板按 job 筛、规则按 job 过滤都指向一个不存在的服务"
            )
            continue
        expected = known[name][1]
        for port in ports:
            if expected is None:
                problems.append(
                    f"{rel(known[name][2], root)} 没写 server.port，"
                    f"而 {PROMETHEUS} 的 job「{name}」按端口抓取——端口无从对账"
                )
            elif str(port) != str(expected):
                problems.append(
                    f"{PROMETHEUS} 的 job「{name}」抓 {port}，"
                    f"而 {rel(known[name][2], root)} 的 server.port 是 {expected}"
                    f"——抓取直接失败，规则语法与挂载都正常，只有 target 是 down"
                )

    checked_job = checked_app = 0
    for kind, value, path, line in literals(root):
        if kind == "job":
            checked_job += 1
            if value not in job_names:
                problems.append(
                    f"{rel(path, root)}:{line} 用 job=\"{value}\" 过滤，"
                    f"{PROMETHEUS} 里没有这个 job_name——这条过滤永远空"
                    f"（告警不会触发，看板那格永远是空）"
                )
        else:
            checked_app += 1
            if value not in known:
                problems.append(
                    f"{rel(path, root)}:{line} 用 application=\"{value}\" 作为指标标签值，"
                    f"而真机标签是 {prefix}xxx 去掉前缀后的 {'/'.join(sorted(known))} 之一"
                    f"——拿一个真机不会出现的值做证明，规则一加过滤就假绿"
                )

    print(
        f"[service-names] 服务名 {len(known)} 个（去 {prefix} 前缀）、"
        f"prometheus {len(job_names)} 个 job、规则/看板里 job 过滤 {checked_job} 处、"
        f"application 字面值 {checked_app} 处；报出 {len(problems)} 条"
    )
    for problem in problems:
        print(f"FAILED: {problem}")
    return 1 if problems else 0


def write(path, text):
    os.makedirs(os.path.dirname(path), exist_ok=True)
    with open(path, "w", encoding="utf-8") as handle:
        handle.write(text)


def fixture(names, jobs_spec, extra=None):
    """造一套最小仓库：两个服务 + prometheus + 一份规则。"""
    files = {}
    for short, port in names:
        files[f"services/athena-{short}/src/main/resources/application.yml"] = (
            f"server:\n  port: {port}\n\nspring:\n  application:\n    name: spring-cloud-{short}\n"
        )
    files["components/athena-component-monitoring/src/main/java/x/AthenaMetricsAutoConfiguration.java"] = (
        'public class AthenaMetricsAutoConfiguration {\n'
        '    static final String SERVICE_NAME_PREFIX = "spring-cloud-";\n'
        '}\n'
    )
    body = "scrape_configs:\n"
    for job, port in jobs_spec:
        body += (f"  - job_name: {job}\n"
                 f"    static_configs:\n"
                 f"      - targets: [\"host.docker.internal:{port}\"]\n")
    files[PROMETHEUS] = body
    files["deploy/monitoring/prometheus/rules/athena-runtime.yml"] = (
        "- alert: X\n  expr: sum by (application) (rate(http_server_requests_seconds_count[5m])) > 0.2\n"
    )
    files.update(extra or {})
    return files


def case(name, files, expect):
    root = tempfile.mkdtemp(prefix="service-names-")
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


GOOD = [("order-service", 8011), ("stock-service", 8031)]
GOOD_JOBS = [("order-service", 8011), ("stock-service", 8031)]


def selftest():
    print("[service-names] 自测")
    ok = True
    ok &= case("job 名与端口都对得上，规则只按 application 分组", fixture(GOOD, GOOD_JOBS), 0)
    ok &= case("job_name 拼错（order_service）", fixture(GOOD, [("order_service", 8011), ("stock-service", 8031)]), 1)
    ok &= case("job 端口写错（order 写成 8012）", fixture(GOOD, [("order-service", 8012), ("stock-service", 8031)]), 1)
    ok &= case("规则里 job 过滤写成不存在的 job", fixture(GOOD, GOOD_JOBS, {
        "deploy/monitoring/prometheus/rules/athena-gateway.yml":
            '- alert: Y\n  expr: up{job="order_service"} == 0\n',
    }), 1)
    ok &= case("用例里 application 写全名（本件要修的那个方向）", fixture(GOOD, GOOD_JOBS, {
        "deploy/monitoring/prometheus/tests/http-5xx.test.yml":
            "  - series: 'http_server_requests_seconds_count{application=\"spring-cloud-order-service\",status=\"500\"}'\n",
    }), 1)
    ok &= case("用例里 application 写去前缀名", fixture(GOOD, GOOD_JOBS, {
        "deploy/monitoring/prometheus/tests/http-5xx.test.yml":
            "  - series: 'http_server_requests_seconds_count{application=\"order-service\",status=\"500\"}'\n",
    }), 0)
    ok &= case("读不到 SERVICE_NAME_PREFIX", {
        PROMETHEUS: "scrape_configs:\n  - job_name: order-service\n    static_configs:\n      - targets: [\"h:8011\"]\n",
        "services/athena-order-service/src/main/resources/application.yml":
            "server:\n  port: 8011\nspring:\n  application:\n    name: spring-cloud-order-service\n",
    }, 1)
    ok &= case("服务名不带前缀（athena-api-docs 那种）", {
        "services/athena-api-docs/src/main/resources/application.yml":
            "server:\n  port: 8061\nspring:\n  application:\n    name: athena-api-docs\n",
        "components/athena-component-monitoring/src/main/java/x/AthenaMetricsAutoConfiguration.java":
            'static final String SERVICE_NAME_PREFIX = "spring-cloud-";\n',
        PROMETHEUS: "scrape_configs:\n  - job_name: athena-api-docs\n    static_configs:\n      - targets: [\"h:8061\"]\n",
    }, 0)
    print("[service-names] 自测通过" if ok else "[service-names] 自测失败")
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
