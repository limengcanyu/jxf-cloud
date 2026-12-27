#!/usr/bin/env python3
"""镜像里说「非 root 运行」，清单里也得有人强制这件事。

根 `Dockerfile` 做得是对的：建 `app` 用户（`--uid 10001`）、把 `/app` 与 `/app/logs` chown 给它、
`USER app`。所以容器起来时确实不是 root。

但**清单对此一无所知**。9 个 Deployment 的容器定义里没有一个 `securityContext`：

- `runAsNonRoot: true` 是唯一能让 **kubelet 在启动前**核对「这个镜像的 USER 真的是非 root」的开关。
  没有它，镜像哪天被人改成 `USER root`（或者某个服务换成一个基础镜像），Pod 照样起、照样全绿，
  只是它忽然开始以 root 跑——而「以 root 跑」这件事在运行期没有任何报错；
- `allowPrivilegeEscalation` 默认是 `true`：进程可以通过 setuid 提权，JVM 用不到这个能力；
- `capabilities` 默认保留一组：容器只需要监听端口和读文件，不需要任何 capability；
- `seccompProfile` 默认是 `Unconfined`：系统调用不做过滤。

这是「同一件事两处各写一遍」的又一例，而且比前面几件更隐蔽：Dockerfile 里的注释写着
「非 root 运行」，读起来像是一条已经在守的规矩——实际守它的只有那句 `USER app`，
而清单这边完全没有第二道关。

判据：

1. 每个 Deployment / Job 的每个容器必须有 `securityContext`；
2. `allowPrivilegeEscalation` 必须显式为 `false`（写了别的值、或者不写，都算没表态）；
3. `capabilities.drop` 必须包含 `ALL`——不用逐条列举，白名单从空集开始；
4. `athena/` 开头的镜像（本仓库 `Dockerfile` 构建的）必须 `runAsNonRoot: true`，且
   `runAsUser` 必须等于 Dockerfile 里 `useradd --uid` 的号码——两处各写一遍的 UID，
   Dockerfile 改了 UID 而清单没改，容器会以「一个不拥有 /app 的用户」起，运行期才炸；
5. `Dockerfile` 自己必须 `USER` 一个非 root 用户（缺 `USER` 或 `USER root` 都算）；
6. 外部镜像（如 `mysql:8.4`）允许不带 `runAsNonRoot`，但必须在
   `deploy/kubernetes/security-waivers.txt` 里写明理由；清单双向校验——登记的要存在、
   后来加了 `runAsNonRoot` 就报「豁免过期」。

`seccompProfile: RuntimeDefault` 一并要求：它不需要额外能力，默认就不该是 Unconfined。

用法：
    python3 scripts/check_k8s_security.py --root .
    python3 scripts/check_k8s_security.py --root . --selftest
"""

import argparse
import glob
import os
import re
import sys

import yaml

WAIVER = os.path.join("deploy", "kubernetes", "security-waivers.txt")
MANIFEST = os.path.join("deploy", "kubernetes", "*.yaml")
DOCKERFILE = "Dockerfile"
LOCAL_PREFIX = "athena/"
UID = re.compile(r"--uid\s+(\d+)")
USER = re.compile(r"^USER\s+(\S+)\s*$", re.MULTILINE)


def read_waivers(root):
    """返回 ({容器/workload 名: 理由}, [格式错误])。"""
    entries = {}
    problems = []
    path = os.path.join(root, WAIVER)
    if not os.path.exists(path):
        return entries, problems
    with open(path, encoding="utf-8", errors="replace") as handle:
        for number, raw in enumerate(handle, 1):
            text = raw.strip()
            if not text or text.startswith("#"):
                continue
            parts = text.split(None, 1)
            name = parts[0]
            if len(parts) < 2 or not parts[1].strip():
                problems.append("{}:{}: `{}` 没写理由——只写名字等于没表态".format(WAIVER, number, name))
                continue
            if name in entries:
                problems.append("{}:{}: `{}` 重复登记".format(WAIVER, number, name))
                continue
            entries[name] = parts[1].strip()
    return entries, problems


def dockerfile_uid(root):
    """返回 (uid 或 None, USER 指令或 None, errors)。"""
    errors = []
    path = os.path.join(root, DOCKERFILE)
    if not os.path.exists(path):
        return None, None, ["{}: 不存在——本地镜像的 UID 无从对账".format(DOCKERFILE)]
    with open(path, encoding="utf-8", errors="replace") as handle:
        text = handle.read()
    users = USER.findall(text)
    if not users:
        errors.append("{}: 没有 `USER` 指令——镜像会以 root 跑".format(DOCKERFILE))
    elif users[-1].lower() in ("root", "0"):
        errors.append("{}: `USER {}` 还是 root".format(DOCKERFILE, users[-1]))
    match = UID.search(text)
    if not match:
        errors.append("{}: 没有 `useradd --uid` —— runAsUser 无从对账".format(DOCKERFILE))
        return None, (users[-1] if users else None), errors
    return int(match.group(1)), (users[-1] if users else None), errors


