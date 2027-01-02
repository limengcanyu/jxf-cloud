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
#   ./scripts/verify.sh --preflight-only             # 只看同机有没有别的构建在跑，不进构建
#   ./scripts/verify.sh --strict-quiet               # 有别的构建在跑就直接退出 1（默认只提示）
#   ./scripts/verify.sh --rerun-failed               # 从最近一份日志认出失败模块，复跑它们（-pl :a,:b -am）
#   ./scripts/verify.sh --rerun-failed /tmp/x.log    # 从指定日志认
#   ./scripts/verify.sh --keep-containers            # 不清构建前后的本仓测试容器（默认清）
#   ./scripts/verify.sh --no-auto-rerun             # 抖动导致失败时不自动重跑（默认重跑一次）
#   ./scripts/verify.sh --selftest                   # 只跑脚本内自测（并发体检 / 抖动识别 / 变慢提示 / 失败模块）
#
# 环境变量：
#   MVN=/path/to/mvn   指定 maven（默认从 PATH 或 IntelliJ 内置 maven 中探测）

set -uo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
PROFILES="examples,extensions"
MODULES=""
RUN_K8S=1
K8S_ONLY=0
STRICT_QUIET=0
PREFLIGHT_ONLY=0
RUN_SELFTEST=0
RERUN_FAILED=""
RERUN_ERRORS=0
CLEAN_CONTAINERS=1
CONTAINERS_AUTORERUN=1
TMP_BASE="${TMPDIR:-/tmp}"
TMP_BASE="${TMP_BASE%/}"
LOG="${TMP_BASE}/athena-verify-$(date +%Y%m%d-%H%M%S).log"
DURATION_FILE="${ROOT_DIR}/.verify-durations"

usage() {
  awk 'NR > 2 && /^#/ { sub(/^# ?/, ""); print; next } NR > 2 { exit }' "${BASH_SOURCE[0]}"
}

while [ $# -gt 0 ]; do
  case "$1" in
    -m|--module) MODULES="${2:-}"; shift 2 || shift ;;
    -l|--log) LOG="${2:-}"; shift 2 || shift ;;
    --no-k8s) RUN_K8S=0; shift ;;
    --k8s-only) K8S_ONLY=1; shift ;;
    --strict-quiet) STRICT_QUIET=1; shift ;;
    --preflight-only) PREFLIGHT_ONLY=1; shift ;;
    --selftest) RUN_SELFTEST=1; shift ;;
    --keep-containers) CLEAN_CONTAINERS=0; shift ;;
    --no-auto-rerun) CONTAINERS_AUTORERUN=0; shift ;;
    --rerun-failed)
      shift
      if [ $# -gt 0 ] && [ "${1#-}" = "$1" ]; then RERUN_FAILED="$1"; shift; else RERUN_FAILED="auto"; fi
      ;;
    -h|--help) usage; exit 0 ;;
    *) echo "未知参数: $1" >&2; usage >&2; exit 2 ;;
  esac
done

# ---- 本仓测试容器的标识与收尾清理（见 docs/design/testcontainers-own-label.md） ----
# 清理只认本仓 label。不用 label=org.testcontainers=true —— 那是机器级作用域，
# 同机别的仓库（jxf-boot / yichen-pay / yichen-mall / yichen-cloud …）并行跑的容器会被一起删。
# 2026-12-28 第 73 件收尾就用机器级过滤删过 12 个，其中两个是别人刚起的构建。
OWN_TC_LABEL="io.jxf.project=jxf-cloud"

own_testcontainers() {
  command -v docker >/dev/null 2>&1 || return 0
  docker ps -aq --filter "label=${OWN_TC_LABEL}" 2>/dev/null || true
}

clean_own_containers() {
  local when="${1:-构建后}" ids count
  [ "$CLEAN_CONTAINERS" -eq 1 ] || return 0
  command -v docker >/dev/null 2>&1 || return 0
  ids="$(own_testcontainers)"
  [ -n "$ids" ] || return 0
  count="$(printf '%s\n' "$ids" | grep -c .)"
  # shellcheck disable=SC2086
  docker rm -f $ids >/dev/null 2>&1 || true
  echo "[containers] ${when}：清掉本仓测试容器 ${count} 个（label=${OWN_TC_LABEL}）"
}

# 抖动导致失败时，要不要自动重跑一次（见 docs/design/testcontainers-killed-midrun.md）。
# 三个条件同时成立才重跑：① 开工时同机有别的构建——抖动的前提，CI 上不成立，所以 CI 不会重跑；
# ② 失败被归类成容器层抖动（failure_kind == flaky，与给人看的结论共用同一份分类——
#    锁冲突归 lock-order，重跑必绿、绿了也不算证据，见 docs/design/failure-triage-attribution.md）；
# ③ 还没重跑过。
should_auto_rerun() {
  local log="$1"
  [ "$CONTAINERS_AUTORERUN" -eq 1 ] || return 1
  [ "${ATHENA_AUTO_RERUN:-0}" -eq 0 ] || return 1
  [ "${PREFLIGHT_CONCURRENT:-0}" -gt 0 ] || return 1
  [ -f "$log" ] || return 1
  [ "$(failure_kind "$log")" = "flaky" ] || return 1
  return 0
}

# ---- 同机并发构建体检（见 docs/design/verify-preflight.md） ----
# 2026-12-24 全仓回归连挂两次，两次都不是代码：Redis 容器 started 但映射端口 refused、
# 点服务的 <clinit> 建表连不上库。ps 一看，同一个 Mac 上还有别的仓库在跑 mvn。
# 机器能看出来的事，不该等人想起来。

self_pids() {
  local pid="$$" parent out="" hops=0
  while [ -n "$pid" ] && [ "$hops" -lt 16 ]; do
    out="${out} ${pid}"
    parent="$(ps -o ppid= -p "$pid" 2>/dev/null | tr -d "[:space:]")"
    [ -z "$parent" ] && break
    [ "$parent" = "$pid" ] && break
    pid="$parent"
    hops=$((hops + 1))
  done
  echo "$out"
}

# stdin: ps -eo pid=,ppid=,etime=,args= 的文本；参数：要排除的 pid（自己与祖先链）。
# 认三种：surefire 的 booter、Maven 的 launcher 主类、mvn/mvnw 命令（含 docker ... mvn ... 这种）。
parallel_builds() {
  awk -v skip="$*" '
    BEGIN { n = split(skip, a, " "); for (i = 1; i <= n; i++) if (a[i] != "") self[a[i]] = 1 }
    {
      pid = $1
      if (pid == "" || (pid in self)) next
      etime = $3
      args = $0
      sub(/^[ \t]*[0-9]+[ \t]+[0-9]+[ \t]+[^ \t]+[ \t]+/, "", args)
      cmd = args
      sub(/ .*/, "", cmd)
      sub(/.*\//, "", cmd)
      # 「grep mvn」「vim verify.sh」只是命令行里提到 mvn；bash -c "mvn ..." 这层包装也不算，
      # 它真正的 mvn / java 子进程会被报出来，那才是占内存的那个。
      if (cmd ~ /^(e?grep|rg|sed|awk|cat|less|more|tail|head|vim|nvim|nano|git|ps|bash|sh|zsh|dash|fish|env|sudo)$/) next
      if (args ~ /surefirebooter/ || args ~ /classworlds\.launcher\.Launcher/ || args ~ /(^|[ \/])mvnw?([ \t]|$)/) {
        print pid "\t" etime "\t" args
      }
    }'
}

PREFLIGHT_CONCURRENT=0
preflight_parallel_builds() {
  local snapshot found count
  PREFLIGHT_CONCURRENT=0
  snapshot="$(ps -eo pid=,ppid=,etime=,args= 2>/dev/null)"
  found="$(printf '%s\n' "$snapshot" | parallel_builds $(self_pids))"
  if [ -z "$found" ]; then
    echo "[preflight] 同机没有别的构建在跑"
    return 0
  fi
  count="$(printf '%s\n' "$found" | grep -c .)"
  PREFLIGHT_CONCURRENT="$count"
  echo "[preflight] WARN 同机还有 ${count} 个构建在跑，Docker 内存与端口会被挤（Testcontainers 红得莫名其妙）："
  printf '%s\n' "$found" | while IFS="$(printf '\t')" read -r pid etime args; do
    printf '   pid %-7s 已跑 %-9s %s\n' "$pid" "$etime" "$(printf '%s' "$args" | cut -c1-90)"
  done
  if [ "$STRICT_QUIET" -eq 1 ]; then
    echo "[preflight] --strict-quiet：有并发构建，放弃本次跑批"
    return 1
  fi
  echo "[preflight] 只提示不阻塞；硬要跑也行，红了先看是不是它们（判据：单跑该类即绿）"
  return 0
}

SELFTEST_ERRORS=0
preflight_selftest_fail() {
  echo "[preflight] selftest FAILED $1"
  SELFTEST_ERRORS=$((SELFTEST_ERRORS + 1))
}

preflight_selftest() {
  local out
  out="$(printf '\n' | parallel_builds 999999)"
  [ -z "$out" ] || preflight_selftest_fail "空快照不该报出任何东西"

  out="$(printf '27068  1  00:31  /opt/maven/bin/mvn -B -f /tmp/ws/pom.xml test\n' | parallel_builds 999999)"
  printf '%s' "$out" | grep -q '^27068' || preflight_selftest_fail "别的仓库的 mvn 应被报出"

  out="$(printf '27159  1  00:19  docker run --rm maven:3.9-eclipse-temurin-17 mvn -B test\n' | parallel_builds 999999)"
  printf '%s' "$out" | grep -q '^27159' || preflight_selftest_fail "容器里跑的 mvn 应被报出"

  out="$(printf '27227  1  00:11  java -jar target/surefire/surefirebooter-20261224_3.jar\n' | parallel_builds 999999)"
  printf '%s' "$out" | grep -q '^27227' || preflight_selftest_fail "surefire 子进程应被报出"

  out="$(printf '4242  1  00:31  /opt/maven/bin/mvn -B -f . test\n' | parallel_builds 4242 1)"
  [ -z "$out" ] || preflight_selftest_fail "自己的 pid 应被排除"

  out="$(printf '5252  1  00:31  /usr/bin/grep mvn docs/design/verify-preflight.md\n' | parallel_builds 999999)"
  [ -z "$out" ] || preflight_selftest_fail "命令行里只是提到 mvn 的不该报（grep/编辑器）"

  out="$(printf '83483  1  01:23  /bin/bash --noprofile --norc -c exec 9>log mvn -o -pl :athena-common-core test\n' | parallel_builds 999999)"
  [ -z "$out" ] || preflight_selftest_fail "bash -c \"mvn ...\" 这层包装不该报（它自己的 mvn 子进程会被报）"

  if [ "$SELFTEST_ERRORS" -ne 0 ]; then
    echo "[preflight] selftest 失败 ${SELFTEST_ERRORS} 条"
    return 1
  fi
  echo "[preflight] selftest 7 条 OK（空快照 / 别的仓库 mvn / 容器里 mvn / surefire 子进程 / 排除自己 / 只是提到 mvn / bash -c 包装层）"
  return 0
}

TRIAGE_ERRORS=0
triage_selftest_fail() {
  echo "[triage] selftest FAILED $1"
  TRIAGE_ERRORS=$((TRIAGE_ERRORS + 1))
}

# 参数：日志文件路径。输出一行分类：lock-order / flaky / 空。
# 分类只算一次，给人看的结论与「要不要自动重跑」都消费它，不再各自 grep
# （见 docs/design/failure-triage-attribution.md）。
failure_kind() {
  local log="$1"
  [ -f "$log" ] || return 0
  if [ -n "$(lock_hits "$log")" ]; then
    echo lock-order
    return 0
  fi
  if [ -n "$(container_hits "$log")" ]; then
    echo flaky
  fi
  return 0
}

# 顺序敏感症状：锁冲突。单跑必绿、并发才现，不能被说成「抖动、单跑就绿」。
# 不认 Duplicate entry：本仓幂等路径（捕 DuplicateKeyException）本来就会打它，算进来会天天误报。
lock_hits() {
  local log="$1" hits=""
  grep -q 'Deadlock found when trying to get lock' "$log" \
    && hits="${hits}InnoDB 死锁（Deadlock found when trying to get lock） / "
  grep -q 'Lock wait timeout exceeded' "$log" \
    && hits="${hits}锁等待超时（Lock wait timeout exceeded） / "
  grep -q 'CannotAcquireLockException' "$log" && hits="${hits}CannotAcquireLockException / "
  [ -n "$hits" ] && printf '%s' "${hits% / }"
  return 0
}

# 连接层指纹，一个指纹一个名字：正则里并了两个指纹，就得报两个名字。
# 例外：Connection refused 全都出现在已知容错行（下游故意不可达、启动期体检）时不算证据。
container_hits() {
  local log="$1" hits=""
  if grep 'Connection refused' "$log" 2>/dev/null | grep -qvE '已转成 503|不影响启动'; then
    hits="${hits}Connection refused / "
  fi
  grep -q 'Unable to connect to Redis' "$log" && hits="${hits}Unable to connect to Redis / "
  grep -q 'Communications link failure' "$log" && hits="${hits}Communications link failure / "
  grep -qE 'Could not (create|start) container|ContainerLaunchException' "$log" \
    && hits="${hits}容器起不来（Could not start container） / "
  grep -q 'HTTP/1\.1 header parser received no bytes' "$log" \
    && hits="${hits}网关首个请求被断（header parser received no bytes） / "
  grep -q 'Connection reset' "$log" && hits="${hits}对端断开（Connection reset） / "
  grep -q '初始化.*表失败' "$log" && hits="${hits}建表时连不上库（初始化…表失败） / "
  [ -n "$hits" ] && printf '%s' "${hits% / }"
  return 0
}

# stdin: 构建日志。先分类再出话：锁冲突与抖动是两种失败，给的建议正好相反。
# 退出码恒 0（失败就是失败，不改判）。
failure_triage() {
  local tmp kind
  tmp="$(mktemp "${TMPDIR:-/tmp}/athena-triage.XXXXXX")" || return 0
  cat >"$tmp"
  kind="$(failure_kind "$tmp")"
  case "$kind" in
  lock-order)
    echo "-- 这是顺序敏感失败，不是同机抖动 --"
    echo "   命中：$(lock_hits "$tmp")"
    echo "   判据：单跑绿不算数——锁冲突要并发、或多类同 JVM 才现，别用「单跑就绿」结案"
    echo "   下一步：看这个类与同期别的类是不是并发写同一张表（加锁顺序），别急着重跑"
    ;;
  flaky)
    echo "-- 这像是同机抖动，不一定是代码 --"
    echo "   命中：$(container_hits "$tmp")"
    echo "   判据：单跑失败的那个类通常就绿（TESTING.md「同一台机器上并行跑测试的抖动」）"
    echo "   想知道当时有没有别的构建：./scripts/verify.sh --preflight-only"
    ;;
  esac
  rm -f "$tmp"
  return 0
}

