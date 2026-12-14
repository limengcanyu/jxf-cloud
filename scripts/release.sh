#!/usr/bin/env bash
#
# 发布编排：静默 → 滚动重启 → 冒烟 → 解除静默，一条命令走完。
#
# 用法：
#   ./scripts/release.sh --application order-service \
#       [--deploy athena-order] [--namespace athena] [--for 30m] [--timeout 300s] \
#       --order http://<gateway>/order 或 http://127.0.0.1:8011 \
#       [--stock http://127.0.0.1:8031] [--prometheus http://127.0.0.1:9090] \
#       [--gateway http://127.0.0.1:8091] [--report-dir logs] \
#       [--alert-url http://127.0.0.1:8085] \
#       [--skip-rollout] [--skip-silence] [--dry-run]
#   ./scripts/release.sh --self-check        # 用假实现把三种剧本跑一遍（不需要集群）
#
# 失败口径（写死，不靠人记）：
#   静默建不上 / 滚动重启失败 → 先撤静默再退出 1（还没动或已回滚，不需要留静默）；
#   冒烟失败 → **保留静默**，打印回滚命令，回滚完再手动 `silence.sh stop`。
#
# 环境变量：KUBECTL / SILENCE_CMD / SMOKE_CMD / CURL 可替换实现（自检用），默认 kubectl 与仓库脚本；
#          ALERTMANAGER_URL 透传给 silence.sh；ALERT_SERVICE_URL 等同于 --alert-url。
# 报告上传：配了 --alert-url 就把冒烟报告 POST 给 alert-service（成功失败都传）；
#          上传失败只在输出里标 [warn]，**不改变发布结论**（结论由冒烟定）。
# 退出码：0 成功，1 流程失败，2 用法错误。

set -uo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
KUBECTL="${KUBECTL:-kubectl}"
SILENCE_CMD="${SILENCE_CMD:-$ROOT_DIR/scripts/silence.sh}"
SMOKE_CMD="${SMOKE_CMD:-$ROOT_DIR/scripts/smoke.sh}"
CURL="${CURL:-curl}"

APPLICATION=""
DEPLOY=""
NAMESPACE="athena"
DURATION="30m"
TIMEOUT="300s"
ORDER_BASE=""
STOCK_BASE=""
PROM_BASE=""
GATEWAY_BASE=""
REPORT_DIR=""
REPORT=""
ALERT_URL="${ALERT_SERVICE_URL:-}"
SKIP_ROLLOUT=0
SKIP_SILENCE=0
DRY_RUN=0
SELF_CHECK=0
SILENCED=0

usage() {
  awk 'NR > 2 && /^#/ { sub(/^# ?/, ""); print; next } NR > 2 { exit }' "${BASH_SOURCE[0]}"
}

die_usage() {
  echo "$*" >&2
  echo "用法：$0 --application <名字> [--deploy <deployment>] [--order <地址>] [--dry-run]（详见 --help）" >&2
  exit 2
}

while [ $# -gt 0 ]; do
  case "$1" in
    --application) APPLICATION="${2:?--application 需要一个名字}"; shift 2 ;;
    --deploy) DEPLOY="${2:?--deploy 需要一个名字}"; shift 2 ;;
    --namespace) NAMESPACE="${2:?--namespace 需要一个名字}"; shift 2 ;;
    --for) DURATION="${2:?--for 需要一个时长}"; shift 2 ;;
    --timeout) TIMEOUT="${2:?--timeout 需要一个时长}"; shift 2 ;;
    --order) ORDER_BASE="${2:?--order 需要一个地址}"; shift 2 ;;
    --stock) STOCK_BASE="${2:?--stock 需要一个地址}"; shift 2 ;;
    --prometheus) PROM_BASE="${2:?--prometheus 需要一个地址}"; shift 2 ;;
    --gateway) GATEWAY_BASE="${2:?--gateway 需要一个地址}"; shift 2 ;;
    --report-dir) REPORT_DIR="${2:?--report-dir 需要一个目录}"; shift 2 ;;
    --alert-url) ALERT_URL="${2:?--alert-url 需要一个地址}"; shift 2 ;;
    --skip-rollout) SKIP_ROLLOUT=1; shift ;;
    --skip-silence) SKIP_SILENCE=1; shift ;;
    --dry-run) DRY_RUN=1; shift ;;
    --self-check) SELF_CHECK=1; shift ;;
    -h|--help) usage; exit 0 ;;
    *) die_usage "未知参数：$1" ;;
  esac
