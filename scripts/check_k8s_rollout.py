#!/usr/bin/env python3
"""发布多久算失败这件事，k8s 与 `release.sh` 各写一个超时，必须让 k8s 先说话。

`release.sh` 发布后靠一条 `kubectl rollout status --timeout=300s` 等结论（`TIMEOUT="300s"`）。
清单里 9 个 Deployment 一个都没写 `progressDeadlineSeconds`，于是走 k8s 默认的 **600 秒**。
两个数说的是同一件事，差了一倍：

* 300 秒到，脚本判失败、打印一句 `timed out waiting for the condition`，接着按失败流程往下走；
* 同一时刻 k8s 仍认为这次 rollout 在进行，继续拉新 Pod、继续换旧 Pod，直到 600 秒才标
  `ProgressDeadlineExceeded`。脚本要是已经去回滚，就有两个动作在改同一组 Pod。

判据：

1. 每个 Deployment 显式写 `progressDeadlineSeconds`，且**小于** `release.sh` 的默认 `TIMEOUT`。
   让 k8s 先判失败，脚本那条 `rollout status` 才能带着原因返回，而不是自己数到 300 秒说
   「超时了，不知道为什么」。
2. 每个 Deployment 显式写 `minReadySeconds` 且大于 0。readiness 只证明「这一秒能应答」，
   不证明「库连上了、消费位点就绪了」；默认 0 意味着 Pod 一 Ready 旧的就删。
3. 每个 Deployment 显式写 `strategy`：`RollingUpdate` + `maxUnavailable: 0` + `maxSurge: 1`。
   9 个都是 `replicas: 1`，今天靠默认值算出来恰好是「先起新、再删旧」——默认值碰巧对，
   不是有人定的；`replicas` 改到 4 时 `maxUnavailable` 就变成 1。
4. Job 不在范围内：`45-point-backfill.yaml` 是一次性回填，没有滚动发布。

用法：
    python3 scripts/check_k8s_rollout.py --root .
    python3 scripts/check_k8s_rollout.py --root . --selftest
"""

import argparse
import glob
import os
import re
import shutil
import sys
import tempfile

import yaml

MANIFESTS = os.path.join("deploy", "kubernetes")
RELEASE = os.path.join("scripts", "release.sh")
MANIFEST_SAMPLE = os.path.join(MANIFESTS, "a.yaml")
RELEASE_SAMPLE = RELEASE


def script_timeout(root):
    with open(os.path.join(root, RELEASE), encoding="utf-8") as handle:
        text = handle.read()
    match = re.search(r'^TIMEOUT="(\d+)([sm])"', text, re.M)
    if not match:
        return None
    value = int(match.group(1))
    return value * 60 if match.group(2) == "m" else value


def deployments(root):
    found = []
    for path in sorted(glob.glob(os.path.join(root, MANIFESTS, "*.yaml"))):
        with open(path, encoding="utf-8") as handle:
            for document in yaml.safe_load_all(handle):
                if isinstance(document, dict) and document.get("kind") == "Deployment":
                    found.append((document, os.path.basename(path)))
    return found