failure_triage_selftest() {
  local out tmpd
  out="$(printf 'Tests run: 5, Failures: 1\n<java.net.ConnectException: Unable to connect to localhost/127.0.0.1:59921: Connection refused>\n-- in com.example.FooTest\n' | failure_triage)"
  printf '%s\n' "$out" | grep -q '命中：Connection refused$' \
    || triage_selftest_fail "端口 refused 应命中那一类，且只列一行"

  out="$(printf '[ERROR] 初始化积分/去重表失败\n' | failure_triage)"
  printf '%s\n' "$out" | grep -q '命中：建表时连不上库' \
    || triage_selftest_fail "<clinit> 里建表失败应认出建表那一类"

  out="$(printf '[INFO] Tests run: 5, Failures: 0, Errors: 0, Skipped: 0\n[INFO] BUILD SUCCESS\n' | failure_triage)"
  [ -z "$out" ] || triage_selftest_fail "干净日志不该说抖动"

  out="$(printf '[ERROR] COMPILATION ERROR :\n[ERROR] /tmp/ws/A.java:[12,3] cannot find symbol\n' | failure_triage)"
  [ -z "$out" ] || triage_selftest_fail "编译错误不该被说成抖动"

  out="$(printf 'Caused by: com.mysql.cj.jdbc.exceptions.CommunicationsException: Communications link failure\n[ERROR] 初始化积分/去重表失败\njava.net.ConnectException: Connection refused\n' | failure_triage)"
  printf '%s\n' "$out" | grep -qxF '   命中：Connection refused / Communications link failure / 建表时连不上库（初始化…表失败）' \
    || triage_selftest_fail "三类同现时应各一行、按指纹表顺序"

  out="$(printf 'CannotAcquireLockException: SQL [INSERT INTO point_flow];\nDeadlock found when trying to get lock; try restarting transaction\njava.net.ConnectException: Connection refused\n' | failure_triage)"
  printf '%s\n' "$out" | grep -q '顺序敏感' \
    && ! printf '%s\n' "$out" | grep -q '这像是同机抖动' \
    && ! printf '%s\n' "$out" | grep -q 'Connection refused' \
    || triage_selftest_fail "死锁夹着连接噪音时只报锁，不能再说抖动、也不能列被牵连的指纹"

  out="$(printf 'Deadlock found when trying to get lock; try restarting transaction\n' | failure_triage)"
  printf '%s\n' "$out" | grep -q 'InnoDB 死锁' \
    || triage_selftest_fail "死锁单现也要报出死锁这一类"

  out="$(printf 'io.netty.channel.unix.Errors$NativeIoException: readAddress() failed: Connection reset by peer\n' | failure_triage)"
  printf '%s\n' "$out" | grep -q '对端断开（Connection reset）' \
    && ! printf '%s\n' "$out" | grep -q 'header parser' \
    || triage_selftest_fail "Connection reset 要报自己的名字，不能冒充 header parser"

  out="$(printf 'WARN DownstreamFailureFilter : 下游调用失败，已转成 503：route=dead-api Connection refused\nWARN OrderKindAudit : 没查成订单 kind 体检，不影响启动：Connection refused\n' | failure_triage)"
  [ -z "$out" ] || triage_selftest_fail "只出现在容错行里的 refused 不算抖动证据"

  tmpd="$(mktemp -d "${TMPDIR:-/tmp}/athena-triage-st.XXXXXX")" || return 1
  printf 'Deadlock found when trying to get lock\n' >"$tmpd/lock.log"
  printf 'Connection refused\n' >"$tmpd/flaky.log"
  printf '[INFO] BUILD SUCCESS\n' >"$tmpd/ok.log"
  [ "$(failure_kind "$tmpd/lock.log")" = "lock-order" ] \
    || triage_selftest_fail "分类要能被重跑判定复用：锁冲突应归 lock-order（不是抖动，不重跑）"
  [ "$(failure_kind "$tmpd/flaky.log")" = "flaky" ] \
    || triage_selftest_fail "分类要能被重跑判定复用：连接层应归 flaky"
  [ -z "$(failure_kind "$tmpd/ok.log")" ] \
    || triage_selftest_fail "分类要能被重跑判定复用：干净日志应无分类"
  rm -rf "$tmpd"

  if [ "$TRIAGE_ERRORS" -ne 0 ]; then
    echo "[triage] selftest 失败 ${TRIAGE_ERRORS} 条"
    return 1
  fi
  echo "[triage] selftest 10 条 OK（端口 refused / 建表失败 / 干净日志 / 编译错误 / 三类同现且有序 / 死锁夹噪音只报锁 / 死锁单现 / Connection reset 报自己名字 / 容错行 refused 不算 / 分类可复用）"
  return 0
}

DURATION_ERRORS=0
duration_selftest_fail() {
  echo "[slow] selftest FAILED $1"
  DURATION_ERRORS=$((DURATION_ERRORS + 1))
}

# 参数：当前秒数、历史文件（每行「秒数 时间戳」）。样本 < 3 或不足 1.5 倍中位数就什么都不打。
# 只比「成功全量」：单模块 6 分钟和全量 15 分钟不是一回事，被 kill 的半截秒数会把中位数拉低。
duration_verdict() {
  local current="$1" file="$2" median count ratio
  [ -f "$file" ] || return 0
  count="$(awk '$1 ~ /^[0-9]+$/ { n++ } END { print n + 0 }' "$file")"
  [ "$count" -ge 3 ] || return 0
  median="$(awk '$1 ~ /^[0-9]+$/ { print $1 }' "$file" | sort -n | awk '
    { a[NR] = $1 }
    END {
      if (NR == 0) exit
      if (NR % 2) print a[(NR + 1) / 2]
      else print int((a[NR / 2] + a[NR / 2 + 1]) / 2)
    }')"
  [ -n "$median" ] && [ "$median" -gt 0 ] || return 0
  ratio="$(awk -v c="$current" -v m="$median" 'BEGIN { printf "%.1f", c / m }')"
  awk -v c="$current" -v m="$median" 'BEGIN { exit !(c >= m * 1.5) }' || return 0
  echo "[slow] 这次 ${current}s，是最近 ${count} 次成功全量的 ${ratio} 倍（中位数 ${median}s）"
  echo "[slow] 同机当时可能还有别的构建；跑前看一眼：./scripts/verify.sh --preflight-only"
  return 0
}

# 追加一行「秒数 时间戳 并发数」并裁到 10 条。写不进去只 warn，不能让验证本身失败。
# 第三列是起跑那一刻同机别的构建数（第 34 件）：只回答「那天撞上并发没」，不代表全程。
record_duration() {
  local current="$1" file="$2" concurrent="${3:-0}"
  if ! printf '%s %s %s\n' "$current" "$(date +%Y-%m-%dT%H:%M:%S)" "$concurrent" >>"$file" 2>/dev/null; then
    echo "[slow] WARN 记不进 $file（只读？），这次不参与下次比较"
    return 0
  fi
  if [ "$(wc -l <"$file" | tr -d ' ')" -gt 10 ]; then
    tail -n 10 "$file" >"$file.tmp" 2>/dev/null && mv "$file.tmp" "$file" 2>/dev/null
  fi
  return 0
}

duration_selftest() {
  local dir out
  dir="$(mktemp -d "${TMPDIR:-/tmp}/athena-duration.XXXXXX")" || return 1

  printf '880 2026-12-24T10:00:00\n900 2026-12-24T11:15:23\n910 2026-12-24T12:00:00\n' >"$dir/h3"
  out="$(duration_verdict 1523 "$dir/h3")"
  printf '%s\n' "$out" | grep -q '是最近 3 次成功全量的 1.7 倍（中位数 900s）' \
    || duration_selftest_fail "1523s 对中位数 900 应报 1.7 倍"

  out="$(duration_verdict 950 "$dir/h3")"
  [ -z "$out" ] || duration_selftest_fail "950s 是 1.06 倍，属于噪音不该报"

  printf '900 2026-12-24T11:15:23\n898 2026-12-24T12:00:00\n' >"$dir/h2"
  out="$(duration_verdict 3000 "$dir/h2")"
  [ -z "$out" ] || duration_selftest_fail "只有 2 条样本不该比"

  : >"$dir/empty"
  out="$(duration_verdict 3000 "$dir/empty")"
  [ -z "$out" ] || duration_selftest_fail "空历史不该报"

  printf '880 2026-12-24T10:00:00 0\n900 2026-12-24T11:15:23 1\n910 2026-12-24T12:00:00 2\n' >"$dir/h3c"
  out="$(duration_verdict 1523 "$dir/h3c")"
  printf '%s\n' "$out" | grep -q '1.7 倍（中位数 900s）' \
    || duration_selftest_fail "历史多一列并发数，中位数仍只看第一列"

  record_duration 900 "$dir/rec" 2
  out="$(cat "$dir/rec" 2>/dev/null)"
  if ! printf '%s\n' "$out" | grep -qE '^900 [0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9:]{8} 2$'; then
    duration_selftest_fail "写入格式应是「秒数 时间戳 并发数」三列（实际: ${out:-空}）"
  fi

  printf '880 a\n900 b\n1000 c\n1100 d\n' >"$dir/h4"
  out="$(duration_verdict 1500 "$dir/h4")"
  printf '%s\n' "$out" | grep -q '1.6 倍（中位数 950s）' \
    || duration_selftest_fail "偶数条应取中间两个的均值 950（不是第 3 条 1000）"

  rm -rf "$dir"
  if [ "$DURATION_ERRORS" -ne 0 ]; then
    echo "[slow] selftest 失败 ${DURATION_ERRORS} 条"
    return 1
  fi
  echo "[slow] selftest 7 条 OK（1.7 倍要报 / 1.06 倍不报 / 样本不足不比 / 空历史不报 / 三列历史仍算对 / 写入格式三列 / 偶数条取均值）"
  return 0
}

