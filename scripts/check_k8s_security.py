#!/usr/bin/env python3
"""镜像里说「非 root 运行」「日志写 /app/logs」，清单里也得有人逐条强制。

根 `Dockerfile` 做得是对的：建 `app` 用户（`--uid 10001`）、把 `/app` 与 `/app/logs` chown 给它、
`USER app`；五个服务的 `application.yml` 也写着 `logging.file.name: ${LOG_PATH:./logs}/xxx.log`。
这些配置在本地跑得很好，因为本机没人把根文件系统设成只读。

但**清单从一开始对它们一无所知**。9 个 Deployment 的 9 个容器、1 个 Job 的 1 个容器，
定义里一个 `securityContext` 都没有：

- `runAsNonRoot: true` 是唯一能让 **kubelet 在启动前**核对「这个镜像的 USER 真的是非 root」的开关。
  没有它，镜像哪天被人改成 `USER root`，Pod 照样起、照样全绿，只是它忽然开始以 root 跑；
- `allowPrivilegeEscalation` 默认 `true`、`capabilities` 默认保留一组、`seccompProfile` 默认
  `Unconfined`——三项都不是最紧的那档；
- 根文件系统默认可写：进程能往镜像里任何地方落文件，镜像的完整性在运行期没有保证。

这是「同一件事两处各写一遍」的又一例，而且比前面几件更隐蔽：Dockerfile 里那句「非 root 运行」
读起来像是一条已经在守的规矩——实际守它的只有 `USER app` 一行，清单这边完全没有第二道关。

判据：

1. 每个 Deployment / Job 的每个容器必须有 `securityContext`；
2. `allowPrivilegeEscalation` 必须显式为 `false`；
3. `capabilities.drop` 必须包含 `ALL`；
4. `seccompProfile.type` 必须是 `RuntimeDefault`；
5. `athena/` 开头的镜像（本仓库 `Dockerfile` 构建的）必须 `runAsNonRoot: true`，且
   `runAsUser` 必须等于 Dockerfile 里 `useradd --uid` 的号码；
6. `Dockerfile` 自己必须 `USER` 一个非 root 用户；外部镜像的 `runAsNonRoot` 允许豁免，
   但要在 `deploy/kubernetes/security-waivers.txt` 里写明理由，清单双向校验；
7. `readOnlyRootFilesystem` 必须是 `true`——根文件系统只读；
8. 每个容器必须有挂到 `/tmp` 的 `emptyDir`——根文件系统只读之后，JVM 的 `java.io.tmpdir`
   没有地方落文件；
9. 配置里写日志文件的服务（`logging.file.name: ${LOG_PATH…}`）必须有挂到 `LOG_PATH` 那个
   目录的 `emptyDir`，且 pod 级 `securityContext.fsGroup` 必须等于 Dockerfile 的 UID——
   kubelet 用 fsGroup 给 emptyDir 定属组，镜像里 `/app` 属于 `10001:10001`，卷不归它
   就写不进日志。`LOG_PATH` 的值从清单的 ConfigMap 取（现在是 `/app/logs`）；
10. namespace 必须打 `pod-security.kubernetes.io/enforce: restricted`（`audit` / `warn`
    写了就必须同值）——标签是「有人真的在拦」的凭证，没有它上面九条都只是自我约束；
11. 每个容器必须有 `runAsGroup`、非 0，且等于该容器的 `runAsUser`——restricted 档位
    要求进程的组也不是 root，留空会落到镜像的默认组；
12. 卷类型必须在 restricted 白名单里（`configMap` / `secret` / `emptyDir` /
    `persistentVolumeClaim` / `projected` / `downwardAPI` / `ephemeral` / `csi`）；
13. 不许 `privileged`、不许 `hostNetwork` / `hostPID` / `hostIPC`、不许 `hostPath` 卷。

判据 5 与 9 是本文件最「两处一份事实」的两条：`10001` 与 `/app/logs` 都各写在两个地方。
判据 10-13 是 restricted 档位本身的要求——本地没有集群，`kubectl apply --dry-run=server`
跑不起来，这四条就是那份「集群会做的事」在仓库里的替身。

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
MODULE_ROOTS = ("services", "monitor", "platform")
UID = re.compile(r"--uid\s+(\d+)")
USER = re.compile(r"^USER\s+(\S+)\s*$", re.MULTILINE)
LOG_FILE = re.compile(r"\bfile:\s*\n\s+name:\s*[\"']?\$\{LOG_PATH")
PSA_PREFIX = "pod-security.kubernetes.io/"
VOLUME_KINDS = ("configMap", "secret", "emptyDir", "persistentVolumeClaim",
                "projected", "downwardAPI", "ephemeral", "csi")


def read_waivers(root):
    """返回 ({workload 名: 理由}, [格式错误])。"""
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


def documents(path):
    with open(path, encoding="utf-8", errors="replace") as handle:
        for doc in yaml.safe_load_all(handle):
            if doc and doc.get("kind") in ("Deployment", "Job"):
                yield doc


def workloads(root):
    """返回 [(文件, kind, workload 名, 容器名, image, securityContext 或 {})]。"""
    found = []
    for path in sorted(glob.glob(os.path.join(root, MANIFEST))):
        rel = os.path.relpath(path, root)
        for doc in documents(path):
            spec = (doc.get("spec") or {}).get("template", {}).get("spec", {}) or {}
            for container in spec.get("containers") or []:
                found.append((rel, doc["kind"], doc["metadata"]["name"],
                              container.get("name", "?"), container.get("image", ""),
                              container.get("securityContext") or {}))
    return found


def pod_facts(root):
    """返回 {(workload 名, 容器名): (volumes, mounts, pod securityContext, pod spec)}。"""
    facts = {}
    for path in sorted(glob.glob(os.path.join(root, MANIFEST))):
        for doc in documents(path):
            spec = (doc.get("spec") or {}).get("template", {}).get("spec", {}) or {}
            volumes = {item.get("name"): item for item in spec.get("volumes") or []}
            pod_ctx = spec.get("securityContext") or {}
            for container in spec.get("containers") or []:
                mounts = {item.get("name"): item.get("mountPath")
                          for item in container.get("volumeMounts") or []}
                facts[(doc["metadata"]["name"], container.get("name", "?"))] = (
                    volumes, mounts, pod_ctx, spec)
    return facts


def namespace_labels(root):
    """所有 Namespace 对象的 labels 合起来。"""
    labels = {}
    for path in sorted(glob.glob(os.path.join(root, MANIFEST))):
        with open(path, encoding="utf-8", errors="replace") as handle:
            for doc in yaml.safe_load_all(handle):
                if doc and doc.get("kind") == "Namespace":
                    labels.update((doc.get("metadata") or {}).get("labels") or {})
    return labels


def config_data(root):
    """清单里所有 ConfigMap 的 data 合起来（同名 key 取第一个）。"""
    data = {}
    for path in sorted(glob.glob(os.path.join(root, MANIFEST))):
        for doc in yaml.safe_load_all(open(path, encoding="utf-8", errors="replace")):
            if doc and doc.get("kind") == "ConfigMap":
                for key, value in (doc.get("data") or {}).items():
                    data.setdefault(key, str(value))
    return data


def module_dir(root_dir, module):
    for top in MODULE_ROOTS:
        path = os.path.join(root_dir, top, module)
        if os.path.isdir(path):
            return path
    return None


def writes_log_file(directory):
    path = os.path.join(directory, "src", "main", "resources", "application.yml")
    if not os.path.exists(path):
        return False
    with open(path, encoding="utf-8", errors="replace") as handle:
        return bool(LOG_FILE.search(handle.read()))


def check(root):
    errors = []
    uid, user, docker_errors = dockerfile_uid(root)
    errors.extend(docker_errors)

    waivers, problems = read_waivers(root)
    errors.extend(problems)

    items = workloads(root)
    if not items:
        errors.append("{}: 没读到任何 Deployment / Job 容器——判据会全部空转".format(MANIFEST))
        return 0, 0, 0, 0, 0, errors

    facts = pod_facts(root)
    log_path = config_data(root).get("LOG_PATH", "/app/logs")

    # 判据 10：namespace 的档位标签
    labels = namespace_labels(root)
    enforce = labels.get(PSA_PREFIX + "enforce")
    if enforce != "restricted":
        errors.append("{}: namespace 的 `{}enforce` 是 {!r}——没有它，上面九条只是自我约束，"
                      "集群不会在 apply 时拦下任何不合规的 Pod"
                      .format("deploy/kubernetes/00-namespace.yaml", PSA_PREFIX, enforce))
    for level in ("audit", "warn"):
        value = labels.get(PSA_PREFIX + level)
        if value is not None and value != "restricted":
            errors.append("{}: namespace 的 `{}{}` 是 {!r}，与 enforce 不一致——只看一档时会误判"
                          .format("deploy/kubernetes/00-namespace.yaml", PSA_PREFIX, level, value))

    checked = 0
    readonly = 0
    seen_pods = set()
    for rel, kind, name, container, image, ctx in items:
        checked += 1
        where = "{}: {} {}/{}".format(rel, kind, name, container)
        volumes, mounts, pod_ctx, pod_spec = facts.get((name, container), ({}, {}, {}, {}))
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

        # 判据 7：根文件系统只读
        if ctx.get("readOnlyRootFilesystem") is not True:
            errors.append("{}: readOnlyRootFilesystem 不是 `true`（现在是 {!r}）——运行期能往镜像里落文件"
                          .format(where, ctx.get("readOnlyRootFilesystem")))
        else:
            readonly += 1

        # 判据 8：/tmp 必须是 emptyDir（只读根之后 JVM 的 java.io.tmpdir 没地方写）
        tmp_volume = next((vol for vol, path in mounts.items() if path == "/tmp"), None)
        if tmp_volume is None:
            errors.append("{}: 没有挂到 `/tmp` 的卷——根文件系统只读时 JVM 的临时目录没有地方写"
                          .format(where))
        elif "emptyDir" not in (volumes.get(tmp_volume) or {}):
            errors.append("{}: 挂到 `/tmp` 的卷 `{}` 不是 `emptyDir`".format(where, tmp_volume))

        # 判据 11：runAsGroup 非 0 且与 runAsUser 一致
        group = ctx.get("runAsGroup")
        run_as = ctx.get("runAsUser")
        if group is None:
            errors.append("{}: 没有 `runAsGroup`——restricted 档位下组留空会落到镜像的默认组"
                          .format(where))
        elif group == 0:
            errors.append("{}: `runAsGroup` 是 0——进程的主组还是 root".format(where))
        elif run_as is not None and group != run_as:
            errors.append("{}: `runAsGroup` 是 {!r}，与 `runAsUser` {!r} 不一致——两处各写一遍的组号"
                          .format(where, group, run_as))

        # 判据 13：privileged
        if ctx.get("privileged") is True:
            errors.append("{}: `privileged: true`——restricted 档位直接拒".format(where))

        # 判据 12 / 13：pod 级只查一次（同一 pod 的多个容器不重复报）
        if name not in seen_pods:
            seen_pods.add(name)
            for flag in ("hostNetwork", "hostPID", "hostIPC"):
                if pod_spec.get(flag):
                    errors.append("{}: pod 级 `{}: true`——restricted 档位直接拒".format(rel + ": " + name, flag))
            for volume in volumes.values():
                kinds = [key for key in volume if key != "name"]
                if len(kinds) != 1:
                    errors.append("{}: 卷 `{}` 的类型说不清（{!r}）".format(rel + ": " + name,
                                                                     volume.get("name"), kinds))
                elif kinds[0] not in VOLUME_KINDS:
                    errors.append("{}: 卷 `{}` 是 `{}` 类型——restricted 档位的白名单里没有它"
                                  .format(rel + ": " + name, volume.get("name"), kinds[0]))

        if image.startswith(LOCAL_PREFIX):
            if ctx.get("runAsNonRoot") is not True:
                errors.append("{}: 本地镜像没有 `runAsNonRoot: true`——kubelet 不会核对镜像的 USER"
                              .format(where))
            if uid is not None and run_as != uid:
                errors.append("{}: runAsUser 是 {!r}，而 {} 里 `useradd --uid` 是 {}——两处各写一遍的 UID 对不上"
                              .format(where, run_as, DOCKERFILE, uid))
            # 判据 9：写日志文件的服务，日志目录必须是归 10001 的 emptyDir
            module = image[len(LOCAL_PREFIX):].rsplit(":", 1)[0]
            directory = module_dir(root, module)
            if directory and writes_log_file(directory):
                log_volume = next((vol for vol, path in mounts.items() if path == log_path), None)
                if log_volume is None:
                    errors.append("{}: `{}` 的配置写日志到 `{}`，但容器没挂这个目录——只读根下写不进去"
                                  .format(where, module, log_path))
                elif "emptyDir" not in (volumes.get(log_volume) or {}):
                    errors.append("{}: 挂到 `{}` 的卷 `{}` 不是 `emptyDir`".format(where, log_path, log_volume))
                elif uid is not None and pod_ctx.get("fsGroup") != uid:
                    errors.append("{}: 日志目录挂着 emptyDir，但 pod 的 `fsGroup` 是 {!r}（应为 {}）"
                                  "——emptyDir 的属组由 fsGroup 定，不归 app 就写不进日志"
                                  .format(where, pod_ctx.get("fsGroup"), uid))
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
    return checked, len(waivers), len(names), uid or 0, readonly, errors


DOCKER_OK = """FROM eclipse-temurin:25-jre
RUN groupadd --gid 10001 app && useradd --uid 10001 --gid app app
USER app
"""

SERVICE_WITH_LOG = """logging:
  level:
    root: INFO
  file:
    name: "${LOG_PATH:./logs}/x.log"
