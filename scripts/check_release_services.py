#!/usr/bin/env python3
"""服务名名单（`scripts/service-names.txt`）↔ 各模块 `spring.application.name` ↔ 清单里的 Deployment。

一份服务名在这个仓里有四个出处：配置里的 `spring.application.name`（注册名）、指标与告警的
`application` 标签（去前缀后的名字）、prometheus 的 `job_name`、以及脚本入参。前三个由
`[service-names]` 守；脚本入参此前没有任何人看，都是「静默错」：

1. `release.sh --application order-servic`（少一个 `e`）不报错，打印
   `发布 order-servic（deploy=athena-order-servic…）`，建静默、写单子、上报一条
   `smoke_ok{application="order-servic"}`——面板上多一个不属于任何服务的行，真服务的值
   还停在上一轮，`AthenaSmokeFailed` 也不会因为它触发。
2. `silence.sh start order-servic` 打印「静默已生效（order-servic）」、退出 0，Alertmanager
   也照收这条 matcher——它只是永远匹配不到任何告警。发布窗口里真告警一条都没被压住，而
   值班手里握着一条看起来在生效的静默。`status order-servic` 说「没有生效中的静默」，
   与「这个服务真的没静默」长得完全一样。
3. Deployment 名靠 `${APPLICATION%-service}` 推导，对 `eureka-server` / `admin-server`
   不成立（清单里叫 `athena-eureka` / `athena-admin`），算出来是 `athena-eureka-server`，
   `kubectl rollout status` 直接 NotFound——只有加了 `--skip-rollout` 才会静默走完。

所以名单只有一份（`scripts/service-names.txt`），两个脚本都读它。判据：

1. **硬**：名单文件在，且至少一行。
2. **硬**：左列（服务名）必须能在某个模块的 `spring.application.name` 里去前缀
   （`spring-cloud-` 或 `athena-`）找到。
3. **硬**：右列（Deployment 名）必须是 `deploy/kubernetes/*.yaml` 里真有的
   `kind: Deployment` 的 `metadata.name`。
4. **硬**：反向——清单里每个 Deployment 都要被右列覆盖，否则那个服务发布不了。
5. **硬**：`release.sh` 里不能再出现后缀推导（`DEPLOY="athena-$base"`、`${APPLICATION%-service}`）。
6. **硬**：`release.sh` 与 `silence.sh` 都必须读同一条 `service-names.txt` 路径。
7. **硬**：两个脚本都不许内联自己的副本——`release.sh` 里不许再有 `名字:athena-xxx` 的表行，
   `silence.sh` 里不许出现 `athena-` 字面（它只需要服务名，不需要 Deployment 名）。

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

NAMES = os.path.join("scripts", "service-names.txt")
RELEASE = os.path.join("scripts", "release.sh")
SILENCE = os.path.join("scripts", "silence.sh")
MANIFESTS = os.path.join("deploy", "kubernetes")
ROW = re.compile(r"^([a-z][a-z0-9-]*)\s+(athena-[a-z0-9-]+)\s*$", re.M)
INLINE_TABLE = re.compile(r"^\s*[a-z][a-z0-9-]*\s*:\s*athena-[a-z0-9-]+\s*$", re.M)
DERIVATION = re.compile(r'DEPLOY="athena-\$base"|\$\{APPLICATION%-service\}')
# 行注释（`#` 在行首或前面有空白）先剥掉再扫：两个脚本的注释里都写着「这份名单是唯一的一份」
# 「原来那条 `${APPLICATION%-service}` 不成立」，不剥会把说明文字当成代码。
# `${APPLICATION#athena-}` 里的 `#` 前面没有空白，不会被当成注释。
COMMENT = re.compile(r"(^|\s)#.*$")
PREFIXES = ("spring-cloud-", "athena-")
SKIP = os.sep + "target" + os.sep


def read(path):
    with open(path, encoding="utf-8", errors="ignore") as handle:
        return handle.read()


def code_of(text):
    return "\n".join(COMMENT.sub("", line) for line in text.splitlines())


def pairs(root):
    """名单文件里的 (服务名, Deployment 名) → 文件文本（缺文件时 None）。"""
    path = os.path.join(root, NAMES)
    if not os.path.exists(path):
        return None, []
    text = read(path)
    return text, ROW.findall(code_of(text))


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
    text, rows = pairs(root)
    if text is None:
        print("[release-services] 找不到 %s" % NAMES)
        return 1
    if not rows:
        problems.append("%s 里一行都没解析出来 —— 服务名没有权威名单，"
                        "拼错的名字不会被任何一步拦住" % NAMES)
    services = configured(root)
    existing = deployments(root)

    names = [name for name, _ in rows]
    targets = [deploy for _, deploy in rows]
    for name in names:
        if name not in services:
            problems.append(
                "%s 里有 %s，但没有任何模块的 spring.application.name 去前缀后叫这个名字"
                "（配了 %d 个：%s）—— 认一个不存在的服务，等于让它一路走到上报或建一条压不住"
                "任何告警的静默" % (NAMES, name, len(services), "、".join(sorted(services))))
    for name, deploy in rows:
        if deploy not in existing:
            problems.append(
                "%s 把 %s 指向 %s，但清单里没有这个 Deployment —— "
                "rollout 与并发检查都会 NotFound" % (NAMES, name, deploy))

    for deploy in sorted(existing):
        if deploy not in targets:
            problems.append(
                "%s 是清单里的 Deployment，却没有任何服务名指向它 —— 这个服务用 release.sh 发布不了"
                % deploy)

    readers = 0
    for relative in (RELEASE, SILENCE):
        path = os.path.join(root, relative)
        if not os.path.exists(path):
            problems.append("找不到 %s（读名单的那个脚本不见了）" % relative)
            continue
        script = code_of(read(path))
        if "service-names.txt" in script and "SERVICE_NAMES_FILE" in script:
            readers += 1
        else:
            problems.append(
                "%s 没有读 %s —— 两个脚本各认一套名字时，会出现「发布认的名字静默不认」，"
                "而静默建错的后果是它一直生效却压不住任何告警" % (relative, NAMES))

    release_script = os.path.join(root, RELEASE)
    if os.path.exists(release_script):
        script = code_of(read(release_script))
        for match in DERIVATION.finditer(script):
            problems.append(
                "%s 里还留着后缀推导（%s）—— 与名单并存时哪边生效取决于代码顺序；"
                "推导对 eureka-server / admin-server 是错的" % (RELEASE, match.group(0)))
        for match in INLINE_TABLE.finditer(script):
            problems.append(
                "%s 里又内联了一份名单（%s）—— 名单只有 %s 一份，内联的副本改了也不会有人跟"
                % (RELEASE, match.group(0).strip(), NAMES))

    # 读文件 ≠ 会校验：留着 `SERVICE_NAMES_FILE=…` 却把三个入口的 `require_known_app` 删掉，
    # 上一个判据照样过，而拼错的名字又会一路建静默。计数钉住「1 处定义 + 3 个入口」。
    for relative, marker, least in ((RELEASE, "require_known_service", 4),
                                    (SILENCE, "require_known_app", 4)):
        path = os.path.join(root, relative)
        if not os.path.exists(path):
            continue
        calls = code_of(read(path)).count(marker)
        if calls < least:
            problems.append(
                "%s 里 %s 只出现 %d 次（至少 %d 次：1 处定义 + %s 的每个入口各一次）—— "
                "名单读了却不在入口上校验，等于没读"
                % (relative, marker, calls, least,
                   "--application/--services/--batch" if relative == RELEASE
                   else "start/status/stop"))

    silence_script = os.path.join(root, SILENCE)
    if os.path.exists(silence_script):
        script = code_of(read(silence_script))
        if "athena-" in script:
            problems.append(
                "%s 里出现 Deployment 名（athena-…）—— 静默只需要服务名，写了 Deployment 名等于"
                "在脚本里又存了一份事实，而它与 %s 没法对账" % (SILENCE, NAMES))

    print("[release-services] 服务名 %d 个、清单 Deployment %d 个、配置里的服务名 %d 个、"
          "读名单的脚本 %d 个、报出 %d 条"
          % (len(names), len(existing), len(services), readers, len(problems)))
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

FIXTURE_NAMES_OK = """\
# 服务名 → Deployment 名
order-service   athena-order
eureka-server   athena-eureka
"""

FIXTURE_NAMES_UNKNOWN = """\
order-servic     athena-order
eureka-server    athena-eureka
"""

FIXTURE_NAMES_BAD_DEPLOY = """\
order-service   athena-order-servic
eureka-server   athena-eureka
"""

FIXTURE_NAMES_MISSING_DEPLOY = """\
order-service   athena-order
"""

FIXTURE_SH_OK = """\
#!/usr/bin/env bash
ROOT_DIR="$(cd "$(dirname "$0")/.." && pwd)"
SERVICE_NAMES_FILE="${SERVICE_NAMES_FILE:-$ROOT_DIR/scripts/service-names.txt}"
KNOWN_SERVICES=()
require_known_service() { echo x; }
run_release() { require_known_service "$1" "--application"; }
run_rollback() { require_known_service "$1" "--application"; }
parse_service_list() { require_known_service "$1" "--services"; }
"""

FIXTURE_SH_DERIVATION = """\
SERVICE_NAMES_FILE="${SERVICE_NAMES_FILE:-$ROOT_DIR/scripts/service-names.txt}"
KNOWN_SERVICES=()
if [ -z "${DEPLOY}" ]; then
  base="${APPLICATION#athena-}"
  base="${base%-service}"
  DEPLOY="athena-$base"
