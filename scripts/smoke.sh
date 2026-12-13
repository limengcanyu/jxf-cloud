#!/usr/bin/env bash
#
# 发布后冒烟：一条命令确认主链路没被这版弄坏。
#
# 用法：
#   ./scripts/smoke.sh --order http://127.0.0.1:8011 [--stock http://127.0.0.1:8031] \
#                      [--prometheus http://127.0.0.1:9090] [--gateway http://127.0.0.1:8091]
#   ./scripts/smoke.sh --self-check          # 用本地桩验证脚本自身（CI 可跑，不需要完整环境）
#
# 断言：订单/库存健康、下单成功、同一 requestNo 重发返回原订单、库存侧确认已扣过（applied=false）、
#       近 10 分钟没有新增 5xx（给了 --prometheus 才查）。
# 退出码：全过 0，任一断言失败 1，参数错误 2。

set -uo pipefail

LOG_DIR="${TMPDIR:-/tmp}/athena-smoke"
mkdir -p "$LOG_DIR"

ORDER_BASE="http://127.0.0.1:8011"
STOCK_BASE=""
PROM_BASE=""
GATEWAY_BASE=""
SELF_CHECK=0
PASS=0
FAIL=0
REQUEST_NO=""

usage() {
  awk 'NR > 2 && /^#/ { sub(/^# ?/, ""); print; next } NR > 2 { exit }' "${BASH_SOURCE[0]}"
}

while [ $# -gt 0 ]; do
  case "$1" in
    --order) ORDER_BASE="${2:?--order 需要一个地址}"; shift 2 ;;
    --stock) STOCK_BASE="${2:?--stock 需要一个地址}"; shift 2 ;;
    --prometheus) PROM_BASE="${2:?--prometheus 需要一个地址}"; shift 2 ;;
    --gateway) GATEWAY_BASE="${2:?--gateway 需要一个地址}"; shift 2 ;;
    --self-check) SELF_CHECK=1; shift ;;
    -h|--help) usage; exit 0 ;;
    *) echo "未知参数：$1" >&2; usage >&2; exit 2 ;;
  esac
done

ok() {
  PASS=$((PASS + 1))
  echo "   [ok] $*"
}

bad() {
  FAIL=$((FAIL + 1))
  echo "   [FAIL] $*"
}

assert_eq() {
  local label="$1" actual="$2" expect="$3"
  if [ "$actual" = "$expect" ]; then ok "$label = $actual"; else bad "$label 期望 ${expect}，实际 ${actual:-<空>}"; fi
}

# 取 JSON 里一个字段，支持 a.b 这样的嵌套；取不到输出空串（断言会把它当失败，而不是脚本崩）
json_get() {
  python3 -c '
import json, sys
try:
    data = json.load(sys.stdin)
except Exception:
    print("")
    raise SystemExit
for key in sys.argv[1].split("."):
    data = data.get(key) if isinstance(data, dict) else None
print("" if data is None else data)
' "$1"
}

# POST JSON，输出「<http 状态码>\t<响应体>」，curl 失败时状态码是 000
post_json() {
  local url="$1" body="$2" out="$LOG_DIR/smoke-response.json" code
  : > "$out"
  code="$(curl -s --max-time 10 -o "$out" -w '%{http_code}' -X POST "$url" \
    -H 'Content-Type: application/json' -d "$body" 2>/dev/null)"
  printf '%s\t%s' "${code:-000}" "$(cat "$out" 2>/dev/null)"
}

check_health() {
  local name="$1" base="$2" out code status
  out="$(curl -s --max-time 10 -o - -w '\n%{http_code}' "$base/actuator/health" 2>/dev/null)"
  code="$(printf '%s' "$out" | tail -1)"
  status="$(printf '%s' "$out" | sed '$d' | json_get status)"
  if [ "$code" = "200" ] && [ "$status" = "UP" ]; then
    ok "$name 健康"
  else
    bad "$name 健康（HTTP ${code}，status=${status:-<空>}）——先看该服务的 /actuator/health 与启动日志"
  fi
}