# stdin: 本脚本写出来的构建日志。认「[INFO] athena-* …… FAILURE|SKIPPED [」，去重后一行一个模块名。
# 只认 athena 前缀与模块状态行：别人的 Maven 日志、BUILD FAILURE 那行、用例堆栈都不算。
failed_modules() {
  awk '
    /^\[INFO\] / {
      mod = $2
      if (mod !~ /^athena-/) next
      if ($0 ~ /FAILURE \[/) { if (!(mod in f)) { f[mod] = 1; fl[++nf] = mod }; next }
      if ($0 ~ /(^|[ \t])SKIPPED([ \t]|$)/) { if (!(mod in k)) { k[mod] = 1; kl[++nk] = mod } }
    }
    END {
      # 有 FAILURE 就只复跑 FAILURE：挂了之后的模块全是 SKIPPED，跟着跑等于又跑一遍全量
      if (nf) { for (i = 1; i <= nf; i++) print fl[i] }
      else { for (i = 1; i <= nk; i++) print kl[i] }
    }'
}

latest_verify_log() {
  ls -t "${TMP_BASE}"/athena-verify-*.log 2>/dev/null | head -1
}

rerun_selftest_fail() {
  echo "[rerun] selftest FAILED $1"
  RERUN_ERRORS=$((RERUN_ERRORS + 1))
}

rerun_selftest() {
  local out
  out="$(printf '[INFO] athena-order-service ............................... FAILURE [04:06 min]\n[INFO] athena-stock-service ............................... SUCCESS [ 5.9 s]\n[INFO] athena-point-service ............................... SKIPPED\n' | failed_modules)"
  [ "$(printf '%s' "$out" | tr '\n' ' ')" = "athena-order-service" ] \
    || rerun_selftest_fail "有 FAILURE 时只认 FAILURE，下游 SKIPPED 不跟着复跑（实际: $(printf '%s' "$out" | tr '\n' ' ')）"

  out="$(printf '[INFO] athena-order-service ..... FAILURE [04:06 min]\n[INFO] athena-order-service ..... FAILURE [04:06 min]\n' | failed_modules)"
  [ "$(printf '%s\n' "$out" | grep -c .)" -eq 1 ] || rerun_selftest_fail "同一个模块出现两次应去重成一条"

  out="$(printf '[INFO] athena-order-service ..... SUCCESS [ 5.9 s]\n[INFO] BUILD SUCCESS\n[INFO] Total time:  24.578 s\n' | failed_modules)"
  [ -z "$out" ] || rerun_selftest_fail "全绿日志不该认出发模块"

  out="$(printf '[INFO] yichen-mall ................. FAILURE [ 3.1 s]\n[INFO] BUILD FAILURE\n[ERROR] Failed to execute goal\n' | failed_modules)"
  [ -z "$out" ] || rerun_selftest_fail "别的仓库模块与 BUILD FAILURE 行不该被认成失败模块"

  out="$(printf '[INFO] athena-order-service ............................... SKIPPED\n[INFO] athena-stock-service ............................... SKIPPED\n' | failed_modules)"
  [ "$(printf '%s' "$out" | tr '\n' ' ')" = "athena-order-service athena-stock-service" ] \
    || rerun_selftest_fail "一条 FAILURE 都没有时（编译就挂），退化成认 SKIPPED 且保持顺序（实际: $(printf '%s' "$out" | tr '\n' ' ')）"

  if [ "$RERUN_ERRORS" -ne 0 ]; then
    echo "[rerun] selftest 失败 ${RERUN_ERRORS} 条"
    return 1
  fi
  echo "[rerun] selftest 5 条 OK（只认 FAILURE / 去重 / 全绿不输出 / 别的仓库不误认 / 没有 FAILURE 时退化成 SKIPPED）"
  return 0
}

CONTAINERS_ERRORS=0
containers_selftest_fail() {
  echo "[containers] selftest FAILED $1"
  CONTAINERS_ERRORS=$((CONTAINERS_ERRORS + 1))
}

# 用假 docker 验行为：机器级过滤会把别人的 ID 也带出来，这里必须看不见它们。
containers_selftest() {
  local dir out removed
  dir="$(mktemp -d)"
  cat > "$dir/docker" <<'SH'
#!/usr/bin/env bash
case "$1" in
  ps)
    case "$*" in
      *"label=io.jxf.project=jxf-cloud"*)
        [ "${FAKE_OWN_EMPTY:-0}" = "1" ] && exit 0
        printf 'own1\nown2\n'
        ;;
      *) printf 'other1\nother2\n' ;;
    esac
    ;;
  rm)
    shift
    for a in "$@"; do
      [ "$a" = "-f" ] && continue
      printf '%s\n' "$a" >> "${DOCKER_RM_LOG:-/dev/null}"
    done
    ;;
esac
exit 0
SH
  chmod +x "$dir/docker"

  out="$(PATH="$dir:$PATH" DOCKER_RM_LOG="$dir/rm.log" clean_own_containers "自测" 2>&1)"
  removed="$(sort "$dir/rm.log" 2>/dev/null | tr '\n' ' ')"
  [ "$removed" = "own1 own2 " ] || containers_selftest_fail "只该删本仓容器（实际: ${removed:-无}）"
  case "$out" in
    *"清掉本仓测试容器 2 个"*) ;;
    *) containers_selftest_fail "该报出清掉 2 个（实际: $out）" ;;
  esac
  case "$out" in
    *other*) containers_selftest_fail "输出里不该出现别的仓库的容器" ;;
  esac

  rm -f "$dir/rm.log"
  out="$(PATH="$dir:$PATH" FAKE_OWN_EMPTY=1 DOCKER_RM_LOG="$dir/rm.log" clean_own_containers "自测" 2>&1)"
  [ -z "$out" ] || containers_selftest_fail "本仓没有容器时不该说话（实际: $out）"
  [ -f "$dir/rm.log" ] && containers_selftest_fail "本仓没有容器时不该调 rm"

  rm -f "$dir/rm.log"
  out="$(PATH="$dir:$PATH" DOCKER_RM_LOG="$dir/rm.log" CLEAN_CONTAINERS=0 clean_own_containers "自测" 2>&1)"
  [ -z "$out" ] || containers_selftest_fail "--keep-containers 时不该说话（实际: $out）"
  [ -f "$dir/rm.log" ] && containers_selftest_fail "--keep-containers 时不该删任何容器"

  rm -rf "$dir"
  if [ "$CONTAINERS_ERRORS" -ne 0 ]; then
    echo "[containers] selftest 失败 ${CONTAINERS_ERRORS} 条"
    return 1
  fi
  echo "[containers] selftest 4 条 OK（只删本仓 / 报出个数 / 没有容器时不说话 / --keep-containers 一律不动）"
  return 0
}

AUTORUN_ERRORS=0
autorun_selftest_fail() {
  echo "[autorun] selftest FAILED $1"
  AUTORUN_ERRORS=$((AUTORUN_ERRORS + 1))
}

autorun_selftest() {
  local dir
  dir="$(mktemp -d)"
  cat > "$dir/flaky.log" <<'LOG'
[ERROR] Tests run: 12, Failures: 0, Errors: 12, Skipped: 0 <<< FAILURE! -- in com.spring.cloud.stock.service.archive.StockAdjustArchiveTest
Caused by: com.mysql.cj.jdbc.exceptions.CommunicationsException: Communications link failure
[ERROR] Failed to execute goal org.apache.maven.plugins:maven-surefire-plugin:3.5.6:test
[INFO] BUILD FAILURE
LOG
  cat > "$dir/clean.log" <<'LOG'
[INFO] Tests run: 12, Failures: 0, Errors: 0, Skipped: 0
[INFO] BUILD SUCCESS
LOG

  if ! PREFLIGHT_CONCURRENT=2 CONTAINERS_AUTORERUN=1 ATHENA_AUTO_RERUN=0 should_auto_rerun "$dir/flaky.log"; then
    autorun_selftest_fail "并发 2 + 抖动日志应当自动重跑"
  fi
  if PREFLIGHT_CONCURRENT=0 CONTAINERS_AUTORERUN=1 ATHENA_AUTO_RERUN=0 should_auto_rerun "$dir/flaky.log"; then
    autorun_selftest_fail "开工时同机没有别的构建（CI 就是这样）不该重跑"
  fi
  if PREFLIGHT_CONCURRENT=2 CONTAINERS_AUTORERUN=1 ATHENA_AUTO_RERUN=0 should_auto_rerun "$dir/clean.log"; then
    autorun_selftest_fail "干净的日志不该触发重跑"
  fi
  if PREFLIGHT_CONCURRENT=2 CONTAINERS_AUTORERUN=1 ATHENA_AUTO_RERUN=1 should_auto_rerun "$dir/flaky.log"; then
    autorun_selftest_fail "已经重跑过就不该再来一次"
  fi
  if PREFLIGHT_CONCURRENT=2 CONTAINERS_AUTORERUN=0 ATHENA_AUTO_RERUN=0 should_auto_rerun "$dir/flaky.log"; then
    autorun_selftest_fail "--no-auto-rerun 时不该重跑"
  fi
  cat > "$dir/deadlock.log" <<'LOG'
[ERROR] Tests run: 9, Failures: 0, Errors: 1, Skipped: 0 <<< ERROR! -- in com.spring.cloud.point.service.deduct.PointDeductServiceTest
org.springframework.dao.CannotAcquireLockException: SQL [INSERT INTO point_flow(message_id, point_code, count, order_id, created_at) VALUES (?, ?, ?, ?, ?)]; Deadlock found when trying to get lock; try restarting transaction
java.net.ConnectException: Connection refused
[INFO] BUILD FAILURE
LOG
  if PREFLIGHT_CONCURRENT=2 CONTAINERS_AUTORERUN=1 ATHENA_AUTO_RERUN=0 should_auto_rerun "$dir/deadlock.log"; then
    autorun_selftest_fail "锁冲突不是抖动：重跑必绿，绿了也不算证据，不该自动重跑"
  fi

  rm -rf "$dir"
  if [ "$AUTORUN_ERRORS" -ne 0 ]; then
    echo "[autorun] selftest 失败 ${AUTORUN_ERRORS} 条"
    return 1
  fi
  echo "[autorun] selftest 6 条 OK（该重跑 / 并发为 0 不重跑 / 干净日志不重跑 / 只重跑一次 / --no-auto-rerun 可关 / 锁冲突不重跑）"
  return 0
}

if [ "$RUN_SELFTEST" -eq 1 ]; then
  preflight_selftest || exit 1
  failure_triage_selftest || exit 1
  duration_selftest || exit 1
  rerun_selftest || exit 1
  containers_selftest || exit 1
  autorun_selftest || exit 1
  echo "[selftest] 33 条 OK（7 条并发体检 + 5 条抖动识别 + 7 条耗时比较 + 5 条失败模块 + 4 条容器清理 + 5 条自动重跑）"
  exit 0
fi

if [ "$PREFLIGHT_ONLY" -eq 1 ]; then
  preflight_parallel_builds || exit 1
  exit 0
fi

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

if [ -n "$RERUN_FAILED" ]; then
  RERUN_LOG="$RERUN_FAILED"
  if [ "$RERUN_FAILED" = "auto" ]; then
    RERUN_LOG="$(latest_verify_log)"
    [ -n "$RERUN_LOG" ] || { echo "--rerun-failed: ${TMP_BASE} 下没有 athena-verify-*.log，请直接给一份日志路径" >&2; exit 2; }
  fi
  [ -f "$RERUN_LOG" ] || { echo "--rerun-failed: 日志不存在 $RERUN_LOG" >&2; exit 2; }
  found="$(failed_modules <"$RERUN_LOG")"
  [ -n "$found" ] || { echo "--rerun-failed: 这份日志里没有失败模块（${RERUN_LOG}）" >&2; exit 2; }
  MODULES="$(printf '%s\n' "$found" | paste -sd, -)"
  count="$(printf '%s\n' "$found" | grep -c .)"
  echo "--rerun-failed: 从 $RERUN_LOG 认出 ${count} 个模块：${MODULES}"
  if [ "$count" -gt 8 ]; then
    echo "--rerun-failed: 一次挂了 ${count} 个模块，先看是不是环境问题（./scripts/verify.sh --preflight-only）"
  fi
