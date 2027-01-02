#!/usr/bin/env python3
"""`release.sh` 认的服务名 ↔ 各模块 `spring.application.name` ↔ 清单里的 Deployment。

一份服务名在这个仓里有四个出处：配置里的 `spring.application.name`（注册名）、指标与告警的
`application` 标签（去前缀后的名字）、prometheus 的 `job_name`、以及 `release.sh` 的
`--application` / `--services` / `--batch` 入参。前三个由 `[service-names]` 守，第四个此前
没有任何人看：`parse_service_list` 只去空白、去重、限 20 个，`--application` 连这层都没有。

失效方式是静默的一整条链：

1. `release.sh --application order-servic`（少一个 `e`）不报错，脚本打印
   `发布 order-servic（deploy=athena-order-servic…）`，建静默、写单子、上报一条
   `smoke_ok{application="order-servic"}`——面板上多一个不属于任何服务的行，真服务的值
   还停在上一轮，`AthenaSmokeFailed` 也不会因为它触发。
2. `release.sh --status --services order-servic` 只读，输出「最近一次发布：算不出（读不到）」。
   这行字与「alert-service 挂了」长得一模一样，值班会去查服务，而真相是名字拼错了。
3. Deployment 名靠 `${APPLICATION%-service}` 推导，对 `eureka-server` / `admin-server`
   不成立（清单里叫 `athena-eureka` / `athena-admin`），算出来是 `athena-eureka-server`，
   `kubectl rollout status` 直接 NotFound——只有加 `--skip-rollout` 时才会静默走完。

判据：

1. **硬**：`KNOWN_SERVICES` 左列（服务名）必须能在某个模块的 `spring.application.name`
   里去前缀（`spring-cloud-` 或 `athena-`）找到。
2. **硬**：右列（Deployment 名）必须是 `deploy/kubernetes/*.yaml` 里真的有的
   `kind: Deployment` 的 `metadata.name`。
3. **硬**：反向——清单里每个 Deployment 都要被右列覆盖，否则那个服务没法用 `release.sh` 发布。
4. **硬**：`release.sh` 里不能再出现后缀推导（`DEPLOY="athena-$base"`、`${APPLICATION%-service}`），
   否则等于给表开了第二条例外路径，表格与推导哪边生效取决于代码顺序。

用法：
    python3 scripts/check_release_services.py --root .
    python3 scripts/check_release_services.py --root . --selftest
"""

import argparse
import glob
import io
import os
import re
import shutil
import sys
import tempfile
from contextlib import redirect_stdout

import yaml

SCRIPT = os.path.join("scripts", "release.sh")
MANIFESTS = os.path.join("deploy", "kubernetes")
TABLE = re.compile(r"KNOWN_SERVICES=\((.*?)\n\)", re.S)
ROW = re.compile(r"^\s*([a-z][a-z0-9-]*)\s*:\s*(athena-[a-z0-9-]+)\s*$", re.M)
DERIVATION = re.compile(r'DEPLOY="athena-\$base"|\$\{APPLICATION%-service\}')
# 行注释（`#` 在行首或前面有空白）先剥掉再扫推导：新表的注释里就写着「原来那条
# `${APPLICATION%-service}` 不成立」，不剥会把注释当代码，报一条自己写给自己的错。
# `${APPLICATION#athena-}` 里的 `#` 前面没有空白，不会被当成注释。
COMMENT = re.compile(r"(^|\s)#.*$")
PREFIXES = ("spring-cloud-", "athena-")
SKIP = os.sep + "target" + os.sep


def read(path):
    with open(path, encoding="utf-8", errors="ignore") as handle:
        return handle.read()


def table(root):
    """`KNOWN_SERVICES` 里的 (服务名, Deployment 名) 对 → 出处。"""
    path = os.path.join(root, SCRIPT)
    if not os.path.exists(path):
        return None, []
    text = read(path)
    block = TABLE.search(text)
    if not block:
        return text, []
    return text, [(match.group(1), match.group(2)) for match in ROW.finditer(block.group(1))]


