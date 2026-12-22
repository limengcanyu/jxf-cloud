#!/usr/bin/env python3
"""读口总账：`release.sh` 里每个 `/release/*` 请求地址都要表态——按环境筛，或者说明为什么不。

为什么要有这条：环境（kubectl context）这一维度用了八件才铺到统计、台账、核对率、存活时长、
报告链接、中间的发布上，每一件都是「这里也该按环境」才发现漏的。剩下的读口里还有**故意不按**的
（横跳史、留存容量），光看代码分不出「漏了」和「有意」——所以把它们写成名单，新读口要么带
`$(env_param)`、要么进名单并给理由，两样都没有就是红。

只认**真正发请求**的地址（`url="$ALERT_URL/..."` 这种赋值）。单子上给人点的链接、回执里打印的
`[ok] 报告已进监控`、建议人执行的 cleanup 命令都不在范围内——它们不发请求，筛不筛环境由拼进
单子的那条读口决定。

名单里的每一条都必须真的命中一个地址：留着过期的理由比没有理由更坏，读到的人会以为某处还是那样。

用法：
    python3 scripts/check_release_reads.py --root .
    python3 scripts/check_release_reads.py --root . --selftest
"""

import argparse
import os
import re
import sys
import tempfile

TARGET = os.path.join("scripts", "release.sh")

# 真正发请求的地址：赋给 url 的 `$ALERT_URL/release/...`
# 用贪婪 .* 抓到行尾那个引号：URL 里有 `"$APPLICATION"` 这种内层引号，按 `[^"]*` 会从中间截断
REQUEST_RE = re.compile(r'^\s*(?:local\s+)?url="\$ALERT_URL(.*)"\s*$')
ENV_MARK = "$(env_param)"

# 不按环境的读口：每条都得给理由，且必须真的命中一个地址（过期的理由会被判红）
ALLOW = [
    ("release/report?",
     "写口：环境随请求体走（prepare_labels 已拼进 body），地址上不筛"),
    ("release/rollback?",
     "写口：同上，撤哪一版由入参决定，与环境无关"),
    ("kind=rollback&image=",
     "横跳史：被打回次数是「这个镜像」的属性，同名镜像在哪个集群都是同一份代码，"
     "另一个集群退回来过同样是证据（见 release-rollback-option-history.md 第 6 节）"),
    ("release/retention?",
     "容量视图：问的是「这张表攒了多少、能删多少」，与哪个集群无关（见 release-retention.md）"),
    ("release/schema",
     "结构体检：索引结构是库级事实（一个库一份表结构），与 kubectl context 无关，"
     "按环境筛只会筛出「同一张表在两个集群里结构不同」的假差异（见 release-schema-endpoint.md 第 3 节）"),
]


def scan(text):
    """返回 (命中列表, 名单使用情况, 统计)。"""
    lines = text.splitlines()
    total = filtered = 0
    used = {}          # 名单下标 → 命中的行号列表
    problems = []
    for number, line in enumerate(lines, 1):
        match = REQUEST_RE.match(line)
        if not match:
            continue
        url = match.group(1)
        total += 1
        if ENV_MARK in url:
            filtered += 1
            continue
        hits = [index for index, (needle, _) in enumerate(ALLOW) if needle in url]
        if len(hits) == 1:
            used.setdefault(hits[0], []).append(number)
        elif not hits:
            problems.append("%d 行这个读口不按环境，也不在名单里：%s" % (number, url))
        else:
            problems.append("%d 行这个读口同时命中名单里 %d 条，理由不唯一：%s"
                            % (number, len(hits), url))
    for index, (needle, reason) in enumerate(ALLOW):
        if index in used:
            continue
        problems.append("名单里的 `%s`（%s）没有任何地址命中，是过期的理由" % (needle, reason))
    return problems, used, {"total": total, "filtered": filtered}


def selftest():
    """自检：四种写法各一份，只允许「漏了」与「过期理由」两条被判红。"""
    sample = """#!/usr/bin/env bash
reads_stats() {
  local url="$ALERT_URL/release/stats?application=a&days=7$(env_param)"
}
reads_image_history() {
  local url="$ALERT_URL/release/history?application=a&kind=rollback&image=b&limit=5"
}
reads_new_port() {
  local url="$ALERT_URL/release/operator-stats?application=a&days=7"
}
"""
    problems, used, stats = scan(sample)
    failures = []
    if stats["total"] != 3:
        failures.append("期望认出 3 个地址，实际 %d" % stats["total"])
    if stats["filtered"] != 1:
        failures.append("期望 1 个带 environment，实际 %d" % stats["filtered"])
    leaked = [item for item in problems if "operator-stats" in item]
    if len(leaked) != 1:
        failures.append("期望 operator-stats 那条被判红，实际 %d 条" % len(leaked))
    stale = [item for item in problems if "过期的理由" in item]
    if len(stale) != len(ALLOW) - len(used):
        failures.append("期望 %d 条过期理由，实际 %d 条" % (len(ALLOW) - len(used), len(stale)))
    for item in failures:
        print("[release-reads] FAILED selftest：" + item)
    if failures:
        return 1
    print("[release-reads] selftest 3 个地址：按环境的放过、名单里的放过、新读口没表态的判红")
    return 0


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--root", default=".")
    parser.add_argument("--selftest", action="store_true")
    args = parser.parse_args()

    if args.selftest:
        return selftest()

    path = os.path.join(args.root, TARGET)
    if not os.path.isfile(path):
        print("[release-reads] FAILED 找不到 " + TARGET)
        return 1
    with open(path, encoding="utf-8") as handle:
        text = handle.read()

    problems, used, stats = scan(text)
    print("[release-reads] %d 个请求地址：%d 个带 environment、%d 个在名单里（各有理由）"
          % (stats["total"], stats["filtered"], len(used)))
    for index in sorted(used):
        needle, reason = ALLOW[index]
        print("[release-reads]   %-24s 不筛：%s" % (needle, reason))
    if problems:
        for item in problems:
            print("[release-reads] FAILED release.sh:" + item)
        return 1
    print("[release-reads] OK")
    return 0


if __name__ == "__main__":
    sys.exit(main())