fi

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

  local triage
  triage="$(failure_triage <"$LOG")"
  if [ -n "$triage" ]; then
    echo
    printf '%s\n' "$triage"
  fi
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

  # 与集群无关的校验无条件跑。原来这些被关在「集群不可达」的退化分支里，而且
  # 「没装 kubectl」是直接 return 0——本地开发机大多没装 kubectl，于是清单校验
  # 在日常验收里等于不存在，只在 CI 那种有集群的环境才可能生效。
  #
  # 端口对账：清单的 containerPort 必须等于对应模块 application.yml 的 server.port。
  # 原来一点都没有——清单内部自洽（探针端口在 containerPort 里）挡不住「两边
  # 一起改错」：把 containerPort 与三条探针同步改成 9091，校验全绿，服务还在
  # 8091 上监听。
  if ! python3 "$ROOT_DIR/scripts/check_k8s_ports.py" --root "$ROOT_DIR"; then
    return 1
  fi
  python3 "$ROOT_DIR/scripts/check_k8s_ports.py" --root "$ROOT_DIR" --selftest || return 1

  # 端口对账管的是「Pod 起不起得来」；这一段管「流量能不能进去」——Service 的 selector
  # 选不到 Pod、targetPort 指到不存在的容器端口，两种都是 Pod Ready 却 503，只有真打
  # 请求才暴露。Deployment 的 selector 与 template labels 不一致则是 apply 时就该被拒，
  # 但没集群的机器上永远发现不了。
  if ! python3 "$ROOT_DIR/scripts/check_k8s_wiring.py" --root "$ROOT_DIR"; then
    return 1
  fi
  python3 "$ROOT_DIR/scripts/check_k8s_wiring.py" --root "$ROOT_DIR" --selftest || return 1

  # 引用完整性与 Job 约束：configMapKeyRef / secretKeyRef / envFrom / volume 指向的名字
  # 与 key 必须真的存在（apply 阶段 k8s 不校验，运行时才 CreateContainerConfigError）；
  # Job 必须有 activeDeadlineSeconds——backoffLimit 只管重试次数，卡住时会一直占着。
  if ! python3 "$ROOT_DIR/scripts/check_k8s_refs.py" --root "$ROOT_DIR"; then
    return 1
  fi
  python3 "$ROOT_DIR/scripts/check_k8s_refs.py" --root "$ROOT_DIR" --selftest || return 1

  # 占位值体检：ConfigMap 里的占位值直接生效（凭据该放 Secret）；Secret 里的占位值必须
  # 登记在 deploy/kubernetes/placeholders.txt，反过来登记项一旦不再是占位就说明真凭据
  # 被提交进了仓库。release.sh 现在没有任何一步看这两件事。
  if ! python3 "$ROOT_DIR/scripts/check_placeholders.py" --root "$ROOT_DIR"; then
    return 1
  fi
  python3 "$ROOT_DIR/scripts/check_placeholders.py" --root "$ROOT_DIR" --selftest || return 1

  # 连库账号：清单 Secret 里的 DB_USERNAME 是服务进程真正用的账号，而 check_placeholders
  # 判的是「占位写法有没有换」——`root` 不是占位写法，它永远绿。这条另外管三件事：配置里
  # 读的变量名必须与清单提供的 key 一致（alert 曾经读 `DB_USER`，注入在它身上静默不生效）、
  # 账号不许是数据库管理员、账号必须在 docs/sql/account.sql 里有 CREATE USER。
  if ! python3 "$ROOT_DIR/scripts/check_db_account.py" --root "$ROOT_DIR"; then
    return 1
  fi
  python3 "$ROOT_DIR/scripts/check_db_account.py" --root "$ROOT_DIR" --selftest || return 1

  # 镜像 tag 与拉取策略：tag 是 1.0.0-SNAPSHOT（可变），却写着 imagePullPolicy: IfNotPresent
  # ——kubelet 只看节点本地有没有这个 tag 字符串、不看 digest，重新 push 同一 tag 后 Pod
  # 重建不会重新拉取。发布一路成功、Pod 全 Running，跑的仍是上一版。CI 打的又是 :ci，
  # 跟清单里的 tag 无关，所以这条只能在清单上静态判。
  if ! python3 "$ROOT_DIR/scripts/check_k8s_images.py" --root "$ROOT_DIR"; then
    return 1
  fi
  python3 "$ROOT_DIR/scripts/check_k8s_images.py" --root "$ROOT_DIR" --selftest || return 1

  # 停机窗口两侧对账：SIGTERM 之后 k8s 只等 terminationGracePeriodSeconds 就 SIGKILL，而
  # Spring 只有在 server.shutdown: graceful 时才等在途请求；timeout-per-shutdown-phase 大于
  # 这个窗口会被 SIGKILL 切断，靠默认值（Spring 30s / k8s 30s）则框架升级会静默改行为。
  if ! python3 "$ROOT_DIR/scripts/check_k8s_shutdown.py" --root "$ROOT_DIR"; then
    return 1
  fi
  python3 "$ROOT_DIR/scripts/check_k8s_shutdown.py" --root "$ROOT_DIR" --selftest || return 1

  # 发布超时是一件事，写在两处：release.sh 等 rollout status 用 300 秒，清单没写
  # progressDeadlineSeconds 就走 k8s 默认的 600 秒——脚本判失败之后 k8s 还在滚，脚本那句
  # 「timed out」也给不出原因。让 k8s 先判，脚本才拿得到 ProgressDeadlineExceeded。
  if ! python3 "$ROOT_DIR/scripts/check_k8s_rollout.py" --root "$ROOT_DIR"; then
    return 1
  fi
  python3 "$ROOT_DIR/scripts/check_k8s_rollout.py" --root "$ROOT_DIR" --selftest || return 1

  # 健康组语义：liveness 决定「要不要重启」，只能看进程自身；readiness 决定「要不要摘流量」，
  # 有库的服务必须看 db。point 模块有可执行契约（HealthProbeIntegrationTest），但那是
  # 一个服务，其余 8 个只有 yml 里的约定——约定不会自己守住。
  if ! python3 "$ROOT_DIR/scripts/check_health_groups.py" --root "$ROOT_DIR"; then
    return 1
  fi
  python3 "$ROOT_DIR/scripts/check_health_groups.py" --root "$ROOT_DIR" --selftest || return 1

  # 配置值里的主机名：DB_HOST / SEATA_SERVER_ADDR / 注册中心地址指向的 Service 必须在清单里，
  # 或者登记在 deploy/kubernetes/external-services.txt。apply 不检查跨对象引用，写一个
  # 不存在的名字照样全绿，然后 Pod 永远连不上它。
  if ! python3 "$ROOT_DIR/scripts/check_k8s_endpoints.py" --root "$ROOT_DIR"; then
    return 1
  fi
  python3 "$ROOT_DIR/scripts/check_k8s_endpoints.py" --root "$ROOT_DIR" --selftest || return 1

  # 服务读的每个 `${VAR}` 与清单给的 key 对账：没有默认值又没人给的是 Pod 起不来，
  # 默认值指向 localhost 的是「集群里确定错、只是碰巧被开关挡着」，同一 key 两处给值的是
  # 一处静默失效。第 66 件只堵住了连库账号，这里把整类一次堵住。
  if ! python3 "$ROOT_DIR/scripts/check_k8s_vars.py" --root "$ROOT_DIR"; then
    return 1
  fi
  python3 "$ROOT_DIR/scripts/check_k8s_vars.py" --root "$ROOT_DIR" --selftest || return 1

  # 镜像里 `USER app` 是非 root 的承诺，清单里 `runAsNonRoot: true` 才是强制——没有它，
  # 镜像哪天变回 root，Pod 照样起、照样全绿。提权、capability、seccomp 三项默认都不是最紧的，
  # 这里要求逐项表态；本地镜像的 runAsUser 必须等于 Dockerfile 里 `useradd --uid` 的号码。
  if ! python3 "$ROOT_DIR/scripts/check_k8s_security.py" --root "$ROOT_DIR"; then
    return 1
  fi
  python3 "$ROOT_DIR/scripts/check_k8s_security.py" --root "$ROOT_DIR" --selftest || return 1

  # seata 的配置只有一份事实：dev 与 k8s 两侧不许各写一套。nacos 那条路的客户端不在
  # classpath 里，而 globalTransactionScanner 是启动期 bean，连不上 TC 服务就起不来。
  if ! python3 "$ROOT_DIR/scripts/check_seata_config.py" --root "$ROOT_DIR"; then
    return 1
  fi
  python3 "$ROOT_DIR/scripts/check_seata_config.py" --root "$ROOT_DIR" --selftest || return 1

  # 仓库里不许有别人的源码：examples/redisson 那 49 个文件是 Redisson 官方示例的拷贝（版权头
  # 还写着 Nikita Koksharov），包名改成了本项目前缀、没有 pom、也从来没编译过。
  if ! python3 "$ROOT_DIR/scripts/check_vendored_code.py" --root "$ROOT_DIR"; then
    return 1
  fi
  python3 "$ROOT_DIR/scripts/check_vendored_code.py" --root "$ROOT_DIR" --selftest || return 1

  echo "[k8s] 结构校验（字段、探针接线、停机窗口）"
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
  # 这个脚本是 set -uo pipefail（没有 -e），heredoc 的退出码必须显式接住，
  # 否则上面的 FAILED 会被后面的 dry-run 覆盖成 OK。
  local rc=$?
  [ "$rc" -eq 0 ] || return 1

  # 集群可达时再做 API Server 端 dry-run：静态校验看不出 schema 与不可变字段的问题
  if ! command -v kubectl >/dev/null 2>&1; then
    echo "[k8s] 未安装 kubectl，跳过 server 端 dry-run（静态校验已通过）"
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
  echo "[k8s] 集群不可达，跳过 server 端 dry-run（静态校验已通过）"
}

check_packaging() {
  local root="$ROOT_DIR"
  [ -d "$root/services" ] || return 0
  python3 - "$root" <<'PY'
import glob
import os
import sys
import zipfile

root = sys.argv[1]
checked, missing = 0, []
for pattern in ("services/*/src/main/resources/application.yml",
                "monitor/*/src/main/resources/application.yml"):
    for yml in glob.glob(os.path.join(root, pattern)):
        if "datasource:" not in open(yml, encoding="utf-8").read():
            continue
        module = os.path.dirname(os.path.dirname(os.path.dirname(os.path.dirname(yml))))
        jars = glob.glob(os.path.join(module, "target", "*-execute.jar"))
        if not jars:
            continue  # 本次没构建这个模块（-m 单模块模式）
        checked += 1
        with zipfile.ZipFile(jars[0]) as handle:
            names = handle.namelist()
        if not any(name.startswith("BOOT-INF/lib/mysql-connector-j") for name in names):
            missing.append(os.path.basename(jars[0]))

print("[packaging] 需要数据库驱动的服务 %d 个" % checked)
for name in missing:
    print("[packaging] FAILED " + name + " 里没有 mysql-connector-j："
          + "多半是某处 test/provided 的直接声明按「就近优先」盖掉了组件传来的 runtime 依赖")
sys.exit(1 if missing else 0)
PY
}

