#!/usr/bin/env python3
"""本仓容器都得带本仓 label：`docker run` 起的长驻容器 ↔ 清理时按 label 过滤的口径。

「哪些容器属于本仓」这件事有两处：起容器时打的 label，和清理时按 label 过滤。Java 侧
Testcontainers 全部 `.withLabel("io.jxf.project", "jxf-cloud")`，`verify.sh` 的清理也认
`OWN_TC_LABEL="io.jxf.project=jxf-cloud"`；但 shell 侧的容器一直是只靠**名字前缀**认的：

1. `drill.sh` 起的 `athena-drill-mysql` / `-kafka` / `-alertmanager` 三个容器没有 label，
   收尾靠 `docker rm -f "$NAME"`。演练被 `kill -9`、机器重启、或换个人接手时，名字就断了，
   而按本仓口径 `docker ps -aq --filter label=io.jxf.project=jxf-cloud` 压根看不见它们——
   实测：两个容器都在跑，按 label 过滤只出来一个，按 label 清理后不带的那个还活着。它们占着
   18401 / 19092 / 19094，下一轮演练起不来，还要人手工 `docker ps -a` 去认。
2. CI 的 `gateway-ci` 同样没 label，步骤内靠名字删；跑挂了留下同名容器，下一次靠开头的
   `docker rm -f gateway-ci` 兜住——这是「靠名字」而不是「靠归属」。

判据：

1. **硬**：`scripts/*.sh` 与 `.github/workflows/*.yml` 里每条 `docker run`，没有 `--rm`
   （会留下容器）的必须带本仓 label；带变量 `--label "$OWN_LABEL"` 的，该脚本必须把
   `OWN_LABEL` 声明成本仓的那个值。
2. **硬**：`io.jxf.project=` 出现的每个字面值都必须与 `verify.sh` 的 `OWN_TC_LABEL` 一致
   （一处事实，两处抄写会漂）。
3. **硬**：`drill.sh` 的 `cleanup()` 必须按 label 过滤过——只按名字删的话，换名字/换人就没有
   第二次机会。
4. **硬**：workflow 里 `docker run` 起的容器，收尾处要有按 label 的兜底删除。

用法：
    python3 scripts/check_container_labels.py --root .
    python3 scripts/check_container_labels.py --root . --selftest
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

VERIFY = os.path.join("scripts", "verify.sh")
DRILL = os.path.join("scripts", "drill.sh")
SHELLS = os.path.join("scripts", "*.sh")
WORKFLOWS = os.path.join(".github", "workflows", "*.yml")
OWN_DECL = re.compile(r'OWN_TC_LABEL="([^"]+)"')
SCRIPT_DECL = re.compile(r'OWN_LABEL="([^"]+)"')
LABEL_LITERAL = re.compile(r"io\.jxf\.project=([A-Za-z0-9._-]+)")
RUN = re.compile(r"^.*\bdocker run\b.*$", re.M)
FILTER_BY_LABEL = re.compile(r"--filter\s+['\"]?label=")


def read(path):
    with open(path, encoding="utf-8", errors="ignore") as handle:
        return handle.read()


def joined(text):
    """续行拼成一行，便于把一条 `docker run` 当成一条命令看。"""
    return text.replace("\\\n", " ")


def own_label(root):
    """`verify.sh` 里的本仓 label 常量 → 值（缺失时为 None）。"""
    path = os.path.join(root, VERIFY)
    if not os.path.exists(path):
        return None
    match = OWN_DECL.search(read(path))
    if not match:
        return None
    return match.group(1).split("=", 1)[1]


def run(root):
    problems = []
    own = own_label(root)
    if not own:
        problems.append("scripts/verify.sh 里没有 OWN_TC_LABEL 常量 —— 清理口径没有权威值，"
                        "各脚本的 label 也就无从核对")

    files = sorted(glob.glob(os.path.join(root, SHELLS)))
    files += sorted(glob.glob(os.path.join(root, WORKFLOWS)))
    if not files:
        print("[container-labels] 没有可扫的脚本（scripts/*.sh、.github/workflows/*.yml）")
        return 1

    runs = 0
    long_lived = 0
    values = {}
    for path in files:
        relative = os.path.relpath(path, root)
        text = read(path)
        declared = None
        match = SCRIPT_DECL.search(text)
        if match:
            declared = match.group(1)
        for command in RUN.finditer(joined(text)):
            line = command.group(0).strip()
            runs += 1
            has_label = "io.jxf.project=" in line or "$OWN_LABEL" in line or "${OWN_LABEL}" in line
            if "--rm" in line:
                continue
            long_lived += 1
            if not has_label:
                problems.append(
                    "%s 里这条 docker run 没有本仓 label（也没有 --rm）：%s —— 容器留下后按本仓口径"
                    "清理看不见它，只剩名字能找回" % (relative, line[:110]))
                continue
            if ("$OWN_LABEL" in line or "${OWN_LABEL}" in line) and declared is None:
                problems.append(
                    "%s 用了 $OWN_LABEL 却没声明它 —— 变量为空时 docker 会当成「没有 label」"
                    "静默放过" % relative)
        for found in LABEL_LITERAL.finditer(text):
            values.setdefault(found.group(1), set()).add(relative)

    for value, where in sorted(values.items()):
        if own and value != own:
            problems.append(
                "label 值不一致：%s 里写的是 io.jxf.project=%s，verify.sh 的 OWN_TC_LABEL 是 %s —— "
                "两处各写一份时，清理会漏掉其中一半" % ("、".join(sorted(where)), value, own))

    drill_path = os.path.join(root, DRILL)
    if os.path.exists(drill_path):
        text = joined(read(drill_path))
        block = re.search(r"cleanup\(\)\s*\{(.*?)\n\}", text, re.S)
        body = block.group(1) if block else ""
        if not FILTER_BY_LABEL.search(body):
            problems.append(
                "scripts/drill.sh 的 cleanup() 没有按 label 过滤 —— 只按名字删，演练被中断后换了名字"
                "或换了人都找不回来；它起的三个容器占着 18401 / 19092 / 19094")

    for path in sorted(glob.glob(os.path.join(root, WORKFLOWS))):
        relative = os.path.relpath(path, root)
        text = joined(read(path))
        if not any("docker run" in line and "--rm" not in line for line in text.splitlines()):
            continue
        if not re.search(r"docker rm -f \$\(docker ps -aq [^)]*label=", text):
            problems.append(
                "%s 里起了长驻容器，收尾却没有按 label 的兜底删除 —— 只删名字时，容器被改过名或"
                "步骤中途被打断就留一个在后面" % relative)

    print("[container-labels] 扫 %d 个文件、%d 条 docker run（长驻 %d 条）、label 值 %d 个、报出 %d 条"
          % (len(files), runs, long_lived, len(values), len(problems)))
    if problems:
        for problem in problems:
            print("FAILED: " + problem)
        return 1
    return 0


FIXTURE_VERIFY = """\
OWN_TC_LABEL="io.jxf.project=jxf-cloud"