run_smoke() {
  echo "== 主链路冒烟"
  echo "   订单 : $ORDER_BASE"
  [ -n "$STOCK_BASE" ] && echo "   库存 : $STOCK_BASE"
  [ -n "$PROM_BASE" ] && echo "   Prom : $PROM_BASE"
  [ -n "$GATEWAY_BASE" ] && echo "   网关 : $GATEWAY_BASE"
  echo

  check_health 订单 "$ORDER_BASE"
  [ -n "$STOCK_BASE" ] && check_health 库存 "$STOCK_BASE"
  [ -n "$GATEWAY_BASE" ] && check_health 网关 "$GATEWAY_BASE"

  REQUEST_NO="${REQUEST_NO:-smoke-$(date -u +%Y%m%dT%H%M%SZ)-$$}"
  local payload resp code order_id duplicated replay replay_id replay_dup
  payload="{\"requestNo\":\"${REQUEST_NO}\",\"userId\":\"smoke-user\",\"commodityCode\":\"SKU-SMOKE\",\"count\":1}"

  resp="$(post_json "$ORDER_BASE/order/placeOrder" "$payload")"
  code="$(printf '%s' "$resp" | cut -f1)"
  resp="${resp#*$'\t'}"
  assert_eq "下单 HTTP 状态" "$code" "200"
  assert_eq "下单 code" "$(printf '%s' "$resp" | json_get code)" "0"
  order_id="$(printf '%s' "$resp" | json_get data.orderId)"
  duplicated="$(printf '%s' "$resp" | json_get data.duplicated)"
  if [ -z "$order_id" ] || [ "$order_id" = "None" ]; then
    bad "下单没拿到 orderId（响应：$(printf '%s' "$resp" | head -c 200)）——看该服务日志与 order.created/库存拒绝原因面板"
    order_id=""
  else
    ok "下单 orderId = $order_id"
  fi
  assert_eq "首次下单 duplicated" "$duplicated" "False"

  # 同一 requestNo 重发：发布期间网关重放/客户端重试都会走到这里，只验「能下单」验不出幂等坏了
  replay="$(post_json "$ORDER_BASE/order/placeOrder" "$payload")"
  replay="${replay#*$'\t'}"
  replay_id="$(printf '%s' "$replay" | json_get data.orderId)"
  replay_dup="$(printf '%s' "$replay" | json_get data.duplicated)"
  assert_eq "重发 code" "$(printf '%s' "$replay" | json_get code)" "0"
  if [ -z "$order_id" ]; then
    bad "重发无法比对 orderId：首次没拿到订单号"
    bad "重发无法比对 duplicated：首次没拿到订单号"
  else
    assert_eq "重发 orderId 与首次一致" "$replay_id" "$order_id"
    assert_eq "重发 duplicated" "$replay_dup" "True"
  fi

  # 库存侧对账：用订单自己的幂等键再扣一次，必须 applied=false（说明那一单真的扣过、且没重复扣）
  if [ -n "$STOCK_BASE" ] && [ -n "$order_id" ]; then
    local deduct applied
    deduct="$(post_json "$STOCK_BASE/stock/deduct" \
      "{\"deductNo\":\"order-${order_id}\",\"commodityCode\":\"SKU-SMOKE\",\"count\":1}")"
    deduct="${deduct#*$'\t'}"
    applied="$(printf '%s' "$deduct" | json_get data.applied)"
    assert_eq "库存侧重复扣减 code" "$(printf '%s' "$deduct" | json_get code)" "0"
    assert_eq "库存侧 applied（应为 False）" "$applied" "False"
  fi

  # 5xx：前几步全绿但后台在报错的情况真实存在，这一条把「看不到的坏」也拦下来
  if [ -n "$PROM_BASE" ]; then
    local five_xx
    five_xx="$(curl -s -G --max-time 10 "$PROM_BASE/api/v1/query" \
      --data-urlencode 'query=sum(increase(http_server_requests_seconds_count{status=~"5.."}[10m]))' \
      | python3 -c '
import json, sys
try:
    data = json.load(sys.stdin)["data"]["result"]
except Exception:
    print("")
    raise SystemExit
print(data[0]["value"][1] if data else "0")
')"
    if [ -z "$five_xx" ]; then
      bad "Prometheus 查询失败——确认 --prometheus 指向的是这个环境的 Prometheus"
    else
      assert_eq "近 10 分钟新增 5xx（应为 0）" "${five_xx%%.*}" "0"
    fi
  fi

  echo
  echo "== 冒烟结果：断言 $((PASS + FAIL)) 条，通过 ${PASS}，失败 ${FAIL}"
  [ "$FAIL" -eq 0 ] || {
    echo "   下一步：下单失败看「athena 拒绝与失败」看板的拒绝原因；健康 DOWN 看对应服务日志与 /actuator/health 详情。"
    return 1
  }
  return 0
}