def workloads(root):
    """返回 [(文件, kind, workload 名, 容器名, image, securityContext 或 {})]。"""
    found = []
    for path in sorted(glob.glob(os.path.join(root, MANIFEST))):
        rel = os.path.relpath(path, root)
        with open(path, encoding="utf-8", errors="replace") as handle:
            for doc in yaml.safe_load_all(handle):
                if not doc or doc.get("kind") not in ("Deployment", "Job"):
                    continue
                spec = (doc.get("spec") or {}).get("template", {}).get("spec", {}) or {}
                for container in spec.get("containers") or []:
                    found.append((rel, doc["kind"], doc["metadata"]["name"],
                                  container.get("name", "?"), container.get("image", ""),
                                  container.get("securityContext") or {}))
    return found


def check(root):
    errors = []
    uid, user, docker_errors = dockerfile_uid(root)
    errors.extend(docker_errors)

    waivers, problems = read_waivers(root)
    errors.extend(problems)

    items = workloads(root)
    if not items:
        errors.append("{}: 没读到任何 Deployment / Job 容器——判据会全部空转".format(MANIFEST))
        return 0, 0, 0, 0, errors

    checked = 0
    for rel, kind, name, container, image, ctx in items:
        checked += 1
        where = "{}: {} {}/{}".format(rel, kind, name, container)
        if not ctx:
            errors.append("{}: 没有 securityContext——runAsNonRoot / 提权 / capability 一条都没表态"
                          .format(where))
            continue
        if ctx.get("allowPrivilegeEscalation") is not False:
            errors.append("{}: allowPrivilegeEscalation 不是 `false`（现在是 {!r}）——进程可以 setuid 提权"
                          .format(where, ctx.get("allowPrivilegeEscalation")))
        drop = ((ctx.get("capabilities") or {}).get("drop")) or []
        if not any(str(item).upper() == "ALL" for item in drop):
            errors.append("{}: capabilities.drop 不含 `ALL`（现在是 {!r}）——白名单要从空集开始"
                          .format(where, drop))
        if (ctx.get("seccompProfile") or {}).get("type") != "RuntimeDefault":
            errors.append("{}: seccompProfile 不是 `RuntimeDefault`（现在是 {!r}）——默认会是 Unconfined"
                          .format(where, ctx.get("seccompProfile")))

        if image.startswith(LOCAL_PREFIX):
            if ctx.get("runAsNonRoot") is not True:
                errors.append("{}: 本地镜像没有 `runAsNonRoot: true`——kubelet 不会核对镜像的 USER"
                              .format(where))
            if uid is not None and ctx.get("runAsUser") != uid:
                errors.append("{}: runAsUser 是 {!r}，而 {} 里 `useradd --uid` 是 {}——两处各写一遍的 UID 对不上"
                              .format(where, ctx.get("runAsUser"), DOCKERFILE, uid))
        else:
            if ctx.get("runAsNonRoot") is True:
                continue
            if name in waivers:
                continue
            errors.append("{}: 外部镜像 `{}` 没写 `runAsNonRoot`，也没登记在 {}——它默认以 root 跑"
                          .format(where, image, WAIVER))

    # 豁免双向：登记的要存在、要真的还缺 runAsNonRoot
    names = {item[2] for item in items}
    for name in sorted(set(waivers) - names):
        errors.append("{}: 登记了 `{}`，但清单里没有这个 workload".format(WAIVER, name))
    for rel, kind, name, container, image, ctx in items:
        if name in waivers and ctx.get("runAsNonRoot") is True:
            errors.append("{}: `{}` 已经写了 `runAsNonRoot: true`，登记过期——删掉这一行"
                          .format(WAIVER, name))
    return checked, len(waivers), len({item[2] for item in items}), uid or 0, errors


DOCKER_OK = """FROM eclipse-temurin:25-jre
RUN groupadd --gid 10001 app && useradd --uid 10001 --gid app app
USER app
"""


def manifest(name, image, ctx, kind="Deployment"):
    body = "apiVersion: apps/v1\nkind: {}\nmetadata:\n  name: {}\nspec:\n  template:\n    spec:\n      containers:\n        - name: app\n".format(kind, name)
    body += "          image: {}\n".format(image)
    if ctx is None:
        return body
    body += "          securityContext:\n"
    for key, value in ctx.items():
        if isinstance(value, dict):
            body += "            {}:\n".format(key)
            for inner, inner_value in value.items():
                if isinstance(inner_value, list):
                    body += "              {}:\n".format(inner)
                    for item in inner_value:
                        body += "                - {}\n".format(item)
                else:
                    body += "              {}: {}\n".format(inner, inner_value)
        else:
            body += "            {}: {}\n".format(key, str(value).lower() if isinstance(value, bool) else value)
    return body