own_testcontainers() {
  docker ps -aq --filter "label=${OWN_TC_LABEL}"
}
"""

FIXTURE_DRILL_OK = """\
OWN_LABEL="io.jxf.project=jxf-cloud"
OWN_ROLE_LABEL="io.jxf.role=drill"

cleanup() {
  docker rm -f $(docker ps -aq --filter "label=${OWN_LABEL}" --filter "label=${OWN_ROLE_LABEL}")
  docker rm -f athena-drill-mysql
}

start_db() {
  docker run -d --name athena-drill-mysql \\
    --label "$OWN_LABEL" --label "$OWN_ROLE_LABEL" \\
    -e MYSQL_ROOT_PASSWORD=root mysql:8.4
  docker run --rm -v "$PWD:/w" alpine:3 ls /w
}
"""

FIXTURE_DRILL_NO_LABEL = """\
OWN_LABEL="io.jxf.project=jxf-cloud"

cleanup() {
  docker rm -f athena-drill-mysql
}

start_db() {
  docker run -d --name athena-drill-mysql \\
    -e MYSQL_ROOT_PASSWORD=root mysql:8.4
}
"""

FIXTURE_DRILL_WRONG_VALUE = """\
OWN_LABEL="io.jxf.project=jxf-boot"

cleanup() {
  docker rm -f $(docker ps -aq --filter "label=${OWN_LABEL}")
  docker rm -f athena-drill-mysql
}

