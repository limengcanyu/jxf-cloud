#!/usr/bin/env python3
"""监控栈镜像版本检查：compose 是唯一事实源，别的文件里出现的同一个镜像必须同版本。

本仓踩过的形状：`deploy/monitoring/docker-compose.yml` 写着 `prom/alertmanager:v0.28.1`，
而 `scripts/verify.sh` 跑 `amtool check-config`、`scripts/drill.sh` 起演练用 Alertmanager、
`TESTING.md` 教人手工复核，三处各自又写了一遍 `prom/alertmanager:v0.28.1`。

于是升级 compose 里那个 tag 之后：

- `verify.sh` 仍然用**旧版本**的 `amtool` 校验配置——配置里用了新版本才有的字段会「假红」
  （旧 amtool 不认识），用了新版本已废弃的字段会「假绿」（旧 amtool 还认）；
- `drill.sh` 起的仍是旧版本，演练验的与线上跑的不是同一个东西；
- 照着 `TESTING.md` 手工复核的人，拿到的结论与 CI 无关。

这三种都不会有人发现，因为没有任何一步会报错。

判据：

1. **硬**：compose 里每个服务的 `image` 必须带显式 tag，且不能是 `latest`——tag 飘着，后面
   所有「同版本」的对账都失去意义。
2. **硬**：仓库里其它文件（`*.sh` / `*.md` / `*.yml` / `*.yaml`）引用同一个镜像名时，
   tag 必须与 compose 一致。

明确不做：

- **不要求脚本里不能出现镜像名**：`verify.sh` 里 `image="$(scripts/monitoring_image.sh alertmanager)"`
  这种从 compose 读的写法是鼓励的，本检查只拦字面写死的 tag。
- **不管 compose 之外的镜像**：`mysql:8.4`、`kafka` 那些是测试与演练的基础设施，不在监控栈里，
  归各自的测试代码管。
- **不联网查 tag 是否存在**：那要在 CI 里打 registry，且 `latest` 这类判据本地就够。

用法：
    python3 scripts/check_monitoring_images.py --root .
    python3 scripts/check_monitoring_images.py --root . --selftest   # 自测：故意改坏必须报错
"""

import argparse
import glob
import os
import re
import shutil
import sys
import tempfile

COMPOSE = "deploy/monitoring/docker-compose.yml"
SCAN_SUFFIX = (".sh", ".md", ".yml", ".yaml")
SKIP_PARTS = ("/target/", "/.git/", "/node_modules/", "/.idea/", "/target")

try:
    import yaml
except ImportError:  # pragma: no cover - 环境问题，直接说清楚
    print("[monitoring-images] 需要 PyYAML：pip3 install pyyaml")
    sys.exit(2)


def rel(path, root):
    return os.path.relpath(path, root).replace(os.sep, "/")


def compose_images(root):
    """{服务名: 镜像}，只保留写了 image 的服务。"""
    path = os.path.join(root, COMPOSE)
    if not os.path.exists(path):
        return None
    with open(path, encoding="utf-8") as handle:
        data = yaml.safe_load(handle) or {}
    images = {}
    for name, service in (data.get("services") or {}).items():
        image = (service or {}).get("image")
        if image:
            images[name] = str(image)
    return images


def split_image(image):
    """`prom/prometheus:v3.5.0` → (`prom/prometheus`, `v3.5.0`)；没 tag → (image, None)。"""
    name = image.split("@", 1)[0]
    if ":" not in name:
        return name, None
    repo, tag = name.rsplit(":", 1)
    return repo, tag


def candidates(root):
    found = []
    for pattern in ("**/*" + suffix for suffix in SCAN_SUFFIX):
        for path in glob.glob(os.path.join(root, pattern), recursive=True):
            normalized = path.replace(os.sep, "/")
            if any(part in normalized for part in SKIP_PARTS):
                continue
            if not os.path.isfile(path):
                continue
            found.append(path)
    return sorted(set(found))


