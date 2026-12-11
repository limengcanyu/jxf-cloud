#!/usr/bin/env bash
#
# 回归验证入口：全量构建 + 测试 + k8s 清单校验。
# 成功时打印各模块用例统计；失败时只打印失败的模块与用例，不刷整份日志。
#
# 用法：
#   ./scripts/verify.sh                              # 全量 clean install
#   ./scripts/verify.sh -m athena-point-service      # 单模块（自动带上 -am 构建依赖链）
#   ./scripts/verify.sh -m athena-order-service,athena-stock-service
#   ./scripts/verify.sh --k8s-only                   # 只校验清单，不跑构建
#   ./scripts/verify.sh --no-k8s                     # 跳过清单校验
#   ./scripts/verify.sh -l /tmp/verify.log           # 指定日志路径
#
# 环境变量：
#   MVN=/path/to/mvn   指定 maven（默认从 PATH 或 IntelliJ 内置 maven 中探测）

set -uo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
PROFILES="examples,extensions"
MODULES=""
RUN_K8S=1
K8S_ONLY=0
TMP_BASE="${TMPDIR:-/tmp}"
TMP_BASE="${TMP_BASE%/}"
LOG="${TMP_BASE}/athena-verify-$(date +%Y%m%d-%H%M%S).log"

usage() {
  awk 'NR > 2 && /^#/ { sub(/^# ?/, ""); print; next } NR > 2 { exit }' "${BASH_SOURCE[0]}"
}

while [ $# -gt 0 ]; do
  case "$1" in
    -m|--module) MODULES="${2:-}"; shift 2 || shift ;;
    -l|--log) LOG="${2:-}"; shift 2 || shift ;;
    --no-k8s) RUN_K8S=0; shift ;;
    --k8s-only) K8S_ONLY=1; shift ;;
    -h|--help) usage; exit 0 ;;
    *) echo "未知参数: $1" >&2; usage >&2; exit 2 ;;
  esac
done

detect_maven() {
  if [ -n "${MVN:-}" ]; then
    if [ -x "$MVN" ] || command -v "$MVN" >/dev/null 2>&1; then
      return 0
    fi
    echo "MVN 不可执行: $MVN" >&2
    return 2
  fi
  if command -v mvn >/dev/null 2>&1; then
    MVN="$(command -v mvn)"
    return 0
  fi
  if [ -x "/Applications/IntelliJ IDEA.app/Contents/plugins/maven/lib/maven3/bin/mvn" ]; then
    MVN="/Applications/IntelliJ IDEA.app/Contents/plugins/maven/lib/maven3/bin/mvn"
    return 0
  fi
  echo "找不到 mvn，请用 MVN=/path/to/mvn 指定" >&2
  return 2
}

detect_maven || exit 2

SELECT_ARGS=""
if [ -n "$MODULES" ]; then
  SEL=""
  IFS=','
  for m in $MODULES; do
    m="$(echo "$m" | tr -d '[:space:]')"
    [ -z "$m" ] && continue
    SEL="${SEL}:${m},"
  done
  IFS=$' \t\n'
  SELECT_ARGS="-pl ${SEL%,} -am"
fi

cd "$ROOT_DIR" || exit 2

print_failures() {
  echo
  echo "===== 失败摘要 ====="
  local goals compile cases modules
  goals="$(grep -E '^\[ERROR\] Failed to execute goal|^\[ERROR\] COMPILATION ERROR' "$LOG" | head -10)"
  [ -n "$goals" ] && { echo "$goals"; echo; }

  compile="$(grep -E '^\[ERROR\] .*\.java:\[[0-9]+' "$LOG" | head -10)"
  [ -n "$compile" ] && { echo "-- 源码问题（编译错误 / 风格违规） --"; echo "$compile"; echo; }

  cases="$(grep -A4 -E '^\[ERROR\] .+ <<< (FAILURE|ERROR)!' "$LOG" | grep -vE '^\[ERROR\] Tests run:' | head -60)"
  if [ -n "$cases" ]; then
    echo "-- 失败用例 --"
    echo "$cases"
    echo
  fi

  modules="$(grep -E '^\[INFO\] athena.* (FAILURE|SKIPPED) \[' "$LOG" | head -20)"
  [ -n "$modules" ] && { echo "-- 模块状态 --"; echo "$modules"; }
  echo
  echo "完整日志: $LOG"
}

print_test_totals() {
  awk '
    /^\[INFO\] Building / { mod = $3 }
    /^\[INFO\] Tests run: / && $0 !~ /-- in / {
      line = $0
      sub(/^\[INFO\] /, "", line)
      printf "   %-32s %s\n", mod, line
    }
  ' "$LOG"
}