start_db() {
  docker run -d --name athena-drill-mysql \\
    --label "$OWN_LABEL" \\
    mysql:8.4
}
"""

FIXTURE_DRILL_NO_FILTER = """\
OWN_LABEL="io.jxf.project=jxf-cloud"

cleanup() {
  docker rm -f athena-drill-mysql
}

start_db() {
  docker run -d --name athena-drill-mysql \\
    --label "$OWN_LABEL" \\
    mysql:8.4
}
"""

FIXTURE_CI_OK = """\
jobs:
  build:
    steps:
      - run: |
          docker rm -f gateway-ci >/dev/null 2>&1 || true
          docker rm -f $(docker ps -aq --filter 'label=io.jxf.project=jxf-cloud' --filter 'label=io.jxf.role=ci-smoke') >/dev/null 2>&1 || true
          docker run -d --name gateway-ci -p 8091:8091 \\
            --label io.jxf.project=jxf-cloud --label io.jxf.role=ci-smoke \\
            athena/athena-gateway:ci
      - run: |
          docker run --rm --entrypoint promtool prom/prometheus:v3.5.0 check config /p/prometheus.yml
"""

FIXTURE_CI_NO_FALLBACK = """\
jobs:
  build:
    steps:
      - run: |
          docker run -d --name gateway-ci -p 8091:8091 \\
            --label io.jxf.project=jxf-cloud \\
            athena/athena-gateway:ci
      - run: |
          docker rm -f gateway-ci >/dev/null 2>&1 || true
"""


def write_fixture(root, files):
    for relative, content in files.items():
        path = os.path.join(root, relative)
        os.makedirs(os.path.dirname(path), exist_ok=True)
        with open(path, "w", encoding="utf-8") as handle:
            handle.write(content)


def selftest():
    base = {
        VERIFY: FIXTURE_VERIFY,
        DRILL: FIXTURE_DRILL_OK,
        os.path.join(".github", "workflows", "maven.yml"): FIXTURE_CI_OK,
    }

    def variant(drill=None, ci=None):
        files = dict(base)
        if drill is not None:
            files[DRILL] = drill
        if ci is not None:
            files[os.path.join(".github", "workflows", "maven.yml")] = ci
        return files

    cases = [
        ("全部带 label、按 label 收", base, 0, "报出 0 条"),
        ("长驻容器没有 label", variant(drill=FIXTURE_DRILL_NO_LABEL), 1, "没有本仓 label"),
        ("label 值与本仓不一致", variant(drill=FIXTURE_DRILL_WRONG_VALUE), 1, "label 值不一致"),
        ("cleanup 只按名字删", variant(drill=FIXTURE_DRILL_NO_FILTER), 1, "cleanup() 没有按 label 过滤"),
        ("CI 收尾只删名字", variant(ci=FIXTURE_CI_NO_FALLBACK), 1, "收尾却没有按 label 的兜底删除"),
    ]

    failures = 0
    for name, files, expect_code, expect_text in cases:
        root = tempfile.mkdtemp(prefix="container-labels-")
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

    print("[container-labels] selftest %d 种，失败 %d 种" % (len(cases), failures))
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
