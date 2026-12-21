#!/usr/bin/env python3
"""脚本参数守护：`local x="$1"` 收了位置参数，函数体里就得用它。

为什么要有这条：第 118 件修的那个 bug 就是这一类——`rollback_history_text` 收了 `$1` 存进
`image`，URL 里却拼了全局的 `$DEPLOY_IMAGE`，于是「候选版以前被打回过几次」数成了「当前这版」
的回滚历史：数据是真的，主语是别人的。bash 不会为此报任何错，`bash -n` 照样通过，
桩不看参数、断言只查了 `kind`，于是自检也全绿。

只查这一种（收了位置参数却一次都没用到），因为只有它会把「调用方给的值」静默换成别的东西：

    local image="$1"
    url="...&image=$(url_encode "$DEPLOY_IMAGE")"      # image 一次都没用到 → 命中

不管别的：`local tmp` 这种没用到的普通声明只是多余，报出来全是噪音；变量名只写在注释里也不算使用
（注释救不了一个已经被丢掉的参数）。

认「用到」的两种写法：`$x` / `${x...}`，以及算术里不写 `$` 的 `((x - 1))`——后者在脚本里是合法的，
按 `$` 判会误报（`now`、`gap` 这类都在算术里用）。

用法：
    python3 scripts/check_release_params.py --root .
    python3 scripts/check_release_params.py --root . --selftest
"""

import argparse
import os
import re
import sys
import tempfile

TARGET = os.path.join("scripts", "release.sh")

# 函数定义：`name() {`，行首不含缩进（脚本里函数都在第 0 列）
FUNC_RE = re.compile(r"^([A-Za-z_][A-Za-z0-9_]*)\(\)[ \t]*\{")
# 局部声明：`local a="$1" b c="${2:-x}"`，允许行尾注释
LOCAL_RE = re.compile(r"^[ \t]*local[ \t]+(.+)$")
# 值里引用了位置参数（`$1`、`${2}`、`${3:-x}`、`$@`、`$*`）
POSITIONAL_RE = re.compile(r"\$\{?[1-9]|\$\{?[@*]")


def scan(text):
    """返回 (命中列表, 统计 dict)。命中项是 (行号, 函数名, 变量名, 值)。"""
    lines = text.splitlines()
    # 先切出每个函数的行区间
    spans = []
    for index, line in enumerate(lines):
        match = FUNC_RE.match(line)
        if match:
            spans.append([match.group(1), index, len(lines)])
    for offset, span in enumerate(spans[:-1]):
        span[2] = spans[offset + 1][1]

    hits = []
    stats = {"functions": len(spans), "locals": 0, "positional": 0}
    for name, start, end in spans:
        body = "\n".join(lines[start:end])
        for offset in range(start, end):
            match = LOCAL_RE.match(lines[offset])
            if not match:
                continue
            # 去掉行尾注释再拆，`local a=1 # 说明` 不能把「说明」当成变量名
            declaration = match.group(1).split("#", 1)[0]
            for part in declaration.split():
                variable, _, value = part.partition("=")
                if not re.match(r"^[A-Za-z_][A-Za-z0-9_]*$", variable):
                    continue
                stats["locals"] += 1
                if not POSITIONAL_RE.search(value):
                    continue
                stats["positional"] += 1
                if re.search(r"\$\{?" + re.escape(variable) + r"\b", body):
                    continue
                # 算术里可以不写 `$`：`$((now - first))`
                if re.search(r"\(\([^)]*\b" + re.escape(variable) + r"\b", body):
                    continue
                hits.append((offset + 1, name, variable, value))
    return hits, stats


def selftest():
    """自检：三种写法各来一份，只允许「收了没用」那条命中。

    这里测的是检查器本身——它要是漏了，守护就只是摆设；它要是误报，下一个人会把它关掉。
    """
    sample = """#!/usr/bin/env bash
good_used() {
  local image="$1"
  echo "$image"
}

good_arithmetic() {
  local first="$1" now
  now="$(date +%s)"
  echo "$((now - first))"
}

bad_dropped() {
  local image="$1"
  echo "$DEPLOY_IMAGE"
}

bad_comment_only() {
  local image="$1"
  # image 本来该拼进去
  echo "$DEPLOY_IMAGE"
}
"""
    with tempfile.TemporaryDirectory() as tmp:
        path = os.path.join(tmp, "sample.sh")
        with open(path, "w", encoding="utf-8") as handle:
            handle.write(sample)
        hits, stats = scan(sample)
    failures = []
    names = [item[1] for item in hits]
    if names != ["bad_dropped", "bad_comment_only"]:
        failures.append("期望命中 bad_dropped / bad_comment_only，实际 %s" % (names,))
    if stats["functions"] != 4:
        failures.append("期望认出 4 个函数，实际 %d" % stats["functions"])
    for item in failures:
        print("[release-params] FAILED selftest：" + item)
    if failures:
        return 1
    print("[release-params] selftest 4 个函数：用到的不报、算术里的不报、丢了的两条都报")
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
        print("[release-params] FAILED 找不到 " + TARGET)
        return 1
    with open(path, encoding="utf-8") as handle:
        text = handle.read()

    hits, stats = scan(text)
    print("[release-params] %d 个函数、%d 个局部变量，其中 %d 个收的是位置参数"
          % (stats["functions"], stats["locals"], stats["positional"]))
    if hits:
        for line, name, variable, value in hits:
            print("[release-params] FAILED release.sh:%d %s() 把 %s 收进 %s，函数里一次都没用到"
                  % (line, name, value, variable))
        return 1
    print("[release-params] OK")
    return 0


if __name__ == "__main__":
    sys.exit(main())