done

step() {
  echo "== $*"
}

# dry-run 只打印，不执行
do_cmd() {
  if [ "$DRY_RUN" -eq 1 ]; then
    echo "   [dry-run] $*"
    return 0
  fi
  "$@"
}

rollback_hint() {
  cat <<EOF
   回滚：
     $KUBECTL -n $NAMESPACE rollout undo deployment/$DEPLOY
     $KUBECTL -n $NAMESPACE rollout status deployment/$DEPLOY --timeout=$TIMEOUT
   回滚完再撤静默：$SILENCE_CMD stop $APPLICATION
   静默到期会自动失效（最多 ${DURATION}），不会永久压住告警。
EOF
}

stop_silence() {
  [ "$SILENCED" -eq 1 ] || return 0
  if do_cmd "$SILENCE_CMD" stop "$APPLICATION"; then
    SILENCED=0
  else
    echo "   撤静默失败：手动执行 $SILENCE_CMD stop ${APPLICATION}（静默最长 $DURATION 后自动失效）" >&2
    return 1
  fi
}

smoke_args() {
  local args=(--order "$ORDER_BASE")
  [ -n "$REPORT" ] && args+=(--report "$REPORT")
  [ -n "$STOCK_BASE" ] && args+=(--stock "$STOCK_BASE")
  [ -n "$PROM_BASE" ] && args+=(--prometheus "$PROM_BASE")
  [ -n "$GATEWAY_BASE" ] && args+=(--gateway "$GATEWAY_BASE")
  printf '%s\n' "${args[@]}"
}

# 报告上传：旁路动作，任何失败都只 warn，不影响发布结论
upload_report() {
  if [ -z "$ALERT_URL" ]; then
    echo "   [skip] 没配 --alert-url / ALERT_SERVICE_URL，报告只留在本地：$REPORT"
    return 0
  fi
  # dry-run 排在文件检查之前：这时冒烟只是被打印，报告文件本来就不存在
  if [ "$DRY_RUN" -eq 1 ]; then
    echo "   [dry-run] $CURL -sS --max-time 5 -X POST $ALERT_URL/release/report?application=$APPLICATION --data-binary @$REPORT"
    return 0
  fi
  if [ ! -s "$REPORT" ]; then
    echo "   [warn] 报告文件不存在或为空（没进监控）：$REPORT" >&2
    return 0
  fi
  local out
  if ! out="$("$CURL" -sS --max-time 5 -X POST "$ALERT_URL/release/report?application=$APPLICATION" \
      -H 'Content-Type: application/json' --data-binary "@$REPORT" 2>&1)"; then
    echo "   [warn] 报告没进监控（上传失败）：${out:-无输出}" >&2
    return 0
  fi
  case "$out" in
    *'"code":"0"'*|*'"code": "0"'*)
      echo "   [ok] 报告已进监控：$ALERT_URL/release/last?application=$APPLICATION" ;;
    *)
      echo "   [warn] 报告没进监控（alert-service 返回）：$out" >&2 ;;
  esac
}