def run(root):
    problems = []
    images = compose_images(root)
    if images is None:
        print(f"[monitoring-images] 找不到 {COMPOSE}；报出 1 条")
        print(f"FAILED: 仓库里没有 {COMPOSE}，监控栈镜像无从对账")
        return 1

    tag_of = {}
    for service, image in sorted(images.items()):
        repo, tag = split_image(image)
        if not tag:
            problems.append(
                f"compose 里 {service} 的镜像 {image} 没写 tag（等价于 latest）——"
                f"tag 飘着，用同一个镜像做的 amtool/promtool 校验就与线上不是一回事，回滚也无法复现"
            )
            continue
        if tag == "latest":
            problems.append(
                f"compose 里 {service} 的镜像 {image} 用的是 latest——"
                f"每一次 docker pull 都可能换一个版本，amtool/promtool 的结论随之漂移"
            )
            continue
        tag_of[repo] = tag

    compose_path = os.path.join(root, COMPOSE)
    refs = 0
    for path in candidates(root):
        if os.path.abspath(path) == os.path.abspath(compose_path):
            continue
        with open(path, encoding="utf-8", errors="replace") as handle:
            text = handle.read()
        for repo, tag in sorted(tag_of.items()):
            pattern = re.compile(re.escape(repo) + r":([A-Za-z0-9][A-Za-z0-9_.\-]*)")
            for match in pattern.finditer(text):
                refs += 1
                found_tag = match.group(1)
                if found_tag == tag:
                    continue
                line = text.count("\n", 0, match.start()) + 1
                problems.append(
                    f"{rel(path, root)}:{line} 引用了 {repo}:{found_tag}，而 compose 里是 {repo}:{tag}"
                    f"——照着它跑（amtool / promtool / 演练 / 手工复核）得到的是另一个版本的行为"
                )

    services = "、".join(sorted(images))
    print(
        f"[monitoring-images] compose 里 {len(images)} 个镜像（{services}）、"
        f"别处引用 {refs} 处；报出 {len(problems)} 条"
    )
    for problem in problems:
        print(f"FAILED: {problem}")
    return 1 if problems else 0


def write(path, text):
    os.makedirs(os.path.dirname(path), exist_ok=True)
    with open(path, "w", encoding="utf-8") as handle:
        handle.write(text)


def compose(prometheus="prom/prometheus:v3.5.0", alertmanager="prom/alertmanager:v0.28.1",
            grafana="grafana/grafana:11.6.0"):
    return (
        "services:\n"
        "  prometheus:\n"
        f"    image: {prometheus}\n"
        "  alertmanager:\n"
        f"    image: {alertmanager}\n"
        "  grafana:\n"
        f"    image: {grafana}\n"
    )


def case(name, files, expect):
    root = tempfile.mkdtemp(prefix="monitoring-images-")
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
    print("[monitoring-images] 自测")
    ok = True
    ok &= case("compose 与文档、脚本里的 tag 都一致", {
        COMPOSE: compose(),
        "scripts/verify.sh": 'docker run --entrypoint amtool prom/alertmanager:v0.28.1 check-config\n',
        "TESTING.md": "用 `prom/prometheus:v3.5.0 test rules` 手工跑\n",
    }, 0)
    ok &= case("文档里还写着旧 tag（本件要拦的那个方向）", {
        COMPOSE: compose(alertmanager="prom/alertmanager:v0.29.0"),
        "TESTING.md": "用 `prom/alertmanager:v0.28.1 check-config` 复核\n",
    }, 1)
    ok &= case("compose 某服务用 latest", {
        COMPOSE: compose(grafana="grafana/grafana:latest"),
        "TESTING.md": "无关\n",
    }, 1)
    ok &= case("compose 某服务没写 tag", {
        COMPOSE: compose(prometheus="prom/prometheus"),
        "TESTING.md": "无关\n",
    }, 1)
    ok &= case("脚本里引用的是 compose 之外的镜像（mysql:8.4）", {
        COMPOSE: compose(),
        "scripts/drill.sh": "docker run -d mysql:8.4\n",
    }, 0)
    ok &= case("脚本从 compose 读镜像（没有字面 tag）", {
        COMPOSE: compose(),
        "scripts/verify.sh": 'image="$(scripts/monitoring_image.sh alertmanager)"\n'
                             'docker run --entrypoint amtool "$image" check-config\n',
    }, 0)
    print("[monitoring-images] 自测通过" if ok else "[monitoring-images] 自测失败")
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