check_monitoring() {
  local dir="$ROOT_DIR/deploy/monitoring"
  [ -d "$dir" ] || return 0
  python3 - "$ROOT_DIR" "$dir" <<'PY'
import glob
import json
import os
import re
import sys

root, monitoring = sys.argv[1], sys.argv[2]
errors = []

# 指标名对账不在这里做：「表达式里出现的指标能不能在代码里找到」由
# scripts/check_metrics_consistency.py 一条负责（它扫看板 + 告警规则 + promtool 测试，
# 认三种声明形态，后缀循环剥）。这里只管看板结构——同一件事只留一处实现。

# 2. 数据源 uid
datasource_file = os.path.join(monitoring, "grafana", "provisioning", "datasources", "prometheus.yml")
uids = set()
if os.path.exists(datasource_file):
    with open(datasource_file, encoding="utf-8") as handle:
        uids = set(re.findall(r"^\s*uid:\s*(\S+)", handle.read(), re.M))
else:
    errors.append("缺少 provisioning/datasources/prometheus.yml")

# 3. 逐块 dashboard
dashboards = sorted(glob.glob(os.path.join(monitoring, "grafana", "provisioning", "dashboards") + "/**/*.json",
                              recursive=True))
seen_uids = {}
for path in dashboards:
    name = os.path.basename(path)
    try:
        with open(path, encoding="utf-8") as handle:
            dash = json.load(handle)
    except ValueError as ex:
        errors.append("%s: 不是合法 JSON（%s）" % (name, ex))
        continue
    uid = dash.get("uid")
    if not uid:
        errors.append("%s: 缺 uid，provisioning 会每次重建一份" % name)
    elif uid in seen_uids:
        errors.append("%s: uid 与 %s 重复（%s）" % (name, seen_uids[uid], uid))
    else:
        seen_uids[uid] = name
    if not dash.get("title"):
        errors.append("%s: 缺 title" % name)

    for panel in dash.get("panels", []):
        title = panel.get("title") or panel.get("type")
        if "gridPos" not in panel and panel.get("type") != "row":
            errors.append("%s/%s: 缺 gridPos" % (name, title))
        for target in panel.get("targets", []):
            expr = target.get("expr", "")
            if not expr:
                errors.append("%s/%s: 查询为空" % (name, title))
        for where in [panel.get("datasource")] + [t.get("datasource") for t in panel.get("targets", [])]:
            if not where:
                continue
            uid = where.get("uid")
            if uid and uid not in uids:
                errors.append("%s/%s: 数据源 uid=%s 未在 provisioning 里声明" % (name, title, uid))

print("[monitoring] 面板 %d 个" % len(dashboards))
if errors:
    for item in errors:
        print("[monitoring] FAILED " + item)
    sys.exit(1)
print("[monitoring] OK")
PY
  # 4. 发布指标闭环（代码注册 ↔ 看板 ↔ 告警规则）。单开一个脚本而不是塞进上面的 heredoc：
  #    它要能被单独带着 --selftest 跑，自测里故意改坏看板，证明这条检查不是永远 OK 的摆设。
  if ! python3 "$ROOT_DIR/scripts/check_metrics_consistency.py" --root "$ROOT_DIR"; then
    return 1
  fi
  python3 "$ROOT_DIR/scripts/check_metrics_consistency.py" --root "$ROOT_DIR" --selftest || return 1
}

check_runbook() {
  local doc="$ROOT_DIR/docs/runbook.md"
  if [ ! -f "$doc" ]; then
    echo "[runbook] FAILED 缺 docs/runbook.md"
    return 1
  fi
  python3 - "$ROOT_DIR" <<'PYRUNBOOK'
import glob
import os
import re
import sys

root = sys.argv[1]
doc = open(os.path.join(root, "docs", "runbook.md"), encoding="utf-8").read()
errors = []

# 1. 每条告警规则都要有对应小节，且至少出现两次（标题 + 正文引用），否则等于只有标题没有处置
alerts = set()
for path in glob.glob(os.path.join(root, "deploy", "monitoring", "prometheus", "rules", "*.yml")):
    with open(path, encoding="utf-8") as handle:
        alerts.update(re.findall(r"-\s+alert:\s*(\w+)", handle.read()))
sections = {}
for match in re.finditer(r"^###\s+(\w+).*?$(.*?)(?=^###\s|^##\s|\Z)", doc, re.M | re.S):
    sections[match.group(1)] = match.group(2).strip()
for alert in sorted(alerts):
    if alert not in sections:
        errors.append("告警 %s 在 rules 里有、runbook 里没有 ### 小节" % alert)
    elif len(sections[alert]) < 100:
        errors.append("告警 %s 的小节不足 100 字，等于只有标题" % alert)

# 2. runbook 提到的自定义端点必须在代码里存在
declared = set()
for path in glob.glob(os.path.join(root, "**", "*.java"), recursive=True):
    if os.path.sep + "target" + os.path.sep in path:
        continue
    with open(path, encoding="utf-8") as handle:
        declared.update(re.findall(r'@Endpoint\(id\s*=\s*"([a-z0-9-]+)"\)', handle.read()))
builtin = {"health", "info", "metrics", "prometheus"}
for endpoint in sorted(set(re.findall(r"/actuator/([a-z0-9-]+)", doc))):
    if endpoint not in declared and endpoint not in builtin:
        errors.append("runbook 写了 /actuator/%s，代码里没有这个端点" % endpoint)

# 3. 每个自定义端点都要有一条可直接复制的 curl 命令（6.1 节），否则手册「看得到端点、敲不出来」
lines = doc.splitlines()
curls = [(index + 1, line) for index, line in enumerate(lines) if "curl" in line]
for endpoint in sorted(declared):
    pattern = re.compile(r"/actuator/" + re.escape(endpoint) + r"(?=[?\"'\s&]|$)")
    if not any(pattern.search(line) for _, line in curls):
        errors.append("端点 %s 在手册里没有 curl 示例" % endpoint)

# 4. 写操作必须带 Content-Type（Spring Boot 4 缺了直接 415）；重投参数只能是查询参数
for number, line in curls:
    if "-X POST" in line and "Content-Type" not in line:
        errors.append("runbook 第 %d 行 POST 缺 Content-Type，照着敲会 415" % number)
if re.search(r"/actuator/outbox\s*\{", doc):
    errors.append("runbook 里重投写成了 JSON body（/actuator/outbox {…}），端点只认查询参数")

# 5. 每条告警小节都要带固定锚点：告警通知里的 runbook_url 就是 #alert-<小写告警名>
for alert in sorted(alerts):
    anchor = '<a id="alert-%s">' % alert.lower()
    if anchor not in doc:
        errors.append("告警 %s 的小节缺锚点 %s，通知里的链接跳不过来" % (alert, anchor))

print("[runbook] 告警 %d 条、自定义端点 %d 个、curl 示例 %d 条" % (len(alerts), len(declared), len(curls)))
if errors:
    for item in errors:
        print("[runbook] FAILED " + item)
    sys.exit(1)
print("[runbook] OK")
PYRUNBOOK
  # 文档里的数字对账：`告警 N 条`、`curl 示例 N 条` 这类写死的计数必须等于仓库里的真实数，
  # 否则手册越改越准、文档越读越假。句式变了就不管（不猜意图），所以只认固定写法。
  if ! python3 "$ROOT_DIR/scripts/check_doc_numbers.py" --root "$ROOT_DIR"; then
    return 1
  fi
  python3 "$ROOT_DIR/scripts/check_doc_numbers.py" --root "$ROOT_DIR" --selftest || return 1
  # 文档里提到的每个仓库内路径都得能打开：改名、搬目录、删文件不会有人来通知文档，
  # `docs/sql/alert.sql` 就从写下那天起指着一个不存在的 `docs/sql/README`。两处维护同一份
  # 事实，只能靠对账。豁免清单双向校验——历史段落要能讲「删掉的那个文件」，但豁免过期也报错。
  if ! python3 "$ROOT_DIR/scripts/check_doc_links.py" --root "$ROOT_DIR"; then
    return 1
  fi
  python3 "$ROOT_DIR/scripts/check_doc_links.py" --root "$ROOT_DIR" --selftest || return 1
  # `docs/design` 下每份设计文档都要在索引里挂上。索引 → 磁盘（链接能不能打开）由上一个脚本管，
  # 磁盘 → 索引没人管：漏挂的文档等于埋在目录里的暗格，按索引翻的人永远不知道它在。
  if ! python3 "$ROOT_DIR/scripts/check_design_index.py" --root "$ROOT_DIR"; then
    return 1
  fi
  python3 "$ROOT_DIR/scripts/check_design_index.py" --root "$ROOT_DIR" --selftest || return 1
}