run_release() {
  [ -n "$ORDER_BASE" ] || ORDER_BASE="http://127.0.0.1:8011"
  [ -n "$REPORT_DIR" ] || REPORT_DIR="$ROOT_DIR/logs"
  REPORT="$REPORT_DIR/release-$(printf '%s' "$APPLICATION" | tr '/ ' '--')-$(date -u +%Y%m%dT%H%M%SZ).json"
  if [ -z "$DEPLOY" ]; then
    local base="${APPLICATION#athena-}"
    base="${base%-service}"
    DEPLOY="athena-$base"
  fi

  step "发布 ${APPLICATION}（deploy=${DEPLOY}，ns=${NAMESPACE}，静默 ${DURATION}，超时 ${TIMEOUT}）"
  [ "$DRY_RUN" -eq 1 ] && echo "   [dry-run] 只打印将执行的命令，不动集群"

  if [ "$SKIP_SILENCE" -eq 1 ]; then
    echo "   [skip] 按 --skip-silence 不建静默"
  else
    step "1/6 建静默（${APPLICATION}，${DURATION}）"
    if ! do_cmd "$SILENCE_CMD" start "$APPLICATION" --for "$DURATION"; then
      echo "   静默建不上：先确认 ALERTMANAGER_URL 指向这个栈（curl \$ALERTMANAGER_URL/api/v2/status）。" >&2
      echo "   确认这次不需要静默，再加 --skip-silence 重跑；不动集群，安全。" >&2
      return 1
    fi
    [ "$DRY_RUN" -eq 1 ] || SILENCED=1
  fi

  if [ "$SKIP_ROLLOUT" -eq 1 ]; then
    echo "   [skip] 按 --skip-rollout 不动工作负载（只做静默与冒烟）"
  else
    step "2/6 滚动重启 deployment/$DEPLOY"
    if ! do_cmd "$KUBECTL" -n "$NAMESPACE" rollout restart "deployment/$DEPLOY"; then
      echo "   rollout restart 失败。" >&2
      step "撤静默 $APPLICATION"
      stop_silence
      return 1
    fi
    step "3/6 等待 rollout 完成（timeout=${TIMEOUT}）"
    if ! do_cmd "$KUBECTL" -n "$NAMESPACE" rollout status "deployment/$DEPLOY" --timeout="$TIMEOUT"; then
      echo "   rollout status 失败：新 Pod 没在 $TIMEOUT 内就绪。" >&2
      rollback_hint
      step "撤静默 $APPLICATION"
      stop_silence
      return 1
    fi
  fi

  step "4/6 冒烟"
  local -a args=()
  while IFS= read -r line; do args+=("$line"); done < <(smoke_args)
  if [ "$DRY_RUN" -eq 1 ]; then
    echo "   [dry-run] $SMOKE_CMD ${args[*]}"
  else
    if ! "$SMOKE_CMD" "${args[@]}"; then
      step "5/6 上传冒烟报告（失败的结论也要进监控）"
      upload_report
      echo
      echo "   冒烟没过：**静默先留着**，按上面的下一步提示定位。" >&2
      echo "   冒烟报告：${REPORT}（和回滚记录放一起）" >&2
      rollback_hint
      return 1
    fi
  fi

  step "5/6 上传冒烟报告"
  upload_report

  step "6/6 撤静默 $APPLICATION"
  if [ "$DRY_RUN" -eq 1 ]; then
    echo "   [dry-run] $SILENCE_CMD stop $APPLICATION"
    echo "== 发布完成（dry-run，未执行任何命令）"
    return 0
  fi
  if ! stop_silence; then
    return 1
  fi
  echo "== 发布完成：$APPLICATION 已重启、冒烟通过、静默已解除"
  echo "   冒烟报告：$REPORT"
}

# ---- 自检：假实现 + 三种剧本 ----

assert_eq() {
  local label="$1" actual="$2" expect="$3"
  if [ "$actual" = "$expect" ]; then echo "   [ok] $label"; PASS=$((PASS + 1)); else echo "   [FAIL] $label 期望 ${expect}，实际 ${actual:-<空>}"; FAIL=$((FAIL + 1)); fi
}

assert_contains() {
  local label="$1" file="$2" needle="$3"
  if grep -qF -- "$needle" "$file" 2>/dev/null; then echo "   [ok] $label"; PASS=$((PASS + 1)); else echo "   [FAIL] ${label}（没找到「${needle}」）"; FAIL=$((FAIL + 1)); fi
}