check_k8s() {
  local dir="$ROOT_DIR/deploy/kubernetes"
  [ -d "$dir" ] || return 0
  if ! command -v kubectl >/dev/null 2>&1; then
    echo "[k8s] 未安装 kubectl，跳过清单校验（仅 Java 侧已验证）"
    return 0
  fi
  if kubectl cluster-info --request-timeout=3s >/dev/null 2>&1; then
    echo "[k8s] 集群可达，执行 server 端 dry-run"
    if kubectl apply --dry-run=server -f "$dir" >"$LOG.k8s" 2>&1; then
      echo "[k8s] OK"
      return 0
    fi
    echo "[k8s] FAILED"
    tail -20 "$LOG.k8s"
    return 1
  fi

  echo "[k8s] 集群不可达，退化为结构校验（只验字段与探针接线，不验 API Server schema）"
  python3 - "$dir" <<'PY'
import glob
import os
import sys

import yaml

directory = sys.argv[1]
errors = []
docs = []
for path in sorted(glob.glob(os.path.join(directory, "*.yaml"))):
    with open(path, encoding="utf-8") as handle:
        for index, doc in enumerate(yaml.safe_load_all(handle), 1):
            if doc is None:
                continue
            name = os.path.basename(path)
            if not {"apiVersion", "kind", "metadata"} <= set(doc):
                errors.append("%s#%d: 缺少 apiVersion/kind/metadata" % (name, index))
                continue
            if not doc["metadata"].get("name"):
                errors.append("%s#%d: metadata.name 为空" % (name, index))
                continue
            docs.append((name, doc))

deployments = 0
for name, doc in docs:
    if doc["kind"] != "Deployment":
        continue
    deployments += 1
    dep = "%s/%s" % (name, doc["metadata"]["name"])
    spec = doc["spec"]["template"]["spec"]
    grace = spec.get("terminationGracePeriodSeconds")
    if grace is None or grace < 30:
        errors.append("%s: terminationGracePeriodSeconds 缺失或小于 30（需大于优雅停机窗口）" % dep)
    for container in spec.get("containers", []):
        cname = container.get("name", "?")
        ports = container.get("ports", [])
        names = {p.get("name") for p in ports if p.get("name")}
        numbers = {p.get("containerPort") for p in ports if p.get("containerPort")}
        for probe in ("startupProbe", "readinessProbe", "livenessProbe"):
            body = container.get(probe)
            if not body:
                errors.append("%s/%s: 缺少 %s" % (dep, cname, probe))
                continue
            port = (body.get("httpGet") or {}).get("port")
            if isinstance(port, str) and port not in names:
                errors.append("%s/%s: %s 引用未声明的端口名 %s" % (dep, cname, probe, port))
            if isinstance(port, int) and numbers and port not in numbers:
                errors.append("%s/%s: %s 端口 %d 不在 containerPort 中" % (dep, cname, probe, port))
            if body.get("timeoutSeconds", 1) < 2:
                errors.append("%s/%s: %s 的 timeoutSeconds 小于 2，一次 Full GC 就可能判死" % (dep, cname, probe))

print("[k8s] 解析 %d 个对象，其中 Deployment %d 个" % (len(docs), deployments))
if errors:
    for item in errors:
        print("[k8s] FAILED " + item)
    sys.exit(1)
print("[k8s] OK")
PY
}

STATUS=0
if [ "$K8S_ONLY" -eq 0 ]; then
  echo "== athena 回归验证 =="
  echo "   maven : ${MVN}"
  echo "   目标  : ${SELECT_ARGS:-全量} clean install -P${PROFILES}"
  echo "   日志  : ${LOG}"
  echo

  : > "$LOG" || { echo "无法写入日志文件: $LOG" >&2; exit 2; }

  START_SECONDS=$SECONDS
  "$MVN" -B -P"$PROFILES" $SELECT_ARGS clean install > "$LOG" 2>&1 &
  BUILD_PID=$!
  trap 'kill "$BUILD_PID" 2>/dev/null' INT TERM

  while kill -0 "$BUILD_PID" 2>/dev/null; do
    sleep 5
    if kill -0 "$BUILD_PID" 2>/dev/null && [ -t 1 ]; then
      CURRENT="$(grep -E '^\[INFO\] Building ' "$LOG" | tail -1 | awk '{print $3}')"
      printf '\r   … %-28s %4ss   ' "${CURRENT:-启动中}" "$((SECONDS - START_SECONDS))"
    fi
  done
  wait "$BUILD_PID"
  STATUS=$?
  trap - INT TERM
  printf '\n'

  if [ "$STATUS" -ne 0 ]; then
    echo "===== BUILD FAILURE ($((SECONDS - START_SECONDS))s) ====="
    print_failures
    exit 1
  fi

  echo "===== BUILD SUCCESS ($((SECONDS - START_SECONDS))s) ====="
  print_test_totals
fi

if [ "$RUN_K8S" -eq 0 ]; then
  echo "[k8s] 已按 --no-k8s 跳过清单校验"
  exit 0
fi

check_k8s || exit 1