#!/usr/bin/env bash
#
# 运维演练：把 docs/runbook.md 里最危险的几段操作 + 告警链路（回执 / 通知 / 通知重投与留存 / 静默）+ 发布记录端到端跑一遍。
#
# 用法：
#   ./scripts/drill.sh                      # 全部段依次跑（名单见 --help 末尾，或下面的 ALL_DRILLS）
#   ./scripts/drill.sh <段名> [段名 ...]     # 只跑点名的段
#
# 前置：Docker、Java 21+、已构建的 services/*/target/*-execute.jar 与 monitor/athena-alert-service/target/*-execute.jar。
# 端口：18401 MySQL、19092 Kafka、18011 order、18031 stock、18021 point、18085 alert、
#       19094 alertmanager、19093 webhook、19095 通知桩（与日常探针错开）。
# 退出码：全部断言通过为 0，任何一条失败为 1。

set -uo pipefail

# 演练段名的唯一名单：默认全跑取它、--help 打印它、门禁 check_drill_segments.py 拿它
# 对文档。段名到函数名是机械映射（连字符换下划线，前缀 drill_），所以不需要再写一遍
# case 分发——分发时用 declare -F 判函数在不在，写错段名与原来「未知演练」退出码一致。
ALL_DRILLS=(
  order-archive-recovery
  stock-archive-trigger
  point-expire-trigger
  outbox-replay
  alert-receipt
  alert-notify
  alert-notify-chain
  silence-window
  release-report
)

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
# 本仓容器的归属标识，与 verify.sh 的 OWN_TC_LABEL、Java 侧 Testcontainers 的
# `.withLabel("io.jxf.project", "jxf-cloud")` 是同一份事实。没有它的容器按本仓口径
# （`docker ps -aq --filter label=io.jxf.project=jxf-cloud`）根本看不见，演练被中断后
# 只剩名字前缀能找回来——机器重启或换人接手时就找不回来了。
OWN_LABEL="io.jxf.project=jxf-cloud"
OWN_ROLE_LABEL="io.jxf.role=drill"
MYSQL_CONTAINER="athena-drill-mysql"
MYSQL_PORT=18401
KAFKA_CONTAINER="athena-drill-kafka"
KAFKA_PORT=19092
ALERTMANAGER_CONTAINER="athena-drill-alertmanager"
ALERTMANAGER_PORT=19094
WEBHOOK_PORT=19093
NOTIFY_PORT=19095
MYSQL_PASSWORD=root
LOG_DIR="${TMPDIR:-/tmp}/athena-drill"
PIDS=()
PASS=0
FAIL=0
DRILL_NO=0
DRILL_TOTAL=0

usage() {
  awk 'NR > 2 && /^#/ { sub(/^# ?/, ""); print; next } NR > 2 { exit }' "${BASH_SOURCE[0]}"
  echo
  echo "演练段名（${#ALL_DRILLS[@]} 段）："
  printf '  %s\n' "${ALL_DRILLS[@]}"
}

DRILLS=()
while [ $# -gt 0 ]; do
  case "$1" in
    -h|--help) usage; exit 0 ;;
    *) DRILLS+=("$1"); shift ;;
  esac