self_check() {
  local tmp fakes log_a log_b log_c code rdir
  tmp="$(mktemp -d "${TMPDIR:-/tmp}/release-selfcheck.XXXXXX")"
  fakes="$tmp/bin"
  rdir="$tmp/reports"
  mkdir -p "$fakes" "$rdir"

  cat > "$fakes/kubectl" <<'FAKE'
#!/usr/bin/env bash
echo "kubectl $*" >> "${FAKE_LOG:?}"
exit 0
FAKE
  cat > "$fakes/silence.sh" <<'FAKE'
#!/usr/bin/env bash
echo "silence $*" >> "${FAKE_LOG:?}"
case "$1" in
  start) echo "静默已生效" ;;
  stop) echo "已解除 1 条" ;;
esac
exit 0
FAKE
  cat > "$fakes/smoke.sh" <<'FAKE'
#!/usr/bin/env bash
echo "smoke $*" >> "${FAKE_LOG:?}"
# 收到 --report 就照着真实冒烟写一份报告，供上传段使用
report=""
prev=""
for a in "$@"; do
  [ "$prev" = "--report" ] && report="$a"
  prev="$a"
done
if [ -n "$report" ]; then
  mkdir -p "$(dirname "$report")"
  printf '{"ok":true,"assertions":{"passed":11,"failed":0}}\n' > "$report"
fi
echo "== 冒烟结果：断言 11 条，通过 11，失败 0"
exit "${FAKE_SMOKE_EXIT:-0}"
FAKE
  cat > "$fakes/curl" <<'FAKE'