# ---- 自检：用本地桩验证脚本自己的解析与断言 ----

write_stub() {
  cat > "$LOG_DIR/smoke_stub.py" <<'PYSTUB'
import json
import sys
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

port = int(sys.argv[1])
mode = sys.argv[2]
seen = set()


class Handler(BaseHTTPRequestHandler):
    def log_message(self, *args):
        pass

    def send_json(self, code, payload):
        body = json.dumps(payload, ensure_ascii=False).encode()
        self.send_response(code)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def do_GET(self):
        if self.path.startswith("/actuator/health"):
            return self.send_json(200, {"status": "UP"})
        if self.path.startswith("/api/v1/query"):
            return self.send_json(200, {"status": "success", "data": {"resultType": "vector", "result": []}})
        self.send_json(404, {"code": "404"})

    def do_POST(self):
        length = int(self.headers.get("Content-Length") or 0)
        raw = self.rfile.read(length) or b"{}"
        try:
            request = json.loads(raw)
        except Exception:
            request = {}
        if self.path.startswith("/order/placeOrder"):
            if mode == "bad":
                return self.send_json(503, {"code": "503", "message": "库存不足"})
            request_no = request.get("requestNo")
            duplicated = request_no in seen
            seen.add(request_no)
            return self.send_json(200, {"code": "0", "message": "下单成功", "data": {
                "orderId": 1001, "userId": request.get("userId"),
                "commodityCode": request.get("commodityCode"), "count": request.get("count"),
                "money": 5.00, "duplicated": duplicated}})
        if self.path.startswith("/stock/deduct"):
            return self.send_json(200, {"code": "0", "message": "ok", "data": {
                "deductNo": request.get("deductNo"), "commodityCode": request.get("commodityCode"),
                "count": request.get("count"), "remaining": 9, "applied": False}})
        self.send_json(404, {"code": "404"})


ThreadingHTTPServer(("127.0.0.1", port), Handler).serve_forever()
PYSTUB
}

start_stub() {
  local port="$1" mode="$2"
  python3 "$LOG_DIR/smoke_stub.py" "$port" "$mode" >"$LOG_DIR/stub-$mode.log" 2>&1 &
  STUB_PID=$!
  local i
  for i in $(seq 1 25); do
    if curl -s --max-time 2 -o /dev/null "http://127.0.0.1:$port/actuator/health"; then return 0; fi
    sleep 1
  done
  echo "桩服务 25s 内没起来，看 $LOG_DIR/stub-$mode.log" >&2
  return 1
}

stop_stub() {
  if [ -n "${STUB_PID:-}" ]; then
    kill "$STUB_PID" 2>/dev/null
    sleep 1
    kill -9 "$STUB_PID" 2>/dev/null
    wait "$STUB_PID" 2>/dev/null
  fi
  STUB_PID=""
}

self_check() {
  local port=18191 good_fail bad_fail
  write_stub
  trap 'stop_stub' EXIT INT TERM

  echo "== 自检 1/2：好桩必须全绿"
  if ! start_stub "$port" good; then
    echo "自检失败：桩没起来" >&2
    exit 1
  fi
  ORDER_BASE="http://127.0.0.1:$port"
  STOCK_BASE="http://127.0.0.1:$port"
  PROM_BASE="http://127.0.0.1:$port"
  REQUEST_NO="smoke-selfcheck-good"
  PASS=0
  FAIL=0
  run_smoke >/dev/null
  good_fail=$FAIL
  stop_stub

  echo "== 自检 2/2：坏桩（下单 503）必须红"
  start_stub "$port" bad || exit 1
  ORDER_BASE="http://127.0.0.1:$port"
  STOCK_BASE="http://127.0.0.1:$port"
  PROM_BASE=""
  REQUEST_NO="smoke-selfcheck-bad"
  PASS=0
  FAIL=0
  run_smoke >/dev/null
  bad_fail=$FAIL
  stop_stub

  PASS=0
  FAIL=0
  assert_eq "好桩失败条数" "$good_fail" "0"
  if [ "${bad_fail:-0}" -ge 1 ]; then ok "坏桩失败条数 = ${bad_fail}（>= 1）"; else bad "坏桩没有失败断言，说明断言没生效"; fi
  echo "== 自检结果：通过 ${PASS}，失败 ${FAIL}"
  [ "$FAIL" -eq 0 ]
}

if [ "$SELF_CHECK" -eq 1 ]; then
  self_check
  exit $?
fi

run_smoke
exit $?