done
if [ ${#DRILLS[@]} -eq 0 ]; then
  DRILLS=("${ALL_DRILLS[@]}")
fi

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
  if [ "$actual" = "$expect" ]; then ok "$label = $actual"; else bad "$label 期望 ${expect}，实际 $actual"; fi
}

assert_ge() {
  local label="$1" actual="$2" floor="$3"
  if [ -n "$actual" ] && [ "$actual" -ge "$floor" ] 2>/dev/null; then
    ok "$label = ${actual}（>= ${floor}）"
  else
    bad "$label 期望 >= ${floor}，实际 $actual"
  fi
}

stop_services() {
  local pid
  for pid in "${PIDS[@]:-}"; do
    [ -n "$pid" ] || continue
    kill -9 "$pid" 2>/dev/null
    wait "$pid" 2>/dev/null
  done
  PIDS=()
}

cleanup() {
  stop_services
  # 先按 label 收（这一轮可能换了容器名，或者上一次的中断留下了别的名字），再按名字兜底。
  # 只认本仓 label + 本演练角色的容器：同机的 asura-* / yc-* / yichen-* 一个都不许碰。
  docker rm -f $(docker ps -aq --filter "label=${OWN_LABEL}" --filter "label=${OWN_ROLE_LABEL}" \
    2>/dev/null) >/dev/null 2>&1 || true
  docker rm -f "$MYSQL_CONTAINER" "$KAFKA_CONTAINER" "$ALERTMANAGER_CONTAINER" >/dev/null 2>&1
  rm -rf "$ROOT_DIR/logs" "$ROOT_DIR"/services/*/logs
}

trap cleanup EXIT INT TERM

require() {
  command -v "$1" >/dev/null 2>&1 || { echo "缺少命令：$1" >&2; exit 2; }
}

jar_of() {
  local module="$1"
  local jar
  jar=$(ls "$ROOT_DIR/services/$module/target/"*-execute.jar \
    "$ROOT_DIR/monitor/$module/target/"*-execute.jar 2>/dev/null | head -1)
  if [ -z "$jar" ]; then
    echo "找不到 $module 的 execute jar，先构建：./scripts/verify.sh -m $module" >&2
    exit 2
  fi
  printf '%s' "$jar"
}

mysql_q() {
  local db="$1" sql="$2"
  docker exec "$MYSQL_CONTAINER" mysql -uroot -p"$MYSQL_PASSWORD" -N -B "$db" -e "$sql" 2>/dev/null
}

mysql_file() {
  local db="$1" file="$2"
  docker exec -i "$MYSQL_CONTAINER" mysql -uroot -p"$MYSQL_PASSWORD" "$db" < "$file" 2>/dev/null
}

start_mysql() {
  echo "== 启动 MySQL（${MYSQL_PORT}）"
  docker rm -f "$MYSQL_CONTAINER" >/dev/null 2>&1
  docker run -d --name "$MYSQL_CONTAINER" \
    --label "$OWN_LABEL" --label "$OWN_ROLE_LABEL" \
    -e MYSQL_ROOT_PASSWORD="$MYSQL_PASSWORD" \
    -p "$MYSQL_PORT":3306 mysql:8.4 >/dev/null || { echo "起不来 MySQL 容器" >&2; exit 2; }
  local i
  for i in $(seq 1 40); do
    if mysql_q mysql "SELECT 1" | grep -q 1; then
      # ping 成功不代表初始化完成，再等一次真实查询稳定
      sleep 3
      if mysql_q mysql "SELECT 1" | grep -q 1; then
        echo "   MySQL 就绪"
        return 0
      fi
    fi
    sleep 3
  done
  echo "MySQL 60s 内没就绪" >&2
  exit 2
}

start_service() {
  local name="$1" module="$2" port="$3"
  shift 3
  local jar log
  jar="$(jar_of "$module")"
  log="$LOG_DIR/$name.log"
  mkdir -p "$LOG_DIR"
  env "$@" DB_HOST=127.0.0.1 DB_PORT="$MYSQL_PORT" DB_USERNAME=root DB_PASSWORD="$MYSQL_PASSWORD" \
    nohup java -jar "$jar" --server.port="$port" --eureka.client.enabled=false --seata.enabled=false \
    > "$log" 2>&1 &
  PIDS+=("$!")
  local i
  for i in $(seq 1 60); do
    if [ "$(curl -s -o /dev/null -w '%{http_code}' "http://127.0.0.1:$port/actuator/health" 2>/dev/null)" = "200" ]; then
      echo "   服务 $name 就绪（:${port}）"
      return 0
    fi
    sleep 2
  done
  echo "服务 $name 120s 内没起来，日志：$log" >&2
  tail -20 "$log" >&2
  exit 2
}

# 从 docs/runbook.md 里取一条带 `# drill: <tag>` 标记的命令并执行：演练用的就是手册里的命令，
# 手册改错（比如少了 Content-Type、参数写成 body）演练立刻失败。
runbook_cmd() {
  local tag="$1" port="$2" cmd
  cmd="$(awk -v tag="# drill: $tag" '$0 == tag {found=1; next} found && NF {print; exit}' \
    "$ROOT_DIR/docs/runbook.md")"
  if [ -z "$cmd" ]; then
    echo "docs/runbook.md 里找不到演练命令：$tag" >&2
    exit 2
  fi
  PORT="$port" bash -c "$cmd"
}

get() {
  curl -s "http://127.0.0.1:$1/actuator/$2"
}

json_field() {
  python3 -c 'import json,sys; print(json.load(sys.stdin).get(sys.argv[1]))' "$1"
}

# 从 /actuator/prometheus 取一个指标的值。第二个参数是名字前缀，第三个（可选）是标签片段。
# 标签不能拼进前缀里：Micrometer 按字母序排标签，status 不一定紧跟在花括号后面。
# 整数会去掉 .0：指标文本永远是浮点，1.0 和 1 比会假红。
metric_value() {
  local port="$1" prefix="$2" tag="${3:-}"
  curl -s "http://127.0.0.1:$port/actuator/prometheus" \
    | awk -v p="$prefix" -v t="$tag" \
      'index($1, p) == 1 && (t == "" || index($1, t) > 0) { v = $2; sub(/\.0$/, "", v); print v; exit }'
}

start_kafka() {
  echo "== 启动 Kafka（${KAFKA_PORT}，单节点 KRaft）"
  docker rm -f "$KAFKA_CONTAINER" >/dev/null 2>&1
  docker run -d --name "$KAFKA_CONTAINER" -p "$KAFKA_PORT":9092 \
    --label "$OWN_LABEL" --label "$OWN_ROLE_LABEL" \
    -e KAFKA_NODE_ID=1 \
    -e KAFKA_PROCESS_ROLES=broker,controller \
    -e KAFKA_LISTENERS=INTERNAL://:29092,EXTERNAL://:9092,CONTROLLER://:9093 \
    -e KAFKA_ADVERTISED_LISTENERS=INTERNAL://localhost:29092,EXTERNAL://127.0.0.1:${KAFKA_PORT} \
    -e KAFKA_CONTROLLER_LISTENER_NAMES=CONTROLLER \
    -e KAFKA_LISTENER_SECURITY_PROTOCOL_MAP=INTERNAL:PLAINTEXT,EXTERNAL:PLAINTEXT,CONTROLLER:PLAINTEXT \
    -e KAFKA_CONTROLLER_QUORUM_VOTERS=1@localhost:9093 \
    -e KAFKA_INTER_BROKER_LISTENER_NAME=INTERNAL \
    -e KAFKA_OFFSETS_TOPIC_REPLICATION_FACTOR=1 \
    -e KAFKA_TRANSACTION_STATE_LOG_REPLICATION_FACTOR=1 \
    -e KAFKA_TRANSACTION_STATE_LOG_MIN_ISR=1 \
    -e KAFKA_GROUP_INITIAL_REBALANCE_DELAY_MS=0 \
    apache/kafka:3.9.1 >/dev/null || { echo "起不来 Kafka 容器" >&2; exit 2; }
  local i
  for i in $(seq 1 40); do
    if docker exec "$KAFKA_CONTAINER" /opt/kafka/bin/kafka-topics.sh \
      --bootstrap-server localhost:29092 --list >/dev/null 2>&1; then
      echo "   Kafka 就绪"
      return 0
    fi
    sleep 3
  done
  echo "Kafka 120s 内没就绪" >&2
  exit 2
}

drill_order_archive_recovery() {
  echo
  echo "== 演练 ${DRILL_NO}/${DRILL_TOTAL}：订单归档失败 → 恢复表 → 手动触发"
  mysql_file seata_order "$ROOT_DIR/docs/sql/order.sql"
  mysql_q seata_order "RENAME TABLE order_request TO order_request_offline"
  if [ "$(mysql_q seata_order 'SHOW TABLES LIKE "order_request"')" = "" ]; then
    ok "启动前 order_request 已改名（归档必然失败）"
  else
    bad "改名没生效"
  fi
  mysql_q seata_order "INSERT INTO order_request_offline(request_no, order_id, created_at) VALUES \
    ('drill-old', 9001, NOW() - INTERVAL 40 DAY), \
    ('drill-new', 9002, NOW() - INTERVAL 10 DAY), \
    ('drill-unfilled', NULL, NOW() - INTERVAL 40 DAY)"

  start_service drill-order athena-order-service 18011 \
    ATHENA_ORDER_REQUEST_ARCHIVE_ENABLED=true \
    ATHENA_ORDER_REQUEST_ARCHIVE_ADMIN_ENABLED=true \
    MANAGEMENT_ENDPOINTS_WEB_EXPOSURE_INCLUDE=health,info,metrics,prometheus,order-request-archive

  local body success failed
  body="$(runbook_cmd "order-request-archive POST" 18011)"
  success="$(printf '%s' "$body" | json_field success)"
  assert_eq "表不存在时触发 success" "$success" "False"

  sleep 1
  failed="$(get 18011 order-request-archive | json_field failedRounds)"
  assert_ge "失败轮数 failedRounds" "$failed" "1"

  mysql_q seata_order "RENAME TABLE order_request_offline TO order_request"
  ok "按手册恢复表名"

  body="$(runbook_cmd "order-request-archive POST" 18011)"
  success="$(printf '%s' "$body" | json_field success)"
  assert_eq "恢复后触发 success" "$success" "True"
  assert_eq "恢复后本轮删除行数 deleted" "$(printf '%s' "$body" | json_field deleted)" "1"

  assert_eq "库里剩余行数" "$(mysql_q seata_order 'SELECT COUNT(*) FROM order_request')" "2"
  assert_eq "窗口内行仍在" "$(mysql_q seata_order "SELECT COUNT(*) FROM order_request WHERE request_no='drill-new'")" "1"
  assert_eq "占号未回填行仍在" "$(mysql_q seata_order "SELECT COUNT(*) FROM order_request WHERE request_no='drill-unfilled'")" "1"
  assert_eq "窗口外已回填行已删" "$(mysql_q seata_order "SELECT COUNT(*) FROM order_request WHERE request_no='drill-old'")" "0"

  local failed_metric
  failed_metric="$(curl -s http://127.0.0.1:18011/actuator/prometheus | grep 'athena_order_request_archive_total{.*result="failed"' | tail -1 | awk '{print $NF}')"
  assert_ge "指标 result=failed" "${failed_metric%%.*}" "1"
}

drill_stock_archive_trigger() {
  echo
  echo "== 演练 ${DRILL_NO}/${DRILL_TOTAL}：库存归档手动触发"
  mysql_file seata_stock "$ROOT_DIR/docs/sql/stock.sql"
  mysql_q seata_stock "INSERT INTO stock_deduct(deduct_no, commodity_code, count, created_at) VALUES \
    ('drill-old', 'SKU-DRILL', 1, NOW() - INTERVAL 40 DAY), \
    ('drill-new', 'SKU-DRILL', 1, NOW() - INTERVAL 10 DAY)"

  start_service drill-stock athena-stock-service 18031 \
    ATHENA_STOCK_DEDUCT_ARCHIVE_ENABLED=true \
    ATHENA_STOCK_DEDUCT_ARCHIVE_ADMIN_ENABLED=true \
    MANAGEMENT_ENDPOINTS_WEB_EXPOSURE_INCLUDE=health,info,metrics,prometheus,stock-deduct-archive

  local body
  body="$(runbook_cmd "stock-deduct-archive POST" 18031)"
  assert_eq "触发 success" "$(printf '%s' "$body" | json_field success)" "True"
  assert_eq "本轮删除行数 deleted" "$(printf '%s' "$body" | json_field deleted)" "1"
  assert_eq "表行数 rows" "$(printf '%s' "$body" | json_field rows)" "1"
  assert_eq "库里剩余行数" "$(mysql_q seata_stock 'SELECT COUNT(*) FROM stock_deduct')" "1"
  assert_eq "剩下的是窗口内那行" "$(mysql_q seata_stock "SELECT deduct_no FROM stock_deduct")" "drill-new"
}

drill_point_expire_trigger() {
  echo
  echo "== 演练 ${DRILL_NO}/${DRILL_TOTAL}：积分过期手动触发"
  mysql_file seata_point "$ROOT_DIR/docs/sql/point.sql"
  mysql_q seata_point "INSERT INTO point_tbl(point_code, count) VALUES ('drill-user', 60)"
  mysql_q seata_point "INSERT INTO point_lot(point_code, message_id, count, remaining, expire_at, created_at) \
    VALUES ('drill-user', 'drill-lot-1', 60, 60, NOW() - INTERVAL 1 DAY, NOW() - INTERVAL 400 DAY)"

  start_service drill-point athena-point-service 18021 \
    ATHENA_POINT_EXPIRY_ENABLED=true \
    ATHENA_POINT_EXPIRY_ADMIN_ENABLED=true \
    MANAGEMENT_ENDPOINTS_WEB_EXPOSURE_INCLUDE=health,info,metrics,prometheus,point-expiry

  local body
  body="$(runbook_cmd "point-expiry POST" 18021)"
  assert_eq "触发 success" "$(printf '%s' "$body" | json_field success)" "True"
  assert_eq "过期批次数 expiredBatches" "$(printf '%s' "$body" | json_field expiredBatches)" "1"
  assert_eq "批次剩余已清零" "$(mysql_q seata_point 'SELECT remaining FROM point_lot')" "0"
  assert_eq "余额已扣到 0" "$(mysql_q seata_point "SELECT count FROM point_tbl WHERE point_code='drill-user'")" "0"
  assert_eq "写了一条 -60 的过期流水" "$(mysql_q seata_point "SELECT count FROM point_flow WHERE message_id LIKE 'point-expire:%'")" "-60"
}

drill_outbox_replay() {
  echo
  echo "== 演练 ${DRILL_NO}/${DRILL_TOTAL}：outbox 死信重投（replayAllDead）"
  start_kafka
  mysql_file seata_order "$ROOT_DIR/docs/sql/order.sql"
  mysql_file seata_order "$ROOT_DIR/docs/sql/reliable-message.sql"
  mysql_q seata_order "INSERT INTO athena_outbox_message(message_id, topic, payload, status, retry_count, next_retry_at, last_error, created_at, updated_at) VALUES \
    ('drill-dead-1', 'order.created', '{\"orderId\":990001,\"userId\":\"drill-user\",\"commodityCode\":\"SKU-DRILL\",\"count\":1}', 'FAILED', 3, NOW(3), 'drill: 下游 500', NOW(3), NOW(3))"

  start_service drill-outbox athena-order-service 18011 \
    ATHENA_RELIABLE_MESSAGE_ADMIN_ENABLED=true \
    KAFKA_BOOTSTRAP_SERVERS=127.0.0.1:${KAFKA_PORT} \
    MANAGEMENT_ENDPOINTS_WEB_EXPOSURE_INCLUDE=health,info,metrics,prometheus,outbox

  local overview body
  overview="$(get 18011 outbox)"
  assert_eq "重投前死信条数 failed" "$(printf '%s' "$overview" | json_field failed)" "1"

  body="$(runbook_cmd "outbox POST" 18011)"
  assert_eq "重投请求条数 requested" "$(printf '%s' "$body" | json_field requested)" "1"
  assert_eq "实际放回队列条数 replayed" "$(printf '%s' "$body" | json_field replayed)" "1"

  local i sent failed
  sent=0
  failed=1
  for i in $(seq 1 20); do
    overview="$(get 18011 outbox)"
    sent="$(printf '%s' "$overview" | json_field sent)"
    failed="$(printf '%s' "$overview" | json_field failed)"
    [ "$sent" = "1" ] && [ "$failed" = "0" ] && break
    sleep 2
  done
  assert_eq "重投后已发送 sent" "$sent" "1"
  assert_eq "重投后死信 failed" "$failed" "0"
  assert_eq "库里状态已是 SENT" "$(mysql_q seata_order "SELECT status FROM athena_outbox_message WHERE message_id='drill-dead-1'")" "SENT"

  body="$(runbook_cmd "outbox POST" 18011)"
  assert_eq "重复重投 requested" "$(printf '%s' "$body" | json_field requested)" "0"
  assert_eq "重复重投 replayed" "$(printf '%s' "$body" | json_field replayed)" "0"

  local delivered
  delivered="$(docker exec "$KAFKA_CONTAINER" /opt/kafka/bin/kafka-console-consumer.sh \
    --bootstrap-server localhost:29092 --topic order.created --from-beginning \
    --max-messages 5 --timeout-ms 15000 2>/dev/null | grep -c .)"
  assert_eq "Kafka 上 order.created 的消息条数" "$delivered" "1"
}

# 起一套「仓库配置 + 本地接收端」的 Alertmanager：分组、压制、模板全用仓库原文，
# 只把消息发到本机 HTTP 接收端。用 msteams 而不是 webhook —— webhook 只发原始 JSON、不渲染模板。
start_alertmanager() {
  local dir="$LOG_DIR/alertmanager" inbox="$LOG_DIR/alertmanager-webhook.jsonl"
  rm -rf "$dir"
  mkdir -p "$dir/templates"
  cp "$ROOT_DIR/deploy/monitoring/alertmanager/alertmanager.yml" "$dir/alertmanager.yml"
  cp "$ROOT_DIR"/deploy/monitoring/alertmanager/templates/*.tmpl "$dir/templates/"
  : > "$inbox"
  # 上一轮演练异常退出可能留着接收端进程，占着端口会让这一轮的接收端根本起不来
  lsof -ti "tcp:${WEBHOOK_PORT}" 2>/dev/null | xargs -r kill -9 2>/dev/null

  python3 - "$dir/alertmanager.yml" "$WEBHOOK_PORT" <<'PYAM'
import sys
import yaml

path, port = sys.argv[1], sys.argv[2]
with open(path, encoding="utf-8") as handle:
    config = yaml.safe_load(handle)
config["route"]["receiver"] = "drill-webhook"
config["route"]["group_wait"] = "5s"
config["route"]["routes"] = []
config["receivers"].append(
    {
        "name": "drill-webhook",
        "msteams_configs": [
            {
                "webhook_url": "http://host.docker.internal:%s/alerts" % port,
                "title": '{{ template "athena.subject" . }}',
                "text": '{{ template "athena.body" . }}',
            }
        ],
    }
)
with open(path, "w", encoding="utf-8") as handle:
    yaml.safe_dump(config, handle, allow_unicode=True, sort_keys=False)
PYAM

  python3 - "$WEBHOOK_PORT" "$inbox" <<'PYHOOK' &
import http.server
import sys

port, inbox = int(sys.argv[1]), sys.argv[2]


class Handler(http.server.BaseHTTPRequestHandler):
    def do_POST(self):  # noqa: N802 - 基类要求驼峰
        length = int(self.headers.get("Content-Length") or 0)
        body = self.rfile.read(length).decode("utf-8", "replace")
        with open(inbox, "a", encoding="utf-8") as handle:
            handle.write(body.replace("\n", "\\n") + "\n")
        self.send_response(200)
        self.end_headers()

    def log_message(self, *args):  # noqa: D401 - 静音访问日志
        return


http.server.HTTPServer(("127.0.0.1", port), Handler).serve_forever()
PYHOOK
  PIDS+=($!)

  docker rm -f "$ALERTMANAGER_CONTAINER" >/dev/null 2>&1
  # 镜像 tag 只从 compose 读，与 verify.sh 的 amtool 校验用同一个版本
  local am_image
  am_image="$("$ROOT_DIR/scripts/monitoring_image.sh" alertmanager)" || {
    echo "从 compose 读不到 alertmanager 的镜像" >&2
    return 1
  }
  docker run -d --name "$ALERTMANAGER_CONTAINER" \
    --label "$OWN_LABEL" --label "$OWN_ROLE_LABEL" \
    -p "127.0.0.1:${ALERTMANAGER_PORT}:9093" \
    --add-host=host.docker.internal:host-gateway \
    -v "$dir/alertmanager.yml:/etc/alertmanager/alertmanager.yml:ro" \
    -v "$dir/templates:/etc/alertmanager/templates:ro" \
    "$am_image" \
    --config.file=/etc/alertmanager/alertmanager.yml --storage.path=/tmp/am >/dev/null

  local i
  for i in $(seq 1 30); do
    curl -sf "http://127.0.0.1:${ALERTMANAGER_PORT}/-/ready" >/dev/null && return 0
    sleep 1
  done
  docker logs "$ALERTMANAGER_CONTAINER" 2>&1 | tail -10
  return 1
}

# 往 Alertmanager 自己的 API 注入一条告警；返回 HTTP 状态码
post_alert() {
  local alertname="$1" application="$2" runbook_url="${3:-}"
  local annotations="\"summary\":\"演练注入\",\"description\":\"演练注入的告警\""
  [ -n "$runbook_url" ] && annotations="${annotations},\"runbook_url\":\"${runbook_url}\""
  curl -s -o /dev/null -w '%{http_code}' -X POST \
    -H 'Content-Type: application/json' \
    "http://127.0.0.1:${ALERTMANAGER_PORT}/api/v2/alerts" \
    -d "[{\"labels\":{\"alertname\":\"${alertname}\",\"severity\":\"warning\",\"application\":\"${application}\"},\"annotations\":{${annotations}},\"startsAt\":\"$(date -u +%Y-%m-%dT%H:%M:%SZ)\"}]"
}

# 等通知落到接收端，最多 $1 秒
wait_notification() {
  local seconds="$1" inbox="$LOG_DIR/alertmanager-webhook.jsonl" i
  for i in $(seq 1 "$seconds"); do
    [ -s "$inbox" ] && return 0
    sleep 1
  done
  [ -s "$inbox" ]
}

# 告警回执与通知链路两段共用同一个 alert 库，都断言绝对行数。清掉上一段留下的行，
# 让两段既能一起跑、也能单独跑（运维真按单段排查时不会因为别段的残留而红）。
reset_alert_tables() {
  mysql_q alert "DELETE FROM alert_notify_retry" >/dev/null
  mysql_q alert "DELETE FROM alert_ack" >/dev/null
  mysql_q alert "DELETE FROM alert_event" >/dev/null
}

drill_alert_receipt() {
  echo
  echo "== 演练 ${DRILL_NO}/${DRILL_TOTAL}：告警回执（webhook 落库 → 确认 → 指标归零）"
  mysql_q mysql "CREATE DATABASE IF NOT EXISTS alert"
  mysql_file alert "$ROOT_DIR/docs/sql/reliable-message.sql"
  mysql_file alert "$ROOT_DIR/docs/sql/alert.sql"
  reset_alert_tables

  # 只验回执，不连 Kafka：关掉消费者，否则容器里没有 broker 会一直重连刷日志
  start_service drill-alert athena-alert-service 18085 \
    DB_USERNAME=root DB_PASSWORD="$MYSQL_PASSWORD" \
    SPRING_KAFKA_LISTENER_AUTO_STARTUP=false

  local base="http://127.0.0.1:18085" starts ends payload resolved body
  starts="$(date -u +%Y-%m-%dT%H:%M:%SZ)"
  payload="{\"version\":\"4\",\"status\":\"firing\",\"groupKey\":\"{}:{alertname=\\\"AthenaOutboxDeadLetters\\\"}\",\"alerts\":[{\"status\":\"firing\",\"labels\":{\"alertname\":\"AthenaOutboxDeadLetters\",\"severity\":\"warning\",\"application\":\"order-service\"},\"annotations\":{\"summary\":\"演练：本地消息表出现死信\",\"runbook_url\":\"https://github.com/limengcanyu/jxf-cloud/blob/2025.1.x/docs/runbook.md#alert-athenaoutboxdeadletters\"},\"startsAt\":\"${starts}\",\"endsAt\":null,\"fingerprint\":\"drill-fp-1\"}]}"

  body="$(curl -s -X POST "$base/alertByAlertmanager" -H 'Content-Type: application/json' -d "$payload")"
  assert_eq "webhook 返回文本" "$body" "alert ok"
  assert_eq "alert_event 落 1 行" "$(mysql_q alert 'SELECT COUNT(*) FROM alert_event')" "1"
  assert_eq "事件状态 FIRING" "$(mysql_q alert 'SELECT status FROM alert_event')" "FIRING"
  assert_eq "告警名落库" "$(mysql_q alert 'SELECT alert_name FROM alert_event')" "AthenaOutboxDeadLetters"
  assert_eq "手册链接落库" \
    "$(mysql_q alert 'SELECT runbook_url FROM alert_event' | sed 's/.*#//')" "alert-athenaoutboxdeadletters"

  # Alertmanager 收不到 200 会重投：重复投递必须收敛成同一行
  curl -s -o /dev/null -X POST "$base/alertByAlertmanager" -H 'Content-Type: application/json' -d "$payload"
  assert_eq "重复投递仍 1 行" "$(mysql_q alert 'SELECT COUNT(*) FROM alert_event')" "1"

  assert_eq "pending 里有这条" "$(curl -s "$base/alert/pending" | grep -c 'drill-fp-1')" "1"
  assert_eq "指标 pending = 1" "$(metric_value 18085 athena_alert_pending)" "1"

  body="$(curl -s -X POST "$base/alert/ack" -H 'Content-Type: application/json' \
    -d '{"fingerprint":"drill-fp-1","by":"drill","note":"演练确认"}')"
  assert_eq "确认返回码" "$(printf '%s' "$body" | json_field code)" "0"
  assert_eq "alert_ack 有 1 行" "$(mysql_q alert 'SELECT COUNT(*) FROM alert_ack')" "1"
  assert_eq "确认人" "$(mysql_q alert 'SELECT ack_by FROM alert_ack')" "drill"
  assert_eq "pending 清空" "$(curl -s "$base/alert/pending" | grep -c '"data":\[\]')" "1"
  assert_eq "指标 pending 回 0" "$(metric_value 18085 athena_alert_pending)" "0"
  assert_eq "指标 ack 计数" "$(metric_value 18085 athena_alert_ack_total)" "1"

  # 恢复通知带同一个 startsAt，必须复用同一行而不是插新行
  ends="$(date -u +%Y-%m-%dT%H:%M:%SZ)"
  resolved="$(printf '%s' "$payload" | sed 's/"status":"firing"/"status":"resolved"/g; s/"endsAt":null/"endsAt":"'"${ends}"'"/')"
  curl -s -o /dev/null -X POST "$base/alertByAlertmanager" -H 'Content-Type: application/json' -d "$resolved"
  assert_eq "恢复后仍 1 行（复用）" "$(mysql_q alert 'SELECT COUNT(*) FROM alert_event')" "1"
  assert_eq "状态变 RESOLVED" "$(mysql_q alert 'SELECT status FROM alert_event')" "RESOLVED"
  assert_eq "ends_at 已写" "$(mysql_q alert 'SELECT ends_at IS NOT NULL FROM alert_event')" "1"
  assert_ge "指标 event firing 计数" \
    "$(metric_value 18085 athena_alert_event_total 'status="firing"')" "1"
}

drill_alert_notify() {
  echo
  echo "== 演练 ${DRILL_NO}/${DRILL_TOTAL}：告警通知里的手册链接（runbook_url）"
  if ! start_alertmanager; then
    bad "alertmanager 30s 内没起来"
    return
  fi
  local inbox="$LOG_DIR/alertmanager-webhook.jsonl" url
  # 规则里的 runbook_url 原样取出来：通知正文必须一字不差地带上它
  url="$(grep -A12 'alert: AthenaOutboxDeadLetters' \
    "$ROOT_DIR/deploy/monitoring/prometheus/rules/athena-outbox.yml" | grep runbook_url | head -1 | sed 's/.*"\(.*\)"/\1/')"
  if [ -z "$url" ]; then
    bad "rules 里找不到 AthenaOutboxDeadLetters 的 runbook_url"
    return
  fi

  assert_eq "告警投递被接收（HTTP）" "$(post_alert AthenaOutboxDeadLetters order-service "$url")" "200"
  if ! wait_notification 60; then
    bad "60s 内没收到通知（group_wait 已压到 5s）"
    docker logs "$ALERTMANAGER_CONTAINER" 2>&1 | tail -10
    return
  fi

  assert_eq "通知里有告警名" "$(grep -c 'AthenaOutboxDeadLetters' "$inbox")" "1"
  assert_eq "通知里带手册链接（与规则里一字不差）" "$(grep -cF "处置手册：${url}" "$inbox")" "1"
  assert_eq "链接锚点就是告警小节" "$(printf '%s' "$url" | sed 's/.*#//')" "alert-athenaoutboxdeadletters"
  assert_eq "通知里有级别" "$(grep -c '级别：warning' "$inbox")" "1"
  assert_eq "通知里有服务" "$(grep -c '服务：order-service' "$inbox")" "1"
  assert_eq "标题说了几条在响" "$(grep -cF '[FIRING 1] AthenaOutboxDeadLetters' "$inbox")" "1"
}

# 桩 webhook：读 mode 文件决定回 200 还是 500，收到的报文逐行落盘。
# 用「文件当开关」而不是重启进程——重启会换端口、丢连接池，演练里没必要。
start_notify_stub() {
  local dir="$LOG_DIR/notify" inbox="$LOG_DIR/notify-hook.jsonl"
  rm -rf "$dir"
  mkdir -p "$dir"
  printf 'ok' > "$dir/mode"
  : > "$inbox"
  lsof -ti "tcp:${NOTIFY_PORT}" 2>/dev/null | xargs -r kill -9 2>/dev/null

  python3 - "$NOTIFY_PORT" "$inbox" "$dir/mode" <<'PYHOOK' &
import http.server
import sys

port, inbox, modefile = int(sys.argv[1]), sys.argv[2], sys.argv[3]


class Handler(http.server.BaseHTTPRequestHandler):
    def do_POST(self):  # noqa: N802 - 基类要求驼峰
        length = int(self.headers.get("Content-Length") or 0)
        body = self.rfile.read(length).decode("utf-8", "replace")
        try:
            mode = open(modefile, encoding="utf-8").read().strip()
        except OSError:
            mode = "ok"
        # 拒收时一行都不记：接收端只记「真的收到了」，否则「收到几条」的断言会把失败的也数进去
        if mode != "fail":
            with open(inbox, "a", encoding="utf-8") as handle:
                handle.write(body.replace("\n", "\\n") + "\n")
        self.send_response(500 if mode == "fail" else 200)
        self.end_headers()

    def do_GET(self):  # noqa: N802 - 探活用
        self.send_response(200)
        self.end_headers()

    def log_message(self, *args):  # noqa: D401 - 静音访问日志
        return


http.server.HTTPServer(("127.0.0.1", port), Handler).serve_forever()
PYHOOK
  PIDS+=($!)

  local i
  for i in $(seq 1 20); do
    [ "$(curl -s -o /dev/null -w '%{http_code}' "http://127.0.0.1:${NOTIFY_PORT}/" 2>/dev/null)" = "200" ] && return 0
    sleep 1
  done
  return 1
}

# 让桩下一个请求回 500（fail）还是 200（ok）
notify_mode() {
  printf '%s' "$1" > "$LOG_DIR/notify/mode"
}

# 往 alert-service 投一条 Alertmanager 同构报文；status 为 resolved 时自动带 endsAt
post_chain_alert() {
  local base="$1" fp="$2" name="$3" status="$4" starts="$5" ends=null
  [ "$status" = "resolved" ] && ends="\"$(date -u +%Y-%m-%dT%H:%M:%SZ)\""
  curl -s -o /dev/null -X POST "$base/alertByAlertmanager" -H 'Content-Type: application/json' \
    -d "{\"version\":\"4\",\"status\":\"${status}\",\"groupKey\":\"{}:{alertname=\\\"${name}\\\"}\",\"alerts\":[{\"status\":\"${status}\",\"labels\":{\"alertname\":\"${name}\",\"severity\":\"warning\",\"application\":\"order-service\"},\"annotations\":{\"summary\":\"演练：通知链路\",\"runbook_url\":\"https://example.invalid/runbook#alert-x\"},\"startsAt\":\"${starts}\",\"endsAt\":${ends},\"fingerprint\":\"${fp}\"}]}"
}

# 等重投表里某条到指定状态，最多 $4 秒
wait_retry_status() {
  local fp="$1" kind="$2" want="$3" seconds="$4" i current
  for i in $(seq 1 "$seconds"); do
    current="$(mysql_q alert "SELECT status FROM alert_notify_retry WHERE fingerprint='${fp}' AND kind='${kind}' LIMIT 1")"
    [ "$current" = "$want" ] && return 0
    sleep 1
  done
  return 1
}

# 等重投表里某条消失（发成功就从队列删掉，不留 SENT 行），最多 $3 秒
wait_retry_gone() {
  local fp="$1" kind="$2" seconds="$3" i left
  for i in $(seq 1 "$seconds"); do
    left="$(mysql_q alert "SELECT COUNT(*) FROM alert_notify_retry WHERE fingerprint='${fp}' AND kind='${kind}'")"
    [ "$left" = "0" ] && return 0
    sleep 1
  done
  return 1
}

# 等接收端里出现某段文本，最多 $1 秒
wait_hook_text() {
  local needle="$1" seconds="$2" i
  local inbox="$LOG_DIR/notify-hook.jsonl"
  for i in $(seq 1 "$seconds"); do
    grep -qF "$needle" "$inbox" 2>/dev/null && return 0
    sleep 1
  done
  return 1
}

drill_alert_notify_chain() {
  echo
  echo "== 演练 ${DRILL_NO}/${DRILL_TOTAL}：告警通知链路（推不出去 → 入队 → 重投 / 死信 → replay → 清理）"
  mysql_q mysql "CREATE DATABASE IF NOT EXISTS alert"
  mysql_file alert "$ROOT_DIR/docs/sql/reliable-message.sql"
  mysql_file alert "$ROOT_DIR/docs/sql/alert.sql"
  reset_alert_tables

  if ! start_notify_stub; then
    bad "桩 webhook 20s 内没起来"
    return
  fi

  local base="http://127.0.0.1:18085"
  local inbox="$LOG_DIR/notify-hook.jsonl"
  # 重投压到 1s 一次、3 次即死信，演练在十几秒内就能把整条链走完；
  # 生产默认是 10s 起、5 次转死信（见 application.yml）。
  local json='{"athena":{"alert":{"notify":{"webhook":{"enabled":true,"url":"http://127.0.0.1:19095/hook","timeout":"3s"},"retry":{"maxAttempts":3,"initialDelay":"1s","multiplier":2,"maxDelay":"1s","interval":"1s","claimLease":"30s","archive":{"retention":"7d"}}},"retention":{"days":30}}}}'
  start_service drill-alert-chain athena-alert-service 18085 \
    SPRING_KAFKA_LISTENER_AUTO_STARTUP=false "SPRING_APPLICATION_JSON=$json"

  local starts body fp1="drill-chain-1" fp2="drill-chain-2" fp3="drill-chain-3" fp4="drill-chain-4"
  starts="$(date -u +%Y-%m-%dT%H:%M:%SZ)"

  # 1. 对端挂了：告警照样 200 落库，通知失败进重投队列而不是让 Alertmanager 重投
  notify_mode fail
  post_chain_alert "$base" "$fp1" AthenaDrillChain firing "$starts"
  assert_eq "对端 500 时告警仍落库" "$(mysql_q alert "SELECT COUNT(*) FROM alert_event WHERE fingerprint='$fp1'")" "1"
  if wait_retry_status "$fp1" firing PENDING 15; then
    ok "首发失败已入重投队列（PENDING）"
  else
    bad "首发失败没有入重投队列：$(mysql_q alert "SELECT status FROM alert_notify_retry WHERE fingerprint='$fp1'")"
  fi
  assert_ge "指标 notify failed 计数" \
    "$(metric_value 18085 athena_alert_notify_total 'result="failed"')" "1"

  # 2. 对端恢复：同一轮重投把它发出去
  notify_mode ok
  if wait_retry_gone "$fp1" firing 20; then
    ok "对端恢复后重投成功（发出去就从队列删掉）"
  else
    bad "重投没有成功：$(mysql_q alert "SELECT status, attempts, last_error FROM alert_notify_retry WHERE fingerprint='$fp1' AND kind='firing'")"
  fi
  if wait_hook_text '"alertname":"AthenaDrillChain"' 10; then
    ok "接收端真的收到了这条通知"
  else
    bad "接收端没收到 AthenaDrillChain"
  fi
  assert_eq "补发的报文带 firing" "$(grep -c '"fingerprint":"drill-chain-1".*"status":"FIRING"' "$inbox")" "1"
  assert_ge "指标 retry sent 计数" \
    "$(metric_value 18085 athena_alert_notify_retry_total 'result="sent"')" "1"

  # 3. 恢复通知：复用同一行事件，推第二条
  post_chain_alert "$base" "$fp1" AthenaDrillChain resolved "$starts"
  if wait_hook_text '"status":"RESOLVED"' 15; then
    ok "恢复通知也推出去了（status=RESOLVED）"
  else
    bad "恢复通知没推出去"
  fi
  assert_eq "恢复复用同一行事件" "$(mysql_q alert "SELECT COUNT(*) FROM alert_event WHERE fingerprint='$fp1'")" "1"
  if wait_retry_gone "$fp1" resolved 15; then
    ok "恢复通知发出去之后也没在队列里留下"
  else
    bad "恢复通知还卡在队列里：$(mysql_q alert "SELECT status FROM alert_notify_retry WHERE fingerprint='$fp1' AND kind='resolved'")"
  fi

  # 4. 一直发不出去：3 次之后转死信，Gauge 立刻能看到
  notify_mode fail
  post_chain_alert "$base" "$fp2" AthenaDrillDead firing "$starts"
  if wait_retry_status "$fp2" firing DEAD 30; then
    ok "3 次都失败后转死信（DEAD）"
  else
    bad "没有转死信：$(mysql_q alert "SELECT status, attempts FROM alert_notify_retry WHERE fingerprint='$fp2'")"
  fi
  assert_eq "死信 attempts 就是 max-attempts" \
    "$(mysql_q alert "SELECT attempts FROM alert_notify_retry WHERE fingerprint='$fp2' AND kind='firing'")" "3"
  assert_eq "死信 Gauge 为 1" "$(metric_value 18085 athena_alert_notify_retry_dead)" "1"
  assert_eq "summary 里 dead=1" \
    "$(curl -s "$base/alert/notify/retries/summary" \
      | python3 -c 'import json,sys; print(json.load(sys.stdin)["data"]["dead"])')" "1"

  # 5. 人工回血：replay 之后照样发得出去
  notify_mode ok
  local dead_id
  dead_id="$(mysql_q alert "SELECT id FROM alert_notify_retry WHERE fingerprint='$fp2' AND kind='firing'")"
  assert_eq "replay 返回成功" \
    "$(curl -s -X POST "$base/alert/notify/retries/$dead_id/replay" -H 'Content-Type: application/json' | json_field code)" "0"
  if wait_retry_gone "$fp2" firing 20; then
    ok "replay 之后这条发出去了（队列里也删掉了）"
  else
    bad "replay 之后仍是 $(mysql_q alert "SELECT status FROM alert_notify_retry WHERE fingerprint='$fp2' AND kind='firing'")"
  fi
  if wait_hook_text '"alertname":"AthenaDrillDead"' 10; then
    ok "接收端收到了 replay 的这一条"
  else
    bad "接收端没收到 AthenaDrillDead"
  fi

  # 6. 死信清理：只删 DEAD，还排着队的 PENDING 一条都不动
  notify_mode fail
  post_chain_alert "$base" "$fp3" AthenaDrillPending firing "$starts"
  if wait_retry_status "$fp3" firing PENDING 15; then
    ok "再造一条还在排队的（PENDING）用来对照"
  else
    bad "第三条没有进队列"
  fi
  # 又一条死信（replay 那条发成功就从队列删掉了，没法拿它当清理对象）
  post_chain_alert "$base" "$fp4" AthenaDrillDeadOld firing "$starts"
  if wait_retry_status "$fp4" firing DEAD 30; then
    ok "再造一条死信，用来验清理"
  else
    bad "第四条没有转死信"
  fi
  # 把 fp3 钉成「排着队、已经 40 天没动、下一轮还在一小时后」：这类行任何情况下都不该被清理
  mysql_q alert "UPDATE alert_notify_retry SET status='PENDING', attempts=1, next_attempt_at=NOW(3) + INTERVAL 1 HOUR, updated_at=NOW(3) - INTERVAL 40 DAY WHERE fingerprint='$fp3'" >/dev/null
  mysql_q alert "UPDATE alert_notify_retry SET updated_at=NOW(3) - INTERVAL 40 DAY WHERE fingerprint='$fp4'" >/dev/null
  body="$(curl -s -X POST "$base/alert/notify/retries/purge" -H 'Content-Type: application/json')"
  assert_eq "清理删掉 1 条死信" "$(printf '%s' "$body" | python3 -c 'import json,sys; print(json.load(sys.stdin)["data"]["deleted"])')" "1"
  assert_eq "死信那条已不在" \
    "$(mysql_q alert "SELECT COUNT(*) FROM alert_notify_retry WHERE fingerprint='$fp4'")" "0"
  assert_eq "PENDING 那条留着（只清 DEAD）" \
    "$(mysql_q alert "SELECT COUNT(*) FROM alert_notify_retry WHERE fingerprint='$fp3' AND status='PENDING'")" "1"

  # 7. 事件留存：只删已恢复且超窗的，FIRING 一行不动
  # fp1 已恢复且 40 天前 → 该删；fp2 还在响、也 40 天前 → 再老也不许删（这一条最关键）
  mysql_q alert "UPDATE alert_event SET received_at=NOW(3) - INTERVAL 40 DAY WHERE fingerprint='$fp1'" >/dev/null
  mysql_q alert "UPDATE alert_event SET received_at=NOW(3) - INTERVAL 40 DAY WHERE fingerprint='$fp2'" >/dev/null
  body="$(curl -s "$base/alert/events/retention")"
  assert_eq "预演：可删 1 条（超期 FIRING 不算）" "$(printf '%s' "$body" | python3 -c 'import json,sys; print(json.load(sys.stdin)["data"]["deletable"])')" "1"
  assert_eq "预演：FIRING 3 条不删" "$(printf '%s' "$body" | python3 -c 'import json,sys; print(json.load(sys.stdin)["data"]["firing"])')" "3"
  assert_eq "预演不改数据" "$(mysql_q alert 'SELECT COUNT(*) FROM alert_event')" "4"
  body="$(curl -s -X POST "$base/alert/events/purge" -H 'Content-Type: application/json')"
  assert_eq "清理删掉 1 条已恢复事件" \
    "$(printf '%s' "$body" | python3 -c 'import json,sys; print(json.load(sys.stdin)["data"]["deletedEvents"])')" "1"
  assert_eq "还在响的三条都留着" "$(mysql_q alert 'SELECT COUNT(*) FROM alert_event')" "3"
  assert_eq "已恢复那条真没了" "$(mysql_q alert "SELECT COUNT(*) FROM alert_event WHERE fingerprint='$fp1'")" "0"
  assert_eq "超期还在响的那条没被删" \
    "$(mysql_q alert "SELECT COUNT(*) FROM alert_event WHERE fingerprint='$fp2' AND status='FIRING'")" "1"
  assert_eq "确认记录不受影响（没有 ack，仍是 0 行）" "$(mysql_q alert 'SELECT COUNT(*) FROM alert_ack')" "0"
  assert_ge "指标 event purged 计数" "$(metric_value 18085 athena_alert_event_purged_total)" "1"
}

drill_silence_window() {
  echo
  echo "== 演练 ${DRILL_NO}/${DRILL_TOTAL}：发布静默（静默期内不投递、解除后恢复）"
  if ! start_alertmanager; then
    bad "alertmanager 30s 内没起来"
    return
  fi
  local inbox="$LOG_DIR/alertmanager-webhook.jsonl"
  local script="$ROOT_DIR/scripts/silence.sh"
  local url="http://127.0.0.1:${ALERTMANAGER_PORT}" out code

  # 1. 护栏：超过 4 小时直接拒绝（长期静默等于把告警关掉）
  ALERTMANAGER_URL="$url" "$script" start point-service --for 8h >"$LOG_DIR/silence-guard.out" 2>&1
  code=$?
  assert_eq "8 小时静默被拒（退出码）" "$code" "2"
  assert_eq "拒绝原因写在 stderr" "$(grep -c '最多静默 4 小时' "$LOG_DIR/silence-guard.out")" "1"

  # 2. 建静默
  out="$(ALERTMANAGER_URL="$url" "$script" start order-service --for 3m)" || {
    bad "建静默失败：$out"
    return
  }
  assert_eq "静默已生效" "$(printf '%s' "$out" | grep -c '静默已生效（order-service）')" "1"
  assert_eq "list 里能看到这一条" \
    "$(ALERTMANAGER_URL="$url" "$script" list | grep -c 'application="order-service"')" "1"

  # 3. 静默期内，同服务告警不能投递（group_wait 5s，等 20s 足够）
  : > "$inbox"
  post_alert AthenaOutboxDeadLetters order-service >/dev/null
  sleep 20
  assert_eq "静默期内同服务告警不投递（收到字节数）" "$(wc -c < "$inbox" | tr -d ' ')" "0"

  # 4. 别的服务照常投递：静默只挡 order-service，不是一刀切
  post_alert AthenaOutboxDeadLetters point-service >/dev/null
  if wait_notification 30; then
    ok "静默期内别的服务照常收到通知"
  else
    bad "静默期内别的服务也没收到通知（静默范围过大）"
  fi

  # 5. 解除后，同服务的新告警要能重新投递（换一个 alertname，另起一组，不用等 group_interval）
  assert_eq "解除静默" "$(ALERTMANAGER_URL="$url" "$script" stop order-service | grep -c '已解除 1 条')" "1"
  assert_eq "解除后 list 为空" "$(ALERTMANAGER_URL="$url" "$script" list | grep -c '当前没有生效中的静默')" "1"
  : > "$inbox"
  post_alert AthenaOutboxBacklog order-service >/dev/null
  if wait_notification 30; then
    ok "解除后同服务新告警恢复投递"
  else
    bad "解除后同服务新告警仍收不到（静默没真解除）"
  fi
}


# 发布报告上传：release.sh 的冒烟换成桩（只写报告、按 DRILL_SMOKE_OK 决定过不过），
# 其余步骤（拼报告路径、POST 到 alert-service、判回执）全走真脚本。
drill_release_report() {
  echo
  echo "== 演练 ${DRILL_NO}/${DRILL_TOTAL}：发布报告上传（release.sh → alert-service → 落库 → 指标）"
  mysql_q mysql "CREATE DATABASE IF NOT EXISTS alert"
  mysql_file alert "$ROOT_DIR/docs/sql/alert.sql"

  start_service drill-release-alert athena-alert-service 18085 \
    DB_USERNAME=root DB_PASSWORD="$MYSQL_PASSWORD" \
    SPRING_KAFKA_LISTENER_AUTO_STARTUP=false

  local base="http://127.0.0.1:18085" stub reports code latest
  stub="$LOG_DIR/smoke-stub.sh"
  reports="$LOG_DIR/reports"
  mkdir -p "$reports"
  cat > "$stub" <<'STUB'
#!/usr/bin/env bash
# 假冒烟：照着 smoke.sh --report 的格式写一份，结论由 DRILL_SMOKE_OK 决定
report=""
prev=""
for a in "$@"; do
  [ "$prev" = "--report" ] && report="$a"
  prev="$a"
done
now="$(date -u +%Y-%m-%dT%H:%M:%SZ)"
passed=11
failed=0
ok=true
if [ "${DRILL_SMOKE_OK:-1}" != "1" ]; then
  passed=9
  failed=2
  ok=false
fi
if [ -n "$report" ]; then
  mkdir -p "$(dirname "$report")"
  printf '{"startedAt":"%s","finishedAt":"%s","requestNo":"drill-%s","orderId":"9001","targets":{"order":"drill"},"assertions":{"passed":%s,"failed":%s},"ok":%s,"results":[]}\n' \
    "$now" "$now" "$passed" "$passed" "$failed" "$ok" > "$report"
fi
[ "$ok" = "true" ]
STUB
  chmod +x "$stub"

  # 1. 冒烟通过：报告上传成功，结论进库进指标
  DRILL_SMOKE_OK=1 SMOKE_CMD="$stub" "$ROOT_DIR/scripts/release.sh" \
    --application order-service --order "$base" --skip-rollout --skip-silence \
    --report-dir "$reports" --alert-url "$base" --ticket "$LOG_DIR/ticket-ok.md" >"$LOG_DIR/release-ok.out" 2>&1
  code=$?
  assert_eq "冒烟通过时 release.sh 退出码" "$code" "0"
  assert_eq "输出确认报告进了监控" "$(grep -c '\[ok\] 报告已进监控' "$LOG_DIR/release-ok.out")" "1"
  assert_eq "release_record 落 1 行" "$(mysql_q alert 'SELECT COUNT(*) FROM release_record')" "1"
  assert_eq "application 落库" "$(mysql_q alert 'SELECT application FROM release_record')" "order-service"
  assert_eq "smoke_ok = 1" "$(mysql_q alert 'SELECT smoke_ok FROM release_record')" "1"
  assert_eq "断言计数落库" "$(mysql_q alert 'SELECT CONCAT(passed, CHAR(47), failed) FROM release_record')" "11/0"
  assert_eq "报告原文整份留下" \
    "$(mysql_q alert 'SELECT JSON_EXTRACT(report_json, "$.assertions.failed") FROM release_record')" "0"

  latest="$(curl -s "$base/release/last?application=order-service")"
  assert_eq "GET /release/last 返回码" "$(printf '%s' "$latest" | json_field code)" "0"
  assert_eq "GET 取回结论 ok" "$(printf '%s' "$latest" | python3 -c 'import json,sys; print(json.load(sys.stdin)["data"]["ok"])')" "True"
  assert_eq "指标 smoke.ok = 1" "$(metric_value 18085 athena_release_smoke_ok 'service=\"order-service\"')" "1"

  # 2. 冒烟失败：release.sh 该退出 1 且保留结论，但报告照样上传（库、指标都要反映失败）
  DRILL_SMOKE_OK=0 SMOKE_CMD="$stub" "$ROOT_DIR/scripts/release.sh" \
    --application order-service --order "$base" --skip-rollout --skip-silence \
    --report-dir "$reports" --alert-url "$base" --ticket "$LOG_DIR/ticket-fail.md" >"$LOG_DIR/release-fail.out" 2>&1
  code=$?
  assert_eq "冒烟失败时 release.sh 退出码" "$code" "1"
  assert_eq "失败报告也落库（2 行）" "$(mysql_q alert 'SELECT COUNT(*) FROM release_record')" "2"
  assert_eq "最新一条 smoke_ok = 0" \
    "$(mysql_q alert 'SELECT smoke_ok FROM release_record ORDER BY id DESC LIMIT 1')" "0"
  assert_eq "最新一条 failed = 2" \
    "$(mysql_q alert 'SELECT failed FROM release_record ORDER BY id DESC LIMIT 1')" "2"
  assert_eq "指标 smoke.ok 变 0" "$(metric_value 18085 athena_release_smoke_ok 'service=\"order-service\"')" "0"
  assert_eq "冒烟失败也不撤静默/不误报成功" "$(grep -c '冒烟没过' "$LOG_DIR/release-fail.out")" "1"
  assert_eq "成功发布单结论=成功" "$(grep -c '结论：成功' "$LOG_DIR/ticket-ok.md")" "1"
  assert_eq "失败发布单结论=冒烟没过" "$(grep -c '结论：冒烟没过' "$LOG_DIR/ticket-fail.md")" "1"
  assert_eq "发布单带冒烟报告路径" "$(grep -c '^- 冒烟报告：.*release-order-service-' "$LOG_DIR/ticket-ok.md")" "1"
  assert_eq "发布单路径落库" \
    "$(mysql_q alert 'SELECT ticket_path FROM release_record ORDER BY id DESC LIMIT 1')" "$LOG_DIR/ticket-fail.md"
  assert_eq "latest 回显发布单路径" \
    "$(curl -s "$base/release/last?application=order-service" | grep -cF "\"ticketPath\":\"$LOG_DIR/ticket-fail.md\"")" "1"

  # 3. 不传 application 取全局最新：应当是刚失败的那条
  latest="$(curl -s "$base/release/last")"
  assert_eq "全局最新取到 order-service" \
    "$(printf '%s' "$latest" | python3 -c 'import json,sys; print(json.load(sys.stdin)["data"]["application"])')" "order-service"
  assert_eq "全局最新 ok = False" \
    "$(printf '%s' "$latest" | python3 -c 'import json,sys; print(json.load(sys.stdin)["data"]["ok"])')" "False"

  # 4. 历史：倒序、limit 生效、未知服务给空数组；latest 带报告原文
  assert_eq "history 倒序 2 条（最新是失败那条）" \
    "$(curl -s "$base/release/history?application=order-service" \
      | python3 -c 'import json,sys; d=json.load(sys.stdin)["data"]; print(len(d), d[0]["ok"], d[1]["ok"])')" "2 False True"
  assert_eq "history limit=1" \
    "$(curl -s "$base/release/history?application=order-service&limit=1" \
      | python3 -c 'import json,sys; print(len(json.load(sys.stdin)["data"]))')" "1"
  assert_eq "history 未知服务给空数组（code=0）" \
    "$(curl -s "$base/release/history?application=no-such-service" | json_field code)" "0"
  assert_eq "history 摘要带发布单路径" \
    "$(curl -s "$base/release/history?application=order-service" | grep -cF "\"ticketPath\":\"$LOG_DIR/ticket-fail.md\"")" "1"
  assert_eq "latest 带报告原文" \
    "$(curl -s "$base/release/last?application=order-service" | grep -c reportJson)" "1"

  # 5. 脏 application 拒收；没上报过的服务 404（HTTP 仍 200）
  assert_eq "application 带空格 → 400" \
    "$(curl -s -X POST "$base/release/report?application=bad%20app" -H 'Content-Type: application/json' \
      --data-binary @$(ls "$reports"/release-order-service-*.json | tail -1) | json_field code)" "400"
  assert_eq "脏 application 不落库（仍 2 行）" "$(mysql_q alert 'SELECT COUNT(*) FROM release_record')" "2"
  assert_eq "没上报过的服务 → 404" \
    "$(curl -s "$base/release/last?application=no-such-service" | json_field code)" "404"
}

echo "== athena 运维演练 =="
echo "   根目录 : $ROOT_DIR"
echo "   演练项 : ${DRILLS[*]}"
echo
require docker
require java
require curl
require python3

# 前五段与 release-report 要数据库；alert-notify / silence-window 不用起 MySQL
for drill in "${DRILLS[@]}"; do
  case "$drill" in
    order-archive-recovery|stock-archive-trigger|point-expire-trigger|outbox-replay|alert-receipt|alert-notify-chain|release-report)
      start_mysql
      mysql_q mysql "CREATE DATABASE IF NOT EXISTS seata_order"
      mysql_q mysql "CREATE DATABASE IF NOT EXISTS seata_stock"
      mysql_q mysql "CREATE DATABASE IF NOT EXISTS seata_point"
      break
      ;;
  esac
done

DRILL_TOTAL=${#DRILLS[@]}
for drill in "${DRILLS[@]}"; do
  DRILL_NO=$((DRILL_NO + 1))
  # 段名 → 函数名是机械映射，不再维护一张 case 表：段名写错就是找不到函数，
  # 与原来 *) 分支的行为一致（同样的提示、同样的退出码 2）。
  drill_fn="drill_${drill//-/_}"
  if ! declare -F "$drill_fn" >/dev/null; then
    echo "未知演练：${drill}（可用段名见 ./scripts/drill.sh --help）" >&2
    exit 2
  fi
  "$drill_fn"
  stop_services
done

echo
echo "===== 演练结果：${#DRILLS[@]} 段，断言 $((PASS + FAIL)) 条，通过 ${PASS}，失败 $FAIL ====="
[ "$FAIL" -eq 0 ] || exit 1
echo "全部通过"