def configured(root):
    """各模块 `spring.application.name` 去前缀后的服务名 → 文件。"""
    found = {}
    for path in glob.glob(os.path.join(root, "**", "src", "main", "resources", "application.yml"),
                           recursive=True):
        if SKIP in path:
            continue
        try:
            document = yaml.safe_load(read(path))
        except yaml.YAMLError:
            continue
        if not isinstance(document, dict):
            continue
        name = (document.get("spring") or {}).get("application", {}).get("name")
        if not isinstance(name, str) or not name:
            continue
        for prefix in PREFIXES:
            if name.startswith(prefix):
                name = name[len(prefix):]
                break
        found.setdefault(name, os.path.relpath(path, root))
    return found


def deployments(root):
    """清单里的 Deployment 名 → 文件。"""
    found = {}
    for path in sorted(glob.glob(os.path.join(root, MANIFESTS, "*.yaml"))):
        relative = os.path.relpath(path, root)
        try:
            documents = list(yaml.safe_load_all(read(path)))
        except yaml.YAMLError:
            continue
        for document in documents:
            if not isinstance(document, dict) or document.get("kind") != "Deployment":
                continue
            name = (document.get("metadata") or {}).get("name")
            if name:
                found[name] = relative
    return found


def run(root):
    problems = []
    text, pairs = table(root)
    if text is None:
        print("[release-services] 找不到 scripts/release.sh")
        return 1
    if not pairs:
        problems.append("scripts/release.sh 里没有 KNOWN_SERVICES 表（或一行都没解析出来）——"
                        "服务名没有权威名单，拼错的名字不会被任何一步拦住")
    services = configured(root)
    existing = deployments(root)

    names = [name for name, _ in pairs]
    targets = [deploy for _, deploy in pairs]
    for name in names:
        if name not in services:
            problems.append(
                "KNOWN_SERVICES 里有 %s，但没有任何模块的 spring.application.name 去前缀后叫这个名字"
                "（配了 %d 个：%s）—— 认一个不存在的服务，等于让它一路走到上报"
                % (name, len(services), "、".join(sorted(services))))
    for name, deploy in pairs:
        if deploy not in existing:
            problems.append(
                "KNOWN_SERVICES 把 %s 指向 %s，但清单里没有这个 Deployment —— "
                "rollout 与并发检查都会 NotFound" % (name, deploy))

    for deploy in sorted(existing):
        if deploy not in targets:
            problems.append(
                "%s 是清单里的 Deployment，却没有任何服务名指向它 —— 这个服务用 release.sh 发布不了"
                % deploy)

    code = "\n".join(COMMENT.sub("", line) for line in text.splitlines())
    for match in DERIVATION.finditer(code):
        problems.append(
            "scripts/release.sh 里还留着后缀推导（%s）—— 与 KNOWN_SERVICES 表并存时，"
            "哪边生效取决于代码顺序；推导对 eureka-server / admin-server 是错的"
            % match.group(0))

    print("[release-services] 服务名 %d 个、清单 Deployment %d 个、配置里的服务名 %d 个、"
          "报出 %d 条" % (len(names), len(existing), len(services), len(problems)))
    if problems:
        for problem in problems:
            print("FAILED: " + problem)
        return 1
    return 0


FIXTURE_MANIFEST = """\
apiVersion: apps/v1
kind: Deployment
metadata:
  name: athena-order
---
apiVersion: apps/v1
kind: Deployment
metadata:
  name: athena-eureka
---
apiVersion: v1
kind: Service
metadata:
  name: athena-order
"""

FIXTURE_APP_ORDER = """\
spring:
  application:
    name: spring-cloud-order-service
server:
  port: 8011
"""