fi
"""

FIXTURE_SH_INLINE = """\
SERVICE_NAMES_FILE="${SERVICE_NAMES_FILE:-$ROOT_DIR/scripts/service-names.txt}"
KNOWN_SERVICES=(
  order-service:athena-order
  eureka-server:athena-eureka
)
"""

FIXTURE_SILENCE_OK = """\
SERVICE_NAMES_FILE="${SERVICE_NAMES_FILE:-$(cd "$(dirname "$0")" && pwd)/service-names.txt}"
require_known_app() { echo x; }
cmd_start() { require_known_app "$1"; }
cmd_status() { require_known_app "$1"; }
cmd_stop() { require_known_app "$1"; }
"""

FIXTURE_SILENCE_NOFILE = """\
ALERTMANAGER_URL="${ALERTMANAGER_URL:-http://127.0.0.1:9093}"
echo ok
"""

FIXTURE_SILENCE_ATHENA = """\
SERVICE_NAMES_FILE="${SERVICE_NAMES_FILE:-$(cd "$(dirname "$0")" && pwd)/service-names.txt}"
DEPLOY="athena-order"
"""

FIXTURE_SILENCE_NOCALL = """\
SERVICE_NAMES_FILE="${SERVICE_NAMES_FILE:-$(cd "$(dirname "$0")" && pwd)/service-names.txt}"
require_known_app() { echo x; }
start_order() { :; }
status_order() { :; }
stop_order() { :; }
"""


def write_fixture(root, files):
    for relative, content in files.items():
        path = os.path.join(root, relative)
        os.makedirs(os.path.dirname(path), exist_ok=True)
        with open(path, "w", encoding="utf-8") as handle:
            handle.write(content)


def selftest():
    base = {
        NAMES: FIXTURE_NAMES_OK,
        RELEASE: FIXTURE_SH_OK,
        SILENCE: FIXTURE_SILENCE_OK,
        os.path.join("deploy", "kubernetes", "40.yaml"): FIXTURE_MANIFEST,
        os.path.join("svc", "order", "src", "main", "resources", "application.yml"): FIXTURE_APP_ORDER,
        os.path.join("svc", "eureka", "src", "main", "resources", "application.yml"): FIXTURE_APP_EUREKA,
    }

    def variant(**changes):
        files = dict(base)
        for key, value in changes.items():
            path = {
                "names": NAMES,
                "release": RELEASE,
                "silence": SILENCE,
            }[key]
            if value is None:
                files.pop(path, None)
            else:
                files[path] = value
        return files

    cases = [
        ("名单与两侧一致", base, 0, "报出 0 条"),
        ("名单文件不见了", variant(names=None), 1, "找不到 scripts/service-names.txt"),
        ("服务名拼错（配置里没有）", variant(names=FIXTURE_NAMES_UNKNOWN), 1, "去前缀后叫这个名字"),
        ("Deployment 名写错", variant(names=FIXTURE_NAMES_BAD_DEPLOY), 1, "清单里没有这个 Deployment"),
        ("清单里有个 Deployment 没人指向", variant(names=FIXTURE_NAMES_MISSING_DEPLOY),
         1, "没有任何服务名指向它"),
        ("又加回后缀推导", variant(release=FIXTURE_SH_DERIVATION), 1, "还留着后缀推导"),
        ("release.sh 又内联一份名单", variant(release=FIXTURE_SH_INLINE), 1, "又内联了一份名单"),
        ("silence.sh 不读名单", variant(silence=FIXTURE_SILENCE_NOFILE), 1, "没有读 scripts/service-names.txt"),
        ("silence.sh 里写 Deployment 名", variant(silence=FIXTURE_SILENCE_ATHENA), 1, "里出现 Deployment 名"),
        ("silence.sh 读了名单却不校验", variant(silence=FIXTURE_SILENCE_NOCALL), 1,
         "require_known_app 只出现"),
    ]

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