"""

SERVICE_WITHOUT_LOG = """logging:
  level:
    root: INFO
"""

CONFIGMAP = """apiVersion: v1
kind: ConfigMap
metadata:
  name: athena-env
data:
  LOG_PATH: /app/logs
"""

NAMESPACE = """apiVersion: v1
kind: Namespace
metadata:
  name: athena
  labels:
    pod-security.kubernetes.io/enforce: restricted
    pod-security.kubernetes.io/audit: restricted
    pod-security.kubernetes.io/warn: restricted
"""

GOOD_CTX = {
    "runAsNonRoot": True,
    "runAsUser": 10001,
    "runAsGroup": 10001,
    "allowPrivilegeEscalation": False,
    "capabilities": {"drop": ["ALL"]},
    "seccompProfile": {"type": "RuntimeDefault"},
    "readOnlyRootFilesystem": True,
}

JOB_CTX = {
    "runAsNonRoot": True,
    "runAsUser": 999,
    "runAsGroup": 999,
    "allowPrivilegeEscalation": False,
    "capabilities": {"drop": ["ALL"]},
    "seccompProfile": {"type": "RuntimeDefault"},
    "readOnlyRootFilesystem": True,
}


def workload_yaml(name, image, ctx, *, mounts=None, volumes=None, fs_group=None,
                  kind="Deployment", pod_extra=None):
    """手写清单：不引 YAML 库，避免「生成器自己写错」这一层（缩进与真实清单同形）。"""
    lines = ["apiVersion: apps/v1", "kind: " + kind, "metadata:", "  name: " + name,
             "spec:", "  template:", "    spec:"]
    if pod_extra:
        lines += ["      " + item for item in pod_extra]
    if fs_group is not None:
        lines += ["      securityContext:", "        fsGroup: " + str(fs_group)]
    if volumes is None:
        volumes = [("tmp", "emptyDir", None), ("logs", "emptyDir", None)]
    if volumes:
        lines.append("      volumes:")
        for vol_name, vol_kind, extra in volumes:
            lines.append("        - name: " + vol_name)
            if extra:
                lines.append("          " + vol_kind + ":")
                lines += ["            " + item for item in extra]
            else:
                lines.append("          " + vol_kind + ": {}")
    lines += ["      containers:", "        - name: app", "          image: " + image]
    if mounts is None:
        mounts = [("tmp", "/tmp"), ("logs", "/app/logs")]
    if mounts:
        lines.append("          volumeMounts:")
        for vol_name, path in mounts:
            lines += ["            - name: " + vol_name, "              mountPath: " + path]
    if ctx is not None:
        lines.append("          securityContext:")
        for key, value in ctx.items():
            if isinstance(value, dict):
                lines.append("            {}:".format(key))
                for inner, inner_value in value.items():
                    if isinstance(inner_value, list):
                        lines.append("              {}:".format(inner))
                        for item in inner_value:
                            lines.append("                - {}".format(item))
                    else:
                        lines.append("              {}: {}".format(inner, inner_value))
            else:
                shown = str(value).lower() if isinstance(value, bool) else value
                lines.append("            {}: {}".format(key, shown))
    return "\n".join(lines) + "\n"


SERVICE = "deploy/kubernetes/20-svc.yaml"
JOB = "deploy/kubernetes/45-job.yaml"


def base_files():
    return {
        DOCKERFILE: DOCKER_OK,
        "deploy/kubernetes/00-namespace.yaml": NAMESPACE,
        "deploy/kubernetes/10-config.yaml": CONFIGMAP,
        SERVICE: workload_yaml("athena-x", "athena/athena-x:1.0.0", GOOD_CTX, fs_group=10001),
        JOB: workload_yaml("athena-job", "mysql:8.4", JOB_CTX,
                           mounts=[("tmp", "/tmp")], volumes=[("tmp", "emptyDir", None)],
                           kind="Job"),
        "services/athena-x/src/main/resources/application.yml": SERVICE_WITH_LOG,
        WAIVER: "# 外部镜像\n",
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
            return check(tmp)[5]

    base = base_files()

    def variant(name, text):
        files = dict(base)
        files[name] = text
        return files

    def ctx_variant(update, name="athena-x"):
        ctx = dict(GOOD_CTX)
        ctx.update(update)
        return dict(base, **{SERVICE: workload_yaml(
            name, "athena/athena-x:1.0.0", ctx, fs_group=10001)})

    def service(files, **kwargs):
        return dict(files, **{SERVICE: workload_yaml("athena-x", "athena/athena-x:1.0.0", **kwargs)})

    no_run_non_root = {k: v for k, v in JOB_CTX.items() if k != "runAsNonRoot"}
    cases = [
        ("一致", base, False),
        ("缺 securityContext", variant(SERVICE,
                                        "apiVersion: apps/v1\nkind: Deployment\nmetadata:\n  name: athena-x\n"
                                        "spec:\n  template:\n    spec:\n      volumes:\n"
                                        "        - name: tmp\n          emptyDir: {}\n"
                                        "        - name: logs\n          emptyDir: {}\n"
                                        "      containers:\n        - name: app\n"
                                        "          image: athena/athena-x:1.0.0\n"), True),
        ("缺 runAsNonRoot", ctx_variant({"runAsNonRoot": None}), True),
        ("UID 与 Dockerfile 不一致", ctx_variant({"runAsUser": 1000, "runAsGroup": 1000}), True),
        ("允许提权", ctx_variant({"allowPrivilegeEscalation": True}), True),
        ("capabilities 没 drop ALL", ctx_variant({"capabilities": {"drop": ["NET_RAW"]}}), True),
        ("seccomp 不是 RuntimeDefault", ctx_variant({"seccompProfile": {"type": "Unconfined"}}), True),
        ("根文件系统可写", ctx_variant({"readOnlyRootFilesystem": False}), True),
        ("Dockerfile 缺 USER", variant(DOCKERFILE, DOCKER_OK.replace("USER app\n", "")), True),
        ("Dockerfile 是 root", variant(DOCKERFILE, DOCKER_OK.replace("USER app", "USER root")), True),
        ("Dockerfile 改 UID 而清单没改", variant(DOCKERFILE, DOCKER_OK.replace("--uid 10001", "--uid 10002")), True),
        ("外部镜像没 runAsNonRoot 又没登记",
         dict(base, **{JOB: workload_yaml("athena-job", "mysql:8.4", no_run_non_root,
                                          mounts=[("tmp", "/tmp")],
                                          volumes=[("tmp", "emptyDir", None)], kind="Job")}), True),
        ("外部镜像登记后放行",
         dict(base, **{JOB: workload_yaml("athena-job", "mysql:8.4", no_run_non_root,
                                          mounts=[("tmp", "/tmp")],
                                          volumes=[("tmp", "emptyDir", None)], kind="Job"),
                       WAIVER: "# 外部镜像\nathena-job mysql 官方镜像\n"}), False),
        ("豁免过期",
         dict(base, **{WAIVER: "# 外部镜像\nathena-job 已加\n"}), True),
        ("登记了不存在的 workload", variant(WAIVER, "# 外部镜像\nathena-ghost 没有这个\n"), True),
        ("一个容器都没有", {DOCKERFILE: DOCKER_OK, "deploy/kubernetes/00-namespace.yaml": NAMESPACE}, True),
        ("缺 /tmp 挂载", dict(base, **{SERVICE: workload_yaml(
            "athena-x", "athena/athena-x:1.0.0", GOOD_CTX, mounts=[("logs", "/app/logs")], fs_group=10001)}), True),
        ("/tmp 挂的不是 emptyDir", dict(base, **{SERVICE: workload_yaml(
            "athena-x", "athena/athena-x:1.0.0", GOOD_CTX, fs_group=10001,
            volumes=[("tmp", "configMap", ["name: x"]), ("logs", "emptyDir", None)])}), True),
        ("写日志的服务没挂日志目录", dict(base, **{SERVICE: workload_yaml(
            "athena-x", "athena/athena-x:1.0.0", GOOD_CTX, mounts=[("tmp", "/tmp")],
            volumes=[("tmp", "emptyDir", None)], fs_group=10001)}), True),
        ("日志目录挂了但缺 fsGroup", dict(base, **{SERVICE: workload_yaml(
            "athena-x", "athena/athena-x:1.0.0", GOOD_CTX)}), True),
        ("不写日志文件的服务不要求 logs 挂载", dict(base, **{
            "services/athena-x/src/main/resources/application.yml": SERVICE_WITHOUT_LOG,
            SERVICE: workload_yaml("athena-x", "athena/athena-x:1.0.0", GOOD_CTX,
                                   mounts=[("tmp", "/tmp")], volumes=[("tmp", "emptyDir", None)])}), False),
        # 第 72 件：restricted 档位
        ("namespace 没打 restricted 标签",
         {k: v for k, v in base.items() if k != "deploy/kubernetes/00-namespace.yaml"}, True),
        ("namespace enforce 是 baseline",
         variant("deploy/kubernetes/00-namespace.yaml",
                 NAMESPACE.replace("enforce: restricted", "enforce: baseline")), True),
        ("缺 runAsGroup", ctx_variant({"runAsGroup": None}), True),
        ("runAsGroup 与 runAsUser 不一致", ctx_variant({"runAsGroup": 1000}), True),
        ("runAsGroup 是 0", ctx_variant({"runAsGroup": 0}), True),
        ("hostPath 卷", dict(base, **{SERVICE: workload_yaml(
            "athena-x", "athena/athena-x:1.0.0", GOOD_CTX, fs_group=10001,
            volumes=[("tmp", "emptyDir", None), ("logs", "emptyDir", None),
                     ("host", "hostPath", ["path: /var/run"])],
            mounts=[("tmp", "/tmp"), ("logs", "/app/logs"), ("host", "/host")])}), True),
        ("pod 开了 hostNetwork", dict(base, **{SERVICE: workload_yaml(
            "athena-x", "athena/athena-x:1.0.0", GOOD_CTX, fs_group=10001,
            pod_extra=["hostNetwork: true"])}), True),
        ("容器 privileged", ctx_variant({"privileged": True}), True),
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

    checked, waivers, names, uid, readonly, errors = check(args.root)
    enforce = namespace_labels(args.root).get(PSA_PREFIX + "enforce", "（没打）")
    print("[k8s-security] {} 个容器、{} 个 workload（{} 个只读根），Dockerfile UID {}，"
          "namespace 档位 {}，豁免 {} 条"
          .format(checked, names, readonly, uid, enforce, waivers))
    if errors:
        for item in errors:
            print("[k8s-security] FAILED " + item)
        return 1
    print("[k8s-security] OK")
    return 0


if __name__ == "__main__":
    sys.exit(main())