FIXTURE_APP_EUREKA = """\
spring:
  application:
    name: spring-cloud-eureka-server
"""

FIXTURE_SH_OK = """\
#!/usr/bin/env bash
KNOWN_SERVICES=(
  eureka-server:athena-eureka
  order-service:athena-order
)
echo ok
"""

FIXTURE_SH_UNKNOWN_NAME = """\
KNOWN_SERVICES=(
  order-servic:athena-order
  eureka-server:athena-eureka
)
"""

FIXTURE_SH_BAD_DEPLOY = """\
KNOWN_SERVICES=(
  order-service:athena-order-servic
  eureka-server:athena-eureka
)
"""

FIXTURE_SH_MISSING_DEPLOY = """\
KNOWN_SERVICES=(
  order-service:athena-order
)
"""

FIXTURE_SH_DERIVATION = """\
KNOWN_SERVICES=(
  order-service:athena-order
  eureka-server:athena-eureka
)
if [ -z "$DEPLOY" ]; then
  base="${APPLICATION#athena-}"
  base="${base%-service}"
  DEPLOY="athena-$base"
fi
"""


def write_fixture(root, files):
    for relative, content in files.items():
        path = os.path.join(root, relative)
        os.makedirs(os.path.dirname(path), exist_ok=True)
        with open(path, "w", encoding="utf-8") as handle:
            handle.write(content)


def selftest():
    base = {
        os.path.join("scripts", "release.sh"): FIXTURE_SH_OK,
        os.path.join("deploy", "kubernetes", "40.yaml"): FIXTURE_MANIFEST,
        os.path.join("svc", "order", "src", "main", "resources", "application.yml"): FIXTURE_APP_ORDER,
        os.path.join("svc", "eureka", "src", "main", "resources", "application.yml"): FIXTURE_APP_EUREKA,
    }
    cases = [
        ("表与两侧一致", base, 0, "报出 0 条"),
    ]

    def variant(path, content):
        files = dict(base)
        files[path] = content
        return files

    cases.append(("服务名拼错（配置里没有）",
                  variant(os.path.join("scripts", "release.sh"), FIXTURE_SH_UNKNOWN_NAME),
                  1, "去前缀后叫这个名字"))
    cases.append(("Deployment 名写错",
                  variant(os.path.join("scripts", "release.sh"), FIXTURE_SH_BAD_DEPLOY),
                  1, "清单里没有这个 Deployment"))
    cases.append(("清单里有 Deployment 没人指向",
                  variant(os.path.join("scripts", "release.sh"), FIXTURE_SH_MISSING_DEPLOY),
                  1, "没有任何服务名指向它"))
    cases.append(("又加回后缀推导",
                  variant(os.path.join("scripts", "release.sh"), FIXTURE_SH_DERIVATION),
                  1, "还留着后缀推导"))

    failures = 0
    for name, files, expect_code, expect_text in cases:
        root = tempfile.mkdtemp(prefix="release-services-")
        try:
            write_fixture(root, files)
            buffer = io.StringIO()
            with redirect_stdout(buffer):
                code = run(root)
            output = buffer.getvalue()
        finally:
            shutil.rmtree(root, ignore_errors=True)
        ok = code == expect_code and expect_text in output
        print("%s selftest: %s（退出 %d，%s）"
              % ("[OK]" if ok else "[FAIL]", name, code,
                 "命中预期" if expect_text in output else "没找到「%s」" % expect_text))
        if not ok:
            failures += 1
            print(output)

    print("[release-services] selftest %d 种，失败 %d 种" % (len(cases), failures))
    return 1 if failures else 0


def main():
    parser = argparse.ArgumentParser(add_help=True)
    parser.add_argument("--root", default=".")
    parser.add_argument("--selftest", action="store_true")
    args = parser.parse_args()
    if args.selftest:
        return selftest()
    return run(args.root)


if __name__ == "__main__":
    sys.exit(main())