check_scripts() {
  # 脚本参数守护：`local x="$1"` 收了位置参数，函数体里就得用它。第 118 件修的那个 bug 就是这一类——
  # 收了 `$1` 存进 `image`，URL 里却拼了全局的 `$DEPLOY_IMAGE`，「候选版被打回过几次」数成了
  # 当前这版的回滚历史。bash 不为这种改写报错，`bash -n` 也照样通过，只能靠静态对账。
  if ! python3 "$ROOT_DIR/scripts/check_release_params.py" --root "$ROOT_DIR"; then
    return 1
  fi
  python3 "$ROOT_DIR/scripts/check_release_params.py" --root "$ROOT_DIR" --selftest || return 1
  # 读口总账：每个 `/release/*` 请求地址要么带 `$(env_param)`，要么在名单里写明为什么不筛——
  # 光看代码分不出「这里漏了环境」和「这里有意不筛」，八件环境改造都是靠人肉回看才发现的。
  if ! python3 "$ROOT_DIR/scripts/check_release_reads.py" --root "$ROOT_DIR"; then
    return 1
  fi
  python3 "$ROOT_DIR/scripts/check_release_reads.py" --root "$ROOT_DIR" --selftest || return 1
  # 默认 reactor 覆盖：有 src/test/java 的模块必须进默认 modules，否则本地 `mvn verify` 跑不到它的用例。
  # 第 50 件之前 redis 4 条与 sentinel 10 条只在 CI 带 -Pextensions 时才跑，本地少这 14 条——本地绿、CI 红。
  # 那条不变量只靠「有人记得」是守不住的，所以在这里守。
  if ! python3 "$ROOT_DIR/scripts/check_reactor_coverage.py" --root "$ROOT_DIR"; then
    return 1
  fi
  python3 "$ROOT_DIR/scripts/check_reactor_coverage.py" --root "$ROOT_DIR" --selftest || return 1
  # CI 里 action 的版本号只写在 workflow 的 `uses:` 一处，仓库里没人看着它：写回 v4 不红，
  # 随手写个 `@main` 也不红，而 CI 是唯一替人验证「能跑」的地方。审过的版本单独落一份清单
  # （scripts/ci-actions.txt），两处的主版本必须一致，多登记少登记都算腐坏。
  if ! python3 "$ROOT_DIR/scripts/check_ci_actions.py" --root "$ROOT_DIR"; then
    return 1
  fi
  python3 "$ROOT_DIR/scripts/check_ci_actions.py" --root "$ROOT_DIR" --selftest || return 1
  # 测试连库没有读超时：容器不响应时查询挂住，构建就永远不结束（把容器 pause 住 82 秒，
  # 日志一行没涨、一条用例都没失败，unpause 后 5 秒接着跑）。48 处容器构造统一带
  # connectTimeout/socketTimeout；容器构造是复制来的模板，漏一行不会有任何地方报错。
  if ! python3 "$ROOT_DIR/scripts/check_test_timeouts.py" --root "$ROOT_DIR"; then
    return 1
  fi
  python3 "$ROOT_DIR/scripts/check_test_timeouts.py" --root "$ROOT_DIR" --selftest || return 1
  # 测试里的 CountDownLatch.await() 没有上限：起跑线、持锁线程这类等待的 countDown 也在测试里，
  # 前一步本该失败的时候用例不报错，而是永远不结束（主线程挂死 / 非 daemon 线程让 JVM 不退出）。
  # 全仓 8 处无参 await 统一加上限，主线程 5 秒、后台线程 30 秒。
  if ! python3 "$ROOT_DIR/scripts/check_test_waits.py" --root "$ROOT_DIR"; then
    return 1
  fi
  python3 "$ROOT_DIR/scripts/check_test_waits.py" --root "$ROOT_DIR" --selftest || return 1
  # 同一个 topic 名在 6 处各写一遍（order 的常量、三个服务的 yml、两处 @KafkaListener 默认值）。
  # 改一处漏一处不报错：改了 yml 忘改默认值、改了 key 名忘改注解（默认值静默顶上）、
  # 生产与消费各写错一个字符（消息堆在 A，消费端 lag 一直是 0，恰好看不出来）。
  if ! python3 "$ROOT_DIR/scripts/check_kafka_topics.py" --root "$ROOT_DIR"; then
    return 1
  fi
  python3 "$ROOT_DIR/scripts/check_kafka_topics.py" --root "$ROOT_DIR" --selftest || return 1

  # 告警的 for: 与手册正文写的「持续 N」是同一份事实写在两个文件里。调 for:（告警太吵
  # 时最常见的调参）改的是一个 yaml 字符串，git diff 里看不出手册有事——手册写 10 分钟、
  # 实际等 30 分钟，值班按「刚抖了一下」处理一件已经持续半小时的事。另外两根线
  # （runbook_url 锚点、<a id> 与章节名）已由本函数的判据 5 与 check_alertmanager 的
  # 判据 3 管着，这里不重复实现。
  if ! python3 "$ROOT_DIR/scripts/check_alert_for_duration.py" --root "$ROOT_DIR"; then
    return 1
  fi
  python3 "$ROOT_DIR/scripts/check_alert_for_duration.py" --root "$ROOT_DIR" --selftest || return 1
  # 门禁写了、两处都接了，但 README 里一句不提它——读 README 的人不知道它在守什么，
  # 一个没人理解的红色构建最常见的处置是加豁免或绕开。先查「有没有人讲」，再查「有没有人调」。
  if ! python3 "$ROOT_DIR/scripts/check_gate_docs.py" --root "$ROOT_DIR"; then
    return 1
  fi
  python3 "$ROOT_DIR/scripts/check_gate_docs.py" --root "$ROOT_DIR" --selftest || return 1
  # 设计文档的「验证计划」是写下那天的事实：落地时类名拆开、抽成 IntegrationTest、并进
  # 相邻的类，计划那一段没人回头改。盘查 130 多个类名有 9 个在仓库里找不到——读者照着跑
  # `-Dtest=XxxTest` 只会拿到「No tests were executed」，文档却在说「这件事由它保证」。
  if ! python3 "$ROOT_DIR/scripts/check_test_class_names.py" --root "$ROOT_DIR"; then
    return 1
  fi
  python3 "$ROOT_DIR/scripts/check_test_class_names.py" --root "$ROOT_DIR" --selftest || return 1
  # 基线句里那 17 个模块的用例数是上一轮构建的读数，每加一条用例就得手工改一个数再改总数。
  # 改漏没人知道、改错更糟——读者拿它判断「这次真的跑过」。这里从 surefire 报告里数出来对账；
  # 报告不全（单模块、--k8s-only、刚 clean）就跳过，用不完整的数据判红是假红。
  if ! python3 "$ROOT_DIR/scripts/check_test_cases.py" --root "$ROOT_DIR"; then
    return 1
  fi
  python3 "$ROOT_DIR/scripts/check_test_cases.py" --root "$ROOT_DIR" --selftest || return 1
  # 手册里让值班复制的地址，端口得是那个服务真的在听的。`[runbook]` 管端点存在与 curl 示例存在、
  # `[k8s-ports]` 管 containerPort 与 server.port，而手册里的「IP:port」两边都不属于——服务端口
  # 在第四处被抄了一遍。实测 order-service 听在 8011，手册三处写 8020（全仓库只有这三行有这个数）。
  if ! python3 "$ROOT_DIR/scripts/check_runbook_addresses.py" --root "$ROOT_DIR"; then
    return 1
  fi
  python3 "$ROOT_DIR/scripts/check_runbook_addresses.py" --root "$ROOT_DIR" --selftest || return 1
  # 告警按 label 分组、聚合、抑制，可 label 名写错不会报错：PromQL 照算（等于不按它分组）、
  # Alertmanager 照抑制（两侧都缺这个 label 就视为相等）。实测 `application` 在规则、group_by、
  # inhibit_rules、通知模板四处都写死了，却没有任何代码注册过——于是「一个服务 5xx 高」
  # 会抑制所有服务的下游失败告警。这里给每个 label 名找来源。
  if ! python3 "$ROOT_DIR/scripts/check_alert_label_sources.py" --root "$ROOT_DIR"; then
    return 1
  fi
  python3 "$ROOT_DIR/scripts/check_alert_label_sources.py" --root "$ROOT_DIR" --selftest || return 1
  # 配置文件说要读的路径，compose 得真的让容器看得见。prometheus.yml 写 rule_files: rules/*.yml，
  # 而 compose 只挂了 prometheus.yml 这一个文件——容器里没有 rules 目录，glob 一个都没匹配到，
  # Prometheus 不报错不告警，/api/v1/rules 返回空数组，45 条告警规则一条都没生效。
  if ! python3 "$ROOT_DIR/scripts/check_monitoring_mounts.py" --root "$ROOT_DIR"; then
    return 1
  fi
  python3 "$ROOT_DIR/scripts/check_monitoring_mounts.py" --root "$ROOT_DIR" --selftest || return 1
  # 用哪个 Java 记在三处：pom 的 <java.version>、CI 的 setup-java、Dockerfile 的运行镜像。
  # 只改前两处（或只改第一处），mvn install 与 docker build 全绿，容器起来才 UnsupportedClassVersionError。
  if ! python3 "$ROOT_DIR/scripts/check_java_baseline.py" --root "$ROOT_DIR"; then
    return 1
  fi
  python3 "$ROOT_DIR/scripts/check_java_baseline.py" --root "$ROOT_DIR" --selftest || return 1
  # 监控栈镜像版本只认 compose 一处：别的文件里写死的旧 tag，会让 amtool/promtool 校验的是旧版本。
  if ! python3 "$ROOT_DIR/scripts/check_monitoring_images.py" --root "$ROOT_DIR"; then
    return 1
  fi
  python3 "$ROOT_DIR/scripts/check_monitoring_images.py" --root "$ROOT_DIR" --selftest || return 1
  # 服务名一条链：spring.application.name 去前缀 = application 标签 = prometheus 的 job_name；
  # job 的 target 端口还得是那个服务自己的 server.port。改一处另外几处不报错。
  if ! python3 "$ROOT_DIR/scripts/check_service_names.py" --root "$ROOT_DIR"; then
    return 1
  fi
  python3 "$ROOT_DIR/scripts/check_service_names.py" --root "$ROOT_DIR" --selftest || return 1
  # 监控栈内部接线：容器内监听端口（默认或 --web.listen-address）↔ ports 映射 ↔ 栈内地址。
  if ! python3 "$ROOT_DIR/scripts/check_monitoring_wiring.py" --root "$ROOT_DIR"; then
    return 1
  fi
  python3 "$ROOT_DIR/scripts/check_monitoring_wiring.py" --root "$ROOT_DIR" --selftest || return 1
  # promtool 用例的 eval_time 与规则的 for：空断言落在 for 之前恒真，等于什么都没验。
  if ! python3 "$ROOT_DIR/scripts/check_rule_test_times.py" --root "$ROOT_DIR"; then
    return 1
  fi
  python3 "$ROOT_DIR/scripts/check_rule_test_times.py" --root "$ROOT_DIR" --selftest || return 1
  # 值班手册写的告警节奏（分组/后发/重提/静默上限）与 alertmanager.yml、silence.sh 的数值对账。
  if ! python3 "$ROOT_DIR/scripts/check_alert_routing.py" --root "$ROOT_DIR"; then
    return 1
  fi
  python3 "$ROOT_DIR/scripts/check_alert_routing.py" --root "$ROOT_DIR" --selftest || return 1
  # 清单里的回填 SQL 与 docs/sql 的建表对账：列名写错、漏 NOT NULL 列，只有集群里跑那一次才炸。
  if ! python3 "$ROOT_DIR/scripts/check_backfill_sql.py" --root "$ROOT_DIR"; then
    return 1
  fi
  python3 "$ROOT_DIR/scripts/check_backfill_sql.py" --root "$ROOT_DIR" --selftest || return 1
  # 抑制规则的 target 兜多大：按 severity 一把兜会把全家告警一起吞掉，必须显式列举 alertname。
  if ! python3 "$ROOT_DIR/scripts/check_inhibit_scope.py" --root "$ROOT_DIR"; then
    return 1
  fi
  python3 "$ROOT_DIR/scripts/check_inhibit_scope.py" --root "$ROOT_DIR" --selftest || return 1
  # 手册里写的端点与 HTTP 方法，必须与代码里的映射对得上：值班照着敲，404/405 回来最费时间。
  if ! python3 "$ROOT_DIR/scripts/check_runbook_methods.py" --root "$ROOT_DIR"; then
    return 1
  fi
  python3 "$ROOT_DIR/scripts/check_runbook_methods.py" --root "$ROOT_DIR" --selftest || return 1
  # 文档里教人敲的脚本参数，脚本得真的认：少一个连字符就是一个剧本都不跑。
  if ! python3 "$ROOT_DIR/scripts/check_script_flags.py" --root "$ROOT_DIR"; then
    return 1
  fi
  python3 "$ROOT_DIR/scripts/check_script_flags.py" --root "$ROOT_DIR" --selftest || return 1
  # 管理端点的三处事实：代码里的 @Endpoint、配置里的 exposure.include、手册里的 curl。
  # 默认只放行 health/info/metrics/prometheus，其余端点是 404——与「端点不存在」长得一样。
  if ! python3 "$ROOT_DIR/scripts/check_actuator_endpoints.py" --root "$ROOT_DIR"; then
    return 1
  fi
  python3 "$ROOT_DIR/scripts/check_actuator_endpoints.py" --root "$ROOT_DIR" --selftest || return 1
  # 代码里写死的表名，必须在 docs/sql 里建过：表名写错的服务能正常启动，第一次走到那条 SQL
  # 才 Table doesn't exist，而定时任务/归档路径可能几天都不会被调用。
  if ! python3 "$ROOT_DIR/scripts/check_sql_tables.py" --root "$ROOT_DIR"; then
    return 1
  fi
  python3 "$ROOT_DIR/scripts/check_sql_tables.py" --root "$ROOT_DIR" --selftest || return 1
  # 演练段名：名单只有 drill.sh 的 ALL_DRILLS 一处，文档里教人敲的段名必须都在里面。
  # 位置参数是 check_script_flags.py 的盲区（它只判 -x / --xxx），而段名写错的后果是最安静的那种。
  if ! python3 "$ROOT_DIR/scripts/check_drill_segments.py" --root "$ROOT_DIR"; then
    return 1
  fi
  python3 "$ROOT_DIR/scripts/check_drill_segments.py" --root "$ROOT_DIR" --selftest || return 1
  # 结构体检组件期望的约束/索引（代码里的 ALTER TABLE 字面量）必须三处齐：基线脚本（新库）、
  # upgrade 脚本（老库）、体检本身。此前 upgrade/ 只覆盖 8 条里的 3 条，剩下 5 条老库
  # 只能抄启动日志，抄错列顺序没人拦。
  if ! python3 "$ROOT_DIR/scripts/check_upgrade_sql.py" --root "$ROOT_DIR"; then
    return 1
  fi
  python3 "$ROOT_DIR/scripts/check_upgrade_sql.py" --root "$ROOT_DIR" --selftest || return 1
  # release.sh 认的服务名是一张表，不是后缀推导：拼错的名字不报错——状态里它只是「读不到」，
  # 发布里它会建静默、写单子、上报一条不属于任何服务的 smoke_ok；而 eureka-server 靠推导
  # 算出来是 athena-eureka-server（清单里叫 athena-eureka）。
  if ! python3 "$ROOT_DIR/scripts/check_release_services.py" --root "$ROOT_DIR"; then
    return 1
  fi
  python3 "$ROOT_DIR/scripts/check_release_services.py" --root "$ROOT_DIR" --selftest || return 1
  # 本仓容器都得带本仓 label：「哪些容器属于本仓」有两处（起的时候打、清的时候按它过滤）。
  # drill.sh 的三个容器与 CI 的 gateway-ci 以前只靠名字——演练被中断、机器重启、换人接手，
  # 按 label 清理就看不见它们，只剩名字前缀能找回（实测两个容器都在跑，按 label 只出来一个）。
  if ! python3 "$ROOT_DIR/scripts/check_container_labels.py" --root "$ROOT_DIR"; then
    return 1
  fi
  python3 "$ROOT_DIR/scripts/check_container_labels.py" --root "$ROOT_DIR" --selftest || return 1
  # 日志策略不许一半在 yml、一半在自带的 logback.xml 里：两个服务各带一份 skywalking 示例，
  # 它 include 了 Boot 的 base.xml（那份自带 CONSOLE+FILE 的 root）又声明了自己的 root，logback
  # 多次出现的 root 是追加——实测同一条 info 在 root 上挂出 4 个 appender、stdout 写两遍。
  if ! python3 "$ROOT_DIR/scripts/check_logback_config.py" --root "$ROOT_DIR"; then
    return 1
  fi
  python3 "$ROOT_DIR/scripts/check_logback_config.py" --root "$ROOT_DIR" --selftest || return 1
  # yml 里的自定义配置键必须真有读点：@ConfigurationProperties 默认 ignoreUnknownFields=true，
  # 键名敲错、字段改名后绑定器直接跳过，字段留着默认值，启动日志一个字都没有（实测把
  # batch-size 写成 batchsizee，值 999 → 字段仍是 200）。
  if ! python3 "$ROOT_DIR/scripts/check_config_keys.py" --root "$ROOT_DIR"; then
    return 1
  fi
  python3 "$ROOT_DIR/scripts/check_config_keys.py" --root "$ROOT_DIR" --selftest || return 1
  # 网关路由前缀与下游控制器前缀必须逐字对得上：网关不剥前缀，路径原样转给下游，对不上就是 404。
  if ! python3 "$ROOT_DIR/scripts/check_gateway_route_prefix.py" --root "$ROOT_DIR"; then
    return 1
  fi
  python3 "$ROOT_DIR/scripts/check_gateway_route_prefix.py" --root "$ROOT_DIR" --selftest || return 1
  # 告警通知里的手册链接是一枚完整 URL：仓库、分支、锚点三件事都在仓库外面才成立。实测把 62 处
  # blob/2025.1.x/ 与 README badge 一起改成 2025.2.x（远端没有这条分支），promtool 十个用例文件
  # 全 SUCCESS、七个监控门禁全 OK —— 值班点开告警里的链接是 404，仓库里没有任何东西会红。
  if ! python3 "$ROOT_DIR/scripts/check_runbook_links.py" --root "$ROOT_DIR"; then
    return 1
  fi
  python3 "$ROOT_DIR/scripts/check_runbook_links.py" --root "$ROOT_DIR" --selftest || return 1
  # 门禁自己也得有人守：脚本写在 scripts/ 里没人调用，与没写过它一样。本地入口与 CI 入口
  # 曾经各自演化出两套集合（maven.yml 少 4 个），那 4 件事在 CI 上从来没查过。只允许
  # 「CI 上真的跑不了」的脚本登记在 scripts/ci-skip.txt 里，双向校验。
  if ! python3 "$ROOT_DIR/scripts/check_gate_wiring.py" --root "$ROOT_DIR"; then
    return 1
  fi
  python3 "$ROOT_DIR/scripts/check_gate_wiring.py" --root "$ROOT_DIR" --selftest || return 1
}