#!/usr/bin/env bash
echo "curl $*" >> "${FAKE_LOG:?}"
echo '{"code":"0","message":"ok","data":{}}'
exit "${FAKE_CURL_EXIT:-0}"
FAKE
  chmod +x "$fakes"/*

  PASS=0
  FAIL=0

  echo "== 自检 1/3：全绿（start → restart → status → smoke → upload → stop）"
  log_a="$tmp/a.log"
  : > "$log_a"
  code=0
  KUBECTL="$fakes/kubectl" SILENCE_CMD="$fakes/silence.sh" SMOKE_CMD="$fakes/smoke.sh" \
    CURL="$fakes/curl" FAKE_LOG="$log_a" \
    "$0" --application order-service --for 30m --order http://127.0.0.1:1 \
    --report-dir "$rdir" --alert-url http://127.0.0.1:18085 \
    >"$tmp/a.out" 2>&1 || code=$?
  assert_eq "全绿退出码" "$code" "0"
  assert_contains "建了静默" "$log_a" "silence start order-service --for 30m"
  assert_contains "滚动重启" "$log_a" "rollout restart deployment/athena-order"
  assert_contains "等了 rollout status" "$log_a" "rollout status deployment/athena-order"
  assert_contains "跑了冒烟" "$log_a" "smoke --order http://127.0.0.1:1"
  assert_contains "冒烟带 --report" "$log_a" "--report $rdir/release-order-service-"
  assert_contains "撤了静默" "$log_a" "silence stop order-service"
  assert_contains "报告 POST 到 alert-service" "$log_a" \
    "curl -sS --max-time 5 -X POST http://127.0.0.1:18085/release/report?application=order-service"
  assert_contains "上传用的是刚写的报告文件" "$log_a" "--data-binary @$rdir/release-order-service-"
  assert_contains "上传结果有回执" "$tmp/a.out" "[ok] 报告已进监控"
  local line_start line_restart line_smoke line_curl line_stop
  line_start="$(grep -n "silence start" "$log_a" | head -1 | cut -d: -f1)"
  line_restart="$(grep -n "rollout restart" "$log_a" | head -1 | cut -d: -f1)"
  line_smoke="$(grep -n "^smoke " "$log_a" | head -1 | cut -d: -f1)"
  line_curl="$(grep -n "^curl " "$log_a" | head -1 | cut -d: -f1)"
  line_stop="$(grep -n "silence stop" "$log_a" | head -1 | cut -d: -f1)"
  if [ -n "$line_start" ] && [ -n "$line_restart" ] && [ -n "$line_smoke" ] && [ -n "$line_curl" ] && [ -n "$line_stop" ] \
    && [ "$line_start" -lt "$line_restart" ] && [ "$line_restart" -lt "$line_smoke" ] \
    && [ "$line_smoke" -lt "$line_curl" ] && [ "$line_curl" -lt "$line_stop" ]; then
    echo "   [ok] 调用顺序正确（静默→重启→冒烟→上传→撤静默）"; PASS=$((PASS + 1))
  else
    echo "   [FAIL] 调用顺序不对（start=$line_start restart=$line_restart smoke=$line_smoke curl=$line_curl stop=${line_stop}）"; FAIL=$((FAIL + 1))
  fi

  echo "== 自检 2/3：冒烟失败（必须保留静默 + 给回滚命令）"
  log_b="$tmp/b.log"
  : > "$log_b"
  code=0
  KUBECTL="$fakes/kubectl" SILENCE_CMD="$fakes/silence.sh" SMOKE_CMD="$fakes/smoke.sh" \
    CURL="$fakes/curl" FAKE_LOG="$log_b" FAKE_SMOKE_EXIT=1 \
    "$0" --application order-service --order http://127.0.0.1:1 \
    --report-dir "$rdir" --alert-url http://127.0.0.1:18085 \
    >"$tmp/b.out" 2>&1 || code=$?
  assert_eq "冒烟失败退出码" "$code" "1"
  if grep -q "silence stop" "$log_b"; then
    echo "   [FAIL] 冒烟失败却撤了静默"; FAIL=$((FAIL + 1))
  else
    echo "   [ok] 冒烟失败保留静默"; PASS=$((PASS + 1))
  fi
  assert_contains "提示先回滚" "$tmp/b.out" "静默先留着"
  assert_contains "给了 rollout undo" "$tmp/b.out" "rollout undo deployment/athena-order"
  assert_contains "冒烟失败也把报告传了上去" "$log_b" "/release/report?application=order-service"

  echo "== 自检 3/3：--dry-run（一个外部命令都不许执行）"
  log_c="$tmp/c.log"
  : > "$log_c"
  code=0
  KUBECTL="$fakes/kubectl" SILENCE_CMD="$fakes/silence.sh" SMOKE_CMD="$fakes/smoke.sh" \
    CURL="$fakes/curl" FAKE_LOG="$log_c" \
    "$0" --application order-service --order http://127.0.0.1:1 --dry-run \
    --report-dir "$rdir" --alert-url http://127.0.0.1:18085 \
    >"$tmp/c.out" 2>&1 || code=$?
  assert_eq "dry-run 退出码" "$code" "0"
  if [ -s "$log_c" ]; then
    echo "   [FAIL] dry-run 执行了外部命令：$(tr '\n' ';' < "$log_c")"; FAIL=$((FAIL + 1))
  else
    echo "   [ok] dry-run 未执行外部命令"; PASS=$((PASS + 1))
  fi
  assert_contains "dry-run 也打印报告路径" "$tmp/c.out" "--report $rdir/release-order-service-"
  assert_contains "dry-run 打印了计划" "$tmp/c.out" "[dry-run] $fakes/smoke.sh --order"
  assert_contains "dry-run 打印上传计划" "$tmp/c.out" "[dry-run] $fakes/curl -sS --max-time 5 -X POST"

  rm -rf "$tmp"
  echo "== 自检结果：通过 ${PASS}，失败 ${FAIL}"
  [ "$FAIL" -eq 0 ]
}

if [ "$SELF_CHECK" -eq 1 ]; then
  self_check
  exit $?
fi

[ -n "$APPLICATION" ] || die_usage "缺 --application"
run_release
exit $?