GOOD_CTX = {
    "runAsNonRoot": True,
    "runAsUser": 10001,
    "allowPrivilegeEscalation": False,
    "capabilities": {"drop": ["ALL"]},
    "seccompProfile": {"type": "RuntimeDefault"},
}


def selftest():
    import tempfile

    def run(files):
        with tempfile.TemporaryDirectory() as tmp:
            for name, text in files.items():
                path = os.path.join(tmp, name)
                parent = os.path.dirname(path)
                if parent:
                    os.makedirs(parent, exist_ok=True)
                with open(path, "w", encoding="utf-8") as handle:
                    handle.write(text)
            return check(tmp)[4]

    base = {
        DOCKERFILE: DOCKER_OK,
        "deploy/kubernetes/20-eureka.yaml": manifest("athena-eureka", "athena/athena-eureka:1.0.0", GOOD_CTX),
        "deploy/kubernetes/45-job.yaml": manifest(
            "athena-job", "mysql:8.4",
            {"runAsUser": 999, "allowPrivilegeEscalation": False,
             "capabilities": {"drop": ["ALL"]}, "seccompProfile": {"type": "RuntimeDefault"}},
            kind="Job"),
        WAIVER: "# 外部镜像\nathena-job mysql 官方镜像，用于只读校验\n",
    }

    def variant(name, text):
        files = dict(base)
        files[name] = text
        return files

    def ctx_variant(update):
        ctx = dict(GOOD_CTX)
        ctx.update(update)
        files = dict(base)
        files["deploy/kubernetes/20-eureka.yaml"] = manifest("athena-eureka", "athena/athena-eureka:1.0.0", ctx)
        return files

    cases = [
        ("一致", base, False),
        ("缺 securityContext", variant("deploy/kubernetes/20-eureka.yaml",
                                        "apiVersion: apps/v1\nkind: Deployment\nmetadata:\n  name: athena-eureka\n"
                                        "spec:\n  template:\n    spec:\n      containers:\n"
                                        "        - name: app\n          image: athena/athena-eureka:1.0.0\n"), True),
        ("缺 runAsNonRoot", ctx_variant({"runAsNonRoot": None}), True),
        ("UID 与 Dockerfile 不一致", ctx_variant({"runAsUser": 1000}), True),
        ("允许提权", ctx_variant({"allowPrivilegeEscalation": True}), True),
        ("capabilities 没 drop ALL", ctx_variant({"capabilities": {"drop": ["NET_RAW"]}}), True),
        ("seccomp 不是 RuntimeDefault", ctx_variant({"seccompProfile": {"type": "Unconfined"}}), True),
        ("Dockerfile 缺 USER", variant(DOCKERFILE, DOCKER_OK.replace("USER app\n", "")), True),
        ("Dockerfile 是 root", variant(DOCKERFILE, DOCKER_OK.replace("USER app", "USER root")), True),
        ("Dockerfile 改 UID 而清单没改", variant(DOCKERFILE, DOCKER_OK.replace("--uid 10001", "--uid 10002")), True),
        ("外部镜像没 runAsNonRoot 又没登记", {k: v for k, v in base.items() if k != WAIVER}, True),
        ("外部镜像登记后放行", base, False),
        ("豁免过期", dict(base, **{WAIVER: "# 外部镜像\nathena-eureka 已加\n"}), True),
        ("登记了不存在的 workload", variant(WAIVER, "# 外部镜像\nathena-job mysql\nathena-ghost 没有这个\n"), True),
        ("一个容器都没有", {DOCKERFILE: DOCKER_OK, WAIVER: ""}, True),
    ]
    failed = 0
    for name, files, should_fail in cases:
        errors = run(files)
        if should_fail and not errors:
            print("[k8s-security] FAILED 自测：{} 应该报错却放过了".format(name))
            failed += 1
        if not should_fail and errors:
            print("[k8s-security] FAILED 自测：{} 不该报错却报了 {}".format(name, errors))
            failed += 1
    if failed:
        print("[k8s-security] 自测 {} 种里失败 {} 种".format(len(cases), failed))
        return 1
    print("[k8s-security] 自测 OK（{} 种都判对：{}）"
          .format(len(cases), "、".join(case[0] for case in cases)))
    return 0


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--root", default=".")
    parser.add_argument("--selftest", action="store_true")
    args = parser.parse_args()

    if args.selftest:
        return selftest()

    checked, waivers, names, uid, errors = check(args.root)
    print("[k8s-security] {} 个容器、{} 个 workload，Dockerfile UID {}，豁免 {} 条"
          .format(checked, names, uid, waivers))
    if errors:
        for item in errors:
            print("[k8s-security] FAILED " + item)
        return 1
    print("[k8s-security] OK")
    return 0


if __name__ == "__main__":
    sys.exit(main())