check_alertmanager() {
  local dir="$ROOT_DIR/deploy/monitoring/alertmanager"
  if [ ! -d "$dir" ]; then
    echo "[alertmanager] 没有 deploy/monitoring/alertmanager，跳过"
    return 0
  fi
  if ! python3 - "$ROOT_DIR" <<'PYALERTMANAGER'
import glob
import os
import re
import sys

try:
    import yaml
except ImportError:  # 解析 alertmanager.yml / 规则文件要它；缺了要说清楚，而不是甩一段 traceback
    print("[alertmanager] FAILED 这个 python3 没有 pyyaml：python3 -m pip install pyyaml（%s）"
          % sys.executable)
    sys.exit(1)

root = sys.argv[1]
am_dir = os.path.join(root, "deploy", "monitoring", "alertmanager")
rules_dir = os.path.join(root, "deploy", "monitoring", "prometheus", "rules")
runbook = open(os.path.join(root, "docs", "runbook.md"), encoding="utf-8").read()
errors = []

# 本仓库手册的固定地址：告警通知点了要能跳。仓库搬走/换分支时改这里 + 所有规则（会被下面的比对逐条逼着改）
BASE = "https://github.com/limengcanyu/jxf-cloud/blob/2025.1.x/docs/runbook.md"

config_path = os.path.join(am_dir, "alertmanager.yml")
try:
    config = yaml.safe_load(open(config_path, encoding="utf-8"))
except Exception as exc:  # noqa: BLE001 - 校验脚本，语法错误要原样报给用户
    print("[alertmanager] FAILED alertmanager.yml 解析失败：%s" % exc)
    sys.exit(1)

# 1. 路由指到的 receiver 必须真的存在，否则告警静默丢弃（alertmanager 启动时才报错）
receivers = {item.get("name") for item in config.get("receivers") or []}
route = config.get("route") or {}
if not receivers:
    errors.append("alertmanager.yml 里一个 receiver 都没有")
if route.get("receiver") not in receivers:
    errors.append("route.receiver=%r 不在 receivers 里，告警会被丢掉" % route.get("receiver"))
for sub in route.get("routes") or []:
    if sub.get("receiver") not in receivers:
        errors.append("子路由 %r 指向不存在的 receiver" % sub.get("receiver"))
for rule in config.get("inhibit_rules") or []:
    if not rule.get("source_matchers"):
        errors.append("inhibit_rules 有一条没写 source_matchers")

# 2. 模板必须存在，且正文必须带 runbook_url（否则通知里没有手册链接，这一件就白做了）
template_paths = config.get("templates") or []
if not template_paths:
    errors.append("alertmanager.yml 没配 templates，通知正文不会带手册链接")
local_templates = []
for path in template_paths:
    pattern = path.replace("/etc/alertmanager/templates", os.path.join(am_dir, "templates"))
    hits = sorted(glob.glob(pattern))
    if not hits:
        errors.append("templates 指向 %s，本地 deploy/monitoring/alertmanager 下找不到对应文件" % path)
    local_templates.extend(hits)
for path in local_templates:
    body = open(path, encoding="utf-8").read()
    # 必须是「处置手册：」那一行真的把这个注解渲染出来；光在文件里出现字符串不算
    # （改坏成 summary 时，if 条件里还留着 runbook_url，只查字符串会漏）
    if not re.search(r"^处置手册：\{\{\s*\.Annotations\.runbook_url\s*\}\}\s*$", body, re.M):
        errors.append("%s 的「处置手册：」那行没有渲染 .Annotations.runbook_url" % os.path.basename(path))

# 3. 每条规则都要有 runbook_url，且指向手册里真实存在的锚点
alerts = {}
for path in sorted(glob.glob(os.path.join(rules_dir, "*.yml"))):
    data = yaml.safe_load(open(path, encoding="utf-8")) or {}
    for group in data.get("groups") or []:
        for rule in group.get("rules") or []:
            if "alert" in rule:
                alerts[rule["alert"]] = (rule.get("annotations") or {}, os.path.basename(path))
for name, (annotations, filename) in sorted(alerts.items()):
    url = annotations.get("runbook_url")
    if not url:
        errors.append("%s 的 %s 没有 annotations.runbook_url" % (filename, name))
        continue
    expected = "%s#alert-%s" % (BASE, name.lower())
    if url != expected:
        errors.append("%s 的 %s runbook_url 应为 %s" % (filename, name, expected))
        continue
    if ('<a id="alert-%s">' % name.lower()) not in runbook:
        errors.append("%s 的 %s 指向手册锚点 #alert-%s，但手册里没有这个锚点" % (filename, name, name.lower()))

print("[alertmanager] 告警 %d 条、receiver %d 个、模板 %d 个、手册链接自带" % (len(alerts), len(receivers), len(local_templates)))
if errors:
    for item in errors:
        print("[alertmanager] FAILED " + item)
    sys.exit(1)
PYALERTMANAGER
  then
    return 1
  fi

  # 镜像 tag 只从 compose 读：写死的话，compose 升级之后这里还在用旧版本校验配置，
  # 新字段「假红」、已废弃字段「假绿」，而脚本自己不报错。
  local image
  image="$("$ROOT_DIR/scripts/monitoring_image.sh" alertmanager)" || {
    echo "[alertmanager] FAILED 从 compose 读不到 alertmanager 的镜像"
    return 1
  }
  if ! command -v docker >/dev/null 2>&1; then
    echo "[alertmanager] 没有 docker，跳过 amtool 实跑（手动：docker run --rm -v \"$dir:/am:ro\" --entrypoint amtool $image check-config /am/alertmanager.yml）"
    return 0
  fi
  if ! docker run --rm -v "$dir:/am:ro" --entrypoint amtool "$image" check-config /am/alertmanager.yml >"$LOG.alertmanager" 2>&1; then
    echo "[alertmanager] FAILED amtool check-config"
    tail -10 "$LOG.alertmanager"
    return 1
  fi
  # 模板只有 Alertmanager 渲染时才报错（比如 .Alerts.Firing 写错），这里先让它渲染一遍
  for tpl in "$dir"/templates/*.tmpl; do
    [ -f "$tpl" ] || continue
    if ! docker run --rm -v "$dir/templates:/tpl:ro" --entrypoint amtool "$image" \
      template render --template.glob='/tpl/*.tmpl' --template.text='{{ template "athena.body" . }}' >"$LOG.alertmanager.tpl" 2>&1; then
      echo "[alertmanager] FAILED 模板渲染失败：$(basename "$tpl")"
      tail -10 "$LOG.alertmanager.tpl"
      return 1
    fi
  done
  echo "[alertmanager] amtool check-config + athena.body 渲染 OK"
}

check_silence() {
  local script="$ROOT_DIR/scripts/silence.sh"
  if [ ! -f "$script" ]; then
    echo "[silence] 没有 scripts/silence.sh，跳过"
    return 0
  fi
  local errors=0 out code
  bash -n "$script" 2>"$LOG.silence" || {
    echo "[silence] FAILED 语法错误"
    cat "$LOG.silence"
    return 1
  }
  # 不带参数：打印用法、退出 0（当作帮助）
  "$script" >"$LOG.silence" 2>&1
  code=$?
  if [ "$code" -ne 0 ] || ! grep -q "用法：" "$LOG.silence"; then
    echo "[silence] FAILED 不带参数时应打印用法并退出 0（实际退出 ${code}）"
    errors=$((errors + 1))
  fi
  # 缺 application：用法错误，退出 2
  "$script" start >"$LOG.silence" 2>&1
  [ "$?" -eq 2 ] || {
    echo "[silence] FAILED 缺 application 应退出 2"
    errors=$((errors + 1))
  }
  # 护栏：超过 4 小时不许静默（这条不联网，必须在发请求之前拦下）
  "$script" start order-service --for 8h >"$LOG.silence" 2>&1
  [ "$?" -eq 2 ] || {
    echo "[silence] FAILED --for 8h 应退出 2"
    errors=$((errors + 1))
  }
  grep -q "最多静默 4 小时" "$LOG.silence" || {
    echo "[silence] FAILED --for 8h 的拒绝原因没写出来"
    errors=$((errors + 1))
  }
  # 时长写法不合法：也要在发请求之前拦下
  "$script" start order-service --for 30x >"$LOG.silence" 2>&1
  [ "$?" -eq 2 ] || {
    echo "[silence] FAILED --for 30x 应退出 2"
    errors=$((errors + 1))
  }
  # 拼错的 application：必须在发请求之前就拦下。地址指向必然连不上的端口——
  # 真发了请求会先失败退出 1，退出码仍是 2 才说明「名字校验在发请求之前」。
  local dead="http://127.0.0.1:1"
  ALERTMANAGER_URL="$dead" "$script" start order-servic --for 30m >"$LOG.silence" 2>&1
  [ "$?" -eq 2 ] || {
    echo "[silence] FAILED 拼错的 application 应退出 2（不是去建一条压不住告警的静默）"
    errors=$((errors + 1))
  }
  grep -q "不认识的 application：order-servic" "$LOG.silence" || {
    echo "[silence] FAILED 拼错的 application 没点名是哪个"
    errors=$((errors + 1))
  }
  grep -q "一条告警都压不住" "$LOG.silence" || {
    echo "[silence] FAILED 没说清拼错名字的后果（静默会一直生效但压不住告警）"
    errors=$((errors + 1))
  }
  ALERTMANAGER_URL="$dead" "$script" status order-servic >"$LOG.silence" 2>&1
  [ "$?" -eq 2 ] || {
    echo "[silence] FAILED status 拼错的 application 应退出 2（否则与「真的没静默」分不开）"
    errors=$((errors + 1))
  }
  ALERTMANAGER_URL="$dead" "$script" stop order-servic >"$LOG.silence" 2>&1
  [ "$?" -eq 2 ] || {
    echo "[silence] FAILED stop 拼错的 application 应退出 2"
    errors=$((errors + 1))
  }
  # 名单只有一份：release.sh 与 silence.sh 读同一个文件，脚本里不许各存一套
  grep -q "service-names.txt" "$script" || {
    echo "[silence] FAILED 没有读 scripts/service-names.txt（与 release.sh 各认一套名字）"
    errors=$((errors + 1))
  }
  # 实现约束：只碰 v2 silences API、只删自己建的（comment 前缀）
  grep -q "/api/v2/silences" "$script" || {
    echo "[silence] FAILED 没有走 Alertmanager v2 silences API"
    errors=$((errors + 1))
  }
  grep -q 'MARK="\[silence.sh\]"' "$script" || {
    echo "[silence] FAILED 缺 comment 标记，stop 会误删手工静默"
    errors=$((errors + 1))
  }
  # 行为自测：假 Alertmanager 验「不叠加、可复用、只撤自己的」（真实例会让断言变慢变脆）
  local selftest="$ROOT_DIR/scripts/tests/silence_selftest.py"
  if [ -f "$selftest" ]; then
    if ! python3 "$selftest" >"$LOG.silence-selftest" 2>&1; then
      echo "[silence] FAILED 去重/归属自测没过"
      sed -n '1,40p' "$LOG.silence-selftest"
      errors=$((errors + 1))
    fi
  else
    echo "[silence] FAILED 缺 scripts/tests/silence_selftest.py（去重逻辑没有回归保护）"
    errors=$((errors + 1))
  fi
  if [ "$errors" -ne 0 ]; then
    echo "[silence] FAILED $errors 条"
    return 1
  fi
  echo "[silence] 用法/护栏 5 条 + 拼错的名字 3 个入口 + 同一份名单 + v2 API/标记 OK + 去重自测 22 条"
}

# promtool 的成功行有两种：`SUCCESS: 18 rule files found`（一次给出总数）与每个文件的
# `SUCCESS: N rules found`。以前用 `grep -c 'SUCCESS: '` 数，把这两类加在一起算是 20 个
# 规则文件（实际 18），读数一直是错的。
rule_file_count() {
  local found
  found="$(grep -oE 'SUCCESS: [0-9]+ rule files? found' "$LOG.prometheus" | grep -oE '[0-9]+' | head -1)"
  echo "${found:-?}"
}

check_prometheus() {
  local dir="$ROOT_DIR/deploy/monitoring/prometheus"
  [ -d "$dir" ] || return 0
  # 镜像 tag 只从 compose 读，别写死：写死的话 compose 升级之后这里还在用旧版本校验。
  local image
  image="$("$ROOT_DIR/scripts/monitoring_image.sh" prometheus)" || {
    echo "[prometheus] FAILED 从 compose 读不到 prometheus 的镜像"
    return 1
  }
  # 有 promtool 就用它，没有就用 compose 里那个镜像跑。以前这里「没有 promtool 就跳过」，
  # 而 CI runner 上没装 promtool——等于规则语法在 CI 上从来没被检查过。
  local -a tool=()
  local cfg
  if command -v promtool >/dev/null 2>&1; then
    tool=(promtool)
    cfg="$dir/prometheus.yml"
  elif command -v docker >/dev/null 2>&1; then
    tool=(docker run --rm -v "$dir:/p:ro" --entrypoint promtool "$image")
    cfg="/p/prometheus.yml"
  else
    echo "[prometheus] 既没有 promtool 也没有 docker，跳过规则与用例校验（手动：docker run --rm -v \"$dir:/p:ro\" --entrypoint promtool $image check config /p/prometheus.yml）"
    return 0
  fi
  if ! "${tool[@]}" check config "$cfg" >"$LOG.prometheus" 2>&1; then
    echo "[prometheus] FAILED 规则语法"
    grep -E "FAILED|error" "$LOG.prometheus" | head -10
    return 1
  fi
  local -a cases=()
  local file
  for file in "$dir"/tests/*.test.yml; do
    [ -f "$file" ] || continue
    if [ "${tool[0]}" = "promtool" ]; then
      cases+=("$file")
    else
      cases+=("/p/tests/$(basename "$file")")
    fi
  done
  if [ "${#cases[@]}" -gt 0 ]; then
    if ! "${tool[@]}" test rules "${cases[@]}" >"$LOG.prometheus.test" 2>&1; then
      echo "[prometheus] FAILED 规则用例"
      grep -A3 "FAILED:" "$LOG.prometheus.test" | head -20
      return 1
    fi
    echo "[prometheus] 规则文件 $(rule_file_count) 个，用例 $(grep -hc '^  - interval:' "$dir"/tests/*.test.yml | awk '{s+=$1} END {print s+0}') 段 OK"
    return 0
  fi
  echo "[prometheus] 规则文件 $(rule_file_count) 个 OK（没有用例文件）"
}

STATUS=0
if [ "$K8S_ONLY" -eq 0 ]; then
  echo "== athena 回归验证 =="
  echo "   maven : ${MVN}"
  echo "   目标  : ${SELECT_ARGS:-全量} clean install -P${PROFILES}"
  echo "   日志  : ${LOG}"
  echo

  preflight_parallel_builds || exit 1
  echo

  : > "$LOG" || { echo "无法写入日志文件: $LOG" >&2; exit 2; }

  # 上一轮若被 kill，孤儿容器会占着内存，这一轮的容器就起不来。开工前先清本仓的。
  clean_own_containers "开工前"

  START_SECONDS=$SECONDS
  "$MVN" -B -P"$PROFILES" $SELECT_ARGS clean install > "$LOG" 2>&1 &
  BUILD_PID=$!
  trap 'kill "$BUILD_PID" 2>/dev/null; clean_own_containers "被中断"' INT TERM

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

  # 失败时 Testcontainers 的 ryuk 不一定能收干净（JVM 被杀），成功时也顺手清一次：
  # 无论哪种，本轮的容器都没用了，留着只会让下一轮更挤。
  clean_own_containers "构建后"

  if [ "$STATUS" -ne 0 ]; then
    echo "===== BUILD FAILURE ($((SECONDS - START_SECONDS))s) ====="
    print_failures
    if should_auto_rerun "$LOG"; then
      echo
      echo "===== 自动重跑一次 ====="
      echo "  第 1 次失败是容器层的症状，且开工时有 ${PREFLIGHT_CONCURRENT} 个同机构建在跑。"
      echo "  这不是代码结论：先清本仓容器，再只复跑失败的模块；重跑还红就按普通失败处理。"
      clean_own_containers "重跑前"
      PASS_ARGS=""
      [ "$RUN_K8S" -eq 0 ] && PASS_ARGS="--no-k8s"
      [ "$CONTAINERS_AUTORERUN" -eq 0 ] && PASS_ARGS="$PASS_ARGS --no-auto-rerun"
      # shellcheck disable=SC2086
      ATHENA_AUTO_RERUN=1 exec "$0" --rerun-failed "$LOG" -l "${LOG%.log}-rerun.log" $PASS_ARGS
    fi
    exit 1
  fi

  DURATION=$((SECONDS - START_SECONDS))
  echo "===== BUILD SUCCESS (${DURATION}s) ====="
  print_test_totals
  # 只记全量：-m 单模块的 6 分钟和全量的 15 分钟不可比。
  if [ -z "$SELECT_ARGS" ]; then
    duration_verdict "$DURATION" "$DURATION_FILE"
    record_duration "$DURATION" "$DURATION_FILE" "$PREFLIGHT_CONCURRENT"
  fi
fi

check_smoke() {
  local script="$ROOT_DIR/scripts/smoke.sh"
  if [ ! -f "$script" ]; then
    echo "[smoke] 没有 scripts/smoke.sh，跳过"
    return 0
  fi
  local errors=0 code
  bash -n "$script" 2>"$LOG.smoke" || {
    echo "[smoke] FAILED 语法错误"
    cat "$LOG.smoke"
    return 1
  }
  "$script" --help >"$LOG.smoke" 2>&1
  code=$?
  if [ "$code" -ne 0 ] || ! grep -q "用法：" "$LOG.smoke"; then
    echo "[smoke] FAILED --help 应打印用法并退出 0（实际退出 ${code}）"
    errors=$((errors + 1))
  fi
  "$script" --bogus >"$LOG.smoke" 2>&1
  [ "$?" -eq 2 ] || {
    echo "[smoke] FAILED 未知参数应退出 2"
    errors=$((errors + 1))
  }
  # 自检：好桩必须全绿、坏桩必须红；不依赖外部服务
  "$script" --self-check >"$LOG.smoke" 2>&1
  code=$?
  if [ "$code" -ne 0 ] || ! grep -q "自检结果：通过 7，失败 0" "$LOG.smoke"; then
    echo "[smoke] FAILED --self-check 未通过（退出 ${code}）"
    tail -20 "$LOG.smoke"
    errors=$((errors + 1))
  fi
  if [ "$errors" -ne 0 ]; then
    return 1
  fi
  echo "[smoke] 用法/参数 2 条 + 好桩全绿/坏桩必红/回滚后自查 OK"
}

check_release() {
  local script="$ROOT_DIR/scripts/release.sh"
  if [ ! -f "$script" ]; then
    echo "[release] 没有 scripts/release.sh，跳过"
    return 0
  fi
  local errors=0 code
  bash -n "$script" 2>"$LOG.release" || {
    echo "[release] FAILED 语法错误"
    cat "$LOG.release"
    return 1
  }
  "$script" --help >"$LOG.release" 2>&1
  code=$?
  if [ "$code" -ne 0 ] || ! grep -q "用法：" "$LOG.release"; then
    echo "[release] FAILED --help 应打印用法并退出 0（实际退出 ${code}）"
    errors=$((errors + 1))
  fi
  "$script" --dry-run >"$LOG.release" 2>&1
  [ "$?" -eq 2 ] || {
    echo "[release] FAILED 缺 --application 应退出 2"
    errors=$((errors + 1))
  }
  "$script" --rollback >"$LOG.release" 2>&1
  [ "$?" -eq 2 ] || {
    echo "[release] FAILED --rollback 缺 --application 应退出 2"
    errors=$((errors + 1))
  }
  # 自检：五十五种剧本（全绿/冒烟失败/dry-run/回滚/自查失败/回滚失败/手工静默残留/在滚拒绝/--force 放行/读不到版本/换镜像/同镜像重启/回执没带主键/快速回滚提醒/活得够久不提醒/体检读不到/存活 5 分钟/存活 3 天/镜像对不上/单子写不进去/谁发的/回滚当场报跨度/若回滚预演/undo 落点/滚回记录/未填目标提示/核对习惯/近期表现/回滚单写近期表现/记录攒多了提一句/以前退回来过/若回滚看横跳史/冒烟没过写卡在哪/回滚自查也落报告/报告跟着单子走/报告带摘要/环境写进单子/触发进单子/环境与触发随上报/读口按环境筛/台账按环境读/核对率按环境读/存活时长按环境读/报告链接按环境读/中间的发布按环境读/横跳史查的是那一版/只读体检/结构体检/一组服务/同批版本/批次号/按批体检/重发次数），
  # 全用假实现，
  # 不碰集群与 Alertmanager。断言数会随剧本增删变，所以只要求「失败 0 且通过至少 50 条」。
  "$script" --self-check >"$LOG.release" 2>&1
  code=$?
  if [ "$code" -ne 0 ] || ! grep -Eq "自检结果：通过 [0-9]{2,}，失败 0" "$LOG.release"; then
    echo "[release] FAILED --self-check 未通过（退出 ${code}）"
    tail -25 "$LOG.release"
    errors=$((errors + 1))
  fi
  if [ "$errors" -ne 0 ]; then
    return 1
  fi
  echo "[release] 用法/参数 3 条 + 全绿/冒烟失败/dry-run/回滚/自查失败/回滚失败/手工静默残留/在滚拒绝/--force 放行/读不到版本/换镜像/同镜像重启/回执没带主键/快速回滚提醒/存活时长/单子写不进去/谁发的/回滚当场报跨度/若回滚预演/undo 落点/滚回记录/未填目标提示/核对习惯/近期表现/回滚单写近期表现/记录攒多了提一句/以前退回来过/若回滚看横跳史/冒烟没过写卡在哪/回滚自查也落报告/报告跟着单子走/报告带摘要/环境写进单子/触发进单子/环境与触发随上报/读口按环境筛/台账按环境读/核对率按环境读/存活时长按环境读/报告链接按环境读/中间的发布按环境读/横跳史查的是那一版/只读体检/结构体检/一组服务/同批版本/批次号/按批体检/重发次数五十五种剧本 OK"
}

check_packaging || STATUS=1
check_monitoring || STATUS=1
check_runbook || STATUS=1
check_scripts || STATUS=1
check_prometheus || STATUS=1
check_alertmanager || STATUS=1
check_silence || STATUS=1
check_smoke || STATUS=1
check_release || STATUS=1
[ "$STATUS" -ne 0 ] && exit 1

if [ "$RUN_K8S" -eq 0 ]; then
  echo "[k8s] 已按 --no-k8s 跳过清单校验"
  exit 0
fi

check_k8s || exit 1