def check(root):
    limit = script_timeout(root)
    if limit is None:
        return ["{}: 找不到默认的 TIMEOUT=\"<n>s\"——这个门禁靠它判断谁先说话".format(RELEASE)]
    found = deployments(root)
    errors = []
    earlier = 0
    ready = 0
    strategies = 0
    for document, filename in found:
        spec = document.get("spec") or {}
        name = (document.get("metadata") or {}).get("name", "?")
        deadline = spec.get("progressDeadlineSeconds")
        if deadline is None:
            errors.append("{}: {} 没写 progressDeadlineSeconds——走默认 600 秒，而脚本 {} 秒就认输，"
                          "脚本判失败之后 k8s 还在滚".format(filename, name, limit))
        elif deadline >= limit:
            errors.append("{}: {} 的 progressDeadlineSeconds={} 不小于脚本的 {} 秒——"
                          "脚本会先超时，而且拿不到 k8s 给的失败原因".format(
                              filename, name, deadline, limit))
        else:
            earlier += 1
        min_ready = spec.get("minReadySeconds")
        if min_ready is None:
            errors.append("{}: {} 没写 minReadySeconds——默认 0，Pod 一 Ready 就被算作可用、"
                          "旧的立刻删，连库与预热还没完成".format(filename, name))
        elif min_ready <= 0:
            errors.append("{}: {} 的 minReadySeconds={}，等于没设".format(filename, name, min_ready))
        else:
            ready += 1
        strategy = spec.get("strategy") or {}
        rolling = strategy.get("rollingUpdate") or {}
        if strategy.get("type") != "RollingUpdate":
            errors.append("{}: {} 没写 strategy.type=RollingUpdate——发布方式要靠默认值决定".format(
                filename, name))
        elif rolling.get("maxUnavailable") != 0:
            errors.append("{}: {} 的 maxUnavailable={}——replicas=1 时会让旧 Pod 先死、"
                          "发布期间没有实例可用".format(filename, name, rolling.get("maxUnavailable")))
        elif not rolling.get("maxSurge"):
            errors.append("{}: {} 的 maxSurge 没写（或为 0）——maxUnavailable=0 又不起新 Pod，"
                          "发布永远推进不下去".format(filename, name))
        else:
            strategies += 1
    print("[k8s-rollout] {} 个 Deployment、脚本默认超时 {}s；"
          "超时更早 {} 个、minReady 有效 {} 个、策略显式 {} 个".format(
              len(found), limit, earlier, ready, strategies))
    return errors


def selftest():
    release = 'TIMEOUT="300s"\n'
    good = """apiVersion: apps/v1
kind: Deployment
metadata:
  name: d
spec:
  replicas: 1
  progressDeadlineSeconds: 240
  minReadySeconds: 10
  strategy:
    type: RollingUpdate
    rollingUpdate:
      maxUnavailable: 0
      maxSurge: 1
"""

    cases = []

    def case(name, body, expect):
        cases.append((name, body, expect))

    case("全都写了", good, 0)
    case("缺 progressDeadlineSeconds", good.replace("  progressDeadlineSeconds: 240\n", ""), 1)
    case("超时不小于脚本", good.replace("progressDeadlineSeconds: 240", "progressDeadlineSeconds: 300"), 1)
    case("minReadySeconds 为 0", good.replace("minReadySeconds: 10", "minReadySeconds: 0"), 1)
    case("没写 strategy", re.sub(r"  strategy:\n(    .*\n)+", "", good), 1)
    case("maxUnavailable 非 0", good.replace("maxUnavailable: 0", "maxUnavailable: 1"), 1)
    case("Job 不要求", good + "---\napiVersion: batch/v1\nkind: Job\nmetadata:\n  name: j\nspec: {}\n", 0)
    case("没有 Deployment 时放行", "", 0)

    failed = 0
    for name, body, expect in cases:
        root = tempfile.mkdtemp(prefix="k8s-rollout-")
        try:
            for rel, content in {RELEASE_SAMPLE: release, MANIFEST_SAMPLE: body}.items():
                full = os.path.join(root, rel)
                os.makedirs(os.path.dirname(full), exist_ok=True)
                with open(full, "w", encoding="utf-8") as handle:
                    handle.write(content)
            got = len(check(root))
            if got != expect:
                print("  [自测失败] {}：期望 {} 条，实际 {} 条".format(name, expect, got))
                failed += 1
        finally:
            shutil.rmtree(root, ignore_errors=True)
    if failed:
        print("自测 {} 种里失败 {} 种".format(len(cases), failed))
        return 1
    print("自测 OK（{} 种都判对）".format("、".join(item[0] for item in cases)))
    return 0


def main():
    parser = argparse.ArgumentParser(description="发布超时：k8s 要先于 release.sh 判失败")
    parser.add_argument("--root", default=".")
    parser.add_argument("--selftest", action="store_true")
    args = parser.parse_args()
    if args.selftest:
        return selftest()
    root = os.path.abspath(args.root)
    errors = check(root)
    if errors:
        for error in errors:
            print("FAILED: " + error)
        return 1
    print("OK")
    return 0


if __name__ == "__main__":
    sys.exit(main())
