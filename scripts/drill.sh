#!/usr/bin/env bash
#
# 运维演练：把 docs/runbook.md 里最危险的三段操作端到端跑一遍。
#
# 用法：
#   ./scripts/drill.sh                      # 四段全跑
#   ./scripts/drill.sh order-archive-recovery
#   ./scripts/drill.sh stock-archive-trigger point-expire-trigger outbox-replay
#
# 前置：Docker、Java 21+、已构建的 services/*/target/*-execute.jar。
# 端口：18401 MySQL、19092 Kafka、18011 order、18031 stock、18021 point（与日常探针错开）。
# 退出码：全部断言通过为 0，任何一条失败为 1。

set -uo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
MYSQL_CONTAINER="athena-drill-mysql"
MYSQL_PORT=18401
KAFKA_CONTAINER="athena-drill-kafka"
KAFKA_PORT=19092
MYSQL_PASSWORD=root
LOG_DIR="${TMPDIR:-/tmp}/athena-drill"
PIDS=()
PASS=0
FAIL=0

usage() {
  awk 'NR > 2 && /^#/ { sub(/^# ?/, ""); print; next } NR > 2 { exit }' "${BASH_SOURCE[0]}"
}

DRILLS=()
while [ $# -gt 0 ]; do
  case "$1" in
    -h|--help) usage; exit 0 ;;
    *) DRILLS+=("$1"); shift ;;
  esac
done
if [ ${#DRILLS[@]} -eq 0 ]; then
  DRILLS=(order-archive-recovery stock-archive-trigger point-expire-trigger outbox-replay)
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
  docker rm -f "$MYSQL_CONTAINER" "$KAFKA_CONTAINER" >/dev/null 2>&1
  rm -rf "$ROOT_DIR/logs" "$ROOT_DIR"/services/*/logs
}

trap cleanup EXIT INT TERM

require() {
  command -v "$1" >/dev/null 2>&1 || { echo "缺少命令：$1" >&2; exit 2; }
}

jar_of() {
  local module="$1"
  local jar
  jar=$(ls "$ROOT_DIR/services/$module/target/"*-execute.jar 2>/dev/null | head -1)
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

start_kafka() {
  echo "== 启动 Kafka（${KAFKA_PORT}，单节点 KRaft）"
  docker rm -f "$KAFKA_CONTAINER" >/dev/null 2>&1
  docker run -d --name "$KAFKA_CONTAINER" -p "$KAFKA_PORT":9092 \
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
  echo "== 演练 1/3：订单归档失败 → 恢复表 → 手动触发"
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
  echo "== 演练 2/3：库存归档手动触发"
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
  echo "== 演练 3/3：积分过期手动触发"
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
  echo "== 演练 4/4：outbox 死信重投（replayAllDead）"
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

echo "== athena 运维演练 =="
echo "   根目录 : $ROOT_DIR"
echo "   演练项 : ${DRILLS[*]}"
echo
require docker
require java
require curl
require python3

start_mysql
mysql_q mysql "CREATE DATABASE IF NOT EXISTS seata_order"
mysql_q mysql "CREATE DATABASE IF NOT EXISTS seata_stock"
mysql_q mysql "CREATE DATABASE IF NOT EXISTS seata_point"

for drill in "${DRILLS[@]}"; do
  case "$drill" in
    order-archive-recovery) drill_order_archive_recovery ;;
    stock-archive-trigger) drill_stock_archive_trigger ;;
    point-expire-trigger) drill_point_expire_trigger ;;
    outbox-replay) drill_outbox_replay ;;
    *) echo "未知演练：$drill" >&2; exit 2 ;;
  esac
  stop_services
done

echo
echo "===== 演练结果：${#DRILLS[@]} 段，断言 $((PASS + FAIL)) 条，通过 ${PASS}，失败 $FAIL ====="
[ "$FAIL" -eq 0 ] || exit 1
echo "全部通过"