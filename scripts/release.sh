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
#       [--alert-url http://127.0.0.1:8085] [--ticket logs/release-order-service.md] \
#       [--operator zhang.san] [--trigger 'ci/gitlab#1234'] \
#       [--skip-rollout] [--skip-silence] [--force] [--dry-run]
#   ./scripts/release.sh --application order-service --rollback [--deploy athena-order] \
#       [--namespace athena] [--timeout 300s] [--ticket logs/rollback-order-service.md] \
#       [--rolled-back-to 41] [--alert-url http://127.0.0.1:8085] [--operator zhang.san] \
#       [--trigger cron] \
#       [--order http://<地址> [--prometheus http://127.0.0.1:9090]] [--skip-check] [--force]
#   ./scripts/release.sh --application order-service --status --alert-url http://127.0.0.1:8085
#                                            # 只读体检：最近一次发布 / 近 7 天 / 台账 / 回滚核对 / 结构体检，
#                                            # 不发布、不建静默、不上报、不写单子（给值班半夜看状态用）
#   ./scripts/release.sh --status --services order-service,stock-service --alert-url http://127.0.0.1:8085
#                                            # 一组服务一起看：每个服务六行，末尾一行汇总
#                                            # （几个读到 / 几个还没发过 / 几个算不出；结构体检只查一次）
#   发布时把这一批一起写进单子：在发布命令上加 --batch order-service,stock-service,point-service
#                                            # （必须包含 --application；只在发布用，与 --status/--rollback 互斥）
#                                            # 单子在「版本变化」下多一行「同批版本：…」，见 docs/design/release-ticket-batch.md
#   再加 --batch-no CHG-20261222-01（变更单号，人给）：上报时带上，发布成功后再读一次
#     GET /release/batch 打一行「== 这批（CHG-…）：3 个服务 2 个已发、1 个还没发（point-service）」，
#     单子多一行「批次：CHG-…」；只给 --batch-no 不给 --batch 时只上报、不打这句（不知道本该有谁）。
#     值班时也能按批看一组：--status --services a,b,c --batch-no CHG-… 会在汇总下多说一句
#     「这批（CHG-…）：…」——必须配 --services（清单是「本该有谁」的唯一来源），仍只读。
#     见 docs/design/release-batch-record.md
#   ./scripts/release.sh --self-check        # 用假实现把五十五种剧本跑一遍（不需要集群）
#
# 并发保护：发布（以及回滚）在动手之前先看同一个 deployment 是不是已经有滚动在跑——
#   有就拒绝（连静默都不建），避免两个人同时发时「一个人撤了静默，另一个人还在滚」，
#   也避免后发的那个人看到别人那次滚动的完成状态就误判「发布成功」。--force 显式跳过。
#   读不到状态（没权限 / 对象不存在）不阻断，只打 [warn]。
#
# 失败口径（写死，不靠人记）：
#   静默建不上 / 滚动重启失败 → 先撤静默再退出 1（还没动或已回滚，不需要留静默）；
#   冒烟失败 → **保留静默**，打印回滚命令，回滚完再手动 `silence.sh stop`。
# --rollback 是「收尾」动作，专给告警 AthenaReleaseRollbackOverdue 用：
#   rollout undo → rollout status → 回滚后自查 → 撤静默，一条命令；
#   rollout undo 或就绪失败时**保留静默**退出 1。
#   回滚后自查 = smoke.sh --rollback-check：只验目标服务健康 UP、近 10 分钟无新增 5xx，**不下单**
#   （回滚后跑的是旧版本，旧报文未必兼容，拿整条冒烟当自查会误判）。配了 --order 才跑；
#   自查失败照样撤静默（让告警继续响）、回滚单写「自查未通过」并退出 1——回滚已执行，这个结论不变。
#   配了 --alert-url 还会 POST /release/rollback 落一条 kind=rollback 的记录（刷新回滚 Gauge，
#   让「红了 30 分钟没人管」那条告警停），上传失败只打 [warn]，不影响回滚结论。
#
# 环境变量：KUBECTL / SILENCE_CMD / SMOKE_CMD / CURL 可替换实现（自检用），默认 kubectl 与仓库脚本；
#          ALERTMANAGER_URL 透传给 silence.sh；ALERT_SERVICE_URL 等同于 --alert-url。
# 报告上传：配了 --alert-url 就把冒烟报告 POST 给 alert-service（成功失败都传）；
#          上传失败只在输出里标 [warn]，**不改变发布结论**（结论由冒烟定）。
#
# 发布后体检（hint_fast_rollback，见 docs/design/release-fast-rollback-hint.md）：
#   收尾时查一次 GET /release/stats?application=..&days=7，若近 7 天有过「撤掉的那版活不到 30 分钟」，
#   就在输出里提醒一句「先看发布检查项」；查询失败只 [warn]、什么都不打也算正常，**不改发布结论**。
#   阈值 30 分钟与 alert-service 的 ReleaseReportMetrics.FAST_ROLLBACK 必须一致，改一处要改两处。
#
# 回滚当场报跨度（hint_rollback_span，见 docs/design/rollback-span-hint.md）：
#   回滚单落库后查一次 GET /release/rollback-targets?application=..&days=1，读 lastHops（窗口内最近一次），
#   0 说「回到同一版」、1~2 说「退了 N 版」、>=3 三行 [warn]（中间版本的迁移还在环境里）。
#   用 lastHops 而不是 maxHops：后者是窗口内最大值，今天早上退过五版、现在退一版会误报「你退了五版」。
#   阈值 3 与 alert-service 的 ReleaseReportMetrics.WIDE_ROLLBACK 必须一致，改一处要改两处。
#   读不到只 [warn]、不影响回滚结论。
#
# 回滚单记「这版活了多久」（measure_survival，见 docs/design/release-survival-time.md）：
#   回滚时查最近一条 kind=release 的 finishedAt，与当前被撤镜像比对同一个 tag 才算，
#   写进回滚单「存活时长」一行；不到 30 分钟额外 [warn]（同一条事故线 AthenaReleaseRolledBackFast）。
#   退了几版也写进回滚单「回滚跨度」一行（见 docs/design/rollback-span-ticket.md）。
#   配不上就写「算不出（原因）」，不拿别人的发布时间凑数；失败只 [warn]，不改回滚结论。
#   发布单把 revision 差解读成「中间隔了几次发布」（见 docs/design/release-revision-gap.md）。
#   中间那几次是谁、成没成也列在单子上（见 docs/design/release-gap-detail.md）。
#   回滚单写「退回去的版本」上次成没成（见 docs/design/rollback-target-health.md）。
#   回滚单写「还能再退几个版本」（见 docs/design/release-version-earlier.md）。
#          回执带自增主键（data.id）时打印 GET /release/record?id= 这种精确地址并写进发布单，
#          回执没带（驱动不给主键）就退回 /release/last——地址失效不会让脚本失败。
# 操作人留痕（见 docs/design/release-operator.md）：
#   单子上记「谁发的」，名字按 --operator > ATHENA_RELEASE_OPERATOR > git config user.name > whoami 取，
#   并把来源一起写上——前两个是人自己声明的，后两个只是「这台机器上是谁」，可信度不同不能混。
#   读不到名字就写「未知」，绝不让它影响发布结论；名字同时随上报带上（operator=），
#   否则 /release/history 与 /release/record 看不到人，只有本地那份单子知道。
# 发布单：配了 --ticket 就在结束时写一份 Markdown（结论 / 版本 / 每步耗时 / 报告路径 / 上传回执 / 下一步），
#        失败也写，--dry-run 不写（没发生的事写成记录会误导）；路径同时以 ticketPath 上报，
#        存进 release_record.ticket_path，换台机器也能从 GET /release/last 找到它。
# 退出码：0 成功，1 流程失败，2 用法错误。

set -uo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
KUBECTL="${KUBECTL:-kubectl}"
SILENCE_CMD="${SILENCE_CMD:-$ROOT_DIR/scripts/silence.sh}"
SMOKE_CMD="${SMOKE_CMD:-$ROOT_DIR/scripts/smoke.sh}"
CURL="${CURL:-curl}"

APPLICATION=""
DEPLOY=""
# 服务名 → 集群里的 Deployment 名，读的是 scripts/service-names.txt（**唯一一份**，silence.sh
# 也读同一个文件）。左边是 `--application` / `--services` / `--batch` 认的名字，与 prometheus 的
# job、告警的 application 标签同一套（`spring.application.name` 去掉 `spring-cloud-` / `athena-`
# 前缀）；右边是 deploy/kubernetes 里 Deployment 的 metadata.name。
#
# 为什么不推导：`${APPLICATION%-service}` 对 eureka-server、admin-server 不成立（清单里叫
# athena-eureka、athena-admin），照它算出来是 athena-eureka-server，rollout 直接 NotFound。
# 为什么不写在脚本里：静默脚本按 application 匹配，两份名单只要不同步就会出现「发布认的名字
# 静默不认」，而静默建错的后果是它一直「生效」却一条告警都压不住。
# scripts/check_release_services.py 守这份文件与两个读它的人。
SERVICE_NAMES_FILE="${SERVICE_NAMES_FILE:-$ROOT_DIR/scripts/service-names.txt}"
KNOWN_SERVICES=()
if [ -r "$SERVICE_NAMES_FILE" ]; then
  while read -r known_name known_deploy _known_rest; do
    case "${known_name}" in ''|'#'*) continue ;; esac
    [ -n "${known_deploy}" ] || continue
    KNOWN_SERVICES+=("${known_name}:${known_deploy}")
  done <"$SERVICE_NAMES_FILE"
fi
NAMESPACE="athena"
KUBE_CONTEXT=""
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
SKIP_CHECK=0
DRY_RUN=0
# release_record 攒到这个量就该提一句（只提示，脚本永不删）：5000 行约等于每天发一次攒三年；
# 可删 1000 行说明留存窗口早该收了，哪怕总行数还没到
RETENTION_TOTAL_HINT=5000
RETENTION_STALE_HINT=1000
SELF_CHECK=0
# 发布单的落盘结果：只用于终端汇总（进单子会自指），写失败时标成「写不进去」
TICKET_STATE=""
# 回滚单专用：被撤那版从发布收尾到本次回滚活了多久（算不出时写原因），发布流程不用
SURVIVAL_STATE=""
# 回滚跨度进单子：只在回滚流程里由 hint_rollback_span 设置，发布单永远为空
SPAN_STATE=""
# 谁发的：OPERATOR 是命令行给的原文，后两个是解析后的名字与来源（见 resolve_operator）
OPERATOR=""
OPERATOR_NAME=""
OPERATOR_SOURCE=""
SILENCED=0
LEFTOVER_SILENCE=0
FORCE=0
DEPLOY_IMAGE=""
DEPLOY_REVISION=""
DEPLOY_IMAGE_BEFORE=""
DEPLOY_REVISION_BEFORE=""
VERSION_STATE="未比较"
# 发布单的「版本跨度」：revision 差 > 1 才写，回滚不写
VERSION_GAP_STATE=""
# 发布单的「中间的发布」：只在版本跨度成立时查，列出区间内的记录
GAP_DETAIL_STATE=""
# 回滚单的「退回去的版本」：回滚后读到的镜像在监控里上次成没成
TARGET_RELEASE_STATE=""
# 回滚单的「还能再退几个版本」：台账里比退回去的那版更早发过的不同镜像数
EARLIER_STATE=""
# 回滚单的「候选版本」：比退回去的那版更早的版本，按从近到远列，标上次成没成
CANDIDATE_STATE=""
# 回滚单的「处置建议」：把上面几行的事实翻成一句下一步该干什么
ADVICE_STATE=""
# 发布单的「若回滚」：发布失败时提前算出 undo 会退到哪一版
ROLLBACK_OPTION_STATE=""
# 回滚单的「undo 落点」：集群里上一个 ReplicaSet 的镜像（不是台账里的候选）
UNDO_TARGET_STATE=""
# 回滚单的「核对习惯」：这个服务近 7 天撤过几次、几次填了目标（读 /release/rollback-targets）
HABIT_STATE=""
# 回滚单的「以前退回来过」：这版历史上被退回来过几次（读 /release/history?kind=rollback&image=）
ROLLBACK_HISTORY_STATE=""
# 冒烟报告里第一条没过的断言（失败分支才写）
SMOKE_FAILURE_STATE=""
# 发布单的「近期表现」：这个服务近 7 天发了多少次、几次没过（读 /release/stats）
RECENT_STATE=""
PREV_REVISION=""
PREV_IMAGE=""
# 回滚单的「滚回记录」：--rolled-back-to 填的和集群落点对不对得上（上报已发出，只提示不改）
ROLLBACK_MATCH_STATE=""
ROLLBACK=0
# --status：只读体检。和 --rollback 一样是「另一件事」，不参与发布流程
STATUS=0
# 体检读到的最近一版镜像（台账那行要拿它去 /release/versions 精确匹配）
STATUS_IMAGE=""
# 这一版是「读到了 / 还没发过 / 算不出」：汇总那行要按这个分类数，靠文案前缀判断太脆
STATUS_KIND=""
# 组模式的短话与 ALTER：每个服务那行只放短话，完整 ALTER 在汇总里给一次
SCHEMA_SHORT=""
SCHEMA_ALTER=""
# --services：一次看一组（只在 --status 下有效），拆完放这里
SERVICES=""
SERVICE_LIST=()
# --batch：这一批一起发的服务（发布单里记一行「同批版本」），只在发布时用
BATCH=""
BATCH_LIST=()
BATCH_TEXT=""
# --batch-no：同一次上线的变更单号（CHG-20261222-01），人给；带上才按批查得到「谁没发」
BATCH_NO=""
GROUP_OK=0
GROUP_NONE=0
GROUP_UNKNOWN=0
LAST_KIND=""
# 组里每个读到最近一版的：服务|版本号|revision；有一个是 digest 就整组不比（版本号不存在）
GROUP_ROWS=()
GROUP_HAS_DIGEST=0
# 最近一版的短 tag（order:1.4.0）与 revision：组模式要并排比「整组是不是同一批发的」
STATUS_TAG=""
STATUS_REVISION=""
ROLLED_BACK_TO=""
TICKET=""
TICKET_TITLE="发布单"
TRIGGER=""
TRIGGER_STATE=""
SILENCE_STATE="未启用"
CHECK_FAILED=0
UPLOAD_STATE="没配 --alert-url（报告只在本地）"
# 报告的线上地址：进了监控才有值；失败分支与发布单都要用它，所以提到全局
REPORT_LINK=""
STEP_NAMES=()
STEP_SECS=()
STEP_RESULTS=()
CUR_STEP=""
STEP_START=0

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
    --ticket) TICKET="${2:?--ticket 需要一个路径}"; shift 2 ;;
    --operator) OPERATOR="${2:?--operator 需要一个名字}"; shift 2 ;;
    --trigger) TRIGGER="${2:?--trigger 需要一句说明（谁/什么发起的）}"; shift 2 ;;
    --rollback) ROLLBACK=1; shift ;;
    --status) STATUS=1; shift ;;
    --services) SERVICES="${2:?--services 需要逗号分隔的服务名}"; shift 2 ;;
    --batch) BATCH="${2:?--batch 需要逗号分隔的服务名}"; shift 2 ;;
    --batch-no) BATCH_NO="${2:?--batch-no 需要变更单号（如 CHG-20261222-01）}"; shift 2 ;;
    --rolled-back-to) ROLLED_BACK_TO="${2:?--rolled-back-to 需要版本号或 revision}"; shift 2 ;;
    --skip-rollout) SKIP_ROLLOUT=1; shift ;;
    --skip-check) SKIP_CHECK=1; shift ;;
    --skip-silence) SKIP_SILENCE=1; shift ;;
    --force) FORCE=1; shift ;;
    --dry-run) DRY_RUN=1; shift ;;
    --self-check) SELF_CHECK=1; shift ;;
    -h|--help) usage; exit 0 ;;
    *) die_usage "未知参数：$1" ;;
  esac
done

# --services 是「一组」，--application 是「一个」：同时给说不清要看哪个
if [ -n "$SERVICES" ]; then
  [ -z "$APPLICATION" ] || die_usage "--services 和 --application 只能给一个"
  [ "$STATUS" -eq 1 ] || die_usage "--services 只能和 --status 一起用（发布/回滚一次只针对一个服务）"
fi
# --batch 是「这一批一起发的那些」（发布单里记一行同批版本），只在发布时用；
# 看一组状态是 --services，两件事别混。
if [ -n "$BATCH" ]; then
  [ "$STATUS" -eq 0 ] || die_usage "--batch 是发布时记「这一批」的，看一组状态请用 --services"
  [ "$ROLLBACK" -eq 0 ] || die_usage "--batch 只用在发布上（回滚单不记同批版本）"
fi
# --batch-no 有两个用处：发布时把批次记进单子与上报；值班时 --status --services 按批看一组。
# 单服务状态（没给 --services）与回滚都不带它：一个服务谈不上「这批齐了没有」，撤一个服务更无关。
if [ -n "$BATCH_NO" ]; then
  if [ "$STATUS" -eq 1 ]; then
    [ -n "$SERVICES" ] || die_usage "--batch-no 是发布时记批次的，看一组状态请用 --services"
  fi
  [ "$ROLLBACK" -eq 0 ] || die_usage "--batch-no 只用在发布上（回滚单不记批次）"
  [ "${#BATCH_NO}" -le 64 ] || die_usage "--batch-no 最多 64 字符（变更单号，不是备注）"
  case "$BATCH_NO" in
    *[[:cntrl:]]*) die_usage "--batch-no 不允许换行、制表符这类控制字符" ;;
  esac
fi

step() {
  echo "== $*"
}

# 发布单的步骤计时：macOS 自带 bash 3.2 没有关联数组，用三个并列数组
begin_step() {
  CUR_STEP="$1"
  STEP_START=$SECONDS
}

end_step() {
  [ -n "$CUR_STEP" ] || return 0
  STEP_NAMES+=("$CUR_STEP")
  STEP_SECS+=("$((SECONDS - STEP_START))")
  STEP_RESULTS+=("$1")
  CUR_STEP=""
}

# 谁发的：显式 --operator > 环境变量 > git config user.name > whoami，并把来源记下来。
# 名字是「谁发的」还是「这台机器上是谁」，看来源才知道；光写名字等于让人把猜测当事实。
# 读不到就叫「未知」，不让它影响任何结论。
resolve_operator() {
  [ -n "$OPERATOR_NAME" ] && return 0
  if [ -n "$OPERATOR" ]; then
    OPERATOR_NAME="$OPERATOR"
    OPERATOR_SOURCE="--operator"
    return 0
  fi
  if [ -n "${ATHENA_RELEASE_OPERATOR:-}" ]; then
    OPERATOR_NAME="$ATHENA_RELEASE_OPERATOR"
    OPERATOR_SOURCE="环境变量 ATHENA_RELEASE_OPERATOR"
    return 0
  fi
  local guess
  guess="$(git -C "$ROOT_DIR" config user.name 2>/dev/null || true)"
  if [ -n "$guess" ]; then
    OPERATOR_NAME="$guess"
    OPERATOR_SOURCE="git config user.name（没显式给，可能是这台机器的默认身份）"
    return 0
  fi
  guess="$(whoami 2>/dev/null || true)"
  if [ -n "$guess" ]; then
    OPERATOR_NAME="$guess"
    OPERATOR_SOURCE="whoami（没显式给，只是登录名）"
    return 0
  fi
  OPERATOR_NAME="未知"
  OPERATOR_SOURCE="读不到用户名"
}

# 发布单：只写事实（结论 / 耗时 / 报告路径 / 上传回执 / 下一步），判断留给看的人
write_ticket() {
  local verdict="$1" next="$2" size="" rows="" i=0 dir copy_of="" copy_name="" copy_sum=""
  [ -n "$TICKET" ] || return 0
  if [ "$DRY_RUN" -eq 1 ]; then
    echo "   [skip] --dry-run 不写发布单：什么都没发生，写成记录会误导"
    return 0
  fi
  [ -s "$REPORT" ] && size="（$(wc -c < "$REPORT" | tr -d ' ') 字节）"
  while [ "$i" -lt "${#STEP_NAMES[@]}" ]; do
    rows="${rows}| ${STEP_NAMES[$i]} | ${STEP_SECS[$i]}s | ${STEP_RESULTS[$i]} |
"
    i=$((i + 1))
  done
  [ -n "$rows" ] || rows="| （还没走到任何步骤） | 0s | — |
"
  resolve_operator
  # 同一服务多环境（staging/prod 各一套 --alert-url）时，两份单子长得一样，
  # 只有 deployment 那行不同：把集群记下来，复盘时第一眼就知道这是哪台机器上的事。
  prepare_labels
  ADVICE_STATE="$(advice_text)"
  ROLLBACK_MATCH_STATE="$(rolled_back_match_text)"
  dir="$(dirname "$TICKET")"
  mkdir -p "$dir" 2>/dev/null || true
  # 单子会被贴进群、工单、复盘记录，报告却留在跑发布的那台机器上：复制一份到单子旁边，
  # 两者一起归档。复制失败只 [warn]，单子照写原件路径（没有副本不等于发布失败）。
  if [ -n "$REPORT" ] && [ -s "$REPORT" ]; then
    case "$TICKET" in
      *.md) copy_of="${TICKET%.md}.smoke.json" ;;
      *) copy_of="${TICKET}.smoke.json" ;;
    esac
    if cp -f "$REPORT" "$copy_of" 2>/dev/null; then
      copy_name="$(basename "$copy_of")"
      # 同一张单子反复发布时副本会被覆盖：给个摘要，人拿两个文件一算就知道是不是同一次
      copy_sum="$(shasum -a 256 "$copy_of" 2>/dev/null | awk '{print substr($1, 1, 12)}')"
      [ -n "$copy_sum" ] || copy_sum="$(sha256sum "$copy_of" 2>/dev/null | awk '{print substr($1, 1, 12)}')"
    else
      echo "   [warn] 报告没复制到单子旁边（${copy_of}），单子只写原件路径，结论不变" >&2
    fi
  fi
  # 先在内存里渲染完整一份：直写重定向失败会在磁盘满时留下半份单子，比没有更糟
  local body
  body="$(
    echo "# ${TICKET_TITLE}：$APPLICATION"
    echo
    echo "- 时间：$(date -u +%Y-%m-%dT%H:%M:%SZ)"
    echo "- 环境：${KUBE_CONTEXT}（ns=${NAMESPACE}）"
    echo "- 结论：$verdict"
    [ -n "$ADVICE_STATE" ] && echo "- 处置建议：${ADVICE_STATE}"
    echo "- deployment：${DEPLOY}（ns=${NAMESPACE}）"
    echo "- 版本：$(version_line)"
    echo "- 版本变化：${VERSION_STATE}"
    [ -n "$BATCH_NO" ] && echo "- 批次：${BATCH_NO}"
    [ -n "$BATCH_TEXT" ] && echo "- 同批版本：${BATCH_TEXT}"
    [ -n "$ROLLBACK_OPTION_STATE" ] && echo "- 若回滚：${ROLLBACK_OPTION_STATE}"
    [ -n "$VERSION_GAP_STATE" ] && echo "- 版本跨度：${VERSION_GAP_STATE}"
    [ -n "$GAP_DETAIL_STATE" ] && echo "- 中间的发布：${GAP_DETAIL_STATE}"
    echo "- 操作人：${OPERATOR_NAME}（${OPERATOR_SOURCE}）"
    [ -n "$TRIGGER_STATE" ] && echo "- 触发：${TRIGGER_STATE}"
    [ -n "$RECENT_STATE" ] && echo "- 近期表现：${RECENT_STATE}"
    [ -n "$SURVIVAL_STATE" ] && echo "- 存活时长：${SURVIVAL_STATE}"
    [ -n "$TARGET_RELEASE_STATE" ] && echo "- 退回去的版本：${TARGET_RELEASE_STATE}"
    [ -n "$ROLLBACK_HISTORY_STATE" ] && echo "- 以前退回来过：${ROLLBACK_HISTORY_STATE}"
    [ -n "$EARLIER_STATE" ] && echo "- 还能再退：${EARLIER_STATE}"
    [ -n "$CANDIDATE_STATE" ] && echo "- 候选版本：${CANDIDATE_STATE}"
    [ -n "$UNDO_TARGET_STATE" ] && echo "- undo 落点：${UNDO_TARGET_STATE}"
    [ -n "$ROLLBACK_MATCH_STATE" ] && echo "- 滚回记录：${ROLLBACK_MATCH_STATE}"
    [ -n "$HABIT_STATE" ] && echo "- 核对习惯：${HABIT_STATE}"
    [ -n "$SPAN_STATE" ] && echo "- 回滚跨度：${SPAN_STATE}"
    echo "- 静默：${DURATION}（${SILENCE_STATE}）"
    if [ -n "$REPORT" ]; then
      echo "- 冒烟报告：${REPORT}${size}"
    else
      echo "- 冒烟报告：（本次不产生，最近一次见 GET /release/last）"
    fi
    if [ -n "$copy_name" ]; then
      if [ -n "$copy_sum" ]; then
        echo "- 报告副本：${copy_name}（和这张单子放在一起，sha256 ${copy_sum}）"
      else
        echo "- 报告副本：${copy_name}（和这张单子放在一起）"
      fi
    fi
    [ -n "$SMOKE_FAILURE_STATE" ] && echo "- 卡在哪：${SMOKE_FAILURE_STATE}"
    echo "- 报告上传：$UPLOAD_STATE"
    echo
    echo "## 步骤"
    echo
    echo "| 步骤 | 耗时 | 结果 |"
    echo "| --- | --- | --- |"
    printf '%s' "$rows"
    echo
    echo "## 下一步"
    echo
    echo "$next"
  )"
  # 先看目录能不能写：直接重定向失败时 bash 会先往 stderr 扔一句「Not a directory」，
  # 混在发布输出里像脚本崩了；守卫住之后降级路径只有我们自己那行 [warn]
  if [ -d "$dir" ] && [ -w "$dir" ] && printf '%s\n' "$body" > "$TICKET" 2>/dev/null; then
    echo "   发布单：$TICKET"
    return 0
  fi
  # 写不进去不改结论、不改退出码：发布已经执行了，记录没落盘不等于操作失败。
  # 但绝不能假装写成功——内容整份打到 stderr，现场或 CI 日志里还能捞回来。
  echo "   [warn] 发布单写不进去：${TICKET}（目录不可写或磁盘满），改为打在下面，退出码不变" >&2
  printf '%s\n' "$body" >&2
  TICKET_STATE="写不进去（${TICKET}），内容已打到标准错误"
  return 0
}

# 同一个 deployment 上是不是已经有滚动在跑（别人在发，或上一次没滚完）。
# 0 = 空着，1 = 在滚，2 = 看不出来（没权限 / 对象不存在 / 字段不全）。
# 用 generation/observedGeneration 与副本数判定，比 Progressing 条件可靠：
# 稳态下 Progressing=True(NewReplicaSetAvailable) 是常态，拿它判会一直误报。
rollout_busy() {
  local out gen obs updated total available
  out="$("$KUBECTL" -n "$NAMESPACE" get "deployment/${DEPLOY}" -o jsonpath='\
{.metadata.generation} {.status.observedGeneration} {.status.updatedReplicas} \
{.status.replicas} {.status.availableReplicas}' 2>/dev/null)" || return 2
  read -r gen obs updated total available <<<"$out"
  case "${gen:-x}${obs:-x}${updated:-x}${total:-x}${available:-x}" in
    *[!0-9]*) return 2 ;;
  esac
  if [ "$obs" -lt "$gen" ] || [ "$updated" -lt "$total" ] || [ "$total" -gt "$available" ]; then
    return 1
  fi
  return 0
}

# 动手之前的一次性检查：拒绝发生在任何副作用之前（连静默都不建）
guard_concurrent_rollout() {
  if [ "$FORCE" -eq 1 ]; then
    echo "   [force] 按 --force 跳过「有没有别的发布在滚」的检查"
    return 0
  fi
  rollout_busy
  case $? in
    1)
      echo "   这个 deployment 已经有一次滚动在跑（别人在发，或上一次没滚完）：${NAMESPACE}/${DEPLOY}" >&2
      echo "   现在再发一次会互相踩：后发的那个人可能把前一次的结果当成自己的「发布成功」。" >&2
      echo "   先看进度：$KUBECTL -n $NAMESPACE rollout status deployment/$DEPLOY" >&2
      echo "   确认要覆盖（比如上一次流水线已经死了）再加 --force。" >&2
      return 1
      ;;
    2)
      echo "   [warn] 看不出 ${NAMESPACE}/${DEPLOY} 有没有在滚（没权限或对象不存在），按「没有」继续" >&2
      return 0
      ;;
  esac
  echo "   没有别的发布在滚（generation 已 observed，副本都就绪）"
  return 0
}

# 当前 deployment 跑的镜像 / revision：各一条命令，读不到就空，绝不阻断发布
current_image() {
  "$KUBECTL" -n "$NAMESPACE" get "deployment/${DEPLOY}" \
    -o jsonpath='{.spec.template.spec.containers[0].image}' 2>/dev/null | tr -d '\r\n' || true
}

current_revision() {
  "$KUBECTL" -n "$NAMESPACE" get "deployment/${DEPLOY}" \
    -o jsonpath='{.metadata.annotations.deployment\.kubernetes\.io/revision}' 2>/dev/null | tr -d '\r\n' || true
}

# 发布后（回滚后）读一次：存档用，读不到只留空
read_deploy_version() {
  if [ "$DRY_RUN" -eq 1 ]; then
    echo "   [dry-run] $KUBECTL -n $NAMESPACE get deployment/$DEPLOY -o jsonpath='{.spec.template.spec.containers[0].image}'"
    echo "   [dry-run] $KUBECTL -n $NAMESPACE get deployment/$DEPLOY -o jsonpath='{.metadata.annotations.deployment\.kubernetes\.io/revision}'"
    return 0
  fi
  DEPLOY_IMAGE="$(current_image)"
  DEPLOY_REVISION="$(current_revision)"
  if [ -z "$DEPLOY_IMAGE" ] && [ -z "$DEPLOY_REVISION" ]; then
    echo "   [warn] 读不到 ${NAMESPACE}/${DEPLOY} 的镜像与 revision（没权限或对象不存在），发布单会写「未知」" >&2
    return 0
  fi
  echo "   版本：${DEPLOY_IMAGE:-未知}（revision ${DEPLOY_REVISION:-未知}）"
}

# 滚动之前读一次：只为了后面说清「这次到底换没换版本」。--skip-rollout / --dry-run 不读
read_deploy_version_before() {
  if [ "$DRY_RUN" -eq 1 ]; then
    echo "   [dry-run] 不读发布前版本（没有真实滚动，前后无从比）"
    return 0
  fi
  DEPLOY_IMAGE_BEFORE="$(current_image)"
  DEPLOY_REVISION_BEFORE="$(current_revision)"
}

# 集群里「上一个 revision」跑的镜像：rollout undo 退到的就是它。
# 台账候选来自 30 天的发布记录，集群里的 ReplicaSet 来自 revisionHistoryLimit，
# 两边随时可能对不上（有人手工 set image、候选超出保留数、窗口外的版本……），
# 所以回滚单要把集群这一版单独写出来，让人按 undo 之前能核对。
# 一次调用拿全 ns 的 rs，按 owner 与 revision 过滤：只认「比当前 revision 小的最大那个」，
# 不按名字排序（rs 名带随机后缀，字典序和 revision 无关）。
read_prev_rs_image() {
  PREV_REVISION=""
  PREV_IMAGE=""
  local cur="${DEPLOY_REVISION_BEFORE:-$DEPLOY_REVISION}"
  [ -n "$cur" ] || return 0
  [ "$DRY_RUN" -eq 1 ] && return 0
  local out hit
  out="$("$KUBECTL" -n "$NAMESPACE" get rs \
    -o jsonpath='{range .items[*]}{.metadata.ownerReferences[0].name}{"|"}{.metadata.annotations.deployment\.kubernetes\.io/revision}{"|"}{.spec.template.spec.containers[0].image}{"\n"}{end}' 2>/dev/null)" || true
  [ -n "$out" ] || return 0
  hit="$(printf '%s\n' "$out" | awk -F'|' -v d="$DEPLOY" -v cur="$cur" '
    $1 == d && $2 != "" && $2 + 0 < cur + 0 && $3 != "" {
      if ($2 + 0 > best) { best = $2 + 0; img = $3 }
    }
    END { if (img != "") printf "%s %s", best, img }')"
  [ -n "$hit" ] || return 0
  PREV_REVISION="${hit%% *}"
  PREV_IMAGE="${hit#* }"
  echo "   集群里上一版：${PREV_IMAGE}（revision ${PREV_REVISION}）"
}

# 中间隔了几次发布：revision 是 k8s 自己加的发布序号，差 N 就是中间还有 N-1 次。
# 只看两个坐标，不查接口；两端都得是数字，否则算不出（宁可不说也不猜）。
revision_gap_text() {
  local before="$DEPLOY_REVISION_BEFORE" after="$DEPLOY_REVISION" gap
  [ -n "$before" ] && [ -n "$after" ] || return 0
  case "$before$after" in *[!0-9]*) return 0 ;; esac
  gap=$((after - before))
  [ "$gap" -gt 1 ] || return 0
  echo "中间隔了 $((gap - 1)) 次发布（revision ${before} → ${after}）"
}

# 中间那几次发布：只列 revision 严格落在 (before, after) 之间的记录。
# 只在「版本跨度」成立（差 > 1）时才查——正常连续发版一次请求都不多发。
describe_skipped_releases() {
  GAP_DETAIL_STATE=""
  [ -n "$VERSION_GAP_STATE" ] || return 0
  local before="$DEPLOY_REVISION_BEFORE" after="$DEPLOY_REVISION" low high
  [ -n "$before" ] && [ -n "$after" ] || return 0
  case "$before$after" in *[!0-9]*) return 0 ;; esac
  if [ "$before" -lt "$after" ]; then
    low=$((before + 1)); high=$((after - 1))
  else
    low=$((after + 1)); high=$((before - 1))
  fi
  [ "$low" -le "$high" ] || return 0
  if [ -z "$ALERT_URL" ]; then
    GAP_DETAIL_STATE="查不到（没配 --alert-url，监控里没有中间那几次）"
    return 0
  fi
  # 按环境读：revision 只在同一个集群里有先后意义。两台机器各一套编号时，另一个集群的 41 会被当成
  # 「这次跳过的中间那一版」列进来——它的镜像、成败都是那台机器的事，写在本单上会把人引到错的方向。
  local url="$ALERT_URL/release/history?application=$(url_encode "$APPLICATION")&kind=release&limit=20$(env_param)"
  if [ "$DRY_RUN" -eq 1 ]; then
    echo "   [dry-run] $CURL -sS --max-time 5 $url"
    return 0
  fi
  local out hit
  if ! out="$("$CURL" -sS --max-time 5 "$url" 2>&1)"; then
    GAP_DETAIL_STATE="查不到（读不到 /release/history）"
    echo "   [warn] 中间那几次发布没查成（读不到 /release/history）：${out:-无输出}" >&2
    return 0
  fi
  case "$out" in
    *'"code":"0"'*|*'"code": "0"'*) ;;
    *) GAP_DETAIL_STATE="查不到（alert-service 返回异常）"; return 0 ;;
  esac
  # 记录是倒序的（最新在前），只留区间内的；一条都不留也要说清，那说明中间几次没走这套脚本
  hit="$(printf '%s' "$out" | sed 's/},{/}\n{/g' | awk -v low="$low" -v high="$high" '
    BEGIN { part = ""; n = 0 }
    {
      if (!match($0, /"revision":"[0-9]+"/)) next
      rev = substr($0, RSTART + 12, RLENGTH - 13)
      if (rev + 0 < low + 0 || rev + 0 > high + 0) next
      ok = index($0, "\"ok\":true") ? "成功" : "失败"
      img = ""
      if (match($0, /"imageTag":"[^"]*"/)) {
        img = substr($0, RSTART + 12, RLENGTH - 13)
        sub(/.*\//, "", img)
      }
      n++
      if (n <= 5) part = part (part == "" ? "" : "｜") rev " " ok (img == "" ? "" : "（" img "）")
    }
    END {
      if (n > 5) part = part "｜…还有 " (n - 5) " 条"
      if (n > 0) printf "%s", part
    }')"
  if [ -n "$hit" ]; then
    GAP_DETAIL_STATE="$hit"
    echo "   中间的发布：$hit"
    return 0
  fi
  GAP_DETAIL_STATE="查不到（监控里没有 revision ${low}~${high} 的记录）"
}

# 前后一比，出「版本变化」的文案。存档信息，不改结论、不改退出码
compare_deploy_version() {
  local verb
  if [ "$1" = "回滚" ]; then verb="切回"; else verb="切换"; fi
  # undo 也会让 revision 自增，差出来的数字是 undo 本身造成的，回滚单不写这一行
  VERSION_GAP_STATE=""
  [ "$1" = "回滚" ] || VERSION_GAP_STATE="$(revision_gap_text)"
  if [ "$DRY_RUN" -eq 1 ]; then
    VERSION_STATE="dry-run 未比较"
    return 0
  fi
  if [ -z "$DEPLOY_IMAGE_BEFORE$DEPLOY_REVISION_BEFORE" ]; then
    VERSION_STATE="发布前读不到版本，无法比较（之后：${DEPLOY_IMAGE:-未知}）"
    return 0
  fi
  if [ -z "$DEPLOY_IMAGE$DEPLOY_REVISION" ]; then
    VERSION_STATE="之后读不到版本，无法比较（之前：${DEPLOY_IMAGE_BEFORE}）"
    return 0
  fi
  if [ "$DEPLOY_IMAGE" != "$DEPLOY_IMAGE_BEFORE" ]; then
    VERSION_STATE="镜像已${verb}：${DEPLOY_IMAGE_BEFORE} → ${DEPLOY_IMAGE}"
    VERSION_STATE="${VERSION_STATE}（revision ${DEPLOY_REVISION_BEFORE:-?} → ${DEPLOY_REVISION:-?}）"
    echo "   版本变化：$VERSION_STATE"
    return 0
  fi
  if [ "$DEPLOY_REVISION" != "$DEPLOY_REVISION_BEFORE" ]; then
    if [ "$1" = "回滚" ]; then
      VERSION_STATE="同一镜像回到上一版（image 未变，revision ${DEPLOY_REVISION_BEFORE:-?} → ${DEPLOY_REVISION:-?}）"
    else
      VERSION_STATE="同一镜像重启（image 未变，revision ${DEPLOY_REVISION_BEFORE:-?} → ${DEPLOY_REVISION:-?}）"
    fi
    echo "   版本变化：$VERSION_STATE"
    echo "   [note] 镜像没变，这次只是重启了 Pod；要上新版本得先改 deployment 的镜像" >&2
    return 0
  fi
  VERSION_STATE="镜像与 revision 都没变（${DEPLOY_IMAGE}，revision ${DEPLOY_REVISION}）"
  echo "   [warn] 前后镜像与 revision 相同：这次没有换版本，deployment 也没被改过；要换版本得先用 CI 更新镜像" >&2
}

# 发布单里的「版本」一行：两个都可能为空，读不到就写未知，不编
version_line() {
  if [ -z "$DEPLOY_IMAGE" ] && [ -z "$DEPLOY_REVISION" ]; then
    echo "未知（没读到 deployment 的镜像与 revision）"
    return 0
  fi
  printf '%s（revision %s）' "${DEPLOY_IMAGE:-未知}" "${DEPLOY_REVISION:-未知}"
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
   回滚（一条命令，含撤静默）：
     ./scripts/release.sh --application $APPLICATION --rollback
   想自己一步步来：
     $KUBECTL -n $NAMESPACE rollout undo deployment/$DEPLOY
     $KUBECTL -n $NAMESPACE rollout status deployment/$DEPLOY --timeout=$TIMEOUT
     $SILENCE_CMD stop $APPLICATION
   静默到期会自动失效（最多 ${DURATION}），不会永久压住告警。
EOF
}

stop_silence() {
  [ "$SILENCED" -eq 1 ] || return 0
  if do_cmd "$SILENCE_CMD" stop "$APPLICATION"; then
    SILENCED=0
    warn_leftover_silence
  else
    echo "   撤静默失败：手动执行 $SILENCE_CMD stop ${APPLICATION}（静默最长 $DURATION 后自动失效）" >&2
    return 1
  fi
}

# 撤完自己的静默后再查一次：服务上还挂着静默的话，基本只可能是别人手工加的，
# 脚本不会替人撤（也不该），但必须说出来——不然「发布完了告警还是哑的」要等到出事才发现。
warn_leftover_silence() {
  [ "$DRY_RUN" -eq 1 ] && return 0
  if "$SILENCE_CMD" status "$APPLICATION" >/dev/null 2>&1; then
    return 0
  fi
  echo "   注意：$APPLICATION 还有生效中的静默（不是这次会话建的，脚本不替人撤）：" >&2
  echo "     $SILENCE_CMD status $APPLICATION   # 看清是谁、几点到期" >&2
  echo "     $SILENCE_CMD stop --id <id>        # 确认要撤再动手" >&2
  LEFTOVER_SILENCE=1
}

smoke_args() {
  local args=(--order "$ORDER_BASE")
  [ -n "$REPORT" ] && args+=(--report "$REPORT")
  [ -n "$STOCK_BASE" ] && args+=(--stock "$STOCK_BASE")
  [ -n "$PROM_BASE" ] && args+=(--prometheus "$PROM_BASE")
  [ -n "$GATEWAY_BASE" ] && args+=(--gateway "$GATEWAY_BASE")
  printf '%s\n' "${args[@]}"
}

# 查询参数里的路径要转义：中文目录、空格都能被 alert-service 原样收到
# 环境与触发既写单子、也随上报走：读 context 与清洗触发串各只做一次，谁先要用谁触发（幂等）。
# 读不到 context 记「未知」，上报时按「未知」处理 = 不传（库里留 null，比攒一列「未知」诚实）。
prepare_labels() {
  if [ -z "$KUBE_CONTEXT" ] && [ "$DRY_RUN" -ne 1 ]; then
    KUBE_CONTEXT="$("$KUBECTL" config current-context 2>/dev/null || true)"
    [ -n "$KUBE_CONTEXT" ] || KUBE_CONTEXT="未知"
  fi
  if [ -z "$TRIGGER_STATE" ] && [ -n "$TRIGGER" ]; then
    # --trigger 是自由文本（CI 变量、cron 名、一条命令）：换行会把单子与 URL 弄坏，
    # 连续空格与首尾空白只会让这行难读；超过 120 字截断（服务端列宽 200，留足余量）。
    TRIGGER_STATE="$(printf '%s' "$TRIGGER" | tr '\n\t' '  ' | tr -s ' ' | sed 's/^ *//; s/ *$//')"
    [ "${#TRIGGER_STATE}" -gt 120 ] && TRIGGER_STATE="${TRIGGER_STATE:0:120}…"
  fi
}

url_encode() {
  python3 -c 'import sys, urllib.parse; print(urllib.parse.quote(sys.argv[1], safe=""), end="")' "$1" 2>/dev/null \
    || printf '%s' "$1"
}

# 单子上要写「哪个环境」时用它：env_param 是 URL 形态（&environment=..），这个还原始值。
# 读不到 context（未知）就空——那时单子上不写环境、读口也不加条件，两边保持一致。
env_name() {
  prepare_labels
  if [ -n "$KUBE_CONTEXT" ] && [ "$KUBE_CONTEXT" != "未知" ]; then
    printf '%s' "$KUBE_CONTEXT"
  fi
}

# 读口也要按环境筛：单子上「近 7 天发了 5 次」与 /release/stats 面板必须是同一个数，
# 否则一个含 staging、一个不含，人只会怀疑哪一个在骗他。读不到 context（未知）就不加条件——
# 加了会永远读到 0 条，比混着算更误导。
env_param() {
  prepare_labels
  if [ -n "$KUBE_CONTEXT" ] && [ "$KUBE_CONTEXT" != "未知" ]; then
    printf '&environment=%s' "$(url_encode "$KUBE_CONTEXT")"
  fi
}

# 报告上传：旁路动作，任何失败都只 warn，不影响发布结论
upload_report() {
  if [ -z "$ALERT_URL" ]; then
    UPLOAD_STATE="没配 --alert-url，报告只在本地"
    echo "   [skip] 没配 --alert-url / ALERT_SERVICE_URL，报告只留在本地：$REPORT"
    return 0
  fi
  local url="$ALERT_URL/release/report?application=$APPLICATION"
  if [ -n "$TICKET" ]; then
    url="$url&ticketPath=$(url_encode "$TICKET")"
  fi
  if [ -n "$DEPLOY_IMAGE" ]; then
    url="$url&image=$(url_encode "$DEPLOY_IMAGE")"
  fi
  if [ -n "$DEPLOY_REVISION" ]; then
    url="$url&revision=$(url_encode "$DEPLOY_REVISION")"
  fi
  # 名字解析不出（未知）就不传：库里留 null 比存一个「未知」诚实，四种情况不会糊成一格
  resolve_operator
  if [ -n "$OPERATOR_NAME" ] && [ "$OPERATOR_NAME" != "未知" ]; then
    url="$url&operator=$(url_encode "$OPERATOR_NAME")"
  fi
  # 环境与触发：库里有了这两列，history 才能按「哪个集群、哪条 pipeline」拉一段
  prepare_labels
  if [ -n "$KUBE_CONTEXT" ] && [ "$KUBE_CONTEXT" != "未知" ]; then
    url="$url&environment=$(url_encode "$KUBE_CONTEXT")"
  fi
  if [ -n "$TRIGGER_STATE" ]; then
    url="$url&trigger=$(url_encode "$TRIGGER_STATE")"
  fi
  if [ -n "$BATCH_NO" ]; then
    url="$url&batchNo=$(url_encode "$BATCH_NO")"
  fi
  # dry-run 排在文件检查之前：这时冒烟只是被打印，报告文件本来就不存在
  if [ "$DRY_RUN" -eq 1 ]; then
    echo "   [dry-run] $CURL -sS --max-time 5 -X POST $url --data-binary @$REPORT"
    return 0
  fi
  if [ ! -s "$REPORT" ]; then
    UPLOAD_STATE="报告文件缺失或为空，没进监控"
    echo "   [warn] 报告文件不存在或为空（没进监控）：$REPORT" >&2
    return 0
  fi
  local out
  if ! out="$("$CURL" -sS --max-time 5 -X POST "$url" \
      -H 'Content-Type: application/json' --data-binary "@$REPORT" 2>&1)"; then
    UPLOAD_STATE="上传失败，没进监控"
    echo "   [warn] 报告没进监控（上传失败）：${out:-无输出}" >&2
    return 0
  fi
  case "$out" in
    *'"code":"0"'*|*'"code": "0"'*)
      # 回执里 data.id 排在第一个（ReleaseRecord 的首字段）：有它就拼精确地址，
      # 没有就退回「最近一条」——两种都能点开，区别只在「一定是这一份」还是「大概率是」。
      local id
      id="$(printf '%s' "$out" | sed -n 's/.*"data":{"id":\([0-9][0-9]*\).*/\1/p' | head -1)"
      if [ -n "$id" ]; then
        REPORT_LINK="$ALERT_URL/release/record?id=$id"
        UPLOAD_STATE="已进监控（id=${id}）"
        echo "   [ok] 报告已进监控（id=${id}）：$REPORT_LINK"
      else
        # 带上环境：这个链接只给「这一份报告」，不分环境就是「这个服务最近一条」——
        # staging 的单子点开看到 prod 的报告，等于没链接
        REPORT_LINK="$ALERT_URL/release/last?application=$APPLICATION$(env_param)"
        UPLOAD_STATE="已进监控（回执没带 id，退回最近一条）"
        echo "   [ok] 报告已进监控：$REPORT_LINK"
      fi ;;
    *)
      UPLOAD_STATE="alert-service 拒收，没进监控"
      echo "   [warn] 报告没进监控（alert-service 返回）：$out" >&2 ;;
  esac
}

# ISO-8601（带不带 Z、带不带小数秒都吃）→ epoch 秒。必须按 UTC 解释：
# 后端给的是 Instant，裸时间串按本地时区解会整体偏掉一个时区（本机 UTC+8 就差 8 小时）。
iso_to_epoch() {
  local base="${1%%.*}"
  base="${base%Z}"
  TZ=UTC date -j -f "%Y-%m-%dT%H:%M:%S" "$base" +%s 2>/dev/null && return 0
  TZ=UTC date -d "${base}" +%s 2>/dev/null
}

# 退回去的那版当时成没成：用回滚后读到的镜像去 /release/versions 精确匹配。
# 不用 --rolled-back-to：实际退到哪由 rollout undo 按 ReplicaSet 历史决定，读回来才是事实。
# 旁路：查不到只写原因，不改回滚结论、不改退出码。
# 处置建议：只读已经写进单子的那几行（退回去的版本 / 还能再退 / 候选版本），不再查接口——
# 建议要跟着事实走，不能有自己的数据源。推不出来就返回空串，调用处不写这一行：猜一句比不说更糟。
advice_text() {
  case "$TARGET_RELEASE_STATE" in
    *'上次发布成功'*)
      echo "这一版上次是成功的：先看日志找根因，不用再退"
      return 0 ;;
    *'上次发布失败'*) ;;
    *'查不到'*)
      echo "监控里没有这版的发布记录：先确认这个镜像是不是正常发的，别在没记录时继续退"
      return 0 ;;
    *) return 0 ;;
  esac
  case "$CANDIDATE_STATE" in
    '')
      echo "没有更早的版本可退了：前滚发修复版，或人工介入"
      return 0 ;;
    '查不到'*)
      echo "窗口里查不到更早的版本：去 /release/versions 或 history 确认上一版，再 --rolled-back-to"
      return 0 ;;
  esac
  # 指向第一个候选（离现在最近那个）：真要退大概率只退一格，跳过一格退得更远是人的判断
  local first tag
  first="$(printf '%s' "$CANDIDATE_STATE" | sed 's/｜.*//')"
  tag="$(printf '%s' "$first" | sed 's/（.*//')"
  case "$first" in
    *'（上次成功）'*) echo "再退一次到 ${tag}（它上次是成功的）" ;;
    *'（上次失败）'*) echo "再退一次到 ${tag}，但它上次也失败过——退之前先确认是不是同一个问题" ;;
    *) return 0 ;;
  esac
}

# 「还能再退几个版本」的措辞。入参是 /release/versions 的 earlier：台账里比这一版更早发过的不同镜像数。
# 三档分开写：0 是「真的无路可退」（说清楚 undo 会失败），>10 要提醒这是台账口径——
# rollout undo 只能退到 revisionHistoryLimit（k8s 默认 10）以内的 ReplicaSet，更早的退不回去。
# 认不出的数（空、非数字）返回空串，调用处就不写这一行：算不出不能写成 0。
earlier_text() {
  case "${1-}" in
    ''|*[!0-9]*) return 0 ;;
  esac
  if [ "$1" -eq 0 ]; then
    echo "0 个（这一版已经是最早的，再退 undo 会失败）"
  elif [ "$1" -le 10 ]; then
    echo "$1 个版本"
  else
    echo "$1 个版本（超过 k8s 默认只留 10 个 ReplicaSet，更早的退不回去）"
  fi
}

# 查 /release/versions 里这个镜像那一条：结果放 HIT（「描述|earlier|候选」），
# 读不到把原因放 PROBE_ERROR（原始输出放 PROBE_OUT）。
# 回滚单和发布失败的「若回滚」共用这一路：两处读的必须是同一份事实，否则单子会自相矛盾。
versions_hit() {
  HIT=""
  PROBE_ERROR=""
  PROBE_OUT=""
  local image="$1"
  # 镜像都读不到，就没有坐标去匹配；不猜
  [ -n "$image" ] || return 0
  if [ -z "$ALERT_URL" ]; then
    PROBE_ERROR="没配 --alert-url"
    return 0
  fi
  local url="$ALERT_URL/release/versions?application=$(url_encode "$APPLICATION")&days=30$(env_param)"
  if [ "$DRY_RUN" -eq 1 ]; then
    echo "   [dry-run] $CURL -sS --max-time 5 $url"
    PROBE_ERROR="dry-run"
    return 0
  fi
  local out
  if ! out="$("$CURL" -sS --max-time 5 "$url" 2>&1)"; then
    PROBE_ERROR="读不到 /release/versions"
    PROBE_OUT="$out"
    return 0
  fi
  case "$out" in
    *'"code":"0"'*|*'"code": "0"'*) ;;
    *) PROBE_ERROR="alert-service 返回异常"; return 0 ;;
  esac
  HIT="$(printf '%s' "$out" | sed 's/},{/}\n{/g' | awk -v img="$image" '
    BEGIN { target = "\"imageTag\":\"" img "\""; n = 0; t = 0 }
    {
      if (!index($0, "\"imageTag\":")) next
      tag = ""; ear = ""; rel = ""; fail = ""
      if (match($0, /"imageTag":"[^"]*"/)) tag = substr($0, RSTART + 12, RLENGTH - 13)
      if (tag == "") next
      if (match($0, /"earlier":[0-9]+/)) { v = substr($0, RSTART, RLENGTH); sub(/.*:/, "", v); ear = v }
      if (match($0, /"releases":[0-9]+/)) { v = substr($0, RSTART, RLENGTH); sub(/.*:/, "", v); rel = v }
      if (match($0, /"failed":[0-9]+/)) { v = substr($0, RSTART, RLENGTH); sub(/.*:/, "", v); fail = v }
      n++
      tags[n] = tag; ears[n] = ear; rels[n] = rel; fails[n] = fail
      oks[n] = index($0, "\"lastOk\":true") ? 1 : 0
      if (index($0, target)) t = n
    }
    END {
      if (t == 0) exit
      short = tags[t]; sub(/.*\//, "", short)
      part = short " 上次发布" (oks[t] ? "成功" : "失败")
      if (rels[t] != "") part = part "（发过 " rels[t] " 次" (fails[t] != "" && fails[t] + 0 > 0 ? "，" fails[t] " 次失败" : "") "）"
      cand = ""; cnt = 0; shown = 0
      if (ears[t] != "" && ears[t] + 0 > 0) {
        # 从近到远：位次 ear-1、ear-2 …… 0，一个位次只取一行
        for (k = ears[t] - 1; k >= 0; k--) {
          for (i = 1; i <= n; i++) {
            if (i == t || ears[i] == "" || ears[i] + 0 != k) continue
            cnt++
            # 超过 5 个就只报数：单子是给人扫的，不是台账的副本
            if (shown < 5) {
              shown++
              nm = tags[i]; sub(/.*\//, "", nm)
              cand = cand (cand == "" ? "" : "｜") nm "（上次" (oks[i] ? "成功" : "失败") "）"
            }
            break
          }
        }
        if (cnt == 0) cand = "查不到（比它更早的版本都在 30 天窗口外）"
        else {
          if (cnt > shown) cand = cand "…还有 " (cnt - shown) " 个"
          # earlier 是全历史口径、候选只来自 30 天窗口：对不上要说清，别让人拿着数再查一遍
          if (cnt < ears[t] + 0) cand = cand "（另有 " (ears[t] + 0 - cnt) " 个在 30 天窗口外）"
        }
      }
      printf "%s|%s|%s", part, ears[t], cand
    }')"
}

describe_target_release() {
  TARGET_RELEASE_STATE=""
  EARLIER_STATE=""
  CANDIDATE_STATE=""
  [ "$ROLLBACK" -eq 1 ] || return 0
  versions_hit "$DEPLOY_IMAGE"
  if [ -z "$HIT" ]; then
    case "$PROBE_ERROR" in
      'dry-run') ;;
      '')
        TARGET_RELEASE_STATE="查不到（监控里没有这个镜像的发布记录）" ;;
      '读不到 /release/versions')
        TARGET_RELEASE_STATE="查不到（读不到 /release/versions）"
        echo "   [warn] 退回去的版本没查成（读不到 /release/versions）：${PROBE_OUT:-无输出}" >&2 ;;
      *)
        TARGET_RELEASE_STATE="查不到（${PROBE_ERROR}）" ;;
    esac
    return 0
  fi
  # awk 吐的是「描述|earlier|候选」，拆开：earlier 认不出（端点没给这个字段）时后两行都不写
  local desc rest earlier cand
  desc="${HIT%%|*}"
  rest="${HIT#*|}"
  earlier="${rest%%|*}"
  cand="${rest#*|}"
  TARGET_RELEASE_STATE="$desc"
  echo "   退回去的版本：$desc"
  EARLIER_STATE="$(earlier_text "$earlier")"
  if [ -n "$EARLIER_STATE" ]; then
    echo "   还能再退：$EARLIER_STATE"
  fi
  # earlier=0（最早那版）时 awk 不给候选：没有更早的了，写「候选：无」是空话
  if [ -n "$cand" ]; then
    CANDIDATE_STATE="$cand"
    echo "   候选版本：$cand"
  fi
}

# 发布失败时提前算一遍「真要回滚会退到哪」：这时候人最想知道 undo 会把他带到哪个版本，
# 而不是等回滚完了再从单子上看到。数据源与回滚单同一路（versions_hit），只是触发条件提前了。
# 旁路动作：查不到就什么都不写，不改发布结论、不改退出码。
# 冒烟报告里第一条没过的断言：smoke.sh 落的 JSON 是 indent=2 的多行格式（每个字段一行），
# 所以按行找第一条 "result": "fail"，紧跟的 "detail" 就是挂在哪一步。detail 原样搬，不反解转义。
describe_smoke_failure() {
  SMOKE_FAILURE_STATE=""
  [ -n "$REPORT" ] || return 0
  [ -s "$REPORT" ] || return 0
  [ "$DRY_RUN" -eq 0 ] || return 0
  local row idx detail failed tab
  tab="$(printf '\t')"
  row="$(awk '
    /"result": *"/ {
      n++
      if (want == 0 && /"result": *"fail"/) { want = 1; pos = n }
      next
    }
    want == 1 && /"detail": *"/ {
      line = $0
      sub(/^[ \t]*"detail": *"/, "", line)
      sub(/",?[ \t]*$/, "", line)
      printf "%s\t%s\n", pos, line
      exit
    }' "$REPORT")"
  [ -n "$row" ] || return 0
  idx="${row%%${tab}*}"
  detail="${row#*${tab}}"
  [ -n "$detail" ] || return 0
  # 总数取 assertions.failed：只有一条时不写「共 1 条」，那是废话
  failed="$(grep -o '"failed": *[0-9]*' "$REPORT" 2>/dev/null | head -1 | sed 's/.*: *//')"
  if [ -z "$failed" ] || [ "$failed" -le 1 ] 2>/dev/null; then
    SMOKE_FAILURE_STATE="${detail}（第 ${idx} 条断言）"
  else
    SMOKE_FAILURE_STATE="${detail}（第 ${idx} 条断言，共 ${failed} 条没过）"
  fi
}

describe_rollback_option() {
  ROLLBACK_OPTION_STATE=""
  [ "$ROLLBACK" -eq 1 ] && return 0
  versions_hit "$DEPLOY_IMAGE"
  [ -n "$HIT" ] || return 0
  local rest cand first tag
  rest="${HIT#*|}"
  cand="${rest#*|}"
  # 没有更早的版本、或者更早的都在窗口外：这时候说「若回滚」是骗人的，宁可不写
  case "$cand" in
    ''|'查不到'*) return 0 ;;
  esac
  first="$(printf '%s' "$cand" | sed 's/｜.*//')"
  tag="$(printf '%s' "$first" | sed 's/（.*//')"
  case "$first" in
    *'（上次成功）'*) ROLLBACK_OPTION_STATE="${tag}（它上次是成功的）" ;;
    *'（上次失败）'*) ROLLBACK_OPTION_STATE="${tag}（它上次也失败过，退了未必好）" ;;
    *) return 0 ;;
  esac
  # 这一版自己以前是不是也被人退回来过：两边都「上次成功」的反复横跳，光看「上次成没成」看不出
  local cand_image hist
  case "$tag" in
    */*) cand_image="$tag" ;;
    *) cand_image="${DEPLOY_IMAGE%/*}/${tag}" ;;
  esac
  hist="$(rollback_history_text "$cand_image" 0)"
  if [ -n "$hist" ]; then
    ROLLBACK_OPTION_STATE="${ROLLBACK_OPTION_STATE}；这版以前也被退回来过 ${hist%% 次*} 次"
  fi
  echo "   若回滚：${ROLLBACK_OPTION_STATE}"
}

# 回滚单的「undo 落点」：把集群里上一版与台账候选、回滚后实读镜像对一对。
# 三个来源本该是同一版；不一致就是「单子上的候选」和「undo 真会做的事」分叉了，
# 这种时候按候选去判断会做错决定，所以要把不一致摆到明面上。
describe_undo_target() {
  UNDO_TARGET_STATE=""
  [ "$ROLLBACK" -eq 1 ] || return 0
  [ -n "$PREV_IMAGE" ] || return 0
  local short="${PREV_IMAGE##*/}" first="" note
  if [ -n "$CANDIDATE_STATE" ]; then
    first="$(printf '%s' "$CANDIDATE_STATE" | sed 's/｜.*//;s/（.*//')"
  fi
  # 回滚后实读的镜像：读不到（读不到版本 / 未知）就不拿它下结论
  local real=""
  case "$DEPLOY_IMAGE" in
    ""|"未知") ;;
    *) real="${DEPLOY_IMAGE##*/}" ;;
  esac
  if [ -n "$real" ] && [ "$real" != "$short" ]; then
    note="revision ${PREV_REVISION}；回滚后实读是 ${real}，与落点不符"
  elif [ -n "$first" ] && [ "$first" != "$short" ]; then
    note="revision ${PREV_REVISION}；台账最近候选是 ${first}，两边不一致，undo 退的是集群里这一版"
  elif [ -n "$first" ]; then
    note="revision ${PREV_REVISION}，与最近候选是同一版、回滚后实读一致"
  else
    note="revision ${PREV_REVISION}，台账里没有更早的版本可对照"
  fi
  UNDO_TARGET_STATE="${short}（${note}）"
  echo "   undo 落点：$UNDO_TARGET_STATE"
}

# 回滚单的「核对习惯」：这个服务近 7 天撤过几次、几次真填了目标、上次漏填是多久以前。
# 数据源是 /release/rollback-targets?application=<本服务>&days=7 里本服务那一行——
# 和 warn_unfilled_target 分工：那句说「这一次没填」，这行说「这个服务一直填不填」，
# 填单的人看到「上次漏填就在 3 天前」才知道这不是偶发。
# 旁路动作：读不到、没配 --alert-url、dry-run、本服务没记过回滚 → 空串，单子不写这行。
# 这一版以前被退回来过几次：拿回滚后实读的镜像翻回滚历史（/release/history?kind=rollback&image=）。
# 反复横跳（1.3.1 → 1.4.0 → 1.3.1）时两边都「上次成功」，「退回去的版本」那一行看不出来，这行能。
# 本次回滚刚落库、倒序第一，按「10 分钟内」跳掉，不算进历史；读不到就不写，不改回滚结论。
# 某个镜像历史上被退回来过几次：读 /release/history?kind=rollback&image=（只读，读不到返回空）。
# $1 镜像、$2 = 1 表示「本次回滚刚落库、倒序第一，按 10 分钟内跳掉」（回滚单用），0 表示不跳（发布单用，
# 那时本次还没写回滚记录）。输出「N 次（最近一次 N 天前）」；一次都没有或读不到就给空串。
# 查的是**入参那一版**，不是 deployment 现在跑的那版：回滚单问「刚退回去的这版」，
# 发布单的「若回滚」问「候选那版」——拿错版本会数出另一版的横跳史（第一版就是这么错的：
# 传了候选镜像，URL 里拼的却是 $DEPLOY_IMAGE，函数里那个 `image` 变量从头到尾没人用）。
# 这一处**故意不按环境筛**：被打回的次数是「这个镜像」的属性，同名镜像在哪个集群跑都是同一份代码；
# 另一个集群把它退回来过，同样是「别急着用它」的证据。与「存活时长」按环境不同——那个问的是
# 「这台机器上这版活了多久」，跨集群读没有意义。改这一处之前先想清楚要的是哪一个问题。
rollback_history_text() {
  [ -n "$ALERT_URL" ] || return 0
  [ -n "$1" ] || return 0
  [ "$DRY_RUN" -eq 0 ] || return 0
  local image="$1" skip_recent="${2:-1}" url out times now first_epoch last_epoch count days
  url="$ALERT_URL/release/history?application=$(url_encode "$APPLICATION")&kind=rollback&image=$(url_encode "$image")&limit=5"
  out="$("$CURL" -sS --max-time 5 "$url" 2>/dev/null)" || return 0
  case "$out" in
    *'"code":"0"'*|*'"code": "0"'*) ;;
    *) return 0 ;;
  esac
  times="$(printf '%s' "$out" | grep -o '"finishedAt":"[^"]*"' | sed 's/.*"finishedAt":"//; s/"$//')"
  [ -n "$times" ] || return 0
  if [ "$skip_recent" -eq 1 ]; then
    now="$(date -u +%s)"
    first_epoch="$(iso_to_epoch "$(printf '%s\n' "$times" | head -1)")"
    if [ -n "$first_epoch" ] && [ $((now - first_epoch)) -lt 600 ]; then
      times="$(printf '%s\n' "$times" | tail -n +2)"
    fi
  fi
  times="$(printf '%s\n' "$times" | sed '/^$/d')"
  [ -n "$times" ] || return 0
  count="$(printf '%s\n' "$times" | grep -c .)"
  now="${now:-$(date -u +%s)}"
  last_epoch="$(iso_to_epoch "$(printf '%s\n' "$times" | head -1)")"
  [ -n "$last_epoch" ] || return 0
  days=$(((now - last_epoch) / 86400))
  if [ "$days" -le 0 ]; then
    echo "${count} 次（最近一次今天）"
  else
    echo "${count} 次（最近一次 ${days} 天前）"
  fi
}

# 回滚单的那一行：只有本次回滚已进监控才写（否则库里最新的是上一次，数出来张冠李戴）。
describe_rollback_history() {
  [ -n "$DEPLOY_IMAGE" ] || return 0
  case "$UPLOAD_STATE" in
    *已进监控*) ;;
    *) return 0 ;;
  esac
  ROLLBACK_HISTORY_STATE="$(rollback_history_text "$DEPLOY_IMAGE" 1)"
}

read_check_habit() {
  HABIT_STATE=""
  [ -n "$ALERT_URL" ] || return 0
  [ "$DRY_RUN" -eq 0 ] || return 0
  # 这次没进监控就别写这行：读出来的是旧账（不含本次），摆在回滚单上会被当成「账上已经算进去了」。
  # --status 传 force 跳过这条：体检读的就是历史，没有「本次」这回事。
  if [ "${1:-}" != "force" ]; then
    case "$UPLOAD_STATE" in
      *'进监控'*) ;;
      *) return 0 ;;
    esac
  fi
  local url out row total filled missed last
  url="$ALERT_URL/release/rollback-targets?application=$(url_encode "$APPLICATION")&days=7$(env_param)"
  out="$("$CURL" -sS --max-time 5 "$url" 2>/dev/null)" || return 0
  case "$out" in
    *'"code":"0"'*|*'"code": "0"'*) ;;
    *) return 0 ;;
  esac
  # 只认本服务那一行：application 精确匹配，别把 point-service 的数记到 order-service 头上
  row="$(printf '%s' "$out" | sed 's/},{/}\n{/g' | grep -F "\"application\":\"${APPLICATION}\"" | head -1)"
  [ -n "$row" ] || return 0
  total="$(printf '%s' "$row" | sed -n 's/.*"rollbacks":\([0-9][0-9]*\).*/\1/p')"
  filled="$(printf '%s' "$row" | sed -n 's/.*"checked":\([0-9][0-9]*\).*/\1/p')"
  missed="$(printf '%s' "$row" | sed -n 's/.*"unfilled":\([0-9][0-9]*\).*/\1/p')"
  case "$total" in ''|*[!0-9]*) return 0 ;; esac
  [ "$total" -gt 0 ] || return 0
  [ -n "$filled" ] || filled="$total"
  case "$missed" in ''|*[!0-9]*) missed="" ;; esac
  HABIT_STATE="近 7 天撤过 ${total} 次"
  if [ -z "$missed" ] || [ "$missed" -eq 0 ]; then
    HABIT_STATE="${HABIT_STATE}，每次都填了目标"
    return 0
  fi
  HABIT_STATE="${HABIT_STATE}，${filled} 次填了目标"
  # 上次漏填多久以前：只写到「天」，读不出时间就只说次数——算不出不能编一个「昨天」
  last="$(printf '%s' "$row" | sed -n 's/.*"lastUnfilledAt":"\([^"]*\)".*/\1/p')"
  [ -n "$last" ] || return 0
  local ep now gap
  ep="$(iso_to_epoch "$last")"
  now="$(date +%s)"
  case "$ep" in ''|*[!0-9]*) return 0 ;; esac
  gap=$(( (now - ep) / 86400 ))
  [ "$gap" -lt 0 ] && gap=0
  if [ "$gap" -eq 0 ]; then
    HABIT_STATE="${HABIT_STATE}（上次漏填今天）"
  else
    HABIT_STATE="${HABIT_STATE}（上次漏填 ${gap} 天前）"
  fi
}

# 回滚没填目标时当场提一句：单子上写了「算未核对」，但那条得事后再翻；
# 屏幕上说一句，下次回滚的人才会补参数。/release/rollback-targets 的核对率
# 分母只算填了目标的，长期不填就一直是 0 个样本，看不出任何趋势。
warn_unfilled_target() {
  [ "$ROLLBACK" -eq 1 ] || return 0
  [ "$DRY_RUN" -eq 1 ] && return 0
  [ -n "$ROLLED_BACK_TO" ] && return 0
  # 只有真进了监控才谈得上「算未核对」；没上报（上传失败/没配地址）就是没这条记录
  case "$UPLOAD_STATE" in
    *'进监控'*) ;;
    *) return 0 ;;
  esac
  echo "   [warn] 没给 --rolled-back-to：这条回滚在 /release/rollback-targets 里算「未核对」" >&2
  echo "          核对率只算填了目标的单子（分母不算它）；下次补上：--rolled-back-to <revision 或镜像 tag>" >&2
}

# 回滚单的「滚回记录」：--rolled-back-to 是手填的，落点是群里读出来的权威值。
# 两个对不上，说明这条回滚记录在台账里指向了别的版本（/release/rollback-targets 的
# 核对率会被算歪，日后按版本查回滚也会查错），但上报已经发出去了——只能提示，不能改。
rolled_back_match_text() {
  [ "$ROLLBACK" -eq 1 ] || return 0
  [ -n "$PREV_IMAGE" ] || return 0
  local short="${PREV_IMAGE##*/}" want="$ROLLED_BACK_TO"
  if [ -z "$want" ]; then
    printf '没填 --rolled-back-to（这条回滚在 /release/rollback-targets 里算未核对）'
    return 0
  fi
  case "$want" in
    *[!0-9]*)
      if [ "${want##*/}" = "$short" ]; then
        printf '%s（与落点 %s 一致）' "$want" "$short"
      else
        printf '%s 与落点 %s 不一致（上报已经发出，改不了；下次按落点填）' "$want" "$short"
      fi ;;
    *)
      if [ "$want" = "$PREV_REVISION" ]; then
        printf '%s（与落点 revision %s 一致）' "$want" "$want"
      else
        printf '%s 与落点 revision %s 不一致（上报已经发出，改不了；下次按落点填）' "$want" "$PREV_REVISION"
      fi ;;
  esac
}

# 回滚当场报跨度：这次退了几版。读 /release/rollback-targets 的 lastHops（窗口内最近一次回滚）。
# 旁路动作：不碰集群、不改回滚结论、任何失败只 [warn]。
# 阈值 3 与 alert-service 的 ReleaseReportMetrics.WIDE_ROLLBACK 必须一致，改一处要改两处。
hint_rollback_span() {
  # 上报没成功时库里还是上一次回滚：这时候读 lastHops 会把旧事故记到这张单子上
  if [ -z "$ALERT_URL" ]; then
    SPAN_STATE="算不出（没配 --alert-url，监控里没有这次回滚）"
    return 0
  fi
  case "$UPLOAD_STATE" in
    '已进监控'*) ;;
    *)
      SPAN_STATE="算不出（这次回滚记录没进监控，读到的是上一次）"
      return 0 ;;
  esac
  local url="$ALERT_URL/release/rollback-targets?application=$(url_encode "$APPLICATION")&days=1$(env_param)"
  if [ "$DRY_RUN" -eq 1 ]; then
    echo "   [dry-run] $CURL -sS --max-time 5 $url"
    return 0
  fi
  local out hops
  if ! out="$("$CURL" -sS --max-time 5 "$url" 2>&1)"; then
    SPAN_STATE="算不出（读不到 /release/rollback-targets）"
    echo "   [warn] 这次退了几版没查成（读不到 /release/rollback-targets），不影响回滚结论：${out:-无输出}" >&2
    return 0
  fi
  case "$out" in
    *'"code":"0"'*|*'"code": "0"'*) ;;
    *)
      SPAN_STATE="算不出（alert-service 返回异常）"
      echo "   [warn] 这次退了几版没查成（alert-service 返回）：$out" >&2
      return 0 ;;
  esac
  hops="$(printf '%s' "$out" | sed -n 's/.*"lastHops":\([0-9][0-9]*\).*/\1/p' | head -1)"
  # 算不出（null）就是没结论：不猜，也不打一行噪音
  if [ -z "$hops" ]; then
    SPAN_STATE="算不出（这次没带目标版本）"
    return 0
  fi
  if [ "$hops" -eq 0 ]; then
    SPAN_STATE="0（回到的是同一版）"
    echo "   这次回到的是同一版，没有跨版本"
    return 0
  fi
  if [ "$hops" -lt 3 ]; then
    SPAN_STATE="${hops} 个版本"
    echo "   这次退了 ${hops} 个版本"
    return 0
  fi
  SPAN_STATE="${hops} 个版本（代码退回去了，中间版本的迁移与配置还在环境里）"
  echo "   [warn] 这次一把退了 ${hops} 个版本：代码退回去了，中间版本的数据库迁移与配置还留在环境里" >&2
  echo "   逐版确认旧代码读不读得动新表（加非空列、改字段类型、删表都不兼容）；确认不了先把不兼容的改动回退。" >&2
  echo "   同一条线在监控里叫 AthenaReleaseRollbackSpanWide（见 docs/runbook.md）。" >&2
}

# 「这版活了多久」：最近一条发布记录 vs 当前被撤的那一版。旁路，算不出就写原因。
measure_survival() {
  SURVIVAL_STATE="算不出（没配 --alert-url）"
  [ -n "$ALERT_URL" ] || return 0
  # 按环境读：被撤的那版是「这个集群的 deployment 现在跑的这版」，拿另一个集群的发布时间算它活多久
  # 是错的——两个集群发同一个 tag 时数字看着合理、其实差了几小时，快速回滚结论直接被抹掉。
  local url="$ALERT_URL/release/history?application=$(url_encode "$APPLICATION")&kind=release&limit=1$(env_param)"
  if [ "$DRY_RUN" -eq 1 ]; then
    echo "   [dry-run] $CURL -sS --max-time 5 $url"
    SURVIVAL_STATE="算不出（dry-run 没查）"
    return 0
  fi
  local out finished image epoch now secs mins human
  if ! out="$("$CURL" -sS --max-time 5 "$url" 2>&1)"; then
    SURVIVAL_STATE="算不出（读不到 /release/history）"
    echo "   [warn] 存活时长算不出（读不到 /release/history），不影响回滚结论：${out:-无输出}" >&2
    return 0
  fi
  case "$out" in
    *'"code":"0"'*|*'"code": "0"'*) ;;
    *)
      SURVIVAL_STATE="算不出（alert-service 返回异常）"
      echo "   [warn] 存活时长算不出（alert-service 返回）：$out" >&2
      return 0 ;;
  esac
  finished="$(printf '%s' "$out" | sed -n 's/.*"finishedAt":"\([^"]*\)".*/\1/p' | head -1)"
  image="$(printf '%s' "$out" | sed -n 's/.*"imageTag":"\([^"]*\)".*/\1/p' | head -1)"
  if [ -z "$finished" ]; then
    # 按环境筛过之后再空，可能是「这个集群没发过」而不是「这条线从没发过」，两种分开说
    local envn
    envn="$(env_name)"
    if [ -n "$envn" ]; then
      SURVIVAL_STATE="算不出（${envn} 上没有发布记录）"
      echo "   [warn] 存活时长算不出：${envn} 上没有 ${APPLICATION} 的发布记录（这台机器第一次用它？）" >&2
    else
      SURVIVAL_STATE="算不出（监控里没有发布记录）"
      echo "   [warn] 存活时长算不出：监控里没有 ${APPLICATION} 的发布记录（第一次用这套脚本发的？）" >&2
    fi
    return 0
  fi
  if [ -z "$image" ]; then
    SURVIVAL_STATE="算不出（最近一次发布没记镜像）"
    echo "   [warn] 存活时长算不出：最近一次发布没记镜像，分不清撤的是不是它" >&2
    return 0
  fi
  # 拿别人的发布时间算这一版是错的——宁可写「算不出」，也不要一个看着合理的错数字
  if [ -z "$DEPLOY_IMAGE" ]; then
    SURVIVAL_STATE="算不出（读不到当前镜像）"
    echo "   [warn] 存活时长算不出：读不到 deployment 当前镜像，分不清撤的是不是最近发布的那版" >&2
    return 0
  fi
  if [ "$image" != "$DEPLOY_IMAGE" ]; then
    SURVIVAL_STATE="算不出（最近一次发布是 ${image}，不是这一版）"
    echo "   [warn] 存活时长算不出：最近一次发布是 ${image}，被撤的是 ${DEPLOY_IMAGE}" >&2
    return 0
  fi
  epoch="$(iso_to_epoch "$finished")"
  if [ -z "$epoch" ]; then
    SURVIVAL_STATE="算不出（认不出时间格式 ${finished}）"
    echo "   [warn] 存活时长算不出：认不出 ${finished} 这个时间格式" >&2
    return 0
  fi
  now="$(date -u +%s)"
  secs=$((now - epoch))
  [ "$secs" -lt 0 ] && secs=0
  mins=$((secs / 60))
  if [ "$mins" -lt 60 ]; then
    human="${mins} 分钟"
  elif [ "$mins" -lt 1440 ]; then
    human="$((mins / 60)) 小时 $((mins % 60)) 分钟"
  else
    human="$((mins / 1440)) 天 $(((mins % 1440) / 60)) 小时"
  fi
  SURVIVAL_STATE="${human}（发布收尾 ${finished} → 本次回滚）"
  if [ "$secs" -lt 1800 ]; then
    SURVIVAL_STATE="${SURVIVAL_STATE}，属于「快速回滚」"
    echo "   [warn] 这版从发布收尾到回滚只过了 ${human}：属于「快速回滚」（AthenaReleaseRolledBackFast）" >&2
    echo "   冒烟是过的，说明发布检查漏了东西：配置项 / 依赖版本 / 数据迁移 / 灰度比例。" >&2
    echo "   同一条线在监控里叫 AthenaReleaseRolledBackFast（见 docs/runbook.md）。" >&2
  else
    echo "   这版活了 ${human}（发布收尾 ${finished}）"
  fi
  return 0
}

# 近 7 天一条发布都没有时，补一句「上一次是什么时候」。
# 单子上空着，看的人分不清「新服务第一次发」和「这条线半个月没动了（上报可能早断了）」。
# 只在 releases=0 时调，正常发版不多一次请求；7 天内有记录却查不到发布，说明 stats 与 history
# 对不上，宁可不写也不猜。
last_release_gap_text() {
  local url out finished epoch now days
  url="$ALERT_URL/release/history?application=$(url_encode "$APPLICATION")&kind=release&limit=1$(env_param)"
  out="$("$CURL" -sS --max-time 5 "$url" 2>/dev/null)" || return 0
  case "$out" in
    *'"code":"0"'*|*'"code": "0"'*) ;;
    *) return 0 ;;
  esac
  finished="$(printf '%s' "$out" | sed -n 's/.*"finishedAt":"\([^"]*\)".*/\1/p' | head -1)"
  [ -n "$finished" ] || return 0
  epoch="$(iso_to_epoch "$finished")"
  [ -n "$epoch" ] || return 0
  now="$(date -u +%s)"
  days=$(( (now - epoch) / 86400 ))
  [ "$days" -ge 7 ] || return 0
  echo "近 7 天一次没发（最近一次在 ${days} 天前）"
}

# 单子上的「近期表现」：这个服务近 7 天发了多少次、几次没过。
# 传 no-rollback 时不写「撤过 N 次」：回滚单上「核对习惯」已经在讲这件事，
# 两行都写会像两个数打架（一个按发布记录窗口、一个按回滚记录窗口）。
# 数据源与「发布后体检」是同一个端点（/release/stats），但关心的事不同：那边看「撤得快不快」，
# 这边看「这服务是不是本来就不稳」——一次冒烟红可能是这次改动的问题，也可能是它天天红。
# 旁路动作：没配 --alert-url、dry-run、读不到、近 7 天一次没发过 → 空串，单子不写这行。
read_recent_stats() {
  local skip_rollbacks=0
  [ "${1:-}" = "no-rollback" ] && skip_rollbacks=1
  RECENT_STATE=""
  [ -n "$ALERT_URL" ] || return 0
  [ "$DRY_RUN" -eq 0 ] || return 0
  local url out total failed rate rollbacks reboots
  url="$ALERT_URL/release/stats?application=$(url_encode "$APPLICATION")&days=7$(env_param)"
  out="$("$CURL" -sS --max-time 5 "$url" 2>/dev/null)" || return 0
  case "$out" in
    *'"code":"0"'*|*'"code": "0"'*) ;;
    *) return 0 ;;
  esac
  total="$(printf '%s' "$out" | sed -n 's/.*"releases":\([0-9][0-9]*\).*/\1/p' | head -1)"
  failed="$(printf '%s' "$out" | sed -n 's/.*"failed":\([0-9][0-9]*\).*/\1/p' | head -1)"
  # rollbacks 是「撤过几次」，reboots 是「相邻两次发的是同一个镜像」——版本没动却反复重启，
  # 值班排障时常有，但它只躺在 /release/stats 里没人看
  rollbacks="$(printf '%s' "$out" | sed -n 's/.*"rollbacks":\([0-9][0-9]*\).*/\1/p' | head -1)"
  reboots="$(printf '%s' "$out" | sed -n 's/.*"reboots":\([0-9][0-9]*\).*/\1/p' | head -1)"
  case "$total" in ''|*[!0-9]*) return 0 ;; esac
  # 窗口里一条发布都没有：不写「发了 0 次」（那是噪音），但补一句「上次是什么时候」
  if [ "$total" -eq 0 ]; then
    RECENT_STATE="$(last_release_gap_text)"
    return 0
  fi
  case "$failed" in ''|*[!0-9]*) failed=0 ;; esac
  [ "$failed" -le "$total" ] || failed="$total"
  # 样本少于 3 次不给百分比：`发了 1 次，1 次没过（成功率 0%）` 读起来像这服务从没成功过，
  # 其实只是最近这一次没成。一次说「只发了 1 次」，两次全败说「都没过」，都是人话。
  if [ "$failed" -eq 0 ]; then
    if [ "$total" -eq 1 ]; then
      RECENT_STATE="近 7 天只发了 1 次，通过了"
    else
      RECENT_STATE="近 7 天发了 ${total} 次，都通过了"
    fi
  elif [ "$total" -eq 1 ]; then
    RECENT_STATE="近 7 天只发了 1 次，没过"
  elif [ "$total" -eq 2 ]; then
    if [ "$failed" -eq 2 ]; then
      RECENT_STATE="近 7 天发了 2 次，都没过"
    else
      RECENT_STATE="近 7 天发了 2 次，${failed} 次没过"
    fi
  else
    rate="$(awk -v t="$total" -v f="$failed" 'BEGIN { printf "%d", (t - f) * 100 / t }')"
    RECENT_STATE="近 7 天发了 ${total} 次，${failed} 次没过（成功率 ${rate}%）"
  fi
  # 为 0 的两项不写：正常服务不该背一串「撤过 0 次、0 次同镜像重启」
  case "$rollbacks" in ''|*[!0-9]*) rollbacks=0 ;; esac
  case "$reboots" in ''|*[!0-9]*) reboots=0 ;; esac
  [ "$skip_rollbacks" -eq 0 ] && [ "$rollbacks" -gt 0 ] && RECENT_STATE="${RECENT_STATE}，撤过 ${rollbacks} 次"
  [ "$reboots" -gt 0 ] && RECENT_STATE="${RECENT_STATE}，${reboots} 次同镜像重启"
}

# 记录攒多了提一句：读 /release/retention 只为了算「该不该清」，只打 stderr——
# 不写单子、不改结论、不改退出码，更不会自己删。删记录是人的决定，脚本只负责别忘了。
warn_retention_pressure() {
  [ -n "$ALERT_URL" ] || return 0
  [ "$DRY_RUN" -eq 0 ] || return 0
  local url out total older would
  url="$ALERT_URL/release/retention?application=$(url_encode "$APPLICATION")&olderThanDays=90"
  out="$("$CURL" -sS --max-time 5 "$url" 2>/dev/null)" || return 0
  case "$out" in
    *'"code":"0"'*|*'"code": "0"'*) ;;
    *) return 0 ;;
  esac
  total="$(printf '%s' "$out" | sed -n 's/.*"total":\([0-9][0-9]*\).*/\1/p' | head -1)"
  older="$(printf '%s' "$out" | sed -n 's/.*"older":\([0-9][0-9]*\).*/\1/p' | head -1)"
  would="$(printf '%s' "$out" | sed -n 's/.*"wouldDelete":\([0-9][0-9]*\).*/\1/p' | head -1)"
  case "$total" in ''|*[!0-9]*) return 0 ;; esac
  case "$older" in ''|*[!0-9]*) older=0 ;; esac
  case "$would" in ''|*[!0-9]*) would=0 ;; esac
  # 两个阈值：总行数到了，或「能删的」够多——后者才是真该清的信号，前者只是提醒别忘
  [ "$total" -ge "$RETENTION_TOTAL_HINT" ] || [ "$would" -ge "$RETENTION_STALE_HINT" ] || return 0
  echo "   [warn] release_record 攒了 ${total} 行（超期 ${older} 行，可删 ${would} 行）：该清了" >&2
  echo "   先预演（只报数、不动库）：" >&2
  echo "     curl -s -X POST -H 'Content-Type: application/json' \\" >&2
  echo "       \"$ALERT_URL/release/retention/cleanup?olderThanDays=90\"" >&2
  echo "   确认无误再加 &confirm=true。脚本不会自己删：删范围的权力留给人。" >&2
}

# 发布后体检：近 7 天有没有「发出去不到 30 分钟就被撤」的版本。
# 旁路动作：不碰集群、不改发布结论、任何失败只打 [warn]。
# 判定口径与 alert-service 的 AthenaReleaseRolledBackFast 一致（阈值见那边 FAST_ROLLBACK）。
hint_fast_rollback() {
  [ -n "$ALERT_URL" ] || return 0
  local url="$ALERT_URL/release/stats?application=$(url_encode "$APPLICATION")&days=7$(env_param)"
  if [ "$DRY_RUN" -eq 1 ]; then
    echo "   [dry-run] $CURL -sS --max-time 5 $url"
    return 0
  fi
  local out samples max
  if ! out="$("$CURL" -sS --max-time 5 "$url" 2>&1)"; then
    echo "   [warn] 近 7 天的回滚体检没查成（读不到 /release/stats），不影响发布结论：${out:-无输出}" >&2
    return 0
  fi
  case "$out" in
    *'"code":"0"'*|*'"code": "0"'*) ;;
    *)
      echo "   [warn] 近 7 天的回滚体检没查成（alert-service 返回）：$out" >&2
      return 0 ;;
  esac
  samples="$(printf '%s' "$out" | sed -n 's/.*"rollbackSamples":\([0-9][0-9]*\).*/\1/p' | head -1)"
  max="$(printf '%s' "$out" | sed -n 's/.*"maxRollbackAfterMinutes":\([0-9][0-9.]*\).*/\1/p' | head -1)"
  # 没有样本就是「没撤过」或「撤的那版配不上前一版」：不提示，正常发版不该多一行噪音
  [ -n "$max" ] || return 0
  # 最久的那次也活过了阈值：说明近期的回滚都是「活够了才撤」，不必打扰
  awk -v m="$max" 'BEGIN{exit !(m < 30)}' || return 0
  echo "   [warn] 近 7 天有 ${samples:-?} 次回滚，撤掉的那版活不到 30 分钟（最久 ${max} 分钟）" >&2
  echo "   这类回滚的冒烟是过的，说明发布检查漏了东西：配置项 / 依赖版本 / 数据迁移 / 灰度比例。" >&2
  echo "   最近几次：$ALERT_URL/release/history?application=$APPLICATION&kind=rollback&limit=5" >&2
  echo "   同一条事故线在监控里叫 AthenaReleaseRolledBackFast（见 docs/runbook.md）。" >&2
}

run_release() {
  # --batch：拆清单并确认「要发的这个」就在这一批里——不在的话多半是打错了服务名
  if [ -n "$BATCH" ]; then
    parse_service_list "$BATCH" "--batch"
    BATCH_LIST=("${SERVICE_LIST[@]}")
    case " ${BATCH_LIST[*]} " in
      *" ${APPLICATION} "*) ;;
      *) die_usage "--batch 里要包含 --application（${APPLICATION}），不然记的是别人那一批" ;;
    esac
  fi
  [ -n "$ORDER_BASE" ] || ORDER_BASE="http://127.0.0.1:8011"
  [ -n "$REPORT_DIR" ] || REPORT_DIR="$ROOT_DIR/logs"
  REPORT="$REPORT_DIR/release-$(printf '%s' "$APPLICATION" | tr '/ ' '--')-$(date -u +%Y%m%dT%H%M%SZ).json"
  if [ -z "$DEPLOY" ]; then
    require_known_service "$APPLICATION" "--application"
    DEPLOY="$(known_service_deploy "$APPLICATION")"
  fi

  step "发布 ${APPLICATION}（deploy=${DEPLOY}，ns=${NAMESPACE}，静默 ${DURATION}，超时 ${TIMEOUT}）"
  [ "$DRY_RUN" -eq 1 ] && echo "   [dry-run] 只打印将执行的命令，不动集群"

  # 并发保护：别在别人（或上一次没滚完的那次）的滚动上再叠一次发布
  if [ "$SKIP_ROLLOUT" -eq 0 ]; then
    step "前置：确认 ${DEPLOY} 上没有别的发布在滚"
    if [ "$DRY_RUN" -eq 1 ]; then
      echo "   [dry-run] $KUBECTL -n $NAMESPACE get deployment/$DEPLOY -o jsonpath='{.metadata.generation} {.status.observedGeneration} {.status.updatedReplicas} {.status.replicas} {.status.availableReplicas}'"
    elif ! guard_concurrent_rollout; then
      echo "   不动集群、也不建静默：这次发布没有开始。" >&2
      write_ticket "拒绝发布：已有滚动在跑" "同一个 deployment 上已经有一次滚动没结束。先看进度：
     $KUBECTL -n $NAMESPACE rollout status deployment/$DEPLOY
   等它滚完再发；上一次流水线已经死了、要强制覆盖就加 --force 重跑。"
      return 1
    fi
  else
    echo "   [skip] 按 --skip-rollout 不动工作负载，跳过「有没有别的发布在滚」的检查"
  fi

  if [ "$SKIP_SILENCE" -eq 1 ]; then
    SILENCE_STATE="按 --skip-silence 未启用"
    echo "   [skip] 按 --skip-silence 不建静默"
  else
    step "1/6 建静默（${APPLICATION}，${DURATION}）"
    begin_step "1/6 建静默"
    if ! do_cmd "$SILENCE_CMD" start "$APPLICATION" --for "$DURATION"; then
      end_step "失败"
      SILENCE_STATE="没建上"
      echo "   静默建不上：先确认 ALERTMANAGER_URL 指向这个栈（curl \$ALERTMANAGER_URL/api/v2/status）。" >&2
      echo "   确认这次不需要静默，再加 --skip-silence 重跑；不动集群，安全。" >&2
      write_ticket "静默建不上（未动集群）" "确认 ALERTMANAGER_URL 指向这个栈：curl \$ALERTMANAGER_URL/api/v2/status；不需要静默就加 --skip-silence 重跑。"
      return 1
    fi
    end_step "成功"
    if [ "$DRY_RUN" -eq 1 ]; then SILENCE_STATE="dry-run 未建"; else SILENCED=1; SILENCE_STATE="已建，待解除"; fi
  fi

  if [ "$SKIP_ROLLOUT" -eq 1 ]; then
    echo "   [skip] 按 --skip-rollout 不动工作负载（只做静默与冒烟），不做版本前后对比"
    VERSION_STATE="按 --skip-rollout 未滚动，不比较"
  else
    read_deploy_version_before
    step "2/6 滚动重启 deployment/$DEPLOY"
    begin_step "2/6 滚动重启"
    if ! do_cmd "$KUBECTL" -n "$NAMESPACE" rollout restart "deployment/${DEPLOY}"; then
      end_step "失败"
      echo "   rollout restart 失败。" >&2
      step "撤静默 $APPLICATION"
      stop_silence
      write_ticket "rollout restart 失败" "没有任何 Pod 被新版本重启；先查 RBAC 与 deployment 名（${DEPLOY}），再重跑。"
      return 1
    fi
    end_step "成功"
    step "3/6 等待 rollout 完成（timeout=${TIMEOUT}）"
    begin_step "3/6 等 rollout"
    if ! do_cmd "$KUBECTL" -n "$NAMESPACE" rollout status "deployment/$DEPLOY" --timeout="$TIMEOUT"; then
      end_step "失败"
      echo "   rollout status 失败：新 Pod 没在 $TIMEOUT 内就绪。" >&2
      rollback_hint
      step "撤静默 $APPLICATION"
      stop_silence
      write_ticket "rollout 未在 ${TIMEOUT} 内就绪" "新 Pod 没就绪，按回滚步骤执行：
     $KUBECTL -n $NAMESPACE rollout undo deployment/$DEPLOY
     $KUBECTL -n $NAMESPACE rollout status deployment/$DEPLOY --timeout=$TIMEOUT
   回滚完再撤静默：$SILENCE_CMD stop $APPLICATION"
      return 1
    fi
    end_step "成功"
  fi

  read_deploy_version
  compare_deploy_version 发布

  step "4/6 冒烟"
  begin_step "4/6 冒烟"
  local -a args=()
  while IFS= read -r line; do args+=("$line"); done < <(smoke_args)
  if [ "$DRY_RUN" -eq 1 ]; then
    echo "   [dry-run] $SMOKE_CMD ${args[*]}"
    end_step "跳过（dry-run）"
  else
    if ! "$SMOKE_CMD" "${args[@]}"; then
      end_step "失败"
      step "5/6 上传冒烟报告（失败的结论也要进监控）"
      begin_step "5/6 上传报告"
      upload_report
      end_step "$UPLOAD_STATE"
      SILENCE_STATE="保留中（最多 ${DURATION} 后自动失效）"
      describe_rollback_option
      describe_smoke_failure
      echo
      echo "   冒烟没过：**静默先留着**，按上面的下一步提示定位。" >&2
      # 屏幕上也要能一眼看到挂在哪：人正盯着终端，不该为这一句先去开单子或 cat 报告
      if [ -n "$SMOKE_FAILURE_STATE" ]; then
        echo "   卡在哪：${SMOKE_FAILURE_STATE}（详见 ${REPORT}）" >&2
      fi
      echo "   冒烟报告：${REPORT}（和回滚记录放一起）" >&2
      if [ -n "$REPORT_LINK" ]; then
        echo "   报告原文：$REPORT_LINK" >&2
      fi
      rollback_hint
      read_recent_stats
      write_ticket "冒烟没过（静默保留中）" "冒烟红了，静默先留着：
     $KUBECTL -n $NAMESPACE rollout undo deployment/$DEPLOY
     $KUBECTL -n $NAMESPACE rollout status deployment/$DEPLOY --timeout=$TIMEOUT
   回滚完再撤静默：$SILENCE_CMD stop $APPLICATION
   冒烟报告：${REPORT}（和回滚记录放一起）
   报告原文：${REPORT_LINK:-没进监控，只看本地文件}"
      return 1
    fi
    end_step "成功"
  fi

  step "5/6 上传冒烟报告"
  begin_step "5/6 上传报告"
  upload_report
  end_step "$UPLOAD_STATE"

  describe_skipped_releases

  step "6/6 撤静默 $APPLICATION"
  if [ "$DRY_RUN" -eq 1 ]; then
    echo "   [dry-run] $SILENCE_CMD stop $APPLICATION"
    hint_fast_rollback
    echo "== 发布完成（dry-run，未执行任何命令）"
    return 0
  fi
  begin_step "6/6 撤静默"
  if ! stop_silence; then
    end_step "失败"
    SILENCE_STATE="撤静默失败"
    read_recent_stats
    write_ticket "发布成功但撤静默失败" "手动执行：$SILENCE_CMD stop ${APPLICATION}（静默最长 ${DURATION} 后也会自动失效）。"
    return 1
  fi
  end_step "成功"
  SILENCE_STATE="已解除"
  echo "== 发布完成：$APPLICATION 已重启、冒烟通过、静默已解除"
  echo "   冒烟报告：$REPORT"
  if [ -n "$REPORT_LINK" ]; then
    echo "   报告原文：$REPORT_LINK"
  fi
  read_recent_stats
  hint_fast_rollback
  warn_retention_pressure
  batch_version_snapshot
  batch_view_text
  write_ticket "成功" "发布完成。把这份发布单与冒烟报告（本地 ${REPORT}｜线上 ${REPORT_LINK:-没进监控}）贴进发布单/群里。"
}

# 回滚记录上报：只影响「有没有人管」这条告警，失败不改变回滚结论
upload_rollback() {
  if [ -z "$ALERT_URL" ]; then
    UPLOAD_STATE="没配 --alert-url，回滚记录只在本地单里"
    return 0
  fi
  local url="$ALERT_URL/release/rollback?application=$(url_encode "$APPLICATION")"
  if [ -n "$TICKET" ]; then
    url="$url&ticketPath=$(url_encode "$TICKET")"
  fi
  if [ -n "$ROLLED_BACK_TO" ]; then
    url="$url&rolledBackTo=$(url_encode "$ROLLED_BACK_TO")"
  fi
  if [ -n "$DEPLOY_IMAGE" ]; then
    url="$url&image=$(url_encode "$DEPLOY_IMAGE")"
  fi
  if [ -n "$DEPLOY_REVISION" ]; then
    url="$url&revision=$(url_encode "$DEPLOY_REVISION")"
  fi
  resolve_operator
  if [ -n "$OPERATOR_NAME" ] && [ "$OPERATOR_NAME" != "未知" ]; then
    url="$url&operator=$(url_encode "$OPERATOR_NAME")"
  fi
  prepare_labels
  if [ -n "$KUBE_CONTEXT" ] && [ "$KUBE_CONTEXT" != "未知" ]; then
    url="$url&environment=$(url_encode "$KUBE_CONTEXT")"
  fi
  if [ -n "$TRIGGER_STATE" ]; then
    url="$url&trigger=$(url_encode "$TRIGGER_STATE")"
  fi
  if [ "$DRY_RUN" -eq 1 ]; then
    echo "   [dry-run] $CURL -sS --max-time 5 -X POST $url"
    UPLOAD_STATE="dry-run 未上报"
    return 0
  fi
  local out
  if ! out="$("$CURL" -sS --max-time 5 -X POST "$url" 2>&1)"; then
    UPLOAD_STATE="回滚记录上传失败"
    echo "   [warn] 回滚记录没进监控（上传失败）：${out:-无输出}" >&2
    return 0
  fi
  case "$out" in
    *'"code":"0"'*|*'"code": "0"'*)
      UPLOAD_STATE="已进监控（POST /release/rollback）"
      echo "   [ok] 回滚记录已进监控：$ALERT_URL/release/history?application=$APPLICATION&limit=5" ;;
    *)
      UPLOAD_STATE="alert-service 拒收，回滚记录没进监控"
      echo "   [warn] 回滚记录没进监控（alert-service 返回）：$out" >&2 ;;
  esac
}

# ===== 只读体检（--status）=====
# 这些数平时只躺在「发布完的那张单子」和面板上：值班半夜想知道「这服务现在什么状态」，
# 得先找到最近一张单子、或登进面板挑时间窗。--status 把四个读口聚成五秒能看完的一段话。
# 只读：不发布、不建静默、不上报、不写单子；读不到就写「算不出」，不拿别的数凑。

# 最近一次发布：镜像 + revision + 成没成 + 多久以前。一个读口，四个字段。
status_last_release() {
  STATUS_IMAGE=""
  STATUS_TEXT=""
  STATUS_KIND="unknown"
  local url out image revision finished ok_text ago parts
  url="$ALERT_URL/release/history?application=$(url_encode "$APPLICATION")&kind=release&limit=1$(env_param)"
  if ! out="$("$CURL" -sS --max-time 5 "$url" 2>/dev/null)"; then
    STATUS_TEXT="算不出（读不到 /release/history）"
    return 0
  fi
  case "$out" in
    *'"code":"0"'*|*'"code": "0"'*) ;;
    *) STATUS_TEXT="算不出（alert-service 返回异常）"; return 0 ;;
  esac
  image="$(printf '%s' "$out" | sed -n 's/.*"imageTag":"\([^"]*\)".*/\1/p' | head -1)"
  if [ -z "$image" ]; then
    STATUS_TEXT="还没发过（监控里没有发布记录）"
    STATUS_KIND="none"
    return 0
  fi
  # 台账用完整镜像精确匹配，所以留着原值；给人看的只取 tag
  STATUS_IMAGE="$image"
  STATUS_KIND="ok"
  STATUS_TAG="${image##*/}"
  STATUS_DIGEST=0
  case "$image" in *@*) STATUS_DIGEST=1 ;; esac
  parts="${image##*/}"
  revision="$(printf '%s' "$out" | sed -n 's/.*"revision":"\([^"]*\)".*/\1/p' | head -1)"
  STATUS_REVISION="$revision"
  [ -n "$revision" ] && parts="${parts}（revision ${revision}）"
  # 没有 ok 字段就是没有：「没记成败」不能当成「成功」
  case "$out" in
    *'"ok":true'*) ok_text="成功" ;;
    *'"ok":false'*) ok_text="失败" ;;
    *) ok_text="" ;;
  esac
  [ -n "$ok_text" ] && parts="${parts}${ok_text}"
  finished="$(printf '%s' "$out" | sed -n 's/.*"finishedAt":"\([^"]*\)".*/\1/p' | head -1)"
  ago="$(human_age "$finished")"
  [ -n "$ago" ] && parts="${parts}，${ago}"
  STATUS_TEXT="$parts"
}

# 「多久以前」：只到分钟/小时/天三档。算不出就空着，不写「刚刚」冒充新鲜。
human_age() {
  local finished="$1" epoch now minutes
  [ -n "$finished" ] || return 0
  epoch="$(iso_to_epoch "$finished")"
  [ -n "$epoch" ] || return 0
  now="$(date -u +%s)"
  minutes=$(((now - epoch) / 60))
  # 时钟偏了（记录在未来）也按「刚刚」说，不输出负数
  if [ "$minutes" -lt 1 ]; then
    printf '%s' "刚刚"
  elif [ "$minutes" -lt 60 ]; then
    printf '%s' "${minutes} 分钟前"
  elif [ "$minutes" -lt 1440 ]; then
    printf '%s' "$((minutes / 60)) 小时前"
  else
    printf '%s' "$((minutes / 1440)) 天前"
  fi
}

# 台账那行：这一版发过几次、成没成、还能再退几个。走的是回滚单同一个入口 versions_hit，
# 免得「体检说还能退 2 个、回滚单说 3 个」。
status_ledger() {
  local row part earlier
  if [ -z "$STATUS_IMAGE" ]; then
    printf '%s' "没读到最近一版，台账无从查"
    return 0
  fi
  versions_hit "$STATUS_IMAGE"
  if [ -z "$HIT" ]; then
    printf '%s' "查不到（${PROBE_ERROR:-监控里没有这一版的发布记录}）"
    return 0
  fi
  part="$(printf '%s' "$HIT" | cut -d'|' -f1)"
  earlier="$(printf '%s' "$HIT" | cut -d'|' -f2)"
  case "$earlier" in
    ''|*[!0-9]*) printf '%s' "$part"; return 0 ;;
  esac
  if [ "$earlier" -eq 0 ]; then
    printf '%s' "${part}；已经是最早的一版，再退 undo 会失败"
  else
    printf '%s' "${part}；还能再退 ${earlier} 个版本"
  fi
}

# 结构体检：按镜像查记录那条索引在不在。只读 GET /release/schema。
# 这条读口**故意不按环境筛**：索引结构是库级事实（一个库一份表结构），按环境筛只会筛出假差异。
status_schema() {
  local url out state alter note
  SCHEMA_SHORT=""
  SCHEMA_ALTER=""
  url="$ALERT_URL/release/schema"
  if ! out="$("$CURL" -sS --max-time 5 "$url" 2>/dev/null)"; then
    SCHEMA_STATE="算不出（读不到 /release/schema）"
    SCHEMA_SHORT="$SCHEMA_STATE"
    return 0
  fi
  case "$out" in
    *'"code":"0"'*|*'"code": "0"'*) ;;
    *) SCHEMA_STATE="算不出（alert-service 返回异常）"; SCHEMA_SHORT="$SCHEMA_STATE"; return 0 ;;
  esac
  state="$(printf '%s' "$out" | sed -n 's/.*"state":"\([^"]*\)".*/\1/p' | head -1)"
  case "$state" in
    OK) SCHEMA_STATE="OK（idx_release_image 在位）"; SCHEMA_SHORT="$SCHEMA_STATE" ;;
    MISSING)
      alter="$(printf '%s' "$out" | sed -n 's/.*"alter":"\([^"]*\)".*/\1/p' | head -1)"
      SCHEMA_STATE="缺 idx_release_image（按镜像查记录会退回全表扫）"
      SCHEMA_SHORT="缺 idx_release_image"
      if [ -n "$alter" ]; then
        SCHEMA_ALTER="$alter"
        SCHEMA_STATE="${SCHEMA_STATE}；粘这句：${alter}"
      fi
      ;;
    UNKNOWN)
      note="$(printf '%s' "$out" | sed -n 's/.*"note":"\([^"]*\)".*/\1/p' | head -1)"
      SCHEMA_STATE="没查成（${note:-原因没说}），表可能还没建"
      SCHEMA_SHORT="没查成（${note:-原因没说}）"
      ;;
    '') SCHEMA_STATE="算不出（回执里没有 state）"; SCHEMA_SHORT="$SCHEMA_STATE" ;;
    *) SCHEMA_STATE="$state"; SCHEMA_SHORT="$SCHEMA_STATE" ;;
  esac
}

# 镜像里那个版本号：registry/athena/order:1.4.0 → 1.4.0。
# digest（…@sha256:…）没有版本号，返回空——调用方据此闭嘴，而不是拿哈希比。
image_version() {
  local img="$1" tag
  [ -n "$img" ] || return 0
  case "$img" in *@*) return 0 ;; esac
  tag="${img##*/}"
  case "$tag" in *:*) printf '%s' "${tag##*:}" ;; esac
}

# 某个服务最近一次发布的版本：「1.4.0|42」/「none」（还没发过）/ 空（读不到）。
read_app_version() {
  local app="$1" url out image revision
  url="$ALERT_URL/release/history?application=$(url_encode "$app")&kind=release&limit=1$(env_param)"
  out="$("$CURL" -sS --max-time 5 "$url" 2>/dev/null)" || return 0
  case "$out" in
    *'"code":"0"'*|*'"code": "0"'*) ;;
    *) return 0 ;;
  esac
  image="$(printf '%s' "$out" | sed -n 's/.*"imageTag":"\([^"]*\)".*/\1/p' | head -1)"
  [ -n "$image" ] || { printf '%s' "none"; return 0; }
  revision="$(printf '%s' "$out" | sed -n 's/.*"revision":"\([^"]*\)".*/\1/p' | head -1)"
  printf '%s' "$(image_version "$image")|${revision}"
}

# 这一批一起发的服务，各自现在是什么版本：漏发常常第二天复盘才想起来，单子里留一份快照。
# 数字来自监控记录（不是集群实时）——刚发完还没上报就还是旧值，所以只当快照看，不当结论。
batch_version_snapshot() {
  BATCH_TEXT=""
  [ "${#BATCH_LIST[@]}" -gt 0 ] || return 0
  # 没单子可写、只是预演、没配监控地址：这三种一次请求都不发
  [ -n "$TICKET" ] || return 0
  [ "$DRY_RUN" -eq 0 ] || return 0
  [ -n "$ALERT_URL" ] || return 0
  local cur app row ver rev label all_same=1 line=""
  cur="$(image_version "$DEPLOY_IMAGE")"
  # 本次是 digest：连「这一批都是几」都说不出口，整行不写（与 --status 同一个取舍）
  [ -n "$cur" ] || return 0
  for app in "${BATCH_LIST[@]}"; do
    row="$(read_app_version "$app")"
    case "$row" in
      '') label="${app} 读不到"; ver="" ;;
      none) label="${app} 还没发过"; ver="none" ;;
      *)
        ver="${row%%|*}"
        rev="${row#*|}"
        if [ -z "$ver" ]; then
          label="${app}（digest，版本不可比）"
        else
          label="${app} ${ver}（revision ${rev:--}）"
        fi
        ;;
    esac
    # 「读不到」「digest」都不算同一版：宁可列明细，也不能把不知道的当成齐了
    [ -n "$ver" ] && [ "$ver" = "$cur" ] || all_same=0
    line="${line}${line:+｜}${label}"
  done
  if [ "$all_same" -eq 1 ]; then
    BATCH_TEXT="这批 ${#BATCH_LIST[@]} 个服务都是 ${cur}"
  else
    BATCH_TEXT="$line"
  fi
}

# 这一批现在到哪了：读一次 GET /release/batch，把 expected/reported/missing 说成一句人话。
# 成功时结果放 BATCH_TEXT、返回 0；读不到/看不懂时原因放 BATCH_ERR、返回 1——
# 怎么说（发布流程 warn、值班写成「算不出」）由调用方决定，这里不 echo。
# $1 批次号  $2 逗号分隔的清单（调用方已去重，例如 --batch / --services 拆出来的）
batch_state_text() {
  local batch_no="$1" apps="$2" url out expected reported failed missing text
  BATCH_TEXT=""
  BATCH_ERR=""
  [ -n "$ALERT_URL" ] || { BATCH_ERR="没配 --alert-url"; return 1; }
  url="$ALERT_URL/release/batch?batchNo=$(url_encode "$batch_no")&applications=$(url_encode "$apps")$(env_param)"
  if ! out="$("$CURL" -sS --max-time 5 "$url" 2>/dev/null)"; then
    BATCH_ERR="读不到 /release/batch"
    return 1
  fi
  case "$out" in
    *'"code":"0"'*|*'"code": "0"'*) ;;
    *)
      BATCH_ERR="读不到 /release/batch：$(printf '%s' "$out" | head -c 200)"
      return 1 ;;
  esac
  # 没带清单的回执（老服务端）：expected/missing 是 null，说不出谁没发就不再往下算
  case "$out" in
    *'"expected":null'*)
      BATCH_ERR="回执里没有应有的服务清单（服务端还没升级？），跳过"
      return 1 ;;
  esac
  expected="$(printf '%s' "$out" | sed -n 's/.*"expected":\([0-9][0-9]*\).*/\1/p' | head -1)"
  reported="$(printf '%s' "$out" | sed -n 's/.*"reported":\([0-9][0-9]*\).*/\1/p' | head -1)"
  failed="$(printf '%s' "$out" | sed -n 's/.*"failed":\([0-9][0-9]*\).*/\1/p' | head -1)"
  missing="$(printf '%s' "$out" | sed -n 's/.*"missing":\[\([^]]*\)\].*/\1/p' | head -1 | tr -d '"' | tr ',' ' ')"
  if [ -z "$expected" ] || [ -z "$reported" ]; then
    BATCH_ERR="回执看不懂（缺 expected/reported），跳过"
    return 1
  fi
  # 发过不止一次：回执每一项带 attempts（老服务端没有这个字段，就一个字都不多说）。
  # 按「{」切一项一行，再逐行取 application 与 attempts——不引 jq，与这段别的读法一致。
  local retry_line="" item name n
  while IFS= read -r item; do
    [ -n "$item" ] || continue
    name="$(printf '%s' "$item" | sed -n 's/.*"application":[[:space:]]*"\([^"]*\)".*/\1/p' | head -1)"
    n="$(printf '%s' "$item" | sed -n 's/.*"attempts":[[:space:]]*\([0-9][0-9]*\).*/\1/p' | head -1)"
    [ -n "$name" ] && [ -n "$n" ] || continue
    [ "$n" -gt 1 ] || continue
    retry_line="${retry_line:+${retry_line}、}${name} ${n} 次"
  done <<EOF
$(printf '%s' "$out" | tr '{' '\n')
EOF
  if [ "$reported" -lt "$expected" ]; then
    text="${expected} 个服务 ${reported} 个已发"
    [ "${failed:-0}" -gt 0 ] && text="${text}（其中 ${failed} 个没过）"
    text="${text}、$((expected - reported)) 个还没发（${missing:-不知道是哪个}）"
  else
    text="${expected} 个服务都发完了"
    [ "${failed:-0}" -gt 0 ] && text="${text}，其中 ${failed} 个没过"
  fi
  [ -n "$retry_line" ] && text="${text}；发过不止一次：${retry_line}"
  BATCH_TEXT="$text"
  return 0
}

# 这一批现在到哪了：读一次 GET /release/batch，把 expected/reported/missing 说成一句人话。
# 只给 --batch-no 而没有 --batch 时不打这句——不知道本该有谁，「都发完了」就是编。
# 读不到只 warn，不改发布结论（发布已经成了，这句话只是给人第二天复盘用的）。
batch_view_text() {
  [ "${#BATCH_LIST[@]}" -gt 0 ] || return 0
  [ -n "$BATCH_NO" ] || return 0
  local apps
  apps="$(printf '%s' "${BATCH_LIST[*]}" | tr ' ' ',')"
  if ! batch_state_text "$BATCH_NO" "$apps"; then
    echo "   [warn] 这批到底发全没有${BATCH_ERR}，第二天用 --status --services 再看一眼" >&2
    return 0
  fi
  echo "== 这批（${BATCH_NO}）：${BATCH_TEXT}"
}

# 服务名 → Deployment 名；不认识返回 1，由调用方决定怎么说。
known_service_deploy() {
  local entry
  for entry in "${KNOWN_SERVICES[@]}"; do
    if [ "${entry%%:*}" = "$1" ]; then
      printf '%s' "${entry#*:}"
      return 0
    fi
  done
  return 1
}

# 认不出服务名就退出 2。拼错的名字比拒绝更难查：状态里它只是「读不到」（与 alert-service
# 挂了长得一样），发布里它会建静默、写单子、上报一条不属于任何服务的 smoke_ok——面板上多一个
# 幽灵服务，真服务的值还停在上一轮。
require_known_service() {
  local name="$1" origin="$2" known="" entry
  # 名单文件读不到时不能退化成「什么都接受」——那样这个守卫等于不存在，而它守的正是
  # 「拼错的名字一路走到建静默、上报一条幽灵 smoke_ok」。
  if [ "${#KNOWN_SERVICES[@]}" -eq 0 ]; then
    echo "读不到服务名名单：${SERVICE_NAMES_FILE}" >&2
    echo "格式：每行「服务名 Deployment名」，# 开头是注释（见 scripts/service-names.txt）。" >&2
    echo "没有名单就没法确认 ${name} 是不是真的存在，宁可停下。" >&2
    exit 2
  fi
  known_service_deploy "$name" >/dev/null && return 0
  for entry in "${KNOWN_SERVICES[@]}"; do known="${known}${known:+, }${entry%%:*}"; done
  die_usage "不认识的服务名：${name}（${origin}）—— 认的是：${known}；拼错了也是一种「读不到」"
}

# 把 "--services a, b ,a" 这种清单拆成去空白、去重的数组（status 与 --batch 共用）。
# 去重不是讲究——同一个服务写两遍，会让汇总里「3 个服务」只有 2 个是真的。
parse_service_list() {
  SERVICE_LIST=()
  local item name seen=" "
  local IFS=','
  for item in $1; do
    name="$(printf '%s' "$item" | sed 's/^[[:space:]]*//; s/[[:space:]]*$//')"
    [ -n "$name" ] || continue
    case "$seen" in *" ${name} "*) continue ;; esac
    seen="${seen}${name} "
    SERVICE_LIST+=("$name")
  done
  [ "${#SERVICE_LIST[@]}" -gt 0 ] || die_usage "${2} 里没有服务名"
  # 一次看一组，不是看整个平台：超过 20 个多半是把整份服务清单粘进来了
  [ "${#SERVICE_LIST[@]}" -le 20 ] || die_usage "${2} 最多 20 个服务"
  # 名字对不对放在上限之后：「粘了 30 个进来」比「第一个就不认识」更像真原因
  for name in "${SERVICE_LIST[@]}"; do
    require_known_service "$name" "$2"
  done
}

# 组模式下单个服务：前五行各读各的，第六行用组内那一次读数（库级事实只查一次）
status_one() {
  local app="$1" saved_app="$APPLICATION"
  APPLICATION="$app"
  status_last_release
  echo "   - 最近一次发布：${STATUS_TEXT}"
  read_recent_stats
  # 从没发过版的服务，stats 答的是「窗口里 0 条」而不是「读不到」：
  # 组里最容易被忽略的正是它，这一行写成「算不出」会把人往查链路上带
  if [ -z "$RECENT_STATE" ] && [ "$STATUS_KIND" = "none" ]; then
    echo "   - 近 7 天：还没发过，没什么可算的"
  else
    echo "   - 近 7 天：${RECENT_STATE:-算不出（读不到 /release/stats）}"
  fi
  echo "   - 台账（30 天）：$(status_ledger)"
  read_check_habit force
  echo "   - 回滚核对：${HABIT_STATE:-近 7 天没撤过（或读不到 /release/rollback-targets）}"
  echo "   - 结构体检：${SCHEMA_SHORT}"
  LAST_KIND="$STATUS_KIND"
  [ -n "$LAST_KIND" ] || LAST_KIND="unknown"
  APPLICATION="$saved_app"
}

# 一次看一组：结构体检只查一次——组内同库，读两次中间有人跑 ALTER 会得到互相矛盾的两行。
# 汇总只说三件事（读到几个、还没发过几个、算不出几个），成败明细在那六行里已经有了。
# 整组版本对不对得齐：一次发布通常整组一起发，几个服务版本不一致说明有一次漏了某个服务。
# 比的是 tag 里的版本号（order:1.4.0 / stock:1.4.0 都是 1.4.0），不比 revision——revision 是每个
# deployment 自己数的，42 与 7 并排并不代表谁落后。digest 发布时版本号不存在，宁可不说话。
status_version_align() {
  [ "${#GROUP_ROWS[@]}" -ge 2 ] || return 0
  [ "$GROUP_HAS_DIGEST" -eq 0 ] || return 0
  local row app ver rev first="" differ=0 line=""
  for row in "${GROUP_ROWS[@]}"; do
    IFS='|' read -r app ver rev <<< "$row"
    [ -n "$first" ] || first="$ver"
    [ "$ver" = "$first" ] || differ=1
  done
  [ "$differ" -eq 1 ] || return 0
  for row in "${GROUP_ROWS[@]}"; do
    IFS='|' read -r app ver rev <<< "$row"
    line="${line}${line:+｜}${app} ${ver}（revision ${rev:--}）"
  done
  echo "   版本对不齐：${line}"
}

# 值班按批看一组：给了 --batch-no 就在汇总下面说一句这批齐没齐。
# 清单直接用 --services 那份（去重后的 SERVICE_LIST）——它就是「本该有谁」。
status_batch() {
  [ -n "$BATCH_NO" ] || return 0
  local apps
  apps="$(printf '%s,' "${SERVICE_LIST[@]}")"
  apps="${apps%,}"
  if batch_state_text "$BATCH_NO" "$apps"; then
    echo "   - 这批（${BATCH_NO}）：${BATCH_TEXT}"
  else
    echo "   - 这批（${BATCH_NO}）：算不出（${BATCH_ERR}）"
  fi
  return 0
}

run_status_group() {
  local env_label app
  env_label="$(env_name)"
  [ -n "$env_label" ] || env_label="未知"
  echo "== 状态：${#SERVICE_LIST[@]} 个服务（ns=${NAMESPACE}）"
  echo "   - 环境：${env_label}"
  status_schema
  GROUP_OK=0
  GROUP_NONE=0
  GROUP_UNKNOWN=0
  GROUP_ROWS=()
  GROUP_HAS_DIGEST=0
  for app in "${SERVICE_LIST[@]}"; do
    echo ""
    echo "-- ${app}"
    status_one "$app"
    if [ "$LAST_KIND" = "ok" ]; then
      GROUP_ROWS+=("${app}|${STATUS_TAG##*:}|${STATUS_REVISION}")
      [ "$STATUS_DIGEST" -eq 0 ] || GROUP_HAS_DIGEST=1
    fi
    case "$LAST_KIND" in
      ok) GROUP_OK=$((GROUP_OK + 1)) ;;
      none) GROUP_NONE=$((GROUP_NONE + 1)) ;;
      *) GROUP_UNKNOWN=$((GROUP_UNKNOWN + 1)) ;;
    esac
  done
  echo ""
  echo "== 汇总：${#SERVICE_LIST[@]} 个服务 · 最近一版 ${GROUP_OK} 个读到、${GROUP_NONE} 个还没发过、${GROUP_UNKNOWN} 个算不出 · 结构体检 ${SCHEMA_SHORT:-算不出}"
  # ALTER 只给一次：同一句打三遍，人会以为要跑三次
  [ -n "$SCHEMA_ALTER" ] && echo "   粘这句（整个库都受影响，只需跑一次）：${SCHEMA_ALTER}"
  status_batch
  status_version_align
  echo "   （只读：没发布、没建静默、没上报、没写单子）"
  return 0
}

run_status() {
  local env_label
  [ -n "$ALERT_URL" ] || die_usage "--status 需要 --alert-url（或环境变量 ALERT_SERVICE_URL）"
  # 体检本来就是只读，--dry-run 对它没有意义；不清掉的话 versions_hit 的 dry-run 分支
  # 只打印 URL、台账那行会变成「查不到（dry-run）」——少一行读数，还不如照常读。
  DRY_RUN=0
  # 一组服务走另一条路：单服务那六行一个字都不动
  if [ -n "$SERVICES" ]; then
    parse_service_list "$SERVICES" "--services"
    run_status_group
    return 0
  fi
  env_label="$(env_name)"
  [ -n "$env_label" ] || env_label="未知"
  echo "== 状态：${APPLICATION}（ns=${NAMESPACE}）"
  echo "   - 环境：${env_label}"
  status_last_release
  echo "   - 最近一次发布：${STATUS_TEXT}"
  read_recent_stats
  echo "   - 近 7 天：${RECENT_STATE:-算不出（读不到 /release/stats）}"
  echo "   - 台账（30 天）：$(status_ledger)"
  read_check_habit force
  echo "   - 回滚核对：${HABIT_STATE:-近 7 天没撤过（或读不到 /release/rollback-targets）}"
  status_schema
  echo "   - 结构体检：${SCHEMA_STATE}"
  echo "   （只读：没发布、没建静默、没上报、没写单子）"
}

# 回滚收尾：rollout undo → 等就绪 → 撤静默。给告警 AthenaReleaseRollbackOverdue 一条能直接粘的命令。
run_rollback() {
  if [ -z "$DEPLOY" ]; then
    require_known_service "$APPLICATION" "--application"
    DEPLOY="$(known_service_deploy "$APPLICATION")"
  fi
  TICKET_TITLE="回滚单"
  REPORT=""
  step "回滚 ${APPLICATION}（deploy=${DEPLOY}，ns=${NAMESPACE}，超时 ${TIMEOUT}）"
  [ "$DRY_RUN" -eq 1 ] && echo "   [dry-run] 只打印将执行的命令，不动集群"

  # 回滚同样要避开正在进行的滚动：undo 会把 ReplicaSet 换掉，正在滚的那次可能正是要撤的版本
  step "前置：确认 ${DEPLOY} 上没有别的发布在滚"
  if [ "$DRY_RUN" -eq 1 ]; then
    echo "   [dry-run] $KUBECTL -n $NAMESPACE get deployment/$DEPLOY -o jsonpath='{.metadata.generation} {.status.observedGeneration} {.status.updatedReplicas} {.status.replicas} {.status.availableReplicas}'"
  elif ! guard_concurrent_rollout; then
    echo "   不动集群：这次回滚没有开始。" >&2
    write_ticket "拒绝回滚：已有滚动在跑" "同一个 deployment 上已经有一次滚动没结束。先看进度：
     $KUBECTL -n $NAMESPACE rollout status deployment/$DEPLOY
   等它结束再回滚；确认要覆盖就加 --force 重跑。"
    return 1
  fi

  read_deploy_version_before
  read_prev_rs_image

  begin_step "1/4 rollout undo"
  if ! do_cmd "$KUBECTL" -n "$NAMESPACE" rollout undo "deployment/$DEPLOY"; then
    end_step "失败"
    SILENCE_STATE="保留中（回滚没成功，静默不动）"
    echo "   rollout undo 失败：没有上一个版本可回（首次发布），或 RBAC 不够看 deployment 历史。" >&2
    echo "   静默保持不动，修好后再跑同一条命令；需要手动：$KUBECTL -n $NAMESPACE rollout undo deployment/$DEPLOY" >&2
    write_ticket "回滚失败（静默保留中）" "rollout undo 没成功，静默原样保留。先确认 deployment/${DEPLOY} 有历史版本（kubectl -n $NAMESPACE rollout history deployment/${DEPLOY}），再重跑本命令：
     ./scripts/release.sh --application $APPLICATION --rollback"
    return 1
  fi
  end_step "成功"

  begin_step "2/4 等回滚就绪"
  if ! do_cmd "$KUBECTL" -n "$NAMESPACE" rollout status "deployment/$DEPLOY" --timeout="$TIMEOUT"; then
    end_step "失败"
    SILENCE_STATE="保留中（回滚未就绪）"
    echo "   rollout status 失败：回滚出来的 Pod 没在 $TIMEOUT 内就绪。" >&2
    rollback_hint
    write_ticket "回滚未就绪（静默保留中）" "旧版本 Pod 没就绪，静默先留着。查 kubectl -n $NAMESPACE get pods，必要时再 undo 一次：
     $KUBECTL -n $NAMESPACE rollout undo deployment/$DEPLOY
   就绪后撤静默：$SILENCE_CMD stop $APPLICATION"
    return 1
  fi
  end_step "成功"

  read_deploy_version
  compare_deploy_version 回滚
  measure_survival

  begin_step "3/4 回滚后自查"
  local check_state="跳过（没配 --order）" check_args=()
  if [ -z "$ORDER_BASE" ]; then
    echo "   [skip] 没配 --order，跳过回滚后自查；想验一下就补上：--order http://<该服务地址>"
    end_step "$check_state"
  elif [ "$SKIP_CHECK" -eq 1 ]; then
    check_state="跳过（--skip-check）"
    echo "   [skip] 按 --skip-check 跳过回滚后自查"
    end_step "$check_state"
  else
    check_args=(--rollback-check --order "$ORDER_BASE")
    [ -n "$PROM_BASE" ] && check_args+=(--prometheus "$PROM_BASE")
    # 自查也落一份报告：它同样知道「卡在哪」，回滚单能把人指过去。
    # 没给 --report-dir 时和发布路径一样落到 <repo>/logs：不给兜底的话 REPORT 会变成
    # 根目录下的绝对路径（"/release-….json"），写不进去还看不出来。
    # 文件名带 rollback，别和发布那条冒烟的报告混成一份（两份读的是不同版本）。
    [ -n "$REPORT_DIR" ] || REPORT_DIR="$ROOT_DIR/logs"
    REPORT="$REPORT_DIR/release-$(printf '%s' "$APPLICATION" | tr '/ ' '--')-rollback-$(date -u +%Y%m%dT%H%M%SZ).json"
    check_args+=(--report "$REPORT")
    if [ "$DRY_RUN" -eq 1 ]; then
      echo "   [dry-run] $SMOKE_CMD ${check_args[*]}"
      check_state="跳过（dry-run）"
      end_step "$check_state"
    elif do_cmd "$SMOKE_CMD" "${check_args[@]}"; then
      check_state="通过"
      end_step "通过"
    else
      check_state="未通过"
      CHECK_FAILED=1
      end_step "未通过"
      describe_smoke_failure
      echo "   回滚后自查未通过：旧版本起来了但还在报错（或健康不 UP）。" >&2
      if [ -n "$SMOKE_FAILURE_STATE" ]; then
        echo "   卡在哪：${SMOKE_FAILURE_STATE}（详见 ${REPORT}）" >&2
      fi
      echo "   看该服务的 /actuator/health、启动日志与「athena 运行时」看板的 5xx；必要时换个历史版本：" >&2
      echo "     $KUBECTL -n $NAMESPACE rollout history deployment/$DEPLOY" >&2
    fi
  fi

  step "4/4 撤静默 $APPLICATION"
  if [ "$DRY_RUN" -eq 1 ]; then
    echo "   [dry-run] $SILENCE_CMD stop $APPLICATION"
    end_step "跳过（dry-run）"
    SILENCE_STATE="dry-run 未动"
    upload_rollback
    hint_rollback_span
    describe_target_release
    describe_undo_target
    echo "== 回滚完成（dry-run，未执行任何命令）"
    return 0
  fi
  begin_step "4/4 撤静默"
  if ! do_cmd "$SILENCE_CMD" stop "$APPLICATION"; then
    end_step "失败"
    SILENCE_STATE="撤静默失败"
    SPAN_STATE="算不出（撤静默失败，回滚记录没上报）"
    describe_target_release
    describe_undo_target
    read_check_habit
    read_recent_stats no-rollback
    write_ticket "回滚完成但撤静默失败" "手动执行：$SILENCE_CMD stop ${APPLICATION}（静默最长 ${DURATION} 后也会自动失效）。"
    return 1
  fi
  end_step "成功"
  SILENCE_STATE="已解除"
  warn_leftover_silence
  upload_rollback
  hint_rollback_span
  describe_target_release
  describe_rollback_history
  describe_undo_target
  read_check_habit
  warn_unfilled_target
  # 回滚单也要有「这个服务近 7 天稳不稳」：只退一个版本的好，救不了本来就不稳的服务
  read_recent_stats no-rollback
  if [ "$CHECK_FAILED" -eq 1 ]; then
    echo "== 回滚已执行：$DEPLOY 已回到上一个版本、静默已解除，但**回滚后自查未通过**"
    echo "   静默已解，所以告警会继续响——这正是想要的：旧版本仍不健康就别让它安静"
    write_ticket "回滚完成但自查未通过" "回滚已执行、静默已解除，但回滚后自查未通过（健康不 UP 或近 10 分钟仍有 5xx）：旧版本可能本身也有问题，或依赖没恢复。看：
     curl -s $ORDER_BASE/actuator/health
     $KUBECTL -n $NAMESPACE get pods
     $KUBECTL -n $NAMESPACE rollout history deployment/$DEPLOY
   处理完再跑一次自查：$SMOKE_CMD --rollback-check --order $ORDER_BASE"
    return 1
  fi
  echo "== 回滚完成：$DEPLOY 已回到上一个版本、静默已解除（自查：${check_state}）"
  echo "   收尾提醒：回滚记录会让 AthenaReleaseRollbackOverdue 停，但 smoke_ok 仍是 0，"
  echo "             AthenaReleaseSmokeFailed 会一直响，直到再发一版通过的为止"
  write_ticket "回滚完成" "回滚完成、静默已解除（回滚后自查：${check_state}）。回滚记录已上报的，AthenaReleaseRollbackOverdue 会停；但 **smoke_ok 仍是 0**，AthenaReleaseSmokeFailed 继续响，得再发一版通过的才消。"
}

# ---- 自检：假实现 + 四种剧本 ----

assert_eq() {
  local label="$1" actual="$2" expect="$3"
  if [ "$actual" = "$expect" ]; then echo "   [ok] $label"; PASS=$((PASS + 1)); else echo "   [FAIL] $label 期望 ${expect}，实际 ${actual:-<空>}"; FAIL=$((FAIL + 1)); fi
}

assert_contains() {
  local label="$1" file="$2" needle="$3"
  if grep -qF -- "$needle" "$file" 2>/dev/null; then echo "   [ok] $label"; PASS=$((PASS + 1)); else echo "   [FAIL] ${label}（没找到「${needle}」）"; FAIL=$((FAIL + 1)); fi
}

self_check() {
  local tmp fakes log_a log_b log_c log_d log_e log_m log_n log_o log_p log_q log_r log_s log_u log_v log_w log_x code rdir
  tmp="$(mktemp -d "${TMPDIR:-/tmp}/release-selfcheck.XXXXXX")"
  fakes="$tmp/bin"
  rdir="$tmp/reports"
  mkdir -p "$fakes" "$rdir"

  cat > "$fakes/kubectl" <<'FAKE'
#!/usr/bin/env bash
echo "kubectl $*" >> "${FAKE_LOG:?}"
if [ -n "${FAKE_KUBECTL_FAIL_MATCH:-}" ]; then
  case "$*" in
    *"$FAKE_KUBECTL_FAIL_MATCH"*) exit 1 ;;
  esac
fi
# -o jsonpath= 会被问三种：镜像、revision、并发检查的副本数，按字段分发。
# 并发检查默认「空着」；想演「已经有滚动在跑」就设 FAKE_ROLLOUT_STATE="2 1 1 2 2"。
# 想演「读不到版本」就显式给空的 FAKE_IMAGE="" FAKE_REVISION=""（:- 会把空当没设，所以用 -）。
# 镜像与 revision 各被问两次（滚动前 / 滚动后）：第一次给 FAKE_*_BEFORE，第二次给 FAKE_*。
case "$*" in
  *"config current-context"*)
    # 单子的「环境」行：默认 athena-prod；FAKE_CONTEXT="" 演「没配 kubeconfig / 没权限」
    echo "${FAKE_CONTEXT-athena-prod}"
    exit 0 ;;
  *"get rs"*)
    # 回滚单的「undo 落点」：每行 owner|revision|镜像。默认上一版 revision 40、镜像 1.3.1
    # （正好等于台账最近候选，演「三边一致」）；FAKE_PREV_IMAGE 换上一版镜像；
    # FAKE_RS_NONE=1 演「读不到 rs（RBAC 不够或对象不存在）」。
    [ -n "${FAKE_RS_NONE-}" ] && exit 0
    cat <<EOF
athena-order|${FAKE_RS_REV-40}|${FAKE_PREV_IMAGE-registry/athena/order:1.3.1}
athena-order|41|registry/athena/order:1.4.0
other-app|39|registry/athena/other:9.9.9
EOF
    exit 0 ;;
  *"-o jsonpath="*)
    case "$*" in
      *'.spec.template.spec.containers[0].image'*)
        if [ -e "${FAKE_LOG}.seen-image" ]; then
          echo "${FAKE_IMAGE-registry/athena/order:1.4.0}"
        else
          : > "${FAKE_LOG}.seen-image"
          echo "${FAKE_IMAGE_BEFORE-registry/athena/order:1.3.9}"
        fi ;;
      *'.metadata.annotations.deployment\.kubernetes\.io/revision'*)
        if [ -e "${FAKE_LOG}.seen-revision" ]; then
          echo "${FAKE_REVISION-42}"
        else
          : > "${FAKE_LOG}.seen-revision"
          echo "${FAKE_REVISION_BEFORE-41}"
        fi ;;
      *) echo "${FAKE_ROLLOUT_STATE:-1 1 2 2 2}" ;;
    esac
    exit 0 ;;
esac
exit 0
FAKE
  cat > "$fakes/silence.sh" <<'FAKE'
#!/usr/bin/env bash
echo "silence $*" >> "${FAKE_LOG:?}"
case "$1" in
  start) echo "静默已生效" ;;
  stop)
    # FAKE_SILENCE_STOP_FAIL=1 演「撤静默失败」：回滚单照写，结论要标出来
    if [ "${FAKE_SILENCE_STOP_FAIL:-0}" = "1" ]; then
      echo "撤静默失败：alertmanager 500" >&2
      exit 1
    fi
    echo "已解除 1 条" ;;
  status)
    if [ "${FAKE_SILENCE_LEFTOVER:-0}" = "1" ]; then
      echo "还挂着 1 条手工静默"
      exit 1
    fi
    echo "没有静默"
    ;;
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
  case "${FAKE_SMOKE_REPORT-}" in
    # 真实的 smoke.sh 用 json.dump(indent=2)，每个字段各占一行；桩也照这个形状写，
    # 否则「按行取第一条 fail」的逻辑在自检里测不到真格式。
    fail2)
      cat > "$report" <<'JSON'
{
  "startedAt": "2026-12-21T00:00:00Z",
  "finishedAt": "2026-12-21T00:01:00Z",
  "assertions": {
    "passed": 4,
    "failed": 2
  },
  "ok": false,
  "results": [
    {
      "result": "ok",
      "detail": "健康 UP"
    },
    {
      "result": "fail",
      "detail": "下单 code 期望 0，实际 500"
    },
    {
      "result": "ok",
      "detail": "订单号回来了"
    },
    {
      "result": "fail",
      "detail": "库存扣减 applied 期望 1，实际 0"
    }
  ]
}
JSON
      ;;
    fail1)
      cat > "$report" <<'JSON'
{
  "assertions": {
    "passed": 5,
    "failed": 1
  },
  "ok": false,
  "results": [
    {
      "result": "ok",
      "detail": "健康 UP"
    },
    {
      "result": "fail",
      "detail": "库存扣减 applied 期望 1，实际 0"
    }
  ]
}
JSON
      ;;
    # none：一个字节都不写，演「报告没落盘」（磁盘满 / --report 目录不可写）
    none) ;;
    *)
      printf '{"ok":true,"assertions":{"passed":11,"failed":0}}\n' > "$report"
      ;;
  esac
fi
echo "== 冒烟结果：断言 11 条，通过 11，失败 0"
exit "${FAKE_SMOKE_EXIT:-0}"
FAKE
  cat > "$fakes/curl" <<'FAKE'
#!/usr/bin/env bash
echo "curl $*" >> "${FAKE_LOG:?}"
# 组模式（--services）要能演「组里某一个连不上」：FAKE_FAIL_APP 指定的那个应用，
# 所有请求都失败；其余照常。写口不受影响——体检本来就不写。
if [ -n "${FAKE_FAIL_APP-}" ]; then
  case "$*" in
    *"application=${FAKE_FAIL_APP}"*) exit "${FAKE_FAIL_APP_EXIT:-1}" ;;
  esac
fi
# 组模式要能演「组里版本对不齐」：FAKE_TAGS="stock-service=stock:1.3.1" 这种映射，
# 按 URL 里的 application 取；没配就全给默认的 order:1.4.0 / revision 42。
_maplookup() {
  _m_app="$2"
  _m_out=""
  _m_ifs="$IFS"
  IFS=','
  for _m_kv in $1; do
    case "$_m_kv" in
      "${_m_app}="*) _m_out="${_m_kv#*=}" ;;
    esac
  done
  IFS="$_m_ifs"
  printf '%s' "$_m_out"
}
# 发布后体检要 GET /release/stats：按 URL 分发，默认「没有样本」（不提示）。
# FAKE_STATS_MAX=12.5 演「近 7 天有快速回滚」；FAKE_STATS_MAX=null 演「有回滚但都活得够久」。
# FAKE_STATS_CURL_EXIT=1 演「alert-service 读不到」。
case "$*" in
  *"-X POST"*"/release/rollback?application="*)
    # FAKE_ROLLBACK_CURL_EXIT=1 演「回滚记录没进监控」：这时库里还是上一次回滚，
    # 跨度读出来会张冠李戴，单子必须写「算不出」而不是拿旧值充数。
    echo '{"code":"0","message":"ok","data":{"id":9}}'
    exit "${FAKE_ROLLBACK_CURL_EXIT:-0}" ;;
  *"/release/versions"*)
    # 回滚单「退回去的版本」：默认这一版发过 2 次、都失败——退回去的版本本身也不健康，是最该看见的情况。
    # 台账里另外给两条更早的（earlier 1 成功、earlier 0 失败），单子上要按从近到远列成候选。
    # FAKE_VERSIONS_OK=1 演「上次成功、以前失败过 1 次」；FAKE_VERSIONS_EMPTY=1 演「一次都没发过」；
    # FAKE_VERSIONS_CURL_EXIT=1 演「读不到」；FAKE_VERSIONS_MANY=1 演「候选多到要截断」（7 个）。
    # 候选的成败可切：FAKE_VERSIONS_CAND_FAIL=1 演「能退的那几个上次也都失败」；
    # FAKE_VERSIONS_SOLO=1 演「目标在、更早的都在窗口外」——两种都决定处置建议怎么写。
    vok=true
    [ -n "${FAKE_VERSIONS_CAND_FAIL-}" ] && vok=false
    vcands="{\"application\":\"order-service\",\"imageTag\":\"registry/athena/order:1.3.1\",\"releases\":1,\"failed\":0,\"firstFinishedAt\":\"2026-12-15T09:00:00Z\",\"lastFinishedAt\":\"2026-12-15T09:00:00Z\",\"lastOk\":${vok},\"lastRevision\":\"39\",\"earlier\":1},"
    vcands="${vcands}{\"application\":\"order-service\",\"imageTag\":\"registry/athena/order:1.3.0\",\"releases\":1,\"failed\":0,\"firstFinishedAt\":\"2026-12-12T09:00:00Z\",\"lastFinishedAt\":\"2026-12-12T09:00:00Z\",\"lastOk\":false,\"lastRevision\":\"38\",\"earlier\":0},"
    [ -n "${FAKE_VERSIONS_SOLO-}" ] && vcands=""
    if [ -n "${FAKE_VERSIONS_EMPTY-}" ]; then
      echo '{"code":"0","message":"ok","data":[]}'
    elif [ -n "${FAKE_VERSIONS_MANY-}" ]; then
      vtarget="{\"application\":\"order-service\",\"imageTag\":\"${FAKE_IMAGE-registry/athena/order:1.4.0}\",\"releases\":2,\"failed\":2,\"firstFinishedAt\":\"2026-12-18T09:05:00Z\",\"lastFinishedAt\":\"2026-12-19T09:05:00Z\",\"lastOk\":false,\"lastRevision\":\"42\",\"earlier\":7}"
      vcands=""
      for vi in 6 5 4 3 2 1 0; do
        vcands="${vcands}{\"application\":\"order-service\",\"imageTag\":\"registry/athena/order:1.3.${vi}\",\"releases\":1,\"failed\":0,\"firstFinishedAt\":\"2026-12-10T09:05:00Z\",\"lastFinishedAt\":\"2026-12-10T09:05:00Z\",\"lastOk\":true,\"lastRevision\":\"3${vi}\",\"earlier\":${vi}},"
      done
      echo "{\"code\":\"0\",\"message\":\"ok\",\"data\":[${vcands}${vtarget}]}"
    elif [ -n "${FAKE_VERSIONS_OK-}" ]; then
      vtarget="{\"application\":\"order-service\",\"imageTag\":\"${FAKE_IMAGE-registry/athena/order:1.4.0}\",\"releases\":3,\"failed\":1,\"firstFinishedAt\":\"2026-12-17T09:05:00Z\",\"lastFinishedAt\":\"2026-12-19T09:05:00Z\",\"lastOk\":true,\"lastRevision\":\"42\",\"earlier\":${FAKE_VERSIONS_EARLIER-0}}"
      echo "{\"code\":\"0\",\"message\":\"ok\",\"data\":[${vcands}${vtarget}]}"
    else
      vtarget="{\"application\":\"order-service\",\"imageTag\":\"${FAKE_IMAGE-registry/athena/order:1.4.0}\",\"releases\":2,\"failed\":2,\"firstFinishedAt\":\"2026-12-18T09:05:00Z\",\"lastFinishedAt\":\"2026-12-19T09:05:00Z\",\"lastOk\":false,\"lastRevision\":\"42\",\"earlier\":${FAKE_VERSIONS_EARLIER-2}}"
      echo "{\"code\":\"0\",\"message\":\"ok\",\"data\":[${vcands}${vtarget}]}"
    fi
    exit "${FAKE_VERSIONS_CURL_EXIT:-0}" ;;
  *"/release/history"*)
    # 组模式里的「还没发过的那一个」：FAKE_EMPTY_APP 指定的应用给空 data。
    case "$*" in
      *"application=${FAKE_EMPTY_APP-__none__}"*)
        echo '{"code":"0","message":"ok","data":[]}'
        exit 0 ;;
    esac
    # 回滚单的「以前退回来过」：FAKE_ROLLBACK_HISTORY=N 演「除本次外还有 N 次退到这版」。
    # 第 1 行是本次（刚发生，10 分钟内），脚本该跳掉它；N=0 就只有这一行，于是不写这行。
    # FAKE_ROLLBACK_REPEAT=N：只给 N 条历史（不含「刚发生」那条），演发布单看到的「以前被退回来过 N 次」
    if [ -n "${FAKE_ROLLBACK_REPEAT-}" ]; then
      _rr_rows=""
      _rr_i=1
      while [ "$_rr_i" -le "${FAKE_ROLLBACK_REPEAT}" ]; do
        _rr_ago=$((_rr_i * 3))
        _rr_t="$(TZ=UTC date -u -v-"${_rr_ago}"d +%Y-%m-%dT%H:%M:%SZ 2>/dev/null || TZ=UTC date -u -d "${_rr_ago} days ago" +%Y-%m-%dT%H:%M:%SZ 2>/dev/null)"
        _rr_rows="${_rr_rows}${_rr_rows:+,}{\"id\":$((800 + _rr_i)),\"application\":\"order-service\",\"kind\":\"rollback\",\"finishedAt\":\"${_rr_t}\"}"
        _rr_i=$((_rr_i + 1))
      done
      echo "{\"code\":\"0\",\"message\":\"ok\",\"data\":[${_rr_rows}]}"
      exit "${FAKE_ROLLBACK_HISTORY_CURL_EXIT:-0}"
    fi
    if [ -n "${FAKE_ROLLBACK_HISTORY-}" ]; then
      _rh_now="$(TZ=UTC date -u +%Y-%m-%dT%H:%M:%SZ)"
      _rh_rows="{\"id\":900,\"application\":\"order-service\",\"kind\":\"rollback\",\"finishedAt\":\"${_rh_now}\"}"
      _rh_i=1
      while [ "$_rh_i" -le "${FAKE_ROLLBACK_HISTORY}" ]; do
        _rh_ago=$((_rh_i * 3))
        _rh_t="$(TZ=UTC date -u -v-"${_rh_ago}"d +%Y-%m-%dT%H:%M:%SZ 2>/dev/null || TZ=UTC date -u -d "${_rh_ago} days ago" +%Y-%m-%dT%H:%M:%SZ 2>/dev/null)"
        _rh_rows="${_rh_rows},{\"id\":$((900 + _rh_i)),\"application\":\"order-service\",\"kind\":\"rollback\",\"finishedAt\":\"${_rh_t}\"}"
        _rh_i=$((_rh_i + 1))
      done
      echo "{\"code\":\"0\",\"message\":\"ok\",\"data\":[${_rh_rows}]}"
      exit "${FAKE_ROLLBACK_HISTORY_CURL_EXIT:-0}"
    fi
    # FAKE_HISTORY_EMPTY=1 演「按环境筛完一条都没有」：回滚单要写「这个环境上没有发布记录」，
    # 而不是「监控里没有」——后者会让人以为上报断了，去翻 alert-service。
    if [ -n "${FAKE_HISTORY_EMPTY-}" ]; then
      echo '{"code":"0","message":"ok","data":[]}'
      exit 0
    fi
    # FAKE_RELEASE_FINISHED=23d 演「上次发布在 23 天前」：写死日期过几天就成了别的天数
    fin="${FAKE_RELEASE_FINISHED-}"
    case "$fin" in
      *d) fin="$(TZ=UTC date -u -v-"${fin%d}"d +%Y-%m-%dT%H:%M:%SZ 2>/dev/null || TZ=UTC date -u -d "${fin%d} days ago" +%Y-%m-%dT%H:%M:%SZ 2>/dev/null)" ;;
      # Nh 演「几小时前」（--status 的「3 小时前」）：同样现算，不写死日期
      *h) fin="$(TZ=UTC date -u -v-"${fin%h}"H +%Y-%m-%dT%H:%M:%SZ 2>/dev/null || TZ=UTC date -u -d "${fin%h} hours ago" +%Y-%m-%dT%H:%M:%SZ 2>/dev/null)" ;;
    esac
    # 回滚单的「存活时长」：最近一条发布记录。默认给「5 分钟前、同镜像」以外的中性值——
    # 用 FAKE_RELEASE_FINISHED 直接给 ISO 时间，FAKE_RELEASE_IMAGE 给镜像 tag。
    # FAKE_HISTORY_GAP=1 演「中间那几次发布有记录」：42 是这次、40 失败、41 成功，
    # 只有 40/41 落在 39 → 42 之间，42 与 39 是两端不该被列进来。
    if [ -n "${FAKE_HISTORY_GAP-}" ]; then
      echo '{"code":"0","message":"ok","data":[{"id":42,"application":"order-service","kind":"release","finishedAt":"2026-12-19T12:00:00Z","ok":true,"imageTag":"registry/athena/order:1.4.0","revision":"42"},{"id":9,"application":"order-service","kind":"release","finishedAt":"2026-12-19T10:20:00Z","ok":true,"imageTag":"registry/athena/order:1.3.1","revision":"41"},{"id":8,"application":"order-service","kind":"release","finishedAt":"2026-12-19T09:05:00Z","ok":false,"imageTag":"registry/athena/order:1.3.0","revision":"40"}]}' 
    else
      _h_app="$(printf '%s' "$*" | sed -n 's/.*application=\([^&]*\).*/\1/p')"
      _h_tag="$(_maplookup "${FAKE_TAGS-}" "$_h_app")"
      [ -n "$_h_tag" ] || _h_tag="order:1.4.0"
      _h_rev="$(_maplookup "${FAKE_REVS-}" "$_h_app")"
      [ -n "$_h_rev" ] || _h_rev="42"
      echo "{\"code\":\"0\",\"message\":\"ok\",\"data\":[{\"id\":7,\"application\":\"order-service\",\"kind\":\"release\",\"finishedAt\":\"${fin}\",\"ok\":true,\"imageTag\":\"${FAKE_RELEASE_IMAGE-registry/athena/${_h_tag}}\",\"revision\":\"${_h_rev}\"}]}"
    fi
    exit "${FAKE_HISTORY_CURL_EXIT:-0}" ;;
  *"/release/stats"*)
    # releases / failed 供发布单的「近期表现」；默认 0 次 → 不写那行（老剧本不受影响）
    # 组模式里的「还没发过的那一个」：它的 stats 就该是 0 次，否则会显示成「发了 5 次」
    _st_total="${FAKE_STATS_RELEASES-0}"
    case "$*" in
      *"application=${FAKE_EMPTY_APP-__none__}"*) _st_total=0 ;;
    esac
    echo "{\"code\":\"0\",\"message\":\"ok\",\"data\":{\"releases\":${_st_total},\"failed\":${FAKE_STATS_FAILED-0},\"rollbacks\":${FAKE_STATS_ROLLBACKS-0},\"reboots\":${FAKE_STATS_REBOOTS-0},\"rollbackSamples\":${FAKE_STATS_SAMPLES-0},\"avgRollbackAfterMinutes\":${FAKE_STATS_MAX-null},\"maxRollbackAfterMinutes\":${FAKE_STATS_MAX-null}}}"
    exit "${FAKE_STATS_CURL_EXIT:-0}" ;;
  *"/release/rollback-targets"*)
    # 两个用途共用这个端点，按窗口大小分开给数：
    # days=1 是「回滚当场报跨度」（读 lastHops）；days=7 是回滚单的「核对习惯」（读 rollbacks/checked/unfilled）。
    # 回滚单的核对习惯：FAKE_TARGET_ROLLBACKS / _CHECKED / _UNFILLED / _LAST_UNFILLED 演历史；
    # FAKE_TARGET_OTHER_APP=1 演「返回里有别的服务、没有本服务」。
    case "$*" in
      *days=7*)
        # 时间用相对现在算（FAKE_TARGET_LAST_UNFILLED=2d 就是「两天前」）：写死日期过几天就成了别的天数，
        # 「上次漏填 2 天前」这条断言会跟着日子假红
        lu="${FAKE_TARGET_LAST_UNFILLED-null}"
        if [ "$lu" = "2d" ]; then
          lu="$(TZ=UTC date -u -v-2d +%Y-%m-%dT%H:%M:%SZ 2>/dev/null || TZ=UTC date -u -d '2 days ago' +%Y-%m-%dT%H:%M:%SZ 2>/dev/null)"
        fi
        # 时间是 JSON 字符串、null 是字面量：不补引号会输出 lastUnfilledAt:2026-…，客户端解析不到
        luq=null
        [ "$lu" != "null" ] && luq="\"${lu}\""
        echo "{\"code\":\"0\",\"message\":\"ok\",\"data\":[{\"application\":\"${FAKE_TARGET_APP-order-service}\",\"rollbacks\":${FAKE_TARGET_ROLLBACKS-1},\"checked\":${FAKE_TARGET_CHECKED-1},\"known\":${FAKE_TARGET_CHECKED-1},\"unknown\":0,\"unfilled\":${FAKE_TARGET_UNFILLED-0},\"hitRate\":1.0,\"maxHops\":null,\"lastHops\":null,\"lastUnknownAt\":null,\"lastUnfilledAt\":${luq}}]}"
        exit "${FAKE_TARGET_CURL_EXIT:-0}" ;;
    esac
    # 回滚当场报跨度：默认 lastHops 是 null（算不出、不提示）；
    # FAKE_TARGET_LAST_HOPS=3 演「一把退了三个版本」，FAKE_TARGET_MAX_HOPS 用来证明脚本读的是最近一次、
    # 不是窗口内最大的那次；FAKE_TARGET_CURL_EXIT=1 演「读不到」。
    echo "{\"code\":\"0\",\"message\":\"ok\",\"data\":[{\"application\":\"order-service\",\"rollbacks\":1,\"checked\":1,\"known\":1,\"unknown\":0,\"unfilled\":${FAKE_TARGET_UNFILLED-0},\"hitRate\":1.0,\"maxHops\":${FAKE_TARGET_MAX_HOPS-${FAKE_TARGET_LAST_HOPS-null}},\"lastHops\":${FAKE_TARGET_LAST_HOPS-null},\"lastUnknownAt\":null,\"lastUnfilledAt\":null}]}"
    exit "${FAKE_TARGET_CURL_EXIT:-0}" ;;
  *"/release/retention?application="*)
    # 记录攒多了的提醒：默认 0 行 → 什么都不说（前 29 种剧本不受影响）。
    # FAKE_RETENTION_TOTAL / _OLDER / _WOULD 演库存；FAKE_RETENTION_CURL_EXIT=1 演「读不到」。
    echo "{\"code\":\"0\",\"message\":\"ok\",\"data\":{\"olderThanDays\":90,\"total\":${FAKE_RETENTION_TOTAL-0},\"older\":${FAKE_RETENTION_OLDER-0},\"wouldDelete\":${FAKE_RETENTION_WOULD-0},\"pinned\":0,\"oldestFinishedAt\":null,\"newestFinishedAt\":null,\"applications\":[]}}"
    exit "${FAKE_RETENTION_CURL_EXIT:-0}" ;;
  *"/release/batch?"*)
    # 批次：默认「这一批两个服务都发完了」。FAKE_BATCH_MODE=partial 演缺一个（stock 没发），
    # =failed 演两个都发了但有一个没过；FAKE_BATCH_MODE=thin 演老服务端（回执没带清单）；
    # =retry 演 order 同批发过两次（attempts=2）、stock 一次；=retrypartial 演「stock 还没发 + order 发过两次」；
    # FAKE_BATCH_CURL_EXIT=1 演「读不到」。
    case "${FAKE_BATCH_MODE-full}" in
      partial)
        echo '{"code":"0","message":"ok","data":{"batchNo":"CHG-20261222-01","expected":2,"reported":1,"failed":0,"missing":["stock-service"],"applications":[]}}' ;;
      failed)
        echo '{"code":"0","message":"ok","data":{"batchNo":"CHG-20261222-01","expected":2,"reported":2,"failed":1,"missing":[],"applications":[]}}' ;;
      thin)
        echo '{"code":"0","message":"ok","data":{"batchNo":"CHG-20261222-01","expected":null,"reported":1,"failed":0,"missing":null,"applications":[]}}' ;;
      retry)
        echo '{"code":"0","message":"ok","data":{"batchNo":"CHG-20261222-01","expected":2,"reported":2,"failed":0,"missing":[],"applications":[{"application":"order-service","state":"ok","attempts":2,"image":"registry/athena/order:1.4.0","revision":"42","finishedAt":"2026-12-22T10:12:03Z","operator":"zhang.san"},{"application":"stock-service","state":"ok","attempts":1,"image":"registry/athena/stock:1.4.0","revision":"7","finishedAt":"2026-12-22T10:20:41Z","operator":"zhang.san"}]}}' ;;
      retrypartial)
        echo '{"code":"0","message":"ok","data":{"batchNo":"CHG-20261222-01","expected":2,"reported":1,"failed":0,"missing":["stock-service"],"applications":[{"application":"order-service","state":"ok","attempts":2,"image":"registry/athena/order:1.4.0","revision":"42","finishedAt":"2026-12-22T10:12:03Z","operator":"zhang.san"}]}}' ;;
      *)
        echo '{"code":"0","message":"ok","data":{"batchNo":"CHG-20261222-01","expected":2,"reported":2,"failed":0,"missing":[],"applications":[]}}' ;;
    esac
    exit "${FAKE_BATCH_CURL_EXIT:-0}" ;;
  *"/release/schema"*)
    # 结构体检：默认索引在位（前 46 种剧本不受影响）。FAKE_SCHEMA_STATE=MISSING 演「脚本改了没人跑 ALTER」，
    # FAKE_SCHEMA_STATE=UNKNOWN 演「表还没建、查不动」；FAKE_SCHEMA_CURL_EXIT=1 演「读不到」。
    case "${FAKE_SCHEMA_STATE-OK}" in
      OK)
        echo '{"code":"0","message":"ok","data":{"state":"OK","index":"idx_release_image","columns":["image_tag","kind"]}}' ;;
      MISSING)
        echo '{"code":"0","message":"ok","data":{"state":"MISSING","index":"idx_release_image","columns":[],"alter":"ALTER TABLE release_record ADD KEY idx_release_image (image_tag, kind);"}}' ;;
      *)
        echo '{"code":"0","message":"ok","data":{"state":"UNKNOWN","index":"idx_release_image","columns":[],"note":"release_record 表不存在"}}' ;;
    esac
    exit "${FAKE_SCHEMA_CURL_EXIT:-0}" ;;
esac
# 真实 alert-service 的回执带自增主键（data.id 是第一个字段）；
# FAKE_REPORT_ID="" 用来演「驱动不给主键」，此时不该硬拼 record?id=。
if [ -n "${FAKE_REPORT_ID-42}" ]; then
  echo "{\"code\":\"0\",\"message\":\"ok\",\"data\":{\"id\":${FAKE_REPORT_ID-42}}}"
else
  echo '{"code":"0","message":"ok","data":{}}'
fi
exit "${FAKE_CURL_EXIT:-0}"
FAKE
  chmod +x "$fakes"/*

  PASS=0
  FAIL=0

  echo "== 自检 1/35：全绿（start → restart → status → smoke → upload → stop）"
  log_a="$tmp/a.log"
  : > "$log_a"
  code=0
  KUBECTL="$fakes/kubectl" SILENCE_CMD="$fakes/silence.sh" SMOKE_CMD="$fakes/smoke.sh" \
    CURL="$fakes/curl" FAKE_LOG="$log_a" \
    "$0" --application order-service --for 30m --order http://127.0.0.1:1 \
    --report-dir "$rdir" --alert-url http://127.0.0.1:18085 --ticket "$tmp/ticket-a.md" \
    >"$tmp/a.out" 2>&1 || code=$?
  assert_eq "全绿退出码" "$code" "0"
  assert_eq "连续发布不写版本跨度（没有噪音）" "$(grep -c '版本跨度' "$tmp/ticket-a.md")" "0"
  assert_eq "连续发布只查一次 history（近期表现补上次发布）" \
    "$(grep -c '/release/history' "$log_a")" "1"
  assert_contains "查的是最近一条发布（limit=1，不是版本跨度那次的 20）" "$log_a" \
    "/release/history?application=order-service&kind=release&limit=1"
  assert_eq "发布单不查退回去的版本" "$(grep -c '/release/versions' "$log_a")" "0"
  assert_eq "发布单不写退回去的版本" "$(grep -c '退回去的版本' "$tmp/ticket-a.md")" "0"
  assert_eq "发布单不写还能再退" "$(grep -c '还能再退' "$tmp/ticket-a.md")" "0"
  assert_eq "发布单不写候选版本" "$(grep -c '候选版本' "$tmp/ticket-a.md")" "0"
  assert_eq "发布单不写处置建议" "$(grep -c '处置建议' "$tmp/ticket-a.md")" "0"
  assert_contains "空着就明说" "$tmp/a.out" "没有别的发布在滚"
  assert_contains "建了静默" "$log_a" "silence start order-service --for 30m"
  assert_contains "滚动重启" "$log_a" "rollout restart deployment/athena-order"
  assert_contains "等了 rollout status" "$log_a" "rollout status deployment/athena-order"
  assert_contains "跑了冒烟" "$log_a" "smoke --order http://127.0.0.1:1"
  assert_contains "冒烟带 --report" "$log_a" "--report $rdir/release-order-service-"
  assert_contains "撤了静默" "$log_a" "silence stop order-service"
  assert_contains "报告 POST 到 alert-service" "$log_a" \
    "curl -sS --max-time 5 -X POST http://127.0.0.1:18085/release/report?application=order-service"
  assert_contains "上传用的是刚写的报告文件" "$log_a" "--data-binary @$rdir/release-order-service-"
  assert_contains "上传结果有回执" "$tmp/a.out" \
    "[ok] 报告已进监控（id=42）：http://127.0.0.1:18085/release/record?id=42"
  assert_contains "刚发的那份能点开" "$tmp/a.out" "   报告原文：http://127.0.0.1:18085/release/record?id=42"
  if grep -q "近 7 天有" "$tmp/a.out"; then
    echo "   [FAIL] 没有回滚样本（max=null）时不该提醒：空值被当 0 会让每次发版都多一段废话"
    FAIL=$((FAIL + 1))
  else
    echo "   [ok] 没有回滚样本时不提醒（null 不是「0 分钟就撤」）"; PASS=$((PASS + 1))
  fi
  if [ -s "$tmp/ticket-a.md" ]; then
    echo "   [ok] 成功剧本写了发布单"; PASS=$((PASS + 1))
  else
    echo "   [FAIL] 成功剧本没写发布单"; FAIL=$((FAIL + 1))
  fi
  assert_contains "发布单结论是成功" "$tmp/ticket-a.md" "结论：成功"
  assert_contains "发布单带冒烟报告路径" "$tmp/ticket-a.md" "$rdir/release-order-service-"
  assert_contains "发布单带线上原文地址" "$tmp/ticket-a.md" \
    "线上 http://127.0.0.1:18085/release/record?id=42"
  assert_contains "发布单记了步骤耗时" "$tmp/ticket-a.md" "| 4/6 冒烟 |"
  assert_contains "上传地址带 ticketPath（发布单路径进监控）" "$log_a" "ticketPath="
  assert_contains "读了 deployment 的镜像" "$log_a" "get deployment/athena-order -o jsonpath="
  assert_contains "上传地址带 image" "$log_a" "&image="
  assert_contains "上传地址带 revision" "$log_a" "&revision=42"
  assert_contains "发布单里有版本行" "$tmp/ticket-a.md" \
    "- 版本：registry/athena/order:1.4.0（revision 42）"
  assert_contains "发布单说了版本变化" "$tmp/ticket-a.md" \
    "- 版本变化：镜像已切换：registry/athena/order:1.3.9 → registry/athena/order:1.4.0"
  if grep -q "若回滚" "$tmp/ticket-a.md"; then
    echo "   [FAIL] 发布成功却写了「若回滚」"; FAIL=$((FAIL + 1))
  else
    echo "   [ok] 发布成功不写「若回滚」"; PASS=$((PASS + 1))
  fi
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

  echo "== 自检 2/35：冒烟失败（必须保留静默 + 给回滚命令）"
  log_b="$tmp/b.log"
  : > "$log_b"
  code=0
  KUBECTL="$fakes/kubectl" SILENCE_CMD="$fakes/silence.sh" SMOKE_CMD="$fakes/smoke.sh" \
    CURL="$fakes/curl" FAKE_LOG="$log_b" FAKE_SMOKE_EXIT=1 \
    "$0" --application order-service --order http://127.0.0.1:1 \
    --report-dir "$rdir" --alert-url http://127.0.0.1:18085 --ticket "$tmp/ticket-b.md" \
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
  assert_contains "失败剧本的发布单结论是失败" "$tmp/ticket-b.md" "结论：冒烟没过"
  assert_contains "失败时打印原文地址" "$tmp/b.out" \
    "报告原文：http://127.0.0.1:18085/release/record?id=42"
  assert_contains "失败剧本的发布单也记线上地址" "$tmp/ticket-b.md" \
    "报告原文：http://127.0.0.1:18085/release/record?id=42"
  assert_contains "失败时当场说清真要回滚会退到哪" "$tmp/b.out" \
    "若回滚：order:1.3.1（它上次是成功的）"
  assert_contains "落点也进发布单（不只在屏幕上飘过去）" "$tmp/ticket-b.md" \
    "- 若回滚：order:1.3.1（它上次是成功的）"

  echo "== 自检 3/35：--dry-run（一个外部命令都不许执行）"
  log_c="$tmp/c.log"
  : > "$log_c"
  code=0
  KUBECTL="$fakes/kubectl" SILENCE_CMD="$fakes/silence.sh" SMOKE_CMD="$fakes/smoke.sh" \
    CURL="$fakes/curl" FAKE_LOG="$log_c" \
    "$0" --application order-service --order http://127.0.0.1:1 --dry-run \
    --report-dir "$rdir" --alert-url http://127.0.0.1:18085 --ticket "$tmp/ticket-c.md" \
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
  assert_contains "dry-run 打印取版本的 kubectl" "$tmp/c.out" \
    "[dry-run] $fakes/kubectl -n athena get deployment/athena-order -o jsonpath='{.spec.template.spec.containers[0].image}'"
  if [ -e "$tmp/ticket-c.md" ]; then
    echo "   [FAIL] dry-run 却写了发布单"; FAIL=$((FAIL + 1))
  else
    echo "   [ok] dry-run 不写发布单"; PASS=$((PASS + 1))
  fi

  echo "== 自检 4/35：--rollback（undo → status → 自查 → stop → 上报回滚记录，顺手写回滚单）"
  log_d="$tmp/d.log"
  : > "$log_d"
  code=0
  KUBECTL="$fakes/kubectl" SILENCE_CMD="$fakes/silence.sh" SMOKE_CMD="$fakes/smoke.sh" \
    CURL="$fakes/curl" FAKE_LOG="$log_d" FAKE_TARGET_LAST_HOPS=1 \
    FAKE_REVISION_BEFORE=39 \
    "$0" --application order-service --rollback --ticket "$tmp/ticket-d.md" \
    --order http://127.0.0.1:1 --prometheus http://127.0.0.1:19090 \
    --rolled-back-to 41 --alert-url http://127.0.0.1:18085 --report-dir "$rdir" \
    >"$tmp/d.out" 2>&1 || code=$?
  assert_eq "回滚退出码" "$code" "0"
  assert_contains "回滚先 rollout undo" "$log_d" "rollout undo deployment/athena-order"
  assert_contains "回滚后等 rollout status" "$log_d" "rollout status deployment/athena-order"
  assert_eq "回滚不新建静默" "$(grep -c 'silence start' "$log_d")" "0"
  assert_contains "回滚后跑了自查（带 --rollback-check）" "$log_d" \
    "smoke --rollback-check --order http://127.0.0.1:1 --prometheus http://127.0.0.1:19090"
  assert_contains "回滚完撤静默" "$log_d" "silence stop order-service"
  assert_contains "回滚单结论=回滚完成" "$tmp/ticket-d.md" "结论：回滚完成"
  assert_contains "回滚单记了自查结果" "$tmp/ticket-d.md" "回滚后自查：通过"
  assert_contains "回滚单也带版本行" "$tmp/ticket-d.md" "- 版本：registry/athena/order:1.4.0"
  assert_contains "回滚上报也带 image / revision" "$log_d" "&image="
  assert_contains "回滚上报带 revision" "$log_d" "&revision=42"
  assert_contains "回滚记录 POST 到 /release/rollback" "$log_d" \
    "/release/rollback?application=order-service"
  assert_contains "回滚记录带上目标版本" "$log_d" "rolledBackTo=41"
  assert_contains "回滚记录带上回滚单路径" "$log_d" "ticketPath="
  assert_eq "回滚不传冒烟报告" "$(grep -c '/release/report' "$log_d")" "0"
  assert_contains "回滚单记了上传回执" "$tmp/ticket-d.md" "已进监控"
  assert_contains "回滚当场报跨度（退了 1 版就不吓人）" "$tmp/d.out" "这次退了 1 个版本"
  assert_contains "回滚单记了跨度（事后翻单子知道退了几版）" "$tmp/ticket-d.md" "- 回滚跨度：1 个版本"
  assert_eq "回滚单不写「版本跨度」（undo 自己也会推 revision）" \
    "$(grep -c '版本跨度' "$tmp/ticket-d.md")" "0"
  assert_contains "回滚单写了退回去的版本上次成没成" "$tmp/ticket-d.md" \
    "- 退回去的版本：order:1.4.0 上次发布失败（发过 2 次，2 次失败）"
  assert_contains "按回滚后的镜像去查台账" "$log_d" \
    "/release/versions?application=order-service&days=30"
  assert_contains "回滚单写了还能再退几个版本" "$tmp/ticket-d.md" "- 还能再退：2 个版本"
  assert_contains "回滚单把候选版本列出来（从近到远，标上次成没成）" "$tmp/ticket-d.md" \
    "- 候选版本：order:1.3.1（上次成功）｜order:1.3.0（上次失败）"
  assert_contains "失败 + 有好的候选：直接指到哪个版本" "$tmp/ticket-d.md" \
    "- 处置建议：再退一次到 order:1.3.1（它上次是成功的）"

  # 退回去的这版上次是成功的：也要说清「以前失败过 1 次」，别让人以为这版一直很稳
  log_d2="$tmp/d2.log"
  : > "$log_d2"
  code=0
  KUBECTL="$fakes/kubectl" SILENCE_CMD="$fakes/silence.sh" SMOKE_CMD="$fakes/smoke.sh" \
    CURL="$fakes/curl" FAKE_LOG="$log_d2" FAKE_VERSIONS_OK=1 \
    "$0" --application order-service --rollback --for 30m \
    --report-dir "$rdir" --alert-url http://127.0.0.1:18085 --rolled-back-to 41 \
    --ticket "$tmp/ticket-d2.md" >"$tmp/d2.out" 2>&1 || code=$?
  assert_eq "上次成功的版本也退出 0" "$code" "0"
  assert_contains "成功的版本连次数一起写" "$tmp/ticket-d2.md" \
    "- 退回去的版本：order:1.4.0 上次发布成功（发过 3 次，1 次失败）"
  assert_contains "最早的那版说清再退会失败" "$tmp/ticket-d2.md" \
    "- 还能再退：0 个（这一版已经是最早的，再退 undo 会失败）"
  assert_eq "最早那版不列候选（没有更早的了）" "$(grep -c '候选版本' "$tmp/ticket-d2.md")" "0"
  assert_contains "上次成功：建议先查根因、别乱退" "$tmp/ticket-d2.md" \
    "- 处置建议：这一版上次是成功的：先看日志找根因，不用再退"

  # 这版从没发过（比如别人手动滚上去又撤回来）：写「查不到」，不编一个结论
  log_d3="$tmp/d3.log"
  : > "$log_d3"
  code=0
  KUBECTL="$fakes/kubectl" SILENCE_CMD="$fakes/silence.sh" SMOKE_CMD="$fakes/smoke.sh" \
    CURL="$fakes/curl" FAKE_LOG="$log_d3" FAKE_VERSIONS_EMPTY=1 \
    "$0" --application order-service --rollback --for 30m \
    --report-dir "$rdir" --alert-url http://127.0.0.1:18085 --rolled-back-to 41 \
    --ticket "$tmp/ticket-d3.md" >"$tmp/d3.out" 2>&1 || code=$?
  assert_eq "查不到也不影响回滚" "$code" "0"
  assert_contains "没发过的镜像就写查不到" "$tmp/ticket-d3.md" \
    "- 退回去的版本：查不到（监控里没有这个镜像的发布记录）"
  assert_eq "查不到这版时不写还能再退（算不出不能当 0）" \
    "$(grep -c '还能再退' "$tmp/ticket-d3.md")" "0"
  assert_eq "查不到这版时也不列候选" "$(grep -c '候选版本' "$tmp/ticket-d3.md")" "0"
  assert_contains "没记录就别继续退" "$tmp/ticket-d3.md" \
    "- 处置建议：监控里没有这版的发布记录：先确认这个镜像是不是正常发的，别在没记录时继续退"

  # 台账里更早的版本比 k8s 留的 ReplicaSet 还多：得说清这是台账口径，别读成「能连退 12 次」
  log_d4="$tmp/d4.log"
  : > "$log_d4"
  code=0
  KUBECTL="$fakes/kubectl" SILENCE_CMD="$fakes/silence.sh" SMOKE_CMD="$fakes/smoke.sh" \
    CURL="$fakes/curl" FAKE_LOG="$log_d4" FAKE_VERSIONS_OK=1 FAKE_VERSIONS_EARLIER=12 \
    "$0" --application order-service --rollback --for 30m \
    --report-dir "$rdir" --alert-url http://127.0.0.1:18085 --rolled-back-to 41 \
    --ticket "$tmp/ticket-d4.md" >"$tmp/d4.out" 2>&1 || code=$?
  assert_eq "退得再多也不影响回滚" "$code" "0"
  assert_contains "超过 k8s 保留数就补一句提示" "$tmp/ticket-d4.md" \
    "- 还能再退：12 个版本（超过 k8s 默认只留 10 个 ReplicaSet，更早的退不回去）"
  assert_contains "窗口外的那几个要说清 12 和 2 的差" "$tmp/ticket-d4.md" \
    "- 候选版本：order:1.3.1（上次成功）｜order:1.3.0（上次失败）（另有 10 个在 30 天窗口外）"

  # 候选多到要截断：只列 5 个，其余报数——单子是给人扫的，不是台账的副本
  log_d5="$tmp/d5.log"
  : > "$log_d5"
  code=0
  KUBECTL="$fakes/kubectl" SILENCE_CMD="$fakes/silence.sh" SMOKE_CMD="$fakes/smoke.sh" \
    CURL="$fakes/curl" FAKE_LOG="$log_d5" FAKE_VERSIONS_MANY=1 \
    "$0" --application order-service --rollback --for 30m \
    --report-dir "$rdir" --alert-url http://127.0.0.1:18085 --rolled-back-to 41 \
    --ticket "$tmp/ticket-d5.md" >"$tmp/d5.out" 2>&1 || code=$?
  assert_eq "候选再多也不影响回滚" "$code" "0"
  assert_contains "候选最多列 5 个、其余报数" "$tmp/ticket-d5.md" \
    "- 候选版本：order:1.3.6（上次成功）｜order:1.3.5（上次成功）｜order:1.3.4（上次成功）｜order:1.3.3（上次成功）｜order:1.3.2（上次成功）…还有 2 个"

  # 退到的那版坏了、前面也没得退：只有前滚或人工
  log_d6="$tmp/d6.log"
  : > "$log_d6"
  code=0
  KUBECTL="$fakes/kubectl" SILENCE_CMD="$fakes/silence.sh" SMOKE_CMD="$fakes/smoke.sh" \
    CURL="$fakes/curl" FAKE_LOG="$log_d6" FAKE_VERSIONS_EARLIER=0 \
    "$0" --application order-service --rollback --for 30m \
    --report-dir "$rdir" --alert-url http://127.0.0.1:18085 --rolled-back-to 41 \
    --ticket "$tmp/ticket-d6.md" >"$tmp/d6.out" 2>&1 || code=$?
  assert_contains "无路可退：说清只剩前滚或人工" "$tmp/ticket-d6.md" \
    "- 处置建议：没有更早的版本可退了：前滚发修复版，或人工介入"

  # 能退的那几个上次也失败：照样指过去，但先把风险说出来
  log_d7="$tmp/d7.log"
  : > "$log_d7"
  code=0
  KUBECTL="$fakes/kubectl" SILENCE_CMD="$fakes/silence.sh" SMOKE_CMD="$fakes/smoke.sh" \
    CURL="$fakes/curl" FAKE_LOG="$log_d7" FAKE_VERSIONS_CAND_FAIL=1 \
    "$0" --application order-service --rollback --for 30m \
    --report-dir "$rdir" --alert-url http://127.0.0.1:18085 --rolled-back-to 41 \
    --ticket "$tmp/ticket-d7.md" >"$tmp/d7.out" 2>&1 || code=$?
  assert_contains "候选也坏：指过去但先提醒确认" "$tmp/ticket-d7.md" \
    "- 处置建议：再退一次到 order:1.3.1，但它上次也失败过——退之前先确认是不是同一个问题"

  # 目标在、更早的都在窗口外：别拿「还能再退 5 个」当有 5 个能直接退
  log_d8="$tmp/d8.log"
  : > "$log_d8"
  code=0
  KUBECTL="$fakes/kubectl" SILENCE_CMD="$fakes/silence.sh" SMOKE_CMD="$fakes/smoke.sh" \
    CURL="$fakes/curl" FAKE_LOG="$log_d8" FAKE_VERSIONS_SOLO=1 FAKE_VERSIONS_EARLIER=5 \
    "$0" --application order-service --rollback --for 30m \
    --report-dir "$rdir" --alert-url http://127.0.0.1:18085 --rolled-back-to 41 \
    --ticket "$tmp/ticket-d8.md" >"$tmp/d8.out" 2>&1 || code=$?
  assert_contains "窗口里查不到候选：指去翻台账" "$tmp/ticket-d8.md" \
    "- 处置建议：窗口里查不到更早的版本：去 /release/versions 或 history 确认上一版，再 --rolled-back-to"
  local l_undo l_status l_check l_stop l_curl2
  l_undo="$(grep -n "rollout undo" "$log_d" | head -1 | cut -d: -f1)"
  l_status="$(grep -n "rollout status" "$log_d" | head -1 | cut -d: -f1)"
  l_check="$(grep -n "^smoke --rollback-check" "$log_d" | head -1 | cut -d: -f1)"
  l_stop="$(grep -n "silence stop" "$log_d" | head -1 | cut -d: -f1)"
  # 上报回滚记录那次 POST；不能取「第一条 curl」——查存活时长（/release/history）在撤静默之前
  l_curl2="$(grep -n "^curl .*-X POST .*/release/rollback" "$log_d" | head -1 | cut -d: -f1)"
  local l_hist
  l_hist="$(grep -n "^curl .*/release/history" "$log_d" | head -1 | cut -d: -f1)"
  if [ -n "$l_hist" ] && [ -n "$l_check" ] && [ "$l_hist" -lt "$l_check" ]; then
    echo "   [ok] 存活时长在自查之前查（人在等自查时就能看到结论）"; PASS=$((PASS + 1))
  else
    echo "   [FAIL] 存活时长没排在自查之前（hist=${l_hist} check=${l_check}）"; FAIL=$((FAIL + 1))
  fi
  if [ -n "$l_undo" ] && [ -n "$l_status" ] && [ -n "$l_check" ] && [ -n "$l_stop" ] && [ -n "$l_curl2" ] \
    && [ "$l_undo" -lt "$l_status" ] && [ "$l_status" -lt "$l_check" ] \
    && [ "$l_check" -lt "$l_stop" ] && [ "$l_stop" -lt "$l_curl2" ]; then
    echo "   [ok] 回滚顺序正确（undo→status→自查→撤静默→上报）"; PASS=$((PASS + 1))
  else
    echo "   [FAIL] 回滚顺序不对（undo=$l_undo status=$l_status check=$l_check stop=${l_stop} curl=${l_curl2}）"; FAIL=$((FAIL + 1))
  fi

  echo "== 自检 5/35：--rollback 自查失败（仍撤静默、退出 1、单子写自查未通过）"
  log_f="$tmp/f.log"
  : > "$log_f"
  code=0
  KUBECTL="$fakes/kubectl" SILENCE_CMD="$fakes/silence.sh" SMOKE_CMD="$fakes/smoke.sh" \
    CURL="$fakes/curl" FAKE_LOG="$log_f" FAKE_SMOKE_EXIT=1 \
    "$0" --application order-service --rollback --ticket "$tmp/ticket-f.md" \
    --order http://127.0.0.1:1 --alert-url http://127.0.0.1:18085 --report-dir "$rdir" \
    >"$tmp/f.out" 2>&1 || code=$?
  assert_eq "自查失败退出码" "$code" "1"
  assert_contains "自查失败仍撤静默（让告警继续响）" "$log_f" "silence stop order-service"
  assert_contains "回滚单结论=自查未通过" "$tmp/ticket-f.md" "结论：回滚完成但自查未通过"
  assert_contains "回滚单给了重跑自查的命令" "$tmp/ticket-f.md" "--rollback-check --order http://127.0.0.1:1"

  echo "== 自检 6/35：--rollback 失败（undo 失败 → 保留静默、退出 1）"
  log_e="$tmp/e.log"
  : > "$log_e"
  code=0
  KUBECTL="$fakes/kubectl" SILENCE_CMD="$fakes/silence.sh" FAKE_LOG="$log_e" \
    FAKE_KUBECTL_FAIL_MATCH="rollout undo" \
    "$0" --application order-service --rollback --ticket "$tmp/ticket-e.md" \
    >"$tmp/e.out" 2>&1 || code=$?
  assert_eq "回滚失败退出码" "$code" "1"
  assert_eq "回滚失败不撤静默" "$(grep -c 'silence stop' "$log_e")" "0"
  assert_eq "回滚失败不跑自查" "$(grep -c 'rollback-check' "$log_e")" "0"
  assert_contains "回滚单结论=回滚失败" "$tmp/ticket-e.md" "结论：回滚失败"

  echo "== 自检 7/35：撤完自己的静默但还挂着手工的（必须提示、不许替人撤、不许判失败）"
  log_f="$tmp/f.log"
  : > "$log_f"
  code=0
  KUBECTL="$fakes/kubectl" SILENCE_CMD="$fakes/silence.sh" SMOKE_CMD="$fakes/smoke.sh" \
    CURL="$fakes/curl" FAKE_LOG="$log_f" FAKE_SILENCE_LEFTOVER=1 \
    "$0" --application order-service --order http://127.0.0.1:1 \
    --report-dir "$rdir" --alert-url http://127.0.0.1:18085 --ticket "$tmp/ticket-f.md" \
    >"$tmp/f.out" 2>&1 || code=$?
  assert_eq "有手工残留也算发布成功" "$code" "0"
  assert_contains "撤完自己的会再查一次" "$log_f" "silence status order-service"
  assert_contains "提示还有静默挂着" "$tmp/f.out" "还有生效中的静默"
  assert_contains "给出查看命令" "$tmp/f.out" "silence.sh status order-service"
  assert_eq "绝不替人撤手工静默" "$(grep -c 'silence stop --id' "$log_f")" "0"
  assert_contains "发布单结论仍是成功" "$tmp/ticket-f.md" "结论：成功"

  echo "== 自检 8/35：发布时已经有滚动在跑（必须拒绝，且连静默都不建）"
  log_g="$tmp/g.log"
  : > "$log_g"
  code=0
  KUBECTL="$fakes/kubectl" SILENCE_CMD="$fakes/silence.sh" SMOKE_CMD="$fakes/smoke.sh" \
    CURL="$fakes/curl" FAKE_LOG="$log_g" FAKE_ROLLOUT_STATE="2 1 1 2 2" \
    "$0" --application order-service --order http://127.0.0.1:1 \
    --report-dir "$rdir" --ticket "$tmp/ticket-g.md" \
    >"$tmp/g.out" 2>&1 || code=$?
  assert_eq "在滚时发布退出 1" "$code" "1"
  assert_eq "在滚时一条静默都不建" "$(grep -c 'silence start' "$log_g")" "0"
  assert_eq "在滚时不碰工作负载" "$(grep -c 'rollout restart' "$log_g")" "0"
  assert_contains "说清为什么拒绝" "$tmp/g.out" "已经有一次滚动在跑"
  assert_contains "给看进度的命令" "$tmp/g.out" "rollout status deployment/athena-order"
  assert_contains "发布单结论=拒绝发布" "$tmp/ticket-g.md" "结论：拒绝发布：已有滚动在跑"

  echo "== 自检 9/35：--force 放行在滚的 deployment；回滚同样拦（两种都验）"
  log_h="$tmp/h.log"
  : > "$log_h"
  code=0
  KUBECTL="$fakes/kubectl" SILENCE_CMD="$fakes/silence.sh" SMOKE_CMD="$fakes/smoke.sh" \
    CURL="$fakes/curl" FAKE_LOG="$log_h" FAKE_ROLLOUT_STATE="2 1 1 2 2" \
    "$0" --application order-service --order http://127.0.0.1:1 --force \
    --report-dir "$rdir" --alert-url http://127.0.0.1:18085 --ticket "$tmp/ticket-h.md" \
    >"$tmp/h.out" 2>&1 || code=$?
  assert_eq "--force 时发布照常成功" "$code" "0"
  assert_contains "--force 说明了跳过检查" "$tmp/h.out" "[force] 按 --force 跳过"
  assert_eq "--force 时才建静默" "$(grep -c 'silence start' "$log_h")" "1"

  log_i="$tmp/i.log"
  : > "$log_i"
  code=0
  KUBECTL="$fakes/kubectl" SILENCE_CMD="$fakes/silence.sh" CURL="$fakes/curl" \
    FAKE_LOG="$log_i" FAKE_ROLLOUT_STATE="2 1 1 2 2" \
    "$0" --application order-service --rollback --ticket "$tmp/ticket-i.md" \
    >"$tmp/i.out" 2>&1 || code=$?
  assert_eq "在滚时回滚退出 1" "$code" "1"
  assert_eq "在滚时不做 rollout undo" "$(grep -c 'rollout undo' "$log_i")" "0"
  assert_contains "回滚单结论=拒绝回滚" "$tmp/ticket-i.md" "结论：拒绝回滚：已有滚动在跑"
  grep -q "已经有一次滚动在跑" "$tmp/i.out" \
    && { echo "   [ok] 回滚也说了同样的理由"; PASS=$((PASS + 1)); } \
    || { echo "   [FAIL] 回滚没说清为什么拒绝"; FAIL=$((FAIL + 1)); }

  echo "== 自检 10/35：读不到镜像 / revision 也不许阻断发布（存档项不是门禁）"
  log_j="$tmp/j.log"
  : > "$log_j"
  code=0
  KUBECTL="$fakes/kubectl" SILENCE_CMD="$fakes/silence.sh" SMOKE_CMD="$fakes/smoke.sh" \
    CURL="$fakes/curl" FAKE_LOG="$log_j" FAKE_IMAGE="" FAKE_REVISION="" \
    "$0" --application order-service --order http://127.0.0.1:1 --for 30m \
    --report-dir "$rdir" --alert-url http://127.0.0.1:18085 --ticket "$tmp/ticket-j.md" \
    >"$tmp/j.out" 2>&1 || code=$?
  assert_eq "读不到版本发布照样成功" "$code" "0"
  assert_contains "读不到就明说" "$tmp/j.out" "[warn] 读不到 athena/athena-order 的镜像与 revision"
  assert_contains "发布单写未知不编" "$tmp/ticket-j.md" "- 版本：未知（没读到 deployment 的镜像与 revision）"
  assert_eq "空值不拼 image" "$(grep -c '&image=' "$log_j")" "0"
  assert_eq "空值不拼 revision" "$(grep -c '&revision=' "$log_j")" "0"
  assert_contains "报告照样上报" "$log_j" "POST http://127.0.0.1:18085/release/report?application=order-service"
  assert_contains "读不到也不编版本变化" "$tmp/ticket-j.md" "- 版本变化：之后读不到版本，无法比较"

  echo "== 自检 11/35：发布前读到 version 也能比（写清换成哪一版）"
  log_k="$tmp/k.log"
  : > "$log_k"
  code=0
  KUBECTL="$fakes/kubectl" SILENCE_CMD="$fakes/silence.sh" SMOKE_CMD="$fakes/smoke.sh" \
    CURL="$fakes/curl" FAKE_LOG="$log_k" \
    FAKE_IMAGE_BEFORE="registry/athena/order:1.2.0" FAKE_REVISION_BEFORE="39" FAKE_HISTORY_GAP=1 \
    "$0" --application order-service --order http://127.0.0.1:1 --for 30m \
    --report-dir "$rdir" --alert-url http://127.0.0.1:18085 --ticket "$tmp/ticket-k.md" \
    >"$tmp/k.out" 2>&1 || code=$?
  assert_eq "换了镜像照样发布成功" "$code" "0"
  assert_contains "单子写清从哪一版到哪一版" "$tmp/ticket-k.md" \
    "- 版本变化：镜像已切换：registry/athena/order:1.2.0 → registry/athena/order:1.4.0（revision 39 → 42）"
  assert_eq "滚动前问过镜像" "$(grep -c 'containers\[0\].image' "$log_k")" "2"
  assert_contains "跳版上线要说清中间隔了几次" "$tmp/ticket-k.md" \
    "- 版本跨度：中间隔了 2 次发布（revision 39 → 42）"
  assert_contains "中间那几次也列在单子上" "$tmp/ticket-k.md" \
    "- 中间的发布：41 成功（order:1.3.1）｜40 失败（order:1.3.0）"
  assert_contains "查的是这个服务、这个环境的发布记录" "$log_k" \
    "/release/history?application=order-service&kind=release&limit=20&environment=athena-prod"

  # 中间那几次没走这套脚本：单子要说明「查不到」，不能空着让人以为没发过
  # 用独立日志：镜像/revision 的「第一次问给 before」标记记在 $FAKE_LOG.seen-* 上，共用会被上次残留带跑
  log_k2="$tmp/k2.log"
  : > "$log_k2"
  code=0
  KUBECTL="$fakes/kubectl" SILENCE_CMD="$fakes/silence.sh" SMOKE_CMD="$fakes/smoke.sh" \
    CURL="$fakes/curl" FAKE_LOG="$log_k2" \
    FAKE_IMAGE_BEFORE="registry/athena/order:1.2.0" FAKE_REVISION_BEFORE="39" \
    "$0" --application order-service --order http://127.0.0.1:1 --for 30m \
    --report-dir "$rdir" --alert-url http://127.0.0.1:18085 --ticket "$tmp/ticket-k2.md" \
    >"$tmp/k2.out" 2>&1 || code=$?
  assert_eq "查不到中间记录也不影响发布" "$code" "0"
  assert_contains "中间记录查不到就明说" "$tmp/ticket-k2.md" \
    "- 中间的发布：查不到（监控里没有 revision 40~41 的记录）"

  echo "== 自检 12/35：同一镜像重启（image 没变、revision 变了）也要在单子里说清"
  log_l="$tmp/l.log"
  : > "$log_l"
  code=0
  KUBECTL="$fakes/kubectl" SILENCE_CMD="$fakes/silence.sh" SMOKE_CMD="$fakes/smoke.sh" \
    CURL="$fakes/curl" FAKE_LOG="$log_l" \
    FAKE_IMAGE_BEFORE="registry/athena/order:1.4.0" FAKE_REVISION_BEFORE="41" \
    "$0" --application order-service --order http://127.0.0.1:1 --for 30m \
    --report-dir "$rdir" --alert-url http://127.0.0.1:18085 --ticket "$tmp/ticket-l.md" \
    >"$tmp/l.out" 2>&1 || code=$?
  assert_eq "同一镜像重启也退出 0" "$code" "0"
  assert_contains "单子说同一镜像重启" "$tmp/ticket-l.md" \
    "- 版本变化：同一镜像重启（image 未变，revision 41 → 42）"
  grep -q "镜像没变，这次只是重启了 Pod" "$tmp/l.out" \
    && { echo "   [ok] 提示了「只是重启」"; PASS=$((PASS + 1)); } \
    || { echo "   [FAIL] 没说清只是重启"; FAIL=$((FAIL + 1)); }

  echo "== 自检 13/35：回执没带 id（驱动不给主键）→ 退回最近一条，不硬拼详情地址"
  log_m="$tmp/m.log"
  : > "$log_m"
  code=0
  KUBECTL="$fakes/kubectl" SILENCE_CMD="$fakes/silence.sh" SMOKE_CMD="$fakes/smoke.sh" \
    CURL="$fakes/curl" FAKE_LOG="$log_m" FAKE_REPORT_ID="" \
    "$0" --application order-service --order http://127.0.0.1:1 --for 30m \
    --report-dir "$rdir" --alert-url http://127.0.0.1:18085 --ticket "$tmp/ticket-m.md" \
    >"$tmp/m.out" 2>&1 || code=$?
  assert_eq "没带 id 也退出 0" "$code" "0"
  assert_contains "退回最近一条" "$tmp/m.out" \
    "[ok] 报告已进监控：http://127.0.0.1:18085/release/last?application=order-service&environment=athena-prod"
  assert_contains "单子里说清是退回" "$tmp/ticket-m.md" "报告上传：已进监控（回执没带 id，退回最近一条）"
  if grep -q "/release/record?id=" "$tmp/m.out" "$tmp/ticket-m.md"; then
    echo "   [FAIL] 没带 id 却硬拼了详情地址"; FAIL=$((FAIL + 1))
  else
    echo "   [ok] 没带 id 就不硬拼详情地址（单子写「没进监控」也不写假链接）"; PASS=$((PASS + 1))
  fi

  echo "== 自检 14/35：近 7 天有过快速回滚（max=12.5）→ 当场提醒，结论仍是成功"
  log_n="$tmp/n.log"
  : > "$log_n"
  code=0
  KUBECTL="$fakes/kubectl" SILENCE_CMD="$fakes/silence.sh" SMOKE_CMD="$fakes/smoke.sh"     CURL="$fakes/curl" FAKE_LOG="$log_n" FAKE_STATS_SAMPLES=2 FAKE_STATS_ROLLBACKS=2 FAKE_STATS_MAX=12.5 \
    "$0" --application order-service --order http://127.0.0.1:1 --for 30m \
    --report-dir "$rdir" --alert-url http://127.0.0.1:18085 --ticket "$tmp/ticket-n.md" \
    >"$tmp/n.out" 2>&1 || code=$?
  assert_eq "有快速回滚也退出 0（提示不是门禁）" "$code" "0"
  assert_contains "查的是近 7 天" "$log_n" "/release/stats?application=order-service&days=7"
  assert_contains "提醒次数与最久值" "$tmp/n.out" \
    "[warn] 近 7 天有 2 次回滚，撤掉的那版活不到 30 分钟（最久 12.5 分钟）"
  assert_contains "给了怎么查的思路" "$tmp/n.out" "配置项 / 依赖版本 / 数据迁移 / 灰度比例"
  assert_contains "给了 history 链接" "$tmp/n.out" \
    "http://127.0.0.1:18085/release/history?application=order-service&kind=rollback&limit=5"
  assert_contains "单子结论仍是成功" "$tmp/ticket-n.md" "结论：成功"

  echo "== 自检 15/35：近 7 天也回滚过、但最久那次活了 180 分钟 → 不打扰"
  log_o="$tmp/o.log"
  : > "$log_o"
  code=0
  KUBECTL="$fakes/kubectl" SILENCE_CMD="$fakes/silence.sh" SMOKE_CMD="$fakes/smoke.sh"     CURL="$fakes/curl" FAKE_LOG="$log_o" FAKE_STATS_SAMPLES=3 FAKE_STATS_ROLLBACKS=3 FAKE_STATS_MAX=180 \
    "$0" --application order-service --order http://127.0.0.1:1 --for 30m \
    --report-dir "$rdir" --alert-url http://127.0.0.1:18085 --ticket "$tmp/ticket-o.md" \
    >"$tmp/o.out" 2>&1 || code=$?
  assert_eq "正常回滚退出 0" "$code" "0"
  if grep -q "近 7 天有" "$tmp/o.out"; then
    echo "   [FAIL] 活得够久的回滚不该被提醒（正常运维不是事故）"; FAIL=$((FAIL + 1))
  else
    echo "   [ok] 活得够久的回滚不提醒（正常发版输出不多一行噪音）"; PASS=$((PASS + 1))
  fi

  echo "== 自检 16/35：体检接口读不到 → 只 warn，发布结论与退出码都不变"
  log_p="$tmp/p.log"
  : > "$log_p"
  code=0
  KUBECTL="$fakes/kubectl" SILENCE_CMD="$fakes/silence.sh" SMOKE_CMD="$fakes/smoke.sh"     CURL="$fakes/curl" FAKE_LOG="$log_p" FAKE_STATS_CURL_EXIT=1 \
    "$0" --application order-service --order http://127.0.0.1:1 --for 30m \
    --report-dir "$rdir" --alert-url http://127.0.0.1:18085 --ticket "$tmp/ticket-p.md" \
    >"$tmp/p.out" 2>&1 || code=$?
  assert_eq "读不到体检也退出 0" "$code" "0"
  assert_contains "明说没查成" "$tmp/p.out" "近 7 天的回滚体检没查成"
  assert_contains "明说不影响结论" "$tmp/p.out" "不影响发布结论"
  assert_contains "单子结论仍是成功" "$tmp/ticket-p.md" "结论：成功"

  # 回滚单的「存活时长」：go 脚本不依赖真实时钟，时间点由 ISO 串直接给。
  # macOS 的 date 用 -v，GNU 用 -d；两种都写，谁在跑都行。
  iso_ago() {
    TZ=UTC date -u -v-"$1"M +%Y-%m-%dT%H:%M:%SZ 2>/dev/null && return 0
    TZ=UTC date -u -d "$1 minutes ago" +%Y-%m-%dT%H:%M:%SZ 2>/dev/null
  }

  echo "== 自检 17/35：回滚时算出「这版只活了 5 分钟」→ 单子标快速回滚、输出 [warn]"
  log_q="$tmp/q.log"
  : > "$log_q"
  code=0
  KUBECTL="$fakes/kubectl" SILENCE_CMD="$fakes/silence.sh" SMOKE_CMD="$fakes/smoke.sh" \
    CURL="$fakes/curl" FAKE_LOG="$log_q" FAKE_RELEASE_FINISHED="$(iso_ago 5)" \
    "$0" --application order-service --rollback --for 30m --skip-check \
    --report-dir "$rdir" --alert-url http://127.0.0.1:18085 --ticket "$tmp/ticket-q.md" \
    >"$tmp/q.out" 2>&1 || code=$?
  assert_eq "算出存活时长也退出 0" "$code" "0"
  assert_contains "查的是最近一条发布" "$log_q" "/release/history?application=order-service&kind=release&limit=1"
  assert_contains "单子记了「活了 5 分钟」" "$tmp/ticket-q.md" "- 存活时长：5 分钟（发布收尾"
  assert_contains "单子标了快速回滚" "$tmp/ticket-q.md" "属于「快速回滚」"
  assert_contains "输出里也提醒" "$tmp/q.out" "这版从发布收尾到回滚只过了 5 分钟"

  echo "== 自检 18/35：活了 3 天才撤（正常运维）→ 只记数字、不打 [warn]"
  log_r="$tmp/r.log"
  : > "$log_r"
  code=0
  KUBECTL="$fakes/kubectl" SILENCE_CMD="$fakes/silence.sh" SMOKE_CMD="$fakes/smoke.sh" \
    CURL="$fakes/curl" FAKE_LOG="$log_r" FAKE_RELEASE_FINISHED="$(iso_ago 4320)" \
    "$0" --application order-service --rollback --for 30m --skip-check \
    --report-dir "$rdir" --alert-url http://127.0.0.1:18085 --ticket "$tmp/ticket-r.md" \
    >"$tmp/r.out" 2>&1 || code=$?
  assert_eq "活的够久也退出 0" "$code" "0"
  assert_contains "单子记了「3 天」" "$tmp/ticket-r.md" "- 存活时长：3 天 0 小时（发布收尾"
  if grep -q "属于「快速回滚」" "$tmp/r.out" "$tmp/ticket-r.md"; then
    echo "   [FAIL] 活了三天才撤不该被当成快速回滚"; FAIL=$((FAIL + 1))
  else
    echo "   [ok] 活了三天只记数字，不标快速回滚"; PASS=$((PASS + 1))
  fi

  echo "== 自检 19/35：最近一次发布是别的镜像 → 写「算不出」，不拿别人的时间凑数"
  log_s="$tmp/s.log"
  : > "$log_s"
  code=0
  KUBECTL="$fakes/kubectl" SILENCE_CMD="$fakes/silence.sh" SMOKE_CMD="$fakes/smoke.sh" \
    CURL="$fakes/curl" FAKE_LOG="$log_s" FAKE_RELEASE_FINISHED="$(iso_ago 5)" \
    FAKE_RELEASE_IMAGE=registry/athena/other:9.9.9 \
    "$0" --application order-service --rollback --for 30m --skip-check \
    --report-dir "$rdir" --alert-url http://127.0.0.1:18085 --ticket "$tmp/ticket-s.md" \
    >"$tmp/s.out" 2>&1 || code=$?
  assert_eq "镜像对不上也退出 0（只是算不出）" "$code" "0"
  assert_contains "单子写清算不出的原因" "$tmp/ticket-s.md" \
    "- 存活时长：算不出（最近一次发布是 registry/athena/other:9.9.9，不是这一版）"
  if grep -q "属于「快速回滚」" "$tmp/ticket-s.md"; then
    echo "   [FAIL] 镜像对不上却算出了存活时长（拿别人的发布时间凑数）"; FAIL=$((FAIL + 1))
  else
    echo "   [ok] 对不上就不算，不制造假数字"; PASS=$((PASS + 1))
  fi

  echo "== 自检 20/35：发布单写不进去 → 退出码不变、正文打到输出、不许说写好了"
  log_t="$tmp/t.log"
  : > "$log_t"
  code=0
  KUBECTL="$fakes/kubectl" SILENCE_CMD="$fakes/silence.sh" SMOKE_CMD="$fakes/smoke.sh" \
    CURL="$fakes/curl" FAKE_LOG="$log_t" \
    "$0" --application order-service --order http://127.0.0.1:1 --for 30m \
    --report-dir "$rdir" --alert-url http://127.0.0.1:18085 --ticket /dev/null/order.md \
    >"$tmp/t.out" 2>&1 || code=$?
  assert_eq "单子写不进去也退出 0（发布已经执行了）" "$code" "0"
  assert_contains "明说写不进去" "$tmp/t.out" "[warn] 发布单写不进去：/dev/null/order.md"
  assert_contains "正文第一条打出来了" "$tmp/t.out" "# 发布单：order-service"
  assert_contains "结论也在正文里" "$tmp/t.out" "- 结论：成功"
  if grep -qF "   发布单：/dev/null/order.md" "$tmp/t.out"; then
    echo "   [FAIL] 写失败却照样打印「发布单：<路径>」（人以为存好了）"; FAIL=$((FAIL + 1))
  else
    echo "   [ok] 没写成就不报路径，只说降级到标准错误"; PASS=$((PASS + 1))
  fi

  echo "== 自检 21/35：单子上记清谁发的（--operator 优先，其次环境变量）"
  log_u="$tmp/u.log"
  : > "$log_u"
  code=0
  ATHENA_RELEASE_OPERATOR=ci.bot \
    KUBECTL="$fakes/kubectl" SILENCE_CMD="$fakes/silence.sh" SMOKE_CMD="$fakes/smoke.sh" \
    CURL="$fakes/curl" FAKE_LOG="$log_u" \
    "$0" --application order-service --order http://127.0.0.1:1 --for 30m \
    --report-dir "$rdir" --alert-url http://127.0.0.1:18085 --operator zhang.san \
    --ticket "$tmp/ticket-u.md" >"$tmp/u.out" 2>&1 || code=$?
  assert_eq "给了 --operator 也退出 0" "$code" "0"
  assert_contains "单子记了 --operator 的名字" "$tmp/ticket-u.md" "- 操作人：zhang.san（--operator）"
  if grep -q "ci.bot" "$tmp/ticket-u.md"; then
    echo "   [FAIL] 环境变量盖掉了 --operator（我以为我签了名，其实没签）"; FAIL=$((FAIL + 1))
  else
    echo "   [ok] 显式声明优先，环境变量不抢"; PASS=$((PASS + 1))
  fi
  # 只给环境变量：CI 里就是这么用的，命令行上没有 --operator
  log_v="$tmp/v.log"
  : > "$log_v"
  code=0
  ATHENA_RELEASE_OPERATOR=ci.bot \
    KUBECTL="$fakes/kubectl" SILENCE_CMD="$fakes/silence.sh" SMOKE_CMD="$fakes/smoke.sh" \
    CURL="$fakes/curl" FAKE_LOG="$log_v" \
    "$0" --application order-service --order http://127.0.0.1:1 --for 30m \
    --report-dir "$rdir" --alert-url http://127.0.0.1:18085 \
    --ticket "$tmp/ticket-v.md" >"$tmp/v.out" 2>&1 || code=$?
  assert_eq "只有环境变量也退出 0" "$code" "0"
  assert_contains "环境变量也能当操作人（来源写清楚）" "$tmp/ticket-v.md" \
    "- 操作人：ci.bot（环境变量 ATHENA_RELEASE_OPERATOR）"
  assert_contains "上报也带上了人（不是只有单子有）" "$log_u" "&operator=zhang.san"
  assert_contains "只给环境变量时上报带的是它" "$log_v" "&operator=ci.bot"

  echo "== 自检 22/35：回滚跨度大 → 当场 [warn]，但退出码不变"
  log_w="$tmp/w.log"
  : > "$log_w"
  code=0
  KUBECTL="$fakes/kubectl" SILENCE_CMD="$fakes/silence.sh" SMOKE_CMD="$fakes/smoke.sh" \
    CURL="$fakes/curl" FAKE_LOG="$log_w" FAKE_TARGET_LAST_HOPS=3 FAKE_TARGET_MAX_HOPS=5 \
    "$0" --application order-service --rollback --for 30m --skip-check \
    --report-dir "$rdir" --alert-url http://127.0.0.1:18085 --rolled-back-to 41 \
    --ticket "$tmp/ticket-w.md" \
    >"$tmp/w.out" 2>&1 || code=$?
  assert_eq "跨度大不影响回滚结论" "$code" "0"
  assert_contains "当场点出退了几版" "$tmp/w.out" "这次一把退了 3 个版本"
  assert_contains "提醒里指向监控那条线" "$tmp/w.out" "AthenaReleaseRollbackSpanWide"
  assert_contains "跨度是回滚单落库之后查的（不是猜的）" "$log_w" \
    "/release/rollback-targets?application=order-service&days=1"
  assert_contains "大跨度也写进单子（带上代价）" "$tmp/ticket-w.md" \
    "- 回滚跨度：3 个版本（代码退回去了，中间版本的迁移与配置还在环境里）"

  # 读不到时只 [warn]：不能因为一个提示失败就让回滚看起来失败
  log_x="$tmp/x.log"
  : > "$log_x"
  code=0
  KUBECTL="$fakes/kubectl" SILENCE_CMD="$fakes/silence.sh" SMOKE_CMD="$fakes/smoke.sh" \
    CURL="$fakes/curl" FAKE_LOG="$log_x" FAKE_TARGET_CURL_EXIT=1 \
    "$0" --application order-service --rollback --for 30m --skip-check \
    --report-dir "$rdir" --alert-url http://127.0.0.1:18085 \
    --ticket "$tmp/ticket-x.md" \
    >"$tmp/x.out" 2>&1 || code=$?
  assert_eq "跨度查不到也退出 0" "$code" "0"
  assert_contains "查不到只 warn 并说明不影响结论" "$tmp/x.out" "这次退了几版没查成"
  assert_contains "结论仍然照常" "$tmp/x.out" "== 回滚完成"
  assert_contains "读不到就把「算不出」写进单子" "$tmp/ticket-x.md" \
    "- 回滚跨度：算不出（读不到 /release/rollback-targets）"

  # 回滚记录没进监控时不能读跨度：库里还是上一次回滚，读出来会把旧事故记到这张单子上
  log_y="$tmp/y.log"
  : > "$log_y"
  code=0
  KUBECTL="$fakes/kubectl" SILENCE_CMD="$fakes/silence.sh" SMOKE_CMD="$fakes/smoke.sh" \
    CURL="$fakes/curl" FAKE_LOG="$log_y" FAKE_ROLLBACK_CURL_EXIT=1 FAKE_TARGET_LAST_HOPS=3 \
    "$0" --application order-service --rollback --for 30m --skip-check \
    --report-dir "$rdir" --alert-url http://127.0.0.1:18085 \
    --ticket "$tmp/ticket-y.md" >"$tmp/y.out" 2>&1 || code=$?
  assert_eq "上报失败也退出 0" "$code" "0"
  assert_contains "上报失败时单子写「算不出」（不拿上一次充数）" "$tmp/ticket-y.md" \
    "- 回滚跨度：算不出（这次回滚记录没进监控，读到的是上一次）"
  assert_eq "上报失败就不去查跨度" "$(grep -c '/release/rollback-targets' "$log_y")" "0"

  echo "== 自检 23/35：发布失败时的「若回滚」——没把握就不写"
  # 退过去也未必好：候选自己上次就是失败的，说「能退到 1.3.1」会让人以为退过去就没事了
  log_z1="$tmp/z1.log"
  : > "$log_z1"
  code=0
  KUBECTL="$fakes/kubectl" SILENCE_CMD="$fakes/silence.sh" SMOKE_CMD="$fakes/smoke.sh" \
    CURL="$fakes/curl" FAKE_LOG="$log_z1" FAKE_SMOKE_EXIT=1 FAKE_VERSIONS_CAND_FAIL=1 \
    "$0" --application order-service --order http://127.0.0.1:1 \
    --report-dir "$rdir" --alert-url http://127.0.0.1:18085 --ticket "$tmp/ticket-z1.md" \
    >"$tmp/z1.out" 2>&1 || code=$?
  assert_eq "候选也失败时发布仍退出 1" "$code" "1"
  assert_contains "候选上次也失败就说清「退了未必好」" "$tmp/ticket-z1.md" \
    "- 若回滚：order:1.3.1（它上次也失败过，退了未必好）"

  # 一次都没发过 / 前面没有更早的版本：这两种都无落点可言，硬写一行是编造
  for zi in EMPTY EARLIER0; do
    log_z2="$tmp/z2-${zi}.log"
    : > "$log_z2"
    code=0
    if [ "$zi" = "EMPTY" ]; then zi_env="FAKE_VERSIONS_EMPTY=1"; else zi_env="FAKE_VERSIONS_EARLIER=0"; fi
    env $zi_env KUBECTL="$fakes/kubectl" SILENCE_CMD="$fakes/silence.sh" SMOKE_CMD="$fakes/smoke.sh" \
      CURL="$fakes/curl" FAKE_LOG="$log_z2" FAKE_SMOKE_EXIT=1 \
      "$0" --application order-service --order http://127.0.0.1:1 \
      --report-dir "$rdir" --alert-url http://127.0.0.1:18085 --ticket "$tmp/ticket-z2-${zi}.md" \
      >"$tmp/z2-${zi}.out" 2>&1 || code=$?
    assert_eq "查不到落点时发布仍退出 1（${zi}）" "$code" "1"
    if grep -q "若回滚" "$tmp/ticket-z2-${zi}.md"; then
      echo "   [FAIL] 查不到落点却写了「若回滚」（${zi}）"; FAIL=$((FAIL + 1))
    else
      echo "   [ok] 查不到落点就不写「若回滚」（${zi}）"; PASS=$((PASS + 1))
    fi
  done

  echo "== 自检 24/35：回滚单写「undo 落点」——集群里那一版和台账候选对不对得上"
  # A：集群上一版 = 台账最近候选 = 回滚后实读，三条线一致（正常情况）
  log_u1="$tmp/u1.log"
  : > "$log_u1"
  code=0
  KUBECTL="$fakes/kubectl" SILENCE_CMD="$fakes/silence.sh" SMOKE_CMD="$fakes/smoke.sh" \
    CURL="$fakes/curl" FAKE_LOG="$log_u1" \
    FAKE_IMAGE_BEFORE=registry/athena/order:1.4.0 FAKE_IMAGE=registry/athena/order:1.3.1 \
    "$0" --application order-service --rollback --for 30m --skip-check \
    --report-dir "$rdir" --alert-url http://127.0.0.1:18085 \
    --ticket "$tmp/ticket-u1.md" >"$tmp/u1.out" 2>&1 || code=$?
  assert_eq "undo 落点剧本 A 退出 0" "$code" "0"
  assert_contains "集群版本走 rs 的 owner+revision 过滤（不是随便挑一行）" "$tmp/u1.out" \
    "集群里上一版：registry/athena/order:1.3.1（revision 40）"
  assert_contains "三条线一致时单子把这层核对写明" "$tmp/ticket-u1.md" \
    "- undo 落点：order:1.3.1（revision 40，与最近候选是同一版、回滚后实读一致）"

  # B：集群上一版和台账候选不是同一版（有人手工 set image / 候选超出保留数）
  log_u2="$tmp/u2.log"
  : > "$log_u2"
  code=0
  KUBECTL="$fakes/kubectl" SILENCE_CMD="$fakes/silence.sh" SMOKE_CMD="$fakes/smoke.sh" \
    CURL="$fakes/curl" FAKE_LOG="$log_u2" FAKE_PREV_IMAGE=registry/athena/order:1.2.9 \
    FAKE_IMAGE_BEFORE=registry/athena/order:1.4.0 FAKE_IMAGE=registry/athena/order:1.2.9 \
    "$0" --application order-service --rollback --for 30m --skip-check \
    --report-dir "$rdir" --alert-url http://127.0.0.1:18085 \
    --ticket "$tmp/ticket-u2.md" >"$tmp/u2.out" 2>&1 || code=$?
  assert_contains "两边不一致时点明 undo 退的是集群里那一版" "$tmp/ticket-u2.md" \
    "- undo 落点：order:1.2.9（revision 40；台账最近候选是 order:1.3.1，两边不一致，undo 退的是集群里这一版）"

  # C：undo 落点与回滚后实读对不上（回滚没退到它该退的那版）
  log_u3="$tmp/u3.log"
  : > "$log_u3"
  code=0
  KUBECTL="$fakes/kubectl" SILENCE_CMD="$fakes/silence.sh" SMOKE_CMD="$fakes/smoke.sh" \
    CURL="$fakes/curl" FAKE_LOG="$log_u3" \
    FAKE_IMAGE_BEFORE=registry/athena/order:1.4.0 FAKE_IMAGE=registry/athena/order:1.4.0 \
    "$0" --application order-service --rollback --for 30m --skip-check \
    --report-dir "$rdir" --alert-url http://127.0.0.1:18085 \
    --ticket "$tmp/ticket-u3.md" >"$tmp/u3.out" 2>&1 || code=$?
  assert_contains "退完还停在新版上要立刻说出来" "$tmp/ticket-u3.md" \
    "- undo 落点：order:1.3.1（revision 40；回滚后实读是 order:1.4.0，与落点不符）"

  # D：读不到 rs（RBAC 不够 / 没有历史）→ 这行不写，其余照旧
  log_u4="$tmp/u4.log"
  : > "$log_u4"
  code=0
  KUBECTL="$fakes/kubectl" SILENCE_CMD="$fakes/silence.sh" SMOKE_CMD="$fakes/smoke.sh" \
    CURL="$fakes/curl" FAKE_LOG="$log_u4" FAKE_RS_NONE=1 \
    FAKE_IMAGE_BEFORE=registry/athena/order:1.4.0 FAKE_IMAGE=registry/athena/order:1.3.1 \
    "$0" --application order-service --rollback --for 30m --skip-check \
    --report-dir "$rdir" --alert-url http://127.0.0.1:18085 \
    --ticket "$tmp/ticket-u4.md" >"$tmp/u4.out" 2>&1 || code=$?
  assert_eq "读不到 rs 也退出 0" "$code" "0"
  if grep -q "undo 落点" "$tmp/ticket-u4.md"; then
    echo "   [FAIL] 读不到 rs 却写了「undo 落点」"; FAIL=$((FAIL + 1))
  else
    echo "   [ok] 读不到 rs 就不写「undo 落点」"; PASS=$((PASS + 1))
  fi

  echo "== 自检 25/35：回滚单核对「滚回记录」——手填的 --rolled-back-to 和落点对不对得上"
  # A：填的是 revision，正好等于落点
  log_v1="$tmp/v1.log"
  : > "$log_v1"
  code=0
  KUBECTL="$fakes/kubectl" SILENCE_CMD="$fakes/silence.sh" SMOKE_CMD="$fakes/smoke.sh" \
    CURL="$fakes/curl" FAKE_LOG="$log_v1" \
    FAKE_IMAGE_BEFORE=registry/athena/order:1.4.0 FAKE_IMAGE=registry/athena/order:1.3.1 \
    "$0" --application order-service --rollback --for 30m --skip-check \
    --report-dir "$rdir" --alert-url http://127.0.0.1:18085 --rolled-back-to 40 \
    --ticket "$tmp/ticket-v1.md" >"$tmp/v1.out" 2>&1 || code=$?
  assert_eq "滚回记录核对剧本 A 退出 0" "$code" "0"
  assert_contains "填到 revision 上就说一致" "$tmp/ticket-v1.md" \
    "- 滚回记录：40（与落点 revision 40 一致）"

  # B：填的是镜像 tag，也对得上
  log_v2="$tmp/v2.log"
  : > "$log_v2"
  code=0
  KUBECTL="$fakes/kubectl" SILENCE_CMD="$fakes/silence.sh" SMOKE_CMD="$fakes/smoke.sh" \
    CURL="$fakes/curl" FAKE_LOG="$log_v2" \
    FAKE_IMAGE_BEFORE=registry/athena/order:1.4.0 FAKE_IMAGE=registry/athena/order:1.3.1 \
    "$0" --application order-service --rollback --for 30m --skip-check \
    --report-dir "$rdir" --alert-url http://127.0.0.1:18085 --rolled-back-to order:1.3.1 \
    --ticket "$tmp/ticket-v2.md" >"$tmp/v2.out" 2>&1 || code=$?
  assert_contains "填成镜像 tag 也能认出来" "$tmp/ticket-v2.md" \
    "- 滚回记录：order:1.3.1（与落点 order:1.3.1 一致）"

  # C：填错了（和落点不是同一版）→ 记录在台账里指向了别的版本，但上报已发出，只能提示
  log_v3="$tmp/v3.log"
  : > "$log_v3"
  code=0
  KUBECTL="$fakes/kubectl" SILENCE_CMD="$fakes/silence.sh" SMOKE_CMD="$fakes/smoke.sh" \
    CURL="$fakes/curl" FAKE_LOG="$log_v3" \
    FAKE_IMAGE_BEFORE=registry/athena/order:1.4.0 FAKE_IMAGE=registry/athena/order:1.3.1 \
    "$0" --application order-service --rollback --for 30m --skip-check \
    --report-dir "$rdir" --alert-url http://127.0.0.1:18085 --rolled-back-to 39 \
    --ticket "$tmp/ticket-v3.md" >"$tmp/v3.out" 2>&1 || code=$?
  assert_contains "填错了要直说，且说明改不了" "$tmp/ticket-v3.md" \
    "- 滚回记录：39 与落点 revision 40 不一致（上报已经发出，改不了；下次按落点填）"
  assert_eq "填错了不改回滚结论" "$code" "0"

  # D：根本没填 → 这条回滚在核对率里算未核对，单子上点一句
  log_v4="$tmp/v4.log"
  : > "$log_v4"
  code=0
  KUBECTL="$fakes/kubectl" SILENCE_CMD="$fakes/silence.sh" SMOKE_CMD="$fakes/smoke.sh" \
    CURL="$fakes/curl" FAKE_LOG="$log_v4" \
    FAKE_IMAGE_BEFORE=registry/athena/order:1.4.0 FAKE_IMAGE=registry/athena/order:1.3.1 \
    "$0" --application order-service --rollback --for 30m --skip-check \
    --report-dir "$rdir" --alert-url http://127.0.0.1:18085 \
    --ticket "$tmp/ticket-v4.md" >"$tmp/v4.out" 2>&1 || code=$?
  assert_contains "没填也写一句（算未核对）" "$tmp/ticket-v4.md" \
    "- 滚回记录：没填 --rolled-back-to（这条回滚在 /release/rollback-targets 里算未核对）"
  if grep -q "滚回记录" "$tmp/ticket-a.md"; then
    echo "   [FAIL] 发布单里写了「滚回记录」"; FAIL=$((FAIL + 1))
  else
    echo "   [ok] 发布单不写「滚回记录」"; PASS=$((PASS + 1))
  fi

  echo "== 自检 26/35：回滚没填目标就当场提一句（单子上的「未核对」得事后再翻）"
  # A：没填 + 上报成功 → 屏幕要提醒，且说明核对率分母不算它
  log_n1="$tmp/n1.log"
  : > "$log_n1"
  code=0
  KUBECTL="$fakes/kubectl" SILENCE_CMD="$fakes/silence.sh" SMOKE_CMD="$fakes/smoke.sh" \
    CURL="$fakes/curl" FAKE_LOG="$log_n1" \
    FAKE_IMAGE_BEFORE=registry/athena/order:1.4.0 FAKE_IMAGE=registry/athena/order:1.3.1 \
    "$0" --application order-service --rollback --for 30m --skip-check \
    --report-dir "$rdir" --alert-url http://127.0.0.1:18085 \
    --ticket "$tmp/ticket-n1.md" >"$tmp/n1.out" 2>&1 || code=$?
  assert_eq "没填目标仍退出 0（提示不是失败）" "$code" "0"
  assert_contains "屏幕上点出「未核对」" "$tmp/n1.out" \
    "没给 --rolled-back-to：这条回滚在 /release/rollback-targets 里算「未核对」"
  assert_contains "顺带说清核对率的口径" "$tmp/n1.out" \
    "核对率只算填了目标的单子（分母不算它）"

  # B：填了 → 不许再提（正常回滚不长噪音）
  if grep -q "没给 --rolled-back-to" "$tmp/v1.out"; then
    echo "   [FAIL] 填了 --rolled-back-to 还提示没填"; FAIL=$((FAIL + 1))
  else
    echo "   [ok] 填了就不提示"; PASS=$((PASS + 1))
  fi

  # C：没上报（未配 --alert-url）→ 台账里压根没这条记录，谈不上「算未核对」
  log_n2="$tmp/n2.log"
  : > "$log_n2"
  code=0
  KUBECTL="$fakes/kubectl" SILENCE_CMD="$fakes/silence.sh" SMOKE_CMD="$fakes/smoke.sh" \
    CURL="$fakes/curl" FAKE_LOG="$log_n2" \
    FAKE_IMAGE_BEFORE=registry/athena/order:1.4.0 FAKE_IMAGE=registry/athena/order:1.3.1 \
    "$0" --application order-service --rollback --for 30m --skip-check \
    --report-dir "$rdir" --ticket "$tmp/ticket-n2.md" >"$tmp/n2.out" 2>&1 || code=$?
  assert_eq "没配 alert-url 也退出 0" "$code" "0"
  if grep -q "没给 --rolled-back-to" "$tmp/n2.out"; then
    echo "   [FAIL] 没进监控却谈「算未核对」"; FAIL=$((FAIL + 1))
  else
    echo "   [ok] 没进监控就不谈核对率"; PASS=$((PASS + 1))
  fi

  # D：发布流程不出现这句话
  if grep -q "没给 --rolled-back-to" "$tmp/a.out"; then
    echo "   [FAIL] 发布流程里出现了回滚的提示"; FAIL=$((FAIL + 1))
  else
    echo "   [ok] 发布流程不提示回滚参数"; PASS=$((PASS + 1))
  fi

  echo "== 自检 27/35：回滚单写「核对习惯」——这个服务一直填不填"
  # A：近 7 天撤过 5 次、3 次填了目标、上次漏填 2 天前 → 次数与「多久以前」都写上
  log_p1="$tmp/p1.log"
  : > "$log_p1"
  code=0
  KUBECTL="$fakes/kubectl" SILENCE_CMD="$fakes/silence.sh" SMOKE_CMD="$fakes/smoke.sh" \
    CURL="$fakes/curl" FAKE_LOG="$log_p1" \
    FAKE_TARGET_ROLLBACKS=5 FAKE_TARGET_CHECKED=3 FAKE_TARGET_UNFILLED=2 FAKE_TARGET_LAST_UNFILLED=2d \
    FAKE_IMAGE_BEFORE=registry/athena/order:1.4.0 FAKE_IMAGE=registry/athena/order:1.3.1 \
    "$0" --application order-service --rollback --for 30m --skip-check --rolled-back-to 41 \
    --report-dir "$rdir" --alert-url http://127.0.0.1:18085 \
    --ticket "$tmp/ticket-p1.md" >"$tmp/p1.out" 2>&1 || code=$?
  assert_eq "核对习惯不影响回滚结论" "$code" "0"
  assert_contains "读的是近 7 天那一行" "$log_p1" \
    "/release/rollback-targets?application=order-service&days=7"
  assert_contains "单子记了撤过几次、几次填了目标" "$tmp/ticket-p1.md" \
    "- 核对习惯：近 7 天撤过 5 次，3 次填了目标"
  assert_contains "漏填的老账要写多久以前（2 天前就写 2 天前，别含糊成「最近」）" \
    "$tmp/ticket-p1.md" "（上次漏填 2 天前）"

  # B：一次没漏填 → 说「每次都填了」，不写「上次漏填」
  log_p2="$tmp/p2.log"
  : > "$log_p2"
  code=0
  KUBECTL="$fakes/kubectl" SILENCE_CMD="$fakes/silence.sh" SMOKE_CMD="$fakes/smoke.sh" \
    CURL="$fakes/curl" FAKE_LOG="$log_p2" \
    FAKE_TARGET_ROLLBACKS=2 FAKE_TARGET_CHECKED=2 FAKE_TARGET_UNFILLED=0 \
    FAKE_IMAGE_BEFORE=registry/athena/order:1.4.0 FAKE_IMAGE=registry/athena/order:1.3.1 \
    "$0" --application order-service --rollback --for 30m --skip-check --rolled-back-to 41 \
    --report-dir "$rdir" --alert-url http://127.0.0.1:18085 \
    --ticket "$tmp/ticket-p2.md" >"$tmp/p2.out" 2>&1 || code=$?
  assert_eq "没漏填也退出 0" "$code" "0"
  assert_contains "一次没漏填就说每次都填了" "$tmp/ticket-p2.md" \
    "- 核对习惯：近 7 天撤过 2 次，每次都填了目标"
  if grep -q "上次漏填" "$tmp/ticket-p2.md"; then
    echo "   [FAIL] 没漏填却写了「上次漏填」"; FAIL=$((FAIL + 1))
  else
    echo "   [ok] 没漏填就不写上次漏填"; PASS=$((PASS + 1))
  fi

  # C：返回里有别的服务、没有本服务 → 不写这行（别把别人的习惯记到这张单子上）
  log_p3="$tmp/p3.log"
  : > "$log_p3"
  code=0
  KUBECTL="$fakes/kubectl" SILENCE_CMD="$fakes/silence.sh" SMOKE_CMD="$fakes/smoke.sh" \
    CURL="$fakes/curl" FAKE_LOG="$log_p3" FAKE_TARGET_APP=point-service \
    FAKE_IMAGE_BEFORE=registry/athena/order:1.4.0 FAKE_IMAGE=registry/athena/order:1.3.1 \
    "$0" --application order-service --rollback --for 30m --skip-check --rolled-back-to 41 \
    --report-dir "$rdir" --alert-url http://127.0.0.1:18085 \
    --ticket "$tmp/ticket-p3.md" >"$tmp/p3.out" 2>&1 || code=$?
  assert_eq "没有本服务那行也退出 0" "$code" "0"
  if grep -q "核对习惯" "$tmp/ticket-p3.md"; then
    echo "   [FAIL] 本服务没有读数却写了核对习惯"; FAIL=$((FAIL + 1))
  else
    echo "   [ok] 本服务没读数就不写核对习惯"; PASS=$((PASS + 1))
  fi

  # D：读不到（alert-service 挂了）→ 不写这行，回滚结论不变
  log_p4="$tmp/p4.log"
  : > "$log_p4"
  code=0
  KUBECTL="$fakes/kubectl" SILENCE_CMD="$fakes/silence.sh" SMOKE_CMD="$fakes/smoke.sh" \
    CURL="$fakes/curl" FAKE_LOG="$log_p4" FAKE_TARGET_CURL_EXIT=1 \
    FAKE_IMAGE_BEFORE=registry/athena/order:1.4.0 FAKE_IMAGE=registry/athena/order:1.3.1 \
    "$0" --application order-service --rollback --for 30m --skip-check --rolled-back-to 41 \
    --report-dir "$rdir" --alert-url http://127.0.0.1:18085 \
    --ticket "$tmp/ticket-p4.md" >"$tmp/p4.out" 2>&1 || code=$?
  assert_eq "读不到核对习惯也退出 0" "$code" "0"
  if grep -q "核对习惯" "$tmp/ticket-p4.md"; then
    echo "   [FAIL] 读不到却写了核对习惯"; FAIL=$((FAIL + 1))
  else
    echo "   [ok] 读不到就不写核对习惯"; PASS=$((PASS + 1))
  fi
  assert_contains "别的读数照旧（读不到习惯不影响退回去的版本）" "$tmp/ticket-p4.md" \
    "- 退回去的版本：order:1.3.1 上次发布失败（发过 2 次，2 次失败）"

  echo "== 自检 28/35：发布单写「近期表现」——这服务本来就不稳，还是这次才坏"
  # A：近 7 天发了 5 次、2 次没过 → 次数与成功率都写
  log_q1="$tmp/q1.log"
  : > "$log_q1"
  code=0
  KUBECTL="$fakes/kubectl" SILENCE_CMD="$fakes/silence.sh" SMOKE_CMD="$fakes/smoke.sh" \
    CURL="$fakes/curl" FAKE_LOG="$log_q1" FAKE_STATS_RELEASES=5 FAKE_STATS_FAILED=2 \
    FAKE_STATS_ROLLBACKS=1 FAKE_STATS_REBOOTS=2 \
    "$0" --application order-service --order http://127.0.0.1:1 --skip-rollout \
    --report-dir "$rdir" --alert-url http://127.0.0.1:18085 \
    --ticket "$tmp/ticket-q1.md" >"$tmp/q1.out" 2>&1 || code=$?
  assert_eq "近期表现不影响发布结论" "$code" "0"
  assert_contains "单子记了发了多少次、几次没过、撤过、同镜像重启" "$tmp/ticket-q1.md" \
    "- 近期表现：近 7 天发了 5 次，2 次没过（成功率 60%），撤过 1 次，2 次同镜像重启"

  # B：一次没失败 → 说「都通过了」，不写成功率
  log_q2="$tmp/q2.log"
  : > "$log_q2"
  code=0
  KUBECTL="$fakes/kubectl" SILENCE_CMD="$fakes/silence.sh" SMOKE_CMD="$fakes/smoke.sh" \
    CURL="$fakes/curl" FAKE_LOG="$log_q2" FAKE_STATS_RELEASES=3 FAKE_STATS_FAILED=0 \
    "$0" --application order-service --order http://127.0.0.1:1 --skip-rollout \
    --report-dir "$rdir" --alert-url http://127.0.0.1:18085 \
    --ticket "$tmp/ticket-q2.md" >"$tmp/q2.out" 2>&1 || code=$?
  assert_eq "都通过也退出 0" "$code" "0"
  assert_contains "一次没失败就说都通过了" "$tmp/ticket-q2.md" \
    "- 近期表现：近 7 天发了 3 次，都通过了"
  if grep -q "撤过\|同镜像重启" "$tmp/ticket-q2.md"; then
    echo "   [FAIL] 没有回滚、没有重启却写了这两项"; FAIL=$((FAIL + 1))
  else
    echo "   [ok] 回滚与重启为 0 时不写这两项"; PASS=$((PASS + 1))
  fi

  # C：近 7 天一次没发过（新服务）→ 不写这行，别写成「发了 0 次、成功率 0%」
  log_q3="$tmp/q3.log"
  : > "$log_q3"
  code=0
  KUBECTL="$fakes/kubectl" SILENCE_CMD="$fakes/silence.sh" SMOKE_CMD="$fakes/smoke.sh" \
    CURL="$fakes/curl" FAKE_LOG="$log_q3" FAKE_STATS_RELEASES=0 \
    "$0" --application order-service --order http://127.0.0.1:1 --skip-rollout \
    --report-dir "$rdir" --alert-url http://127.0.0.1:18085 \
    --ticket "$tmp/ticket-q3.md" >"$tmp/q3.out" 2>&1 || code=$?
  assert_eq "没发过也退出 0" "$code" "0"
  if grep -q "近期表现" "$tmp/ticket-q3.md"; then
    echo "   [FAIL] 一次没发、也查不到上次发布，却写了近期表现"; FAIL=$((FAIL + 1))
  else
    echo "   [ok] 一次没发、也查不到上次发布就不写"; PASS=$((PASS + 1))
  fi

  # D：冒烟没过时也要写（「它本来就不稳」比「这次坏了」更该先看见），退出码仍是 1
  log_q4="$tmp/q4.log"
  : > "$log_q4"
  code=0
  KUBECTL="$fakes/kubectl" SILENCE_CMD="$fakes/silence.sh" SMOKE_CMD="$fakes/smoke.sh" \
    CURL="$fakes/curl" FAKE_LOG="$log_q4" FAKE_SMOKE_EXIT=1 \
    FAKE_STATS_RELEASES=5 FAKE_STATS_FAILED=2 \
    "$0" --application order-service --order http://127.0.0.1:1 --skip-rollout \
    --report-dir "$rdir" --alert-url http://127.0.0.1:18085 \
    --ticket "$tmp/ticket-q4.md" >"$tmp/q4.out" 2>&1 || code=$?
  assert_eq "冒烟没过退出 1" "$code" "1"
  assert_contains "失败单上也写近期表现" "$tmp/ticket-q4.md" \
    "- 近期表现：近 7 天发了 5 次，2 次没过（成功率 60%）"
  assert_contains "失败单的结论没被这行改掉" "$tmp/ticket-q4.md" "结论：冒烟没过"

  # E：读不到 stats → 不写这行，发布照常成功
  log_q5="$tmp/q5.log"
  : > "$log_q5"
  code=0
  KUBECTL="$fakes/kubectl" SILENCE_CMD="$fakes/silence.sh" SMOKE_CMD="$fakes/smoke.sh" \
    CURL="$fakes/curl" FAKE_LOG="$log_q5" FAKE_STATS_CURL_EXIT=1 \
    "$0" --application order-service --order http://127.0.0.1:1 --skip-rollout \
    --report-dir "$rdir" --alert-url http://127.0.0.1:18085 \
    --ticket "$tmp/ticket-q5.md" >"$tmp/q5.out" 2>&1 || code=$?
  assert_eq "读不到近期表现也退出 0" "$code" "0"
  if grep -q "近期表现" "$tmp/ticket-q5.md"; then
    echo "   [FAIL] 读不到却写了近期表现"; FAIL=$((FAIL + 1))
  else
    echo "   [ok] 读不到就不写近期表现"; PASS=$((PASS + 1))
  fi

  # F：都通过但撤过 2 次 → 只追加回滚那半句（重启为 0 不写）
  log_q6="$tmp/q6.log"
  : > "$log_q6"
  code=0
  KUBECTL="$fakes/kubectl" SILENCE_CMD="$fakes/silence.sh" SMOKE_CMD="$fakes/smoke.sh" \
    CURL="$fakes/curl" FAKE_LOG="$log_q6" FAKE_STATS_RELEASES=3 FAKE_STATS_FAILED=0 \
    FAKE_STATS_ROLLBACKS=2 \
    "$0" --application order-service --order http://127.0.0.1:1 --skip-rollout \
    --report-dir "$rdir" --alert-url http://127.0.0.1:18085 \
    --ticket "$tmp/ticket-q6.md" >"$tmp/q6.out" 2>&1 || code=$?
  assert_eq "都通过又撤过也退出 0" "$code" "0"
  assert_contains "全通过 + 撤过两次：只追加回滚那半句" "$tmp/ticket-q6.md" \
    "- 近期表现：近 7 天发了 3 次，都通过了，撤过 2 次"
  if grep -q "同镜像重启" "$tmp/ticket-q6.md"; then
    echo "   [FAIL] 没重启却写了同镜像重启"; FAIL=$((FAIL + 1))
  else
    echo "   [ok] 没重启就不写同镜像重启"; PASS=$((PASS + 1))
  fi

  echo "== 自检 29/35：回滚单也写「近期表现」——是这次退坏了，还是它一直不稳"
  # A：回滚完成 + 近 7 天发了 5 次、2 次没过 → 单子上看得见「这不是第一次」。
  #    「撤过」交给「核对习惯」那行：两处都写，一个按发布记录窗口、一个按回滚记录窗口，并排像打架。
  log_r1="$tmp/r1.log"
  : > "$log_r1"
  code=0
  KUBECTL="$fakes/kubectl" SILENCE_CMD="$fakes/silence.sh" SMOKE_CMD="$fakes/smoke.sh" \
    CURL="$fakes/curl" FAKE_LOG="$log_r1" FAKE_STATS_RELEASES=5 FAKE_STATS_FAILED=2 \
    FAKE_STATS_ROLLBACKS=4 FAKE_STATS_REBOOTS=2 \
    "$0" --application order-service --rollback --order http://127.0.0.1:1 \
    --alert-url http://127.0.0.1:18085 --report-dir "$rdir" --rolled-back-to 41 \
    --ticket "$tmp/ticket-r1.md" >"$tmp/r1.out" 2>&1 || code=$?
  assert_eq "回滚单写近期表现不改回滚结论" "$code" "0"
  assert_contains "回滚单记了发过几次、几次没过、同镜像重启" "$tmp/ticket-r1.md" \
    "- 近期表现：近 7 天发了 5 次，2 次没过（成功率 60%），2 次同镜像重启"
  recent_line="$(grep -F -- "- 近期表现：" "$tmp/ticket-r1.md")"
  case "$recent_line" in
    *撤过*) echo "   [FAIL] 近期表现又写了一遍「撤过」，和核对习惯两行会打架"; FAIL=$((FAIL + 1)) ;;
    *) echo "   [ok] 「撤过」只说一次（留给核对习惯）"; PASS=$((PASS + 1)) ;;
  esac
  assert_contains "核对习惯照旧在这张单上" "$tmp/ticket-r1.md" "- 核对习惯："

  # B：回滚后自查未通过 → 更要写：旧版本也不健康时，得知道这服务本来就不稳
  log_r2="$tmp/r2.log"
  : > "$log_r2"
  code=0
  KUBECTL="$fakes/kubectl" SILENCE_CMD="$fakes/silence.sh" SMOKE_CMD="$fakes/smoke.sh" \
    CURL="$fakes/curl" FAKE_LOG="$log_r2" FAKE_SMOKE_EXIT=1 \
    FAKE_STATS_RELEASES=5 FAKE_STATS_FAILED=2 \
    "$0" --application order-service --rollback --order http://127.0.0.1:1 \
    --alert-url http://127.0.0.1:18085 --report-dir "$rdir" --rolled-back-to 41 \
    --ticket "$tmp/ticket-r2.md" >"$tmp/r2.out" 2>&1 || code=$?
  assert_eq "自查未通过仍退出 1" "$code" "1"
  assert_contains "自查未通过的单子也写近期表现" "$tmp/ticket-r2.md" \
    "- 近期表现：近 7 天发了 5 次，2 次没过（成功率 60%）"
  assert_contains "结论还是自查未通过" "$tmp/ticket-r2.md" "结论：回滚完成但自查未通过"

  # C：读不到 stats → 不写这行，回滚结论与退出码都不受影响
  log_r3="$tmp/r3.log"
  : > "$log_r3"
  code=0
  KUBECTL="$fakes/kubectl" SILENCE_CMD="$fakes/silence.sh" SMOKE_CMD="$fakes/smoke.sh" \
    CURL="$fakes/curl" FAKE_LOG="$log_r3" FAKE_STATS_CURL_EXIT=1 \
    "$0" --application order-service --rollback --order http://127.0.0.1:1 \
    --alert-url http://127.0.0.1:18085 --report-dir "$rdir" --rolled-back-to 41 \
    --ticket "$tmp/ticket-r3.md" >"$tmp/r3.out" 2>&1 || code=$?
  assert_eq "读不到近期表现也退出 0" "$code" "0"
  if grep -q "近期表现" "$tmp/ticket-r3.md"; then
    echo "   [FAIL] 读不到却写了近期表现"; FAIL=$((FAIL + 1))
  else
    echo "   [ok] 读不到就不写近期表现"; PASS=$((PASS + 1))
  fi

  # D：近 7 天一次没发过 → 同样不写（别写成「发了 0 次」）
  log_r4="$tmp/r4.log"
  : > "$log_r4"
  code=0
  KUBECTL="$fakes/kubectl" SILENCE_CMD="$fakes/silence.sh" SMOKE_CMD="$fakes/smoke.sh" \
    CURL="$fakes/curl" FAKE_LOG="$log_r4" FAKE_STATS_RELEASES=0 \
    "$0" --application order-service --rollback --order http://127.0.0.1:1 \
    --alert-url http://127.0.0.1:18085 --report-dir "$rdir" --rolled-back-to 41 \
    --ticket "$tmp/ticket-r4.md" >"$tmp/r4.out" 2>&1 || code=$?
  if grep -q "近期表现" "$tmp/ticket-r4.md"; then
    echo "   [FAIL] 近 7 天没发过却写了近期表现"; FAIL=$((FAIL + 1))
  else
    echo "   [ok] 回滚单上没发过也不写近期表现"; PASS=$((PASS + 1))
  fi

  # E：回滚成功但撤静默失败 → 单子照写，结论与退出码照旧
  log_r5="$tmp/r5.log"
  : > "$log_r5"
  code=0
  KUBECTL="$fakes/kubectl" SILENCE_CMD="$fakes/silence.sh" SMOKE_CMD="$fakes/smoke.sh" \
    CURL="$fakes/curl" FAKE_LOG="$log_r5" FAKE_SILENCE_STOP_FAIL=1 \
    FAKE_STATS_RELEASES=4 FAKE_STATS_FAILED=1 \
    "$0" --application order-service --rollback --order http://127.0.0.1:1 \
    --alert-url http://127.0.0.1:18085 --report-dir "$rdir" --rolled-back-to 41 \
    --ticket "$tmp/ticket-r5.md" >"$tmp/r5.out" 2>&1 || code=$?
  assert_eq "撤静默失败仍退出 1" "$code" "1"
  assert_contains "撤静默失败的单子结论没变" "$tmp/ticket-r5.md" "结论：回滚完成但撤静默失败"
  assert_contains "撤静默失败也写了近期表现" "$tmp/ticket-r5.md" \
    "- 近期表现：近 7 天发了 4 次，1 次没过（成功率 75%）"


  # G：只发过 1 次且没过 → 说「只发了 1 次」，不给 0%
  log_q7="$tmp/q7.log"
  : > "$log_q7"
  code=0
  KUBECTL="$fakes/kubectl" SILENCE_CMD="$fakes/silence.sh" SMOKE_CMD="$fakes/smoke.sh" \
    CURL="$fakes/curl" FAKE_LOG="$log_q7" FAKE_STATS_RELEASES=1 FAKE_STATS_FAILED=1 \
    "$0" --application order-service --order http://127.0.0.1:1 --skip-rollout \
    --report-dir "$rdir" --alert-url http://127.0.0.1:18085 \
    --ticket "$tmp/ticket-q7.md" >"$tmp/q7.out" 2>&1 || code=$?
  assert_contains "只发过一次没过：不给百分比" "$tmp/ticket-q7.md" \
    "- 近期表现：近 7 天只发了 1 次，没过"
  assert_eq "只发过一次没过：单子上没有「成功率」" \
    "$(grep -c '成功率' "$tmp/ticket-q7.md")" "0"

  # H：发过 2 次都没过 → 说「都没过」，也不给百分比
  log_q8="$tmp/q8.log"
  : > "$log_q8"
  code=0
  KUBECTL="$fakes/kubectl" SILENCE_CMD="$fakes/silence.sh" SMOKE_CMD="$fakes/smoke.sh" \
    CURL="$fakes/curl" FAKE_LOG="$log_q8" FAKE_STATS_RELEASES=2 FAKE_STATS_FAILED=2 \
    "$0" --application order-service --order http://127.0.0.1:1 --skip-rollout \
    --report-dir "$rdir" --alert-url http://127.0.0.1:18085 \
    --ticket "$tmp/ticket-q8.md" >"$tmp/q8.out" 2>&1 || code=$?
  assert_contains "两次都没过：不给百分比" "$tmp/ticket-q8.md" \
    "- 近期表现：近 7 天发了 2 次，都没过"
  assert_eq "两次都没过：单子上没有「成功率」" \
    "$(grep -c '成功率' "$tmp/ticket-q8.md")" "0"

  # I：发过 2 次 1 次没过 → 报次数就够了
  log_q9="$tmp/q9.log"
  : > "$log_q9"
  code=0
  KUBECTL="$fakes/kubectl" SILENCE_CMD="$fakes/silence.sh" SMOKE_CMD="$fakes/smoke.sh" \
    CURL="$fakes/curl" FAKE_LOG="$log_q9" FAKE_STATS_RELEASES=2 FAKE_STATS_FAILED=1 \
    "$0" --application order-service --order http://127.0.0.1:1 --skip-rollout \
    --report-dir "$rdir" --alert-url http://127.0.0.1:18085 \
    --ticket "$tmp/ticket-q9.md" >"$tmp/q9.out" 2>&1 || code=$?
  assert_contains "两次一次没过：报次数不给百分比" "$tmp/ticket-q9.md" \
    "- 近期表现：近 7 天发了 2 次，1 次没过"
  assert_eq "两次一次没过：单子上没有「成功率」" \
    "$(grep -c '成功率' "$tmp/ticket-q9.md")" "0"

  # J：只发过 1 次且过了 → 「只发了 1 次，通过了」（「都通过了」在单样本上不成立）
  log_qa="$tmp/qa.log"
  : > "$log_qa"
  code=0
  KUBECTL="$fakes/kubectl" SILENCE_CMD="$fakes/silence.sh" SMOKE_CMD="$fakes/smoke.sh" \
    CURL="$fakes/curl" FAKE_LOG="$log_qa" FAKE_STATS_RELEASES=1 FAKE_STATS_FAILED=0 \
    "$0" --application order-service --order http://127.0.0.1:1 --skip-rollout \
    --report-dir "$rdir" --alert-url http://127.0.0.1:18085 \
    --ticket "$tmp/ticket-qa.md" >"$tmp/qa.out" 2>&1 || code=$?
  assert_contains "只发过一次通过：不说「都」" "$tmp/ticket-qa.md" \
    "- 近期表现：近 7 天只发了 1 次，通过了"


  # K：近 7 天一条没有，但台账里上次是 23 天前 → 写出来（空着分不清是新服务还是这条线停了）
  log_qb="$tmp/qb.log"
  : > "$log_qb"
  code=0
  KUBECTL="$fakes/kubectl" SILENCE_CMD="$fakes/silence.sh" SMOKE_CMD="$fakes/smoke.sh" \
    CURL="$fakes/curl" FAKE_LOG="$log_qb" FAKE_STATS_RELEASES=0 FAKE_RELEASE_FINISHED=23d \
    "$0" --application order-service --order http://127.0.0.1:1 --skip-rollout \
    --report-dir "$rdir" --alert-url http://127.0.0.1:18085 \
    --ticket "$tmp/ticket-qb.md" >"$tmp/qb.out" 2>&1 || code=$?
  assert_eq "上次发布很久以前也退出 0" "$code" "0"
  assert_contains "窗口空着就说上次是几天前" "$tmp/ticket-qb.md" \
    "- 近期表现：近 7 天一次没发（最近一次在 23 天前）"

  # L：stats 说 7 天没有、history 说 2 天前有 → 两个口径对不上，不猜
  log_qc="$tmp/qc.log"
  : > "$log_qc"
  code=0
  KUBECTL="$fakes/kubectl" SILENCE_CMD="$fakes/silence.sh" SMOKE_CMD="$fakes/smoke.sh" \
    CURL="$fakes/curl" FAKE_LOG="$log_qc" FAKE_STATS_RELEASES=0 FAKE_RELEASE_FINISHED=2d \
    "$0" --application order-service --order http://127.0.0.1:1 --skip-rollout \
    --report-dir "$rdir" --alert-url http://127.0.0.1:18085 \
    --ticket "$tmp/ticket-qc.md" >"$tmp/qc.out" 2>&1 || code=$?
  if grep -q "近期表现" "$tmp/ticket-qc.md"; then
    echo "   [FAIL] stats 与 history 对不上却写了「一次没发」"; FAIL=$((FAIL + 1))
  else
    echo "   [ok] 两个口径对不上就不写（不猜）"; PASS=$((PASS + 1))
  fi

  # M：连 history 都读不到 → 不写，照常发布
  log_qd="$tmp/qd.log"
  : > "$log_qd"
  code=0
  KUBECTL="$fakes/kubectl" SILENCE_CMD="$fakes/silence.sh" SMOKE_CMD="$fakes/smoke.sh" \
    CURL="$fakes/curl" FAKE_LOG="$log_qd" FAKE_STATS_RELEASES=0 FAKE_HISTORY_CURL_EXIT=1 \
    "$0" --application order-service --order http://127.0.0.1:1 --skip-rollout \
    --report-dir "$rdir" --alert-url http://127.0.0.1:18085 \
    --ticket "$tmp/ticket-qd.md" >"$tmp/qd.out" 2>&1 || code=$?
  assert_eq "读不到上次发布也退出 0" "$code" "0"
  if grep -q "近期表现" "$tmp/ticket-qd.md"; then
    echo "   [FAIL] 读不到 history 却写了近期表现"; FAIL=$((FAIL + 1))
  else
    echo "   [ok] 读不到 history 就不写"; PASS=$((PASS + 1))
  fi

  echo "== 自检 30/35：记录攒多了就提一句（只读、只打 stderr、脚本永不删）"
  # A：总行数到阈值 → 提示 + 预演命令；退出码与单子都不受这句话影响
  log_s1="$tmp/s1.log"
  : > "$log_s1"
  code=0
  KUBECTL="$fakes/kubectl" SILENCE_CMD="$fakes/silence.sh" SMOKE_CMD="$fakes/smoke.sh" \
    CURL="$fakes/curl" FAKE_LOG="$log_s1" \
    FAKE_RETENTION_TOTAL=6000 FAKE_RETENTION_OLDER=4200 FAKE_RETENTION_WOULD=4200 \
    "$0" --application order-service --order http://127.0.0.1:1 --skip-rollout \
    --report-dir "$rdir" --alert-url http://127.0.0.1:18085 \
    --ticket "$tmp/ticket-s1.md" >"$tmp/s1.out" 2>&1 || code=$?
  assert_eq "攒多了也不改退出码" "$code" "0"
  assert_contains "攒多了就提一句" "$tmp/s1.out" \
    "[warn] release_record 攒了 6000 行（超期 4200 行，可删 4200 行）：该清了"
  assert_contains "给出预演命令" "$tmp/s1.out" "/release/retention/cleanup?olderThanDays=90"
  assert_eq "只提示不真删（一次都没调 cleanup）" "$(grep -c 'retention/cleanup' "$log_s1")" "0"
  assert_eq "这句话不写进单子" "$(grep -c '该清了' "$tmp/ticket-s1.md")" "0"

  # B：没到阈值 → 一个字都不多说（正常服务不该每次都看到「该清了」）
  log_s2="$tmp/s2.log"
  : > "$log_s2"
  code=0
  KUBECTL="$fakes/kubectl" SILENCE_CMD="$fakes/silence.sh" SMOKE_CMD="$fakes/smoke.sh" \
    CURL="$fakes/curl" FAKE_LOG="$log_s2" \
    FAKE_RETENTION_TOTAL=1200 FAKE_RETENTION_OLDER=200 FAKE_RETENTION_WOULD=200 \
    "$0" --application order-service --order http://127.0.0.1:1 --skip-rollout \
    --report-dir "$rdir" --alert-url http://127.0.0.1:18085 \
    --ticket "$tmp/ticket-s2.md" >"$tmp/s2.out" 2>&1 || code=$?
  if grep -q "该清了" "$tmp/s2.out"; then
    echo "   [FAIL] 没到阈值也喊「该清了」"; FAIL=$((FAIL + 1))
  else
    echo "   [ok] 没到阈值就不提"; PASS=$((PASS + 1))
  fi

  # C：总行数没到、但能删的够多 → 还是要提（后者才是真该清的信号）
  log_s3="$tmp/s3.log"
  : > "$log_s3"
  code=0
  KUBECTL="$fakes/kubectl" SILENCE_CMD="$fakes/silence.sh" SMOKE_CMD="$fakes/smoke.sh" \
    CURL="$fakes/curl" FAKE_LOG="$log_s3" \
    FAKE_RETENTION_TOTAL=2000 FAKE_RETENTION_OLDER=1500 FAKE_RETENTION_WOULD=1500 \
    "$0" --application order-service --order http://127.0.0.1:1 --skip-rollout \
    --report-dir "$rdir" --alert-url http://127.0.0.1:18085 \
    --ticket "$tmp/ticket-s3.md" >"$tmp/s3.out" 2>&1 || code=$?
  assert_contains "能删的够多也要提" "$tmp/s3.out" \
    "[warn] release_record 攒了 2000 行（超期 1500 行，可删 1500 行）：该清了"

  # D：读不到 → 不提，照常发布
  log_s4="$tmp/s4.log"
  : > "$log_s4"
  code=0
  KUBECTL="$fakes/kubectl" SILENCE_CMD="$fakes/silence.sh" SMOKE_CMD="$fakes/smoke.sh" \
    CURL="$fakes/curl" FAKE_LOG="$log_s4" FAKE_RETENTION_CURL_EXIT=1 \
    "$0" --application order-service --order http://127.0.0.1:1 --skip-rollout \
    --report-dir "$rdir" --alert-url http://127.0.0.1:18085 \
    --ticket "$tmp/ticket-s4.md" >"$tmp/s4.out" 2>&1 || code=$?
  assert_eq "读不到留存也退出 0" "$code" "0"
  if grep -q "该清了" "$tmp/s4.out"; then
    echo "   [FAIL] 读不到留存却提了清理"; FAIL=$((FAIL + 1))
  else
    echo "   [ok] 读不到留存就不提"; PASS=$((PASS + 1))
  fi

  # E：超期很多但大半被钉住（每个服务最新那条不许删）→ 能删的不多，别提
  log_s5="$tmp/s5.log"
  : > "$log_s5"
  code=0
  KUBECTL="$fakes/kubectl" SILENCE_CMD="$fakes/silence.sh" SMOKE_CMD="$fakes/smoke.sh" \
    CURL="$fakes/curl" FAKE_LOG="$log_s5" \
    FAKE_RETENTION_TOTAL=2000 FAKE_RETENTION_OLDER=1200 FAKE_RETENTION_WOULD=400 \
    "$0" --application order-service --order http://127.0.0.1:1 --skip-rollout \
    --report-dir "$rdir" --alert-url http://127.0.0.1:18085 \
    --ticket "$tmp/ticket-s5.md" >"$tmp/s5.out" 2>&1 || code=$?
  if grep -q "该清了" "$tmp/s5.out"; then
    echo "   [FAIL] 大半被钉住也喊「该清了」（拿超期数当了可删数）"; FAIL=$((FAIL + 1))
  else
    echo "   [ok] 钉住的多就不提"; PASS=$((PASS + 1))
  fi

  echo "== 自检 31/35：回滚单写「以前退回来过」——反复横跳时两边都「上次成功」"
  # A：这版以前被退回来 2 次 → 写清几次、最近一次多久前（本次那条不许算进去）
  log_r1="$tmp/r1.log"
  : > "$log_r1"
  code=0
  KUBECTL="$fakes/kubectl" SILENCE_CMD="$fakes/silence.sh" SMOKE_CMD="$fakes/smoke.sh" \
    CURL="$fakes/curl" FAKE_LOG="$log_r1" FAKE_ROLLBACK_HISTORY=2 \
    "$0" --application order-service --rollback --ticket "$tmp/ticket-r1.md" \
    --order http://127.0.0.1:1 --alert-url http://127.0.0.1:18085 --report-dir "$rdir" \
    >"$tmp/r1.out" 2>&1 || code=$?
  assert_eq "以前退过也退出 0" "$code" "0"
  assert_contains "写清退回来过几次、最近一次多久前（本次那条不算）" "$tmp/ticket-r1.md" \
    "- 以前退回来过：2 次（最近一次 3 天前）"
  assert_contains "按回滚后的镜像翻回滚历史" "$log_r1" "kind=rollback"
  assert_contains "只取最近几条就够" "$log_r1" "limit=5"

  # B：只有本次那一条 → 不写这行（「第一次退回来」不该被写成「退过 1 次」）
  log_r2="$tmp/r2.log"
  : > "$log_r2"
  code=0
  KUBECTL="$fakes/kubectl" SILENCE_CMD="$fakes/silence.sh" SMOKE_CMD="$fakes/smoke.sh" \
    CURL="$fakes/curl" FAKE_LOG="$log_r2" FAKE_ROLLBACK_HISTORY=0 \
    "$0" --application order-service --rollback --ticket "$tmp/ticket-r2.md" \
    --order http://127.0.0.1:1 --alert-url http://127.0.0.1:18085 --report-dir "$rdir" \
    >"$tmp/r2.out" 2>&1 || code=$?
  if grep -q "以前退回来过" "$tmp/ticket-r2.md"; then
    echo "   [FAIL] 只有本次那一条也写了「以前退回来过」"; FAIL=$((FAIL + 1))
  else
    echo "   [ok] 第一次退回来就不写"; PASS=$((PASS + 1))
  fi

  # C：读不到回滚历史 → 不写这行，回滚结论与退出码都不变
  log_r3="$tmp/r3.log"
  : > "$log_r3"
  code=0
  KUBECTL="$fakes/kubectl" SILENCE_CMD="$fakes/silence.sh" SMOKE_CMD="$fakes/smoke.sh" \
    CURL="$fakes/curl" FAKE_LOG="$log_r3" FAKE_ROLLBACK_HISTORY=2 FAKE_ROLLBACK_HISTORY_CURL_EXIT=1 \
    "$0" --application order-service --rollback --ticket "$tmp/ticket-r3.md" \
    --order http://127.0.0.1:1 --alert-url http://127.0.0.1:18085 --report-dir "$rdir" \
    >"$tmp/r3.out" 2>&1 || code=$?
  assert_eq "读不到回滚历史也退出 0" "$code" "0"
  if grep -q "以前退回来过" "$tmp/ticket-r3.md"; then
    echo "   [FAIL] 读不到回滚历史却写了次数"; FAIL=$((FAIL + 1))
  else
    echo "   [ok] 读不到就不写"; PASS=$((PASS + 1))
  fi

  # D：本次回滚没进监控 → 一次都不许去翻历史（否则把上一次的当成这次的）
  log_r4="$tmp/r4.log"
  : > "$log_r4"
  code=0
  KUBECTL="$fakes/kubectl" SILENCE_CMD="$fakes/silence.sh" SMOKE_CMD="$fakes/smoke.sh" \
    CURL="$fakes/curl" FAKE_LOG="$log_r4" FAKE_ROLLBACK_HISTORY=2 FAKE_ROLLBACK_CURL_EXIT=1 \
    "$0" --application order-service --rollback --ticket "$tmp/ticket-r4.md" \
    --order http://127.0.0.1:1 --alert-url http://127.0.0.1:18085 --report-dir "$rdir" \
    >"$tmp/r4.out" 2>&1 || code=$?
  assert_eq "回滚没进监控就不翻历史" "$(grep -c 'kind=rollback' "$log_r4")" "0"

  echo "== 自检 32/35：发布单的「若回滚」也要看候选版自己是不是常被退回来"
  # A：候选上次成功、但它自己历史上被退回来 2 次 → 一句话里两个事实都写出来
  log_y1="$tmp/y1.log"
  : > "$log_y1"
  code=0
  KUBECTL="$fakes/kubectl" SILENCE_CMD="$fakes/silence.sh" SMOKE_CMD="$fakes/smoke.sh" \
    CURL="$fakes/curl" FAKE_LOG="$log_y1" FAKE_SMOKE_EXIT=1 \
    FAKE_ROLLBACK_REPEAT=2 \
    "$0" --application order-service --order http://127.0.0.1:1 \
    --report-dir "$rdir" --alert-url http://127.0.0.1:18085 --ticket "$tmp/ticket-y1.md" \
    >"$tmp/y1.out" 2>&1 || code=$?
  assert_eq "有横跳史也还是退出 1（冒烟没过）" "$code" "1"
  assert_eq "候选常被退回来就直说（整行，不多不少）" \
    "$(grep '^- 若回滚：' "$tmp/ticket-y1.md")" \
    "- 若回滚：order:1.3.1（它上次是成功的）；这版以前也被退回来过 2 次"
  assert_contains "查的是回滚历史（不是发布历史）" "$log_y1" "kind=rollback"
  assert_contains "只取最近几条" "$log_y1" "limit=5"

  # B：候选没被退回来过 → 只写原来那句，不硬凑
  log_y2="$tmp/y2.log"
  : > "$log_y2"
  code=0
  KUBECTL="$fakes/kubectl" SILENCE_CMD="$fakes/silence.sh" SMOKE_CMD="$fakes/smoke.sh" \
    CURL="$fakes/curl" FAKE_LOG="$log_y2" FAKE_SMOKE_EXIT=1 \
    "$0" --application order-service --order http://127.0.0.1:1 \
    --report-dir "$rdir" --alert-url http://127.0.0.1:18085 --ticket "$tmp/ticket-y2.md" \
    >"$tmp/y2.out" 2>&1 || code=$?
  assert_eq "没被退回来过就只说上次成没成（整行）" \
    "$(grep '^- 若回滚：' "$tmp/ticket-y2.md")" \
    "- 若回滚：order:1.3.1（它上次是成功的）"
  if grep -q "以前也被退回来过" "$tmp/ticket-y2.md"; then
    echo "   [FAIL] 没被退回来过却写了次数"; FAIL=$((FAIL + 1))
  else
    echo "   [ok] 没被退回来过就不写"; PASS=$((PASS + 1))
  fi

  # C：回滚历史读不到 → 不写这半句，发布结论与退出码都不变
  log_y3="$tmp/y3.log"
  : > "$log_y3"
  code=0
  KUBECTL="$fakes/kubectl" SILENCE_CMD="$fakes/silence.sh" SMOKE_CMD="$fakes/smoke.sh" \
    CURL="$fakes/curl" FAKE_LOG="$log_y3" FAKE_SMOKE_EXIT=1 \
    FAKE_ROLLBACK_REPEAT=2 FAKE_ROLLBACK_HISTORY_CURL_EXIT=1 \
    "$0" --application order-service --order http://127.0.0.1:1 \
    --report-dir "$rdir" --alert-url http://127.0.0.1:18085 --ticket "$tmp/ticket-y3.md" \
    >"$tmp/y3.out" 2>&1 || code=$?
  assert_eq "读不到回滚历史仍退出 1" "$code" "1"
  if grep -q "以前也被退回来过" "$tmp/ticket-y3.md"; then
    echo "   [FAIL] 读不到回滚历史却写了次数"; FAIL=$((FAIL + 1))
  else
    echo "   [ok] 读不到就不写这半句"; PASS=$((PASS + 1))
  fi

  # D：发布成功时一次都不许查回滚历史（「若回滚」只在失败时才需要）
  log_y4="$tmp/y4.log"
  : > "$log_y4"
  code=0
  KUBECTL="$fakes/kubectl" SILENCE_CMD="$fakes/silence.sh" SMOKE_CMD="$fakes/smoke.sh" \
    CURL="$fakes/curl" FAKE_LOG="$log_y4" FAKE_ROLLBACK_REPEAT=2 \
    "$0" --application order-service --order http://127.0.0.1:1 --skip-rollout \
    --report-dir "$rdir" --alert-url http://127.0.0.1:18085 --ticket "$tmp/ticket-y4.md" \
    >"$tmp/y4.out" 2>&1 || code=$?
  assert_eq "发布成功退出 0" "$code" "0"
  assert_eq "成功时不查回滚历史" "$(grep -c 'kind=rollback' "$log_y4")" "0"

  echo "== 自检 33/35：冒烟没过时单子上写清「卡在哪」"
  # A：两条没过 → 只写第一条（人先修第一个），并带上总数
  code=0
  KUBECTL="$fakes/kubectl" SILENCE_CMD="$fakes/silence.sh" SMOKE_CMD="$fakes/smoke.sh" \
    CURL="$fakes/curl" FAKE_LOG="$tmp/aa1.log" FAKE_SMOKE_EXIT=1 FAKE_SMOKE_REPORT=fail2 \
    "$0" --application order-service --order http://127.0.0.1:1 \
    --report-dir "$rdir" --alert-url http://127.0.0.1:18085 --ticket "$tmp/ticket-aa1.md" \
    >"$tmp/aa1.out" 2>&1 || code=$?
  assert_eq "有失败断言时发布仍退出 1" "$code" "1"
  assert_eq "写第一条没过的那句（整行）" \
    "$(grep '^- 卡在哪：' "$tmp/ticket-aa1.md")" \
    "- 卡在哪：下单 code 期望 0，实际 500（第 2 条断言，共 2 条没过）"
  assert_contains "屏幕上先说卡在哪（不用开单子）" "$tmp/aa1.out" \
    "卡在哪：下单 code 期望 0，实际 500（第 2 条断言，共 2 条没过）（详见 "

  # B：只有一条没过 → 不写「共 1 条」（废话）
  code=0
  KUBECTL="$fakes/kubectl" SILENCE_CMD="$fakes/silence.sh" SMOKE_CMD="$fakes/smoke.sh" \
    CURL="$fakes/curl" FAKE_LOG="$tmp/aa2.log" FAKE_SMOKE_EXIT=1 FAKE_SMOKE_REPORT=fail1 \
    "$0" --application order-service --order http://127.0.0.1:1 \
    --report-dir "$rdir" --alert-url http://127.0.0.1:18085 --ticket "$tmp/ticket-aa2.md" \
    >"$tmp/aa2.out" 2>&1 || code=$?
  assert_eq "只有一条没过就不报总数" \
    "$(grep '^- 卡在哪：' "$tmp/ticket-aa2.md")" \
    "- 卡在哪：库存扣减 applied 期望 1，实际 0（第 2 条断言）"

  # C：报告里没有失败行（桩默认 ok=true）→ 不硬写
  code=0
  KUBECTL="$fakes/kubectl" SILENCE_CMD="$fakes/silence.sh" SMOKE_CMD="$fakes/smoke.sh" \
    CURL="$fakes/curl" FAKE_LOG="$tmp/aa3.log" FAKE_SMOKE_EXIT=1 \
    "$0" --application order-service --order http://127.0.0.1:1 \
    --report-dir "$rdir" --alert-url http://127.0.0.1:18085 --ticket "$tmp/ticket-aa3.md" \
    >"$tmp/aa3.out" 2>&1 || code=$?
  assert_eq "报告里没有失败行也退出 1" "$code" "1"
  assert_eq "没有失败行就不写「卡在哪」" "$(grep -c '^- 卡在哪：' "$tmp/ticket-aa3.md")" "0"
  assert_eq "屏幕上也不提卡在哪" "$(grep -c '卡在哪' "$tmp/aa3.out")" "0"

  # D：报告根本没落盘（磁盘满 / 目录不可写）→ 不写、结论与退出码都不变
  code=0
  KUBECTL="$fakes/kubectl" SILENCE_CMD="$fakes/silence.sh" SMOKE_CMD="$fakes/smoke.sh" \
    CURL="$fakes/curl" FAKE_LOG="$tmp/aa4.log" FAKE_SMOKE_EXIT=1 FAKE_SMOKE_REPORT=none \
    "$0" --application order-service --order http://127.0.0.1:1 \
    --report-dir "$rdir" --alert-url http://127.0.0.1:18085 --ticket "$tmp/ticket-aa4.md" \
    >"$tmp/aa4.out" 2>&1 || code=$?
  assert_eq "报告没落盘也退出 1" "$code" "1"
  assert_eq "读不到报告就不写「卡在哪」" "$(grep -c '^- 卡在哪：' "$tmp/ticket-aa4.md")" "0"
  assert_eq "报告没落盘时屏幕上也不提" "$(grep -c '卡在哪' "$tmp/aa4.out")" "0"
  assert_contains "结论不受影响" "$tmp/ticket-aa4.md" "结论：冒烟没过（静默保留中）"

  echo "== 自检 34/35：回滚后自查也落报告，单子上同样写「卡在哪」"
  # A：自查没过 + 报告里有失败断言 → 回滚单指得到报告，也说得清挂在哪
  code=0
  KUBECTL="$fakes/kubectl" SILENCE_CMD="$fakes/silence.sh" SMOKE_CMD="$fakes/smoke.sh" \
    CURL="$fakes/curl" FAKE_LOG="$tmp/ab1.log" FAKE_SMOKE_EXIT=1 FAKE_SMOKE_REPORT=fail1 \
    "$0" --application order-service --rollback --ticket "$tmp/ticket-ab1.md" \
    --order http://127.0.0.1:1 --alert-url http://127.0.0.1:18085 --report-dir "$rdir" \
    >"$tmp/ab1.out" 2>&1 || code=$?
  assert_eq "自查没过退出 1" "$code" "1"
  assert_contains "自查调用带 --report" "$tmp/ab1.log" \
    "--rollback-check --order http://127.0.0.1:1 --report $rdir/release-order-service-rollback-"
  assert_contains "回滚单写报告路径（不再说「本次不产生」）" "$tmp/ticket-ab1.md" \
    "- 冒烟报告：$rdir/release-order-service-rollback-"
  assert_eq "回滚单也写卡在哪" \
    "$(grep '^- 卡在哪：' "$tmp/ticket-ab1.md")" \
    "- 卡在哪：库存扣减 applied 期望 1，实际 0（第 2 条断言）"
  assert_contains "屏幕上说卡在哪" "$tmp/ab1.out" \
    "卡在哪：库存扣减 applied 期望 1，实际 0（第 2 条断言）（详见 $rdir/release-order-service-rollback-"

  # B：自查通过 → 报告照样落盘（回滚单指得到），但不写「卡在哪」
  code=0
  KUBECTL="$fakes/kubectl" SILENCE_CMD="$fakes/silence.sh" SMOKE_CMD="$fakes/smoke.sh" \
    CURL="$fakes/curl" FAKE_LOG="$tmp/ab2.log" \
    "$0" --application order-service --rollback --ticket "$tmp/ticket-ab2.md" \
    --order http://127.0.0.1:1 --alert-url http://127.0.0.1:18085 \
    >"$tmp/ab2.out" 2>&1 || code=$?
  assert_eq "自查通过退出 0" "$code" "0"
  # B 组没给 --report-dir：必须和发布路径一样兜到 <repo>/logs，而不是根目录下的 /release-….json
  assert_contains "没给 --report-dir 就落到仓库 logs" "$tmp/ticket-ab2.md" \
    "- 冒烟报告：$ROOT_DIR/logs/release-order-service-rollback-"
  assert_eq "通过时不写卡在哪" "$(grep -c '卡在哪' "$tmp/ab2.out")" "0"
  # 自检自己写出来的文件自己清掉（只认这张单子上那个路径）
  rp="$(sed -n 's/^- 冒烟报告：//p' "$tmp/ticket-ab2.md")"
  rp="${rp%%（*}"
  case "$rp" in
    "$ROOT_DIR"/logs/release-order-service-rollback-*.json) rm -f "$rp" ;;
  esac

  # C：不带 --order 就不跑自查，回滚单那行保持原样
  code=0
  KUBECTL="$fakes/kubectl" SILENCE_CMD="$fakes/silence.sh" SMOKE_CMD="$fakes/smoke.sh" \
    CURL="$fakes/curl" FAKE_LOG="$tmp/ab3.log" \
    "$0" --application order-service --rollback --skip-check --ticket "$tmp/ticket-ab3.md" \
    --alert-url http://127.0.0.1:18085 \
    >"$tmp/ab3.out" 2>&1 || code=$?
  assert_eq "不跑自查也退出 0" "$code" "0"
  assert_contains "没跑自查就不写报告路径" "$tmp/ticket-ab3.md" \
    "- 冒烟报告：（本次不产生，最近一次见 GET /release/last）"

  echo "== 自检 35/35：报告复制到单子旁边，一起归档"
  # A：冒烟没过 → 单子旁边有副本，内容与原件逐字节相同
  code=0
  KUBECTL="$fakes/kubectl" SILENCE_CMD="$fakes/silence.sh" SMOKE_CMD="$fakes/smoke.sh" \
    CURL="$fakes/curl" FAKE_LOG="$tmp/ac1.log" FAKE_SMOKE_EXIT=1 FAKE_SMOKE_REPORT=fail2 \
    "$0" --application order-service --order http://127.0.0.1:1 \
    --report-dir "$rdir" --alert-url http://127.0.0.1:18085 --ticket "$tmp/ticket-ac1.md" \
    >"$tmp/ac1.out" 2>&1 || code=$?
  assert_eq "冒烟没过仍退出 1" "$code" "1"
  assert_contains "单子写出了副本名" "$tmp/ticket-ac1.md" \
    "- 报告副本：ticket-ac1.smoke.json（和这张单子放在一起，sha256 "
  assert_eq "副本真落在单子旁边" "$([ -f "$tmp/ticket-ac1.smoke.json" ] && echo yes)" "yes"
  # 副本必须与原件一致：拿单子上「冒烟报告」那行的路径逐字节比（不然复制成空文件也算过）
  orig="$(sed -n 's/^- 冒烟报告：//p' "$tmp/ticket-ac1.md")"
  orig="${orig%%（*}"
  assert_eq "副本和原件逐字节相同" \
    "$(cmp -s "$tmp/ticket-ac1.smoke.json" "$orig" && echo same)" "same"
  # 摘要必须能从副本自己算出来：对不上就说明写的不是这个文件的指纹
  assert_eq "单子上的摘要与副本对得上" \
    "$(sed -n 's/^.*sha256 \([0-9a-f]*\)）$/\1/p' "$tmp/ticket-ac1.md")" \
    "$(shasum -a 256 "$tmp/ticket-ac1.smoke.json" | awk '{print substr($1, 1, 12)}')"

  # B：报告没落盘 → 不写副本行、也不留空文件
  # 报告目录必须和 A 分开：报告名的时间戳只到秒，同一秒里 B 会读到 A 留下的文件，
  # 「没有报告」这条就偶发变红（实测撞到过一次）。
  mkdir -p "$tmp/reports-b"
  code=0
  KUBECTL="$fakes/kubectl" SILENCE_CMD="$fakes/silence.sh" SMOKE_CMD="$fakes/smoke.sh" \
    CURL="$fakes/curl" FAKE_LOG="$tmp/ac2.log" FAKE_SMOKE_EXIT=1 FAKE_SMOKE_REPORT=none \
    "$0" --application order-service --order http://127.0.0.1:1 \
    --report-dir "$tmp/reports-b" --alert-url http://127.0.0.1:18085 --ticket "$tmp/ticket-ac2.md" \
    >"$tmp/ac2.out" 2>&1 || code=$?
  assert_eq "报告没落盘也退出 1" "$code" "1"
  assert_eq "没有报告就不写副本行" "$(grep -c '^- 报告副本：' "$tmp/ticket-ac2.md")" "0"
  assert_eq "也不留空副本" "$([ -f "$tmp/ticket-ac2.smoke.json" ] && echo yes || echo no)" "no"

  # C：回滚单同样拿到副本（自查报告也随单子归档）
  code=0
  KUBECTL="$fakes/kubectl" SILENCE_CMD="$fakes/silence.sh" SMOKE_CMD="$fakes/smoke.sh" \
    CURL="$fakes/curl" FAKE_LOG="$tmp/ac3.log" FAKE_SMOKE_EXIT=1 FAKE_SMOKE_REPORT=fail1 \
    "$0" --application order-service --rollback --ticket "$tmp/ticket-ac3.md" \
    --order http://127.0.0.1:1 --alert-url http://127.0.0.1:18085 --report-dir "$rdir" \
    >"$tmp/ac3.out" 2>&1 || code=$?
  assert_eq "自查没过退出 1" "$code" "1"
  assert_contains "回滚单也写副本名" "$tmp/ticket-ac3.md" \
    "- 报告副本：ticket-ac3.smoke.json（和这张单子放在一起，sha256 "
  assert_eq "回滚的副本也在" "$([ -f "$tmp/ticket-ac3.smoke.json" ] && echo yes)" "yes"

  echo "== 自检 36/36：单子写清是哪个环境"
  # A：默认 context → 整行固定，且排在「结论」之前（先看哪台机器，再读成没成）
  code=0
  KUBECTL="$fakes/kubectl" SILENCE_CMD="$fakes/silence.sh" SMOKE_CMD="$fakes/smoke.sh" \
    CURL="$fakes/curl" FAKE_LOG="$tmp/env1.log" \
    "$0" --application order-service --order http://127.0.0.1:1 \
    --alert-url http://127.0.0.1:18085 --ticket "$tmp/ticket-env1.md" \
    >"$tmp/env1.out" 2>&1 || code=$?
  assert_eq "环境剧本退出 0" "$code" "0"
  assert_eq "单子写清环境与命名空间" \
    "$(grep '^- 环境：' "$tmp/ticket-env1.md")" "- 环境：athena-prod（ns=athena）"
  assert_eq "环境排在结论之前" \
    "$(awk '/^- 环境：/ { e = NR } /^- 结论：/ { c = NR } END { print (e && c && e < c) ? "yes" : "no" }' "$tmp/ticket-env1.md")" "yes"
  # B：读不到 context（没权限/没配 kubeconfig）不猜，写「未知」；ns 跟着 --namespace 走
  code=0
  KUBECTL="$fakes/kubectl" SILENCE_CMD="$fakes/silence.sh" SMOKE_CMD="$fakes/smoke.sh" \
    CURL="$fakes/curl" FAKE_LOG="$tmp/env2.log" FAKE_CONTEXT="" \
    "$0" --application order-service --namespace athena-staging --order http://127.0.0.1:1 \
    --alert-url http://127.0.0.1:18085 --ticket "$tmp/ticket-env2.md" \
    >"$tmp/env2.out" 2>&1 || code=$?
  assert_eq "读不到 context 也退出 0" "$code" "0"
  assert_eq "读不到就写未知、ns 跟着 --namespace" \
    "$(grep '^- 环境：' "$tmp/ticket-env2.md")" "- 环境：未知（ns=athena-staging）"

  echo "== 自检 37/37：单子写清这次是怎么发起的"
  # A：显式 --trigger → 整行固定，且排在「操作人」之后（谁 + 什么发起的挨着看）
  code=0
  KUBECTL="$fakes/kubectl" SILENCE_CMD="$fakes/silence.sh" SMOKE_CMD="$fakes/smoke.sh" \
    CURL="$fakes/curl" FAKE_LOG="$tmp/tr1.log" \
    "$0" --application order-service --order http://127.0.0.1:1 \
    --alert-url http://127.0.0.1:18085 --ticket "$tmp/ticket-tr1.md" \
    --operator zhang.san --trigger 'ci/gitlab#1234' \
    >"$tmp/tr1.out" 2>&1 || code=$?
  assert_eq "触发剧本退出 0" "$code" "0"
  assert_eq "单子写清触发来源" \
    "$(grep '^- 触发：' "$tmp/ticket-tr1.md")" "- 触发：ci/gitlab#1234"
  assert_eq "触发排在操作人之后" \
    "$(awk '/^- 操作人：/ { o = NR } /^- 触发：/ { t = NR } END { print (o && t && o < t) ? "yes" : "no" }' "$tmp/ticket-tr1.md")" "yes"
  # B：不给 --trigger 就不写这行（不是所有人都有 CI，空的「触发：」只是噪音）
  code=0
  KUBECTL="$fakes/kubectl" SILENCE_CMD="$fakes/silence.sh" SMOKE_CMD="$fakes/smoke.sh" \
    CURL="$fakes/curl" FAKE_LOG="$tmp/tr2.log" \
    "$0" --application order-service --order http://127.0.0.1:1 \
    --alert-url http://127.0.0.1:18085 --ticket "$tmp/ticket-tr2.md" \
    >"$tmp/tr2.out" 2>&1 || code=$?
  assert_eq "不给 --trigger 也退出 0" "$code" "0"
  assert_eq "不给 --trigger 就不写这行" "$(grep -c '^- 触发：' "$tmp/ticket-tr2.md")" "0"
  # C：自由文本先压成一行（换行/制表/连续空格），太长截断——CI 变量常常是一整段
  long="$(printf 'a%.0s' $(seq 1 140))"
  code=0
  KUBECTL="$fakes/kubectl" SILENCE_CMD="$fakes/silence.sh" SMOKE_CMD="$fakes/smoke.sh" \
    CURL="$fakes/curl" FAKE_LOG="$tmp/tr3.log" \
    "$0" --application order-service --order http://127.0.0.1:1 \
    --alert-url http://127.0.0.1:18085 --ticket "$tmp/ticket-tr3.md" \
    --trigger "$(printf 'ci\n\t run   #12')" \
    >"$tmp/tr3.out" 2>&1 || code=$?
  assert_eq "换行与连续空格压成一行" \
    "$(grep '^- 触发：' "$tmp/ticket-tr3.md")" "- 触发：ci run #12"
  code=0
  KUBECTL="$fakes/kubectl" SILENCE_CMD="$fakes/silence.sh" SMOKE_CMD="$fakes/smoke.sh" \
    CURL="$fakes/curl" FAKE_LOG="$tmp/tr4.log" \
    "$0" --application order-service --order http://127.0.0.1:1 \
    --alert-url http://127.0.0.1:18085 --ticket "$tmp/ticket-tr4.md" \
    --trigger "$long" \
    >"$tmp/tr4.out" 2>&1 || code=$?
  # 不数字符总长（awk 的 length 按字节算，「…」会算 3），直接数 a 的个数：截断保留 120 个
  assert_eq "过长的触发说明截到 120 字" \
    "$(grep '^- 触发：' "$tmp/ticket-tr4.md" | tr -cd 'a' | wc -c | tr -d ' ')" "120"
  assert_eq "截断处带省略号" \
    "$(grep -c '^- 触发：a\{120\}…$' "$tmp/ticket-tr4.md")" "1"

  echo "== 自检 38/38：环境与触发随上报带走（库里才筛得出来）"
  # A：能读到 context、给了 --trigger → 两项都进上报地址；# 必须编码，否则被当 fragment 截断
  code=0
  KUBECTL="$fakes/kubectl" SILENCE_CMD="$fakes/silence.sh" SMOKE_CMD="$fakes/smoke.sh" \
    CURL="$fakes/curl" FAKE_LOG="$tmp/up1.log" \
    "$0" --application order-service --order http://127.0.0.1:1 \
    --report-dir "$rdir" --alert-url http://127.0.0.1:18085 \
    --operator zhang.san --trigger 'ci/gitlab#1234' \
    >"$tmp/up1.out" 2>&1 || code=$?
  assert_eq "上报剧本退出 0" "$code" "0"
  assert_contains "上报带上了环境（kubectl context）" "$tmp/up1.log" "&environment=athena-prod"
  assert_contains "上报带上了触发，且 # 已编码" "$tmp/up1.log" "&trigger=ci%2Fgitlab%231234"
  # B：读不到 context 就不传 environment（库里留 null，别攒一列「未知」）；没给 --trigger 也不传
  code=0
  KUBECTL="$fakes/kubectl" SILENCE_CMD="$fakes/silence.sh" SMOKE_CMD="$fakes/smoke.sh" \
    CURL="$fakes/curl" FAKE_LOG="$tmp/up2.log" FAKE_CONTEXT="" \
    "$0" --application order-service --order http://127.0.0.1:1 \
    --report-dir "$rdir" --alert-url http://127.0.0.1:18085 \
    >"$tmp/up2.out" 2>&1 || code=$?
  assert_eq "读不到 context 也退出 0" "$code" "0"
  assert_eq "读不到 context 就不传 environment" "$(grep -c '&environment=' "$tmp/up2.log")" "0"
  assert_eq "没给 --trigger 就不传 trigger" "$(grep -c '&trigger=' "$tmp/up2.log")" "0"
  # C：回滚记录同样带这两项（撤的时候也要知道在哪个集群、怎么起的），且不多发一条发布记录
  code=0
  KUBECTL="$fakes/kubectl" SILENCE_CMD="$fakes/silence.sh" SMOKE_CMD="$fakes/smoke.sh" \
    CURL="$fakes/curl" FAKE_LOG="$tmp/up3.log" \
    "$0" --application order-service --rollback --for 30m --skip-check \
    --report-dir "$rdir" --alert-url http://127.0.0.1:18085 --rolled-back-to 41 \
    --trigger 'cron:nightly' \
    >"$tmp/up3.out" 2>&1 || code=$?
  assert_eq "回滚上报退出 0" "$code" "0"
  assert_contains "回滚记录也带环境" "$tmp/up3.log" "&environment=athena-prod"
  assert_contains "回滚记录也带触发（: 也编码）" "$tmp/up3.log" "&trigger=cron%3Anightly"
  assert_eq "回滚不多发一条发布记录" "$(grep -c '/release/report' "$tmp/up3.log")" "0"

  echo "== 自检 39/39：读口也按环境筛（单子上的数与面板同一个口径）"
  # A：近期表现与发布后体检都读 /release/stats，两处都要带环境
  code=0
  KUBECTL="$fakes/kubectl" SILENCE_CMD="$fakes/silence.sh" SMOKE_CMD="$fakes/smoke.sh" \
    CURL="$fakes/curl" FAKE_LOG="$tmp/env-read1.log" FAKE_STATS_RELEASES=3 \
    "$0" --application order-service --order http://127.0.0.1:1 \
    --report-dir "$rdir" --alert-url http://127.0.0.1:18085 \
    >"$tmp/env-read1.out" 2>&1 || code=$?
  assert_eq "读口剧本退出 0" "$code" "0"
  assert_eq "近期表现与体检都按环境读 stats（两处）" \
    "$(grep -c 'release/stats?application=order-service&days=7&environment=athena-prod' "$tmp/env-read1.log")" "2"
  # B：近 7 天没发过 → 补「上次」那条 history 也要带环境
  code=0
  KUBECTL="$fakes/kubectl" SILENCE_CMD="$fakes/silence.sh" SMOKE_CMD="$fakes/smoke.sh" \
    CURL="$fakes/curl" FAKE_LOG="$tmp/env-read2.log" \
    FAKE_STATS_RELEASES=0 FAKE_RELEASE_FINISHED=23d \
    "$0" --application order-service --order http://127.0.0.1:1 \
    --report-dir "$rdir" --alert-url http://127.0.0.1:18085 \
    >"$tmp/env-read2.out" 2>&1 || code=$?
  assert_eq "补「上次」剧本退出 0" "$code" "0"
  assert_eq "「上次发布」也按环境读" \
    "$(grep -c 'release/history?application=order-service&kind=release&limit=1&environment=athena-prod' "$tmp/env-read2.log")" "1"
  # C：读不到 context 就不加条件（加了会永远读到 0 条，比混着算更误导）
  code=0
  KUBECTL="$fakes/kubectl" SILENCE_CMD="$fakes/silence.sh" SMOKE_CMD="$fakes/smoke.sh" \
    CURL="$fakes/curl" FAKE_LOG="$tmp/env-read3.log" FAKE_CONTEXT="" FAKE_STATS_RELEASES=3 \
    "$0" --application order-service --order http://127.0.0.1:1 \
    --report-dir "$rdir" --alert-url http://127.0.0.1:18085 \
    >"$tmp/env-read3.out" 2>&1 || code=$?
  assert_eq "读不到 context 也退出 0" "$code" "0"
  assert_eq "读不到 context 就不加环境条件" "$(grep -c '&environment=' "$tmp/env-read3.log")" "0"

  echo "== 自检 40/40：台账也按环境读（回滚单的「退回去的版本」不分两台机器）"
  code=0
  KUBECTL="$fakes/kubectl" SILENCE_CMD="$fakes/silence.sh" SMOKE_CMD="$fakes/smoke.sh" \
    CURL="$fakes/curl" FAKE_LOG="$tmp/env-ver1.log" FAKE_TARGET_LAST_HOPS=1 FAKE_REVISION_BEFORE=39 \
    "$0" --application order-service --rollback --rolled-back-to 41 \
    --order http://127.0.0.1:1 --alert-url http://127.0.0.1:18085 \
    --report-dir "$tmp/reports-env40" --ticket "$tmp/ticket-env40.md" \
    >"$tmp/env-ver1.out" 2>&1 || code=$?
  assert_eq "台账剧本退出 0" "$code" "0"
  assert_eq "退回去的版本按环境查台账" \
    "$(grep -c 'release/versions?application=order-service&days=30&environment=athena-prod' "$tmp/env-ver1.log")" "1"
  assert_contains "单子上真读到了那一版" "$tmp/ticket-env40.md" "- 退回去的版本：order:1.4.0"
  # 读不到 context 就不加条件：加了会永远查到 0 条，单子会写「没发过这一版」
  code=0
  KUBECTL="$fakes/kubectl" SILENCE_CMD="$fakes/silence.sh" SMOKE_CMD="$fakes/smoke.sh" \
    CURL="$fakes/curl" FAKE_LOG="$tmp/env-ver2.log" FAKE_CONTEXT="" FAKE_TARGET_LAST_HOPS=1 \
    FAKE_REVISION_BEFORE=39 "$0" --application order-service --rollback --rolled-back-to 41 \
    --order http://127.0.0.1:1 --alert-url http://127.0.0.1:18085 \
    --report-dir "$tmp/reports-env40" >"$tmp/env-ver2.out" 2>&1 || code=$?
  assert_eq "台账读不到 context 也退出 0" "$code" "0"
  assert_eq "读不到 context 就不加环境条件" "$(grep -c '&environment=' "$tmp/env-ver2.log")" "0"

  echo "== 自检 41/41：核对率与跨度也按环境读（这边撤几次、漏没漏填，只算这边）"
  code=0
  KUBECTL="$fakes/kubectl" SILENCE_CMD="$fakes/silence.sh" SMOKE_CMD="$fakes/smoke.sh" \
    CURL="$fakes/curl" FAKE_LOG="$tmp/env-tgt1.log" FAKE_TARGET_LAST_HOPS=1 FAKE_REVISION_BEFORE=39 \
    "$0" --application order-service --rollback --rolled-back-to 41 \
    --order http://127.0.0.1:1 --alert-url http://127.0.0.1:18085 \
    --report-dir "$tmp/reports-env41" --ticket "$tmp/ticket-env41.md" \
    >"$tmp/env-tgt1.out" 2>&1 || code=$?
  assert_eq "核对率剧本退出 0" "$code" "0"
  assert_eq "当场报跨度按环境读（days=1）" \
    "$(grep -c 'rollback-targets?application=order-service&days=1&environment=athena-prod' "$tmp/env-tgt1.log")" "1"
  assert_eq "核对习惯按环境读（days=7）" \
    "$(grep -c 'rollback-targets?application=order-service&days=7&environment=athena-prod' "$tmp/env-tgt1.log")" "1"
  # 读不到 context 就不加条件：加了会把别的集群的漏填算到这张单上
  code=0
  KUBECTL="$fakes/kubectl" SILENCE_CMD="$fakes/silence.sh" SMOKE_CMD="$fakes/smoke.sh" \
    CURL="$fakes/curl" FAKE_LOG="$tmp/env-tgt2.log" FAKE_CONTEXT="" FAKE_TARGET_LAST_HOPS=1 \
    FAKE_REVISION_BEFORE=39 "$0" --application order-service --rollback --rolled-back-to 41 \
    --order http://127.0.0.1:1 --alert-url http://127.0.0.1:18085 \
    --report-dir "$tmp/reports-env41" >"$tmp/env-tgt2.out" 2>&1 || code=$?
  assert_eq "读不到 context 也退出 0" "$code" "0"
  assert_eq "读不到 context 就不加环境条件" "$(grep -c '&environment=' "$tmp/env-tgt2.log")" "0"

  echo "== 自检 42/42：存活时长也按环境读（别拿另一个集群的发布时间凑数）"
  code=0
  KUBECTL="$fakes/kubectl" SILENCE_CMD="$fakes/silence.sh" SMOKE_CMD="$fakes/smoke.sh" \
    CURL="$fakes/curl" FAKE_LOG="$tmp/env-sur1.log" FAKE_STATS_RELEASES=3 \
    FAKE_RELEASE_FINISHED="$(iso_ago 5)" \
    "$0" --application order-service --rollback --for 30m --skip-check \
    --report-dir "$tmp/reports-env42" --alert-url http://127.0.0.1:18085 \
    --ticket "$tmp/ticket-env42.md" >"$tmp/env-sur1.out" 2>&1 || code=$?
  assert_eq "存活时长按环境剧本退出 0" "$code" "0"
  assert_eq "存活时长按环境读（最近一条发布）" \
    "$(grep -c 'release/history?application=order-service&kind=release&limit=1&environment=athena-prod' "$tmp/env-sur1.log")" "1"
  assert_contains "本地这条发布照旧算得出" "$tmp/ticket-env42.md" "- 存活时长：5 分钟（发布收尾"
  # 按环境筛过是空的：说的是「这个环境没发过」，不是「监控里什么都没有」——后者会让人去查上报
  code=0
  KUBECTL="$fakes/kubectl" SILENCE_CMD="$fakes/silence.sh" SMOKE_CMD="$fakes/smoke.sh" \
    CURL="$fakes/curl" FAKE_LOG="$tmp/env-sur2.log" FAKE_STATS_RELEASES=3 FAKE_HISTORY_EMPTY=1 \
    "$0" --application order-service --rollback --for 30m --skip-check \
    --report-dir "$tmp/reports-env42" --alert-url http://127.0.0.1:18085 \
    --ticket "$tmp/ticket-env42b.md" >"$tmp/env-sur2.out" 2>&1 || code=$?
  assert_eq "环境里没记录也退出 0" "$code" "0"
  assert_contains "说的是这个环境没有" "$tmp/ticket-env42b.md" \
    "- 存活时长：算不出（athena-prod 上没有发布记录）"
  # 读不到 context 就不加条件：那时说的话也不该把「未知」当环境名写进单子
  code=0
  KUBECTL="$fakes/kubectl" SILENCE_CMD="$fakes/silence.sh" SMOKE_CMD="$fakes/smoke.sh" \
    CURL="$fakes/curl" FAKE_LOG="$tmp/env-sur3.log" FAKE_CONTEXT="" FAKE_STATS_RELEASES=3 \
    FAKE_HISTORY_EMPTY=1 \
    "$0" --application order-service --rollback --for 30m --skip-check \
    --report-dir "$tmp/reports-env42" --alert-url http://127.0.0.1:18085 \
    --ticket "$tmp/ticket-env42c.md" >"$tmp/env-sur3.out" 2>&1 || code=$?
  assert_eq "读不到 context 也退出 0" "$code" "0"
  assert_eq "读不到 context 就不加环境条件" "$(grep -c '&environment=' "$tmp/env-sur3.log")" "0"
  assert_contains "退回老说法" "$tmp/ticket-env42c.md" "- 存活时长：算不出（监控里没有发布记录）"

  echo "== 自检 43/43：报告链接也按环境（staging 的单子不许点开 prod 的报告）"
  code=0
  KUBECTL="$fakes/kubectl" SILENCE_CMD="$fakes/silence.sh" SMOKE_CMD="$fakes/smoke.sh" \
    CURL="$fakes/curl" FAKE_LOG="$tmp/env-last1.log" FAKE_REPORT_ID="" FAKE_STATS_RELEASES=3 \
    "$0" --application order-service --order http://127.0.0.1:1 --for 30m \
    --report-dir "$tmp/reports-env43" --alert-url http://127.0.0.1:18085 \
    --ticket "$tmp/ticket-env43.md" >"$tmp/env-last1.out" 2>&1 || code=$?
  assert_eq "报告链接按环境剧本退出 0" "$code" "0"
  assert_eq "单子上的报告原文带环境" \
    "$(grep -c 'release/last?application=order-service&environment=athena-prod' "$tmp/ticket-env43.md")" "1"
  # 读不到 context 就不加条件：加了永远 404，链接反而点不开了
  code=0
  KUBECTL="$fakes/kubectl" SILENCE_CMD="$fakes/silence.sh" SMOKE_CMD="$fakes/smoke.sh" \
    CURL="$fakes/curl" FAKE_LOG="$tmp/env-last2.log" FAKE_REPORT_ID="" FAKE_CONTEXT="" \
    FAKE_STATS_RELEASES=3 \
    "$0" --application order-service --order http://127.0.0.1:1 --for 30m \
    --report-dir "$tmp/reports-env43" --alert-url http://127.0.0.1:18085 \
    --ticket "$tmp/ticket-env43b.md" >"$tmp/env-last2.out" 2>&1 || code=$?
  assert_eq "读不到 context 也退出 0" "$code" "0"
  assert_eq "读不到 context 就不加环境条件" \
    "$(grep -c '&environment=' "$tmp/ticket-env43b.md")" "0"
  assert_eq "链接照旧指到最近一条" \
    "$(grep -c 'release/last?application=order-service' "$tmp/ticket-env43b.md")" "1"

  echo "== 自检 44/44：中间的发布也按环境读（revision 只在同一个集群里有先后）"
  code=0
  KUBECTL="$fakes/kubectl" SILENCE_CMD="$fakes/silence.sh" SMOKE_CMD="$fakes/smoke.sh" \
    CURL="$fakes/curl" FAKE_LOG="$tmp/env-gap1.log" FAKE_HISTORY_GAP=1 FAKE_STATS_RELEASES=3 \
    FAKE_IMAGE_BEFORE="registry/athena/order:1.2.0" FAKE_REVISION_BEFORE=39 \
    "$0" --application order-service --order http://127.0.0.1:1 --for 30m \
    --report-dir "$tmp/reports-env44" --alert-url http://127.0.0.1:18085 \
    --ticket "$tmp/ticket-env44.md" >"$tmp/env-gap1.out" 2>&1 || code=$?
  assert_eq "中间的发布按环境剧本退出 0" "$code" "0"
  assert_eq "中间的发布按环境读（limit=20）" \
    "$(grep -c 'release/history?application=order-service&kind=release&limit=20&environment=athena-prod' "$tmp/env-gap1.log")" "1"
  assert_contains "段内的照样列出来" "$tmp/ticket-env44.md" \
    "- 中间的发布：41 成功（order:1.3.1）｜40 失败（order:1.3.0）"
  # 读不到 context 就不加条件：加了会一条都查不到，单子会写「监控里没有 revision 40~41 的记录」
  code=0
  KUBECTL="$fakes/kubectl" SILENCE_CMD="$fakes/silence.sh" SMOKE_CMD="$fakes/smoke.sh" \
    CURL="$fakes/curl" FAKE_LOG="$tmp/env-gap2.log" FAKE_CONTEXT="" FAKE_HISTORY_GAP=1 \
    FAKE_STATS_RELEASES=3 FAKE_IMAGE_BEFORE="registry/athena/order:1.2.0" FAKE_REVISION_BEFORE=39 \
    "$0" --application order-service --order http://127.0.0.1:1 --for 30m \
    --report-dir "$tmp/reports-env44" --alert-url http://127.0.0.1:18085 \
    --ticket "$tmp/ticket-env44b.md" >"$tmp/env-gap2.out" 2>&1 || code=$?
  assert_eq "读不到 context 也退出 0" "$code" "0"
  assert_eq "读不到 context 就不加环境条件" "$(grep -c '&environment=' "$tmp/env-gap2.log")" "0"
  assert_contains "照样列得出中间那几次" "$tmp/ticket-env44b.md" "- 中间的发布：41 成功"

  echo "== 自检 45/45：横跳史查的是「那一版」，不是当前这版；也故意不按环境筛"
  # A：发布冒烟失败时，「若回滚」讲的是候选版 —— 翻的必须是候选版的回滚历史
  code=0
  KUBECTL="$fakes/kubectl" SILENCE_CMD="$fakes/silence.sh" SMOKE_CMD="$fakes/smoke.sh" \
    CURL="$fakes/curl" FAKE_LOG="$tmp/hist-cand.log" FAKE_SMOKE_EXIT=1 FAKE_ROLLBACK_REPEAT=2 \
    "$0" --application order-service --order http://127.0.0.1:1 \
    --report-dir "$tmp/reports-env45" --alert-url http://127.0.0.1:18085 \
    --ticket "$tmp/ticket-env45.md" >"$tmp/hist-cand.out" 2>&1 || code=$?
  assert_eq "候选横跳史剧本退出 1（冒烟没过）" "$code" "1"
  assert_eq "翻的是候选那一版（1.3.1）的回滚历史" \
    "$(grep -c 'history?application=order-service&kind=rollback&image=registry%2Fathena%2Forder%3A1.3.1&limit=5' "$tmp/hist-cand.log")" "1"
  assert_eq "不是当前这版（1.4.0）的" \
    "$(grep -c 'kind=rollback&image=registry%2Fathena%2Forder%3A1.4.0' "$tmp/hist-cand.log")" "0"
  assert_contains "单子把两个事实写在同一句" "$tmp/ticket-env45.md" \
    "- 若回滚：order:1.3.1（它上次是成功的）；这版以前也被退回来过 2 次"
  # B：回滚单讲的是「刚退回去的那版」，翻的必须是它
  code=0
  KUBECTL="$fakes/kubectl" SILENCE_CMD="$fakes/silence.sh" SMOKE_CMD="$fakes/smoke.sh" \
    CURL="$fakes/curl" FAKE_LOG="$tmp/hist-back.log" FAKE_ROLLBACK_REPEAT=2 \
    "$0" --application order-service --rollback --skip-check --for 30m \
    --report-dir "$tmp/reports-env45" --alert-url http://127.0.0.1:18085 \
    --ticket "$tmp/ticket-env45b.md" >"$tmp/hist-back.out" 2>&1 || code=$?
  assert_eq "回滚单横跳史剧本退出 0" "$code" "0"
  assert_eq "回滚单翻的是退回去那一版（1.4.0）" \
    "$(grep -c 'kind=rollback&image=registry%2Fathena%2Forder%3A1.4.0&limit=5' "$tmp/hist-back.log")" "1"
  # C：这一处故意不按环境筛（被打回次数是「这个镜像」的属性，跨集群同样是证据）。
  #    谁要是顺手拼上 env_param，这条会红——先想清楚要回答的是哪个问题再改
  assert_eq "横跳史故意不带环境条件" \
    "$(grep -c 'kind=rollback&image=registry%2Fathena%2Forder%3A1.3.1&limit=5&environment=' "$tmp/hist-cand.log")" "0"

  echo "== 自检 46/46：只读体检 --status（不发布、不静默、不写单）"
  # A：四个读口都通 → 前五行话说清「现在什么状态」（第六行结构体检见 47/47）
  code=0
  KUBECTL="$fakes/kubectl" CURL="$fakes/curl" FAKE_LOG="$tmp/status.log" \
    FAKE_RELEASE_FINISHED=3h FAKE_STATS_RELEASES=5 FAKE_STATS_FAILED=2 FAKE_STATS_ROLLBACKS=1 \
    FAKE_VERSIONS_OK=1 FAKE_VERSIONS_EARLIER=2 \
    FAKE_TARGET_ROLLBACKS=5 FAKE_TARGET_CHECKED=3 FAKE_TARGET_UNFILLED=2 FAKE_TARGET_LAST_UNFILLED=2d \
    "$0" --application order-service --status --alert-url http://127.0.0.1:18085 \
    >"$tmp/status.out" 2>&1 || code=$?
  assert_eq "体检退出 0" "$code" "0"
  assert_contains "最近一版：镜像 + revision + 成败 + 多久以前" "$tmp/status.out" \
    "- 最近一次发布：order:1.4.0（revision 42）成功，3 小时前"
  assert_contains "近 7 天与单子同一口径" "$tmp/status.out" \
    "- 近 7 天：近 7 天发了 5 次，2 次没过（成功率 60%），撤过 1 次"
  assert_contains "台账走回滚单同一个入口" "$tmp/status.out" \
    "- 台账（30 天）：order:1.4.0 上次发布成功（发过 3 次，1 次失败）；还能再退 2 个版本"
  assert_contains "回滚核对读的是历史，不被「本次没进监控」挡掉" "$tmp/status.out" \
    "- 回滚核对：近 7 天撤过 5 次，3 次填了目标（上次漏填 2 天前）"
  assert_eq "体检不建静默、不冒烟" "$(grep -c -E 'silence|smoke' "$tmp/status.log")" "0"
  assert_eq "四个读口都按环境筛" "$(grep -c '&environment=athena-prod' "$tmp/status.log")" "4"
  # B：没配 --alert-url 直接说清缺什么，一次都不请求
  code=0
  KUBECTL="$fakes/kubectl" CURL="$fakes/curl" FAKE_LOG="$tmp/status-none.log" \
    "$0" --application order-service --status >"$tmp/status-none.out" 2>&1 || code=$?
  assert_eq "体检缺 --alert-url 退出 2" "$code" "2"
  assert_contains "说清缺什么" "$tmp/status-none.out" "--status 需要 --alert-url"
  # C：四个读口全读不到 → 每行都写「算不出」，退出码仍是 0（看状态失败不该像出错）
  code=0
  KUBECTL="$fakes/kubectl" CURL="$fakes/curl" FAKE_LOG="$tmp/status-fail.log" \
    FAKE_HISTORY_CURL_EXIT=1 FAKE_STATS_CURL_EXIT=1 FAKE_TARGET_CURL_EXIT=1 \
    "$0" --application order-service --status --alert-url http://127.0.0.1:18085 \
    >"$tmp/status-fail.out" 2>&1 || code=$?
  assert_eq "读不到也退出 0" "$code" "0"
  assert_contains "最近一版算不出" "$tmp/status-fail.out" "- 最近一次发布：算不出（读不到 /release/history）"
  assert_contains "近 7 天算不出" "$tmp/status-fail.out" "- 近 7 天：算不出（读不到 /release/stats）"
  assert_contains "台账不拿别的版本凑" "$tmp/status-fail.out" "- 台账（30 天）：没读到最近一版，台账无从查"
  assert_contains "回滚核对不编数" "$tmp/status-fail.out" \
    "- 回滚核对：近 7 天没撤过（或读不到 /release/rollback-targets）"
  # D：体检和回滚是两件事，同时给就是用法错误（别让人以为「顺手撤一下」）
  code=0
  KUBECTL="$fakes/kubectl" CURL="$fakes/curl" FAKE_LOG="$tmp/status-both.log" \
    "$0" --application order-service --status --rollback --alert-url http://127.0.0.1:18085 \
    >"$tmp/status-both.out" 2>&1 || code=$?
  assert_eq "--status 与 --rollback 同时给退出 2" "$code" "2"
  assert_contains "说清这两件事不能一起做" "$tmp/status-both.out" "不能和 --rollback 一起用"
  # E：--dry-run 对体检没有意义（它本来就只读），照常读——否则台账那行只剩「查不到（dry-run）」
  code=0
  KUBECTL="$fakes/kubectl" CURL="$fakes/curl" FAKE_LOG="$tmp/status-dry.log" \
    FAKE_VERSIONS_OK=1 FAKE_VERSIONS_EARLIER=2 \
    "$0" --application order-service --status --dry-run --alert-url http://127.0.0.1:18085 \
    >"$tmp/status-dry.out" 2>&1 || code=$?
  assert_eq "体检 + --dry-run 也退出 0" "$code" "0"
  assert_contains "--dry-run 下台账照样读出来" "$tmp/status-dry.out" \
    "- 台账（30 天）：order:1.4.0 上次发布成功"

  echo "== 自检 47/47：体检里那一行「结构体检」（脚本改了没人跑 ALTER 要到得了值班这一步）"
  # A：默认索引在位。这条读口故意不按环境筛——库级事实，按环境筛只会筛出假差异
  code=0
  KUBECTL="$fakes/kubectl" CURL="$fakes/curl" FAKE_LOG="$tmp/schema-ok.log" \
    "$0" --application order-service --status --alert-url http://127.0.0.1:18085 \
    >"$tmp/schema-ok.out" 2>&1 || code=$?
  assert_eq "结构体检剧本退出 0" "$code" "0"
  assert_contains "在位就说在位" "$tmp/schema-ok.out" "- 结构体检：OK（idx_release_image 在位）"
  assert_eq "结构体检只问一次" "$(grep -c 'release/schema' "$tmp/schema-ok.log")" "1"
  assert_eq "这条读口不带 environment（库级事实）" \
    "$(grep 'release/schema' "$tmp/schema-ok.log" | grep -c 'environment=')" "0"
  # B：缺索引 → 把那句能直接粘的 ALTER 摆出来，别只报「缺」
  code=0
  KUBECTL="$fakes/kubectl" CURL="$fakes/curl" FAKE_LOG="$tmp/schema-missing.log" FAKE_SCHEMA_STATE=MISSING \
    "$0" --application order-service --status --alert-url http://127.0.0.1:18085 \
    >"$tmp/schema-missing.out" 2>&1 || code=$?
  assert_eq "缺索引也退出 0" "$code" "0"
  assert_contains "说清缺什么、会退化成什么样" "$tmp/schema-missing.out" \
    "- 结构体检：缺 idx_release_image（按镜像查记录会退回全表扫）"
  assert_contains "顺手给能直接粘的 ALTER" "$tmp/schema-missing.out" \
    "粘这句：ALTER TABLE release_record ADD KEY idx_release_image (image_tag, kind);"
  # C：查不动（表还没建）→ 说清为什么，不叫人去 ALTER 一张不存在的表
  code=0
  KUBECTL="$fakes/kubectl" CURL="$fakes/curl" FAKE_LOG="$tmp/schema-unknown.log" FAKE_SCHEMA_STATE=UNKNOWN \
    "$0" --application order-service --status --alert-url http://127.0.0.1:18085 \
    >"$tmp/schema-unknown.out" 2>&1 || code=$?
  assert_eq "查不动也退出 0" "$code" "0"
  assert_contains "把原因带出来" "$tmp/schema-unknown.out" \
    "- 结构体检：没查成（release_record 表不存在），表可能还没建"
  assert_eq "查不动就别给 ALTER" "$(grep -c '粘这句' "$tmp/schema-unknown.out")" "0"
  # D：连 alert-service 都读不到 → 写「算不出」，退出码仍是 0
  code=0
  KUBECTL="$fakes/kubectl" CURL="$fakes/curl" FAKE_LOG="$tmp/schema-fail.log" FAKE_SCHEMA_CURL_EXIT=1 \
    "$0" --application order-service --status --alert-url http://127.0.0.1:18085 \
    >"$tmp/schema-fail.out" 2>&1 || code=$?
  assert_eq "读不到也退出 0" "$code" "0"
  assert_contains "结构体检算不出就说算不出" "$tmp/schema-fail.out" \
    "- 结构体检：算不出（读不到 /release/schema）"

  echo "== 自检 48/48：一次看一组服务（--services）"
  # A：三个服务都通。结构体检只该问一次——组内同库，读两次既浪费又会出现「前半缺、后半在位」
  code=0
  KUBECTL="$fakes/kubectl" CURL="$fakes/curl" FAKE_LOG="$tmp/group-ok.log" \
    FAKE_STATS_RELEASES=5 FAKE_STATS_FAILED=2 FAKE_STATS_ROLLBACKS=1 \
    "$0" --status --services order-service,stock-service,point-service \
    --alert-url http://127.0.0.1:18085 >"$tmp/group-ok.out" 2>&1 || code=$?
  assert_eq "一组服务退出 0" "$code" "0"
  assert_contains "标题说清是几个服务" "$tmp/group-ok.out" "== 状态：3 个服务（ns=athena）"
  assert_eq "每个服务一段" "$(grep -c '^-- .*-service$' "$tmp/group-ok.out")" "3"
  assert_eq "结构体检三个服务写同一句" \
    "$(grep -c '^   - 结构体检：OK（idx_release_image 在位）$' "$tmp/group-ok.out")" "3"
  assert_eq "结构体检只问一次（库级事实）" "$(grep -c 'release/schema' "$tmp/group-ok.log")" "1"
  # 每服务四个读口（history / stats / versions / targets）都按环境筛：3 × 4
  assert_eq "每个服务的读口都按环境筛" "$(grep -c '&environment=athena-prod' "$tmp/group-ok.log")" "12"
  assert_contains "汇总三个数加起来是 3" "$tmp/group-ok.out" \
    "== 汇总：3 个服务 · 最近一版 3 个读到、0 个还没发过、0 个算不出 · 结构体检 OK（idx_release_image 在位）"
  # 三个服务都是 1.4.0：整组是同一批发的，不多一行
  assert_eq "版本都齐时不说话" "$(grep -c '版本对不齐' "$tmp/group-ok.out")" "0"

  # B：组里有一个从没发过版——逐个敲时最容易漏掉的就是它
  code=0
  KUBECTL="$fakes/kubectl" CURL="$fakes/curl" FAKE_LOG="$tmp/group-none.log" \
    FAKE_STATS_RELEASES=5 FAKE_STATS_FAILED=2 FAKE_EMPTY_APP=stock-service \
    "$0" --status --services order-service,stock-service,point-service \
    --alert-url http://127.0.0.1:18085 >"$tmp/group-none.out" 2>&1 || code=$?
  assert_eq "有没发过的也退出 0" "$code" "0"
  assert_contains "没发过就说没发过" "$tmp/group-none.out" "- 最近一次发布：还没发过（监控里没有发布记录）"
  # 这行不能写「读不到 /release/stats」：stats 答的是 0 次，把人往查链路上带是错的
  assert_contains "近 7 天不冒充读不到" "$tmp/group-none.out" "- 近 7 天：还没发过，没什么可算的"
  assert_contains "汇总里单独点出没发过的" "$tmp/group-none.out" \
    "== 汇总：3 个服务 · 最近一版 2 个读到、1 个还没发过、0 个算不出"
  # 只剩两个能比的、版本还一样：不算「对不齐」（还没发过那件事汇总已经说了）
  assert_eq "少一个可比的也不报对不齐" "$(grep -c '版本对不齐' "$tmp/group-none.out")" "0"

  # C：组里有一个连不上——只有它那几行写算不出，其余服务读数照旧
  code=0
  KUBECTL="$fakes/kubectl" CURL="$fakes/curl" FAKE_LOG="$tmp/group-fail.log" \
    FAKE_STATS_RELEASES=5 FAKE_STATS_FAILED=2 FAKE_FAIL_APP=point-service \
    "$0" --status --services order-service,stock-service,point-service \
    --alert-url http://127.0.0.1:18085 >"$tmp/group-fail.out" 2>&1 || code=$?
  assert_eq "有读不到的也退出 0" "$code" "0"
  assert_contains "读不到的写算不出" "$tmp/group-fail.out" "- 最近一次发布：算不出（读不到 /release/history）"
  assert_eq "另外两个照常读到" \
    "$(grep -c '^   - 最近一次发布：order:1.4.0（revision 42）成功' "$tmp/group-fail.out")" "2"
  assert_contains "汇总里单独点出算不出的" "$tmp/group-fail.out" \
    "== 汇总：3 个服务 · 最近一版 2 个读到、0 个还没发过、1 个算不出"

  # D：结构体检缺索引——每个服务那行只写短话，ALTER 只在汇总里给一次（打三遍像要跑三次）
  code=0
  KUBECTL="$fakes/kubectl" CURL="$fakes/curl" FAKE_LOG="$tmp/group-missing.log" \
    FAKE_STATS_RELEASES=5 FAKE_STATS_FAILED=2 FAKE_SCHEMA_STATE=MISSING \
    "$0" --status --services order-service,stock-service,point-service \
    --alert-url http://127.0.0.1:18085 >"$tmp/group-missing.out" 2>&1 || code=$?
  assert_eq "缺索引也退出 0" "$code" "0"
  assert_eq "每个服务那行只写短话" \
    "$(grep -c '^   - 结构体检：缺 idx_release_image$' "$tmp/group-missing.out")" "3"
  assert_eq "ALTER 只在汇总里给一次" "$(grep -c '粘这句' "$tmp/group-missing.out")" "1"
  assert_contains "ALTER 全文在汇总里" "$tmp/group-missing.out" \
    "ALTER TABLE release_record ADD KEY idx_release_image (image_tag, kind);"

  # F：组里版本对不齐——一次发布通常整组一起发，有一个还停在旧版本说明那次漏了它
  code=0
  KUBECTL="$fakes/kubectl" CURL="$fakes/curl" FAKE_LOG="$tmp/group-tag.log" \
    FAKE_STATS_RELEASES=5 FAKE_STATS_FAILED=2 \
    FAKE_TAGS="stock-service=stock:1.3.1" FAKE_REVS="stock-service=39" \
    "$0" --status --services order-service,stock-service,point-service \
    --alert-url http://127.0.0.1:18085 >"$tmp/group-tag.out" 2>&1 || code=$?
  assert_eq "版本对不齐也退出 0" "$code" "0"
  assert_contains "说清谁落后" "$tmp/group-tag.out" \
    "   版本对不齐：order-service 1.4.0（revision 42）｜stock-service 1.3.1（revision 39）｜point-service 1.4.0（revision 42）"
  assert_eq "对不齐只说一次" "$(grep -c '版本对不齐' "$tmp/group-tag.out")" "1"
  # digest 发布时 tag 里没有版本号，和 revision 一样比不了：宁可不说话，也不报一条假的不齐
  code=0
  KUBECTL="$fakes/kubectl" CURL="$fakes/curl" FAKE_LOG="$tmp/group-digest.log" \
    FAKE_STATS_RELEASES=5 \
    FAKE_TAGS="order-service=order@sha256:aaaa1111" \
    "$0" --status --services order-service,stock-service \
    --alert-url http://127.0.0.1:18085 >"$tmp/group-digest.out" 2>&1 || code=$?
  assert_eq "digest 也退出 0" "$code" "0"
  assert_eq "digest 不比版本（比了就是假警报）" "$(grep -c '版本对不齐' "$tmp/group-digest.out")" "0"

  # E：用法错误——一组与一个不能混，--services 也不能用在发布/回滚上
  code=0
  KUBECTL="$fakes/kubectl" CURL="$fakes/curl" FAKE_LOG="$tmp/group-both.log" \
    "$0" --application order-service --status --services order-service,stock-service \
    --alert-url http://127.0.0.1:18085 >"$tmp/group-both.out" 2>&1 || code=$?
  assert_eq "--application 与 --services 同给退出 2" "$code" "2"
  assert_contains "说清二选一" "$tmp/group-both.out" "只能给一个"
  code=0
  KUBECTL="$fakes/kubectl" CURL="$fakes/curl" FAKE_LOG="$tmp/group-nostatus.log" \
    "$0" --services order-service,stock-service --alert-url http://127.0.0.1:18085 \
    >"$tmp/group-nostatus.out" 2>&1 || code=$?
  assert_eq "--services 不给 --status 退出 2" "$code" "2"
  assert_contains "说清只能配合 --status" "$tmp/group-nostatus.out" "只能和 --status 一起用"
  code=0
  KUBECTL="$fakes/kubectl" CURL="$fakes/curl" FAKE_LOG="$tmp/group-empty.log" \
    "$0" --status --services ",,," --alert-url http://127.0.0.1:18085 \
    >"$tmp/group-empty.out" 2>&1 || code=$?
  assert_eq "全是逗号退出 2（不能「0 个服务都正常」）" "$code" "2"
  assert_contains "说清清单里没有名字" "$tmp/group-empty.out" "里没有服务名"
  many="s1"
  for _i in 2 3 4 5 6 7 8 9 10 11 12 13 14 15 16 17 18 19 20 21 22 23; do
    many="${many},s${_i}"
  done
  code=0
  KUBECTL="$fakes/kubectl" CURL="$fakes/curl" FAKE_LOG="$tmp/group-many.log" \
    "$0" --status --services "$many" --alert-url http://127.0.0.1:18085 \
    >"$tmp/group-many.out" 2>&1 || code=$?
  assert_eq "超过 20 个退出 2" "$code" "2"
  assert_contains "说清上限" "$tmp/group-many.out" "最多 20 个服务"
  # 去重：同一个服务写三遍只算一个，否则汇总里「3 个服务」只有 1 个是真的
  code=0
  KUBECTL="$fakes/kubectl" CURL="$fakes/curl" FAKE_LOG="$tmp/group-dup.log" \
    FAKE_STATS_RELEASES=5 \
    "$0" --status --services "order-service, order-service ,order-service" \
    --alert-url http://127.0.0.1:18085 >"$tmp/group-dup.out" 2>&1 || code=$?
  assert_eq "重复的也退出 0" "$code" "0"
  assert_contains "去重后只算一个服务" "$tmp/group-dup.out" "== 状态：1 个服务（ns=athena）"
  assert_eq "同一个服务不打两遍" "$(grep -c '^-- order-service$' "$tmp/group-dup.out")" "1"

  echo "== 自检 49/49：发布单记一行「同批版本」（漏发第二天复盘才想起来）"
  # A：这一批里 order 刚发完、stock 还停在 1.3.1 → 单子列明细，一眼看出谁落后
  code=0
  KUBECTL="$fakes/kubectl" SILENCE_CMD="$fakes/silence.sh" SMOKE_CMD="$fakes/smoke.sh" \
    CURL="$fakes/curl" FAKE_LOG="$tmp/batch-a.log" \
    FAKE_TAGS="stock-service=stock:1.3.1" FAKE_REVS="stock-service=39" \
    "$0" --application order-service --for 30m --order http://127.0.0.1:1 \
    --report-dir "$rdir" --alert-url http://127.0.0.1:18085 --ticket "$tmp/ticket-batch-a.md" \
    --batch order-service,stock-service >"$tmp/batch-a.out" 2>&1 || code=$?
  assert_eq "带 --batch 发布退出 0" "$code" "0"
  assert_contains "单子写清这一批各自是什么版本" "$tmp/ticket-batch-a.md" \
    "- 同批版本：order-service 1.4.0（revision 42）｜stock-service 1.3.1（revision 39）"
  # 两个服务各问一次 + 发布流程自己补「上次发布」那次 = 3
  assert_eq "每个服务各查一次最近一条" "$(grep -c 'kind=release&limit=1' "$tmp/batch-a.log")" "3"
  assert_contains "同批那条也按环境筛" "$tmp/batch-a.log" \
    "application=stock-service&kind=release&limit=1&environment=athena-prod"
  # B：整批都在 1.4.0 → 不列明细，一句话说「都是几」
  code=0
  KUBECTL="$fakes/kubectl" SILENCE_CMD="$fakes/silence.sh" SMOKE_CMD="$fakes/smoke.sh" \
    CURL="$fakes/curl" FAKE_LOG="$tmp/batch-b.log" \
    "$0" --application order-service --for 30m --order http://127.0.0.1:1 \
    --report-dir "$rdir" --alert-url http://127.0.0.1:18085 --ticket "$tmp/ticket-batch-b.md" \
    --batch order-service,point-service >"$tmp/batch-b.out" 2>&1 || code=$?
  assert_eq "整批一致也退出 0" "$code" "0"
  assert_contains "一致就说都是几" "$tmp/ticket-batch-b.md" "- 同批版本：这批 2 个服务都是 1.4.0"
  # C：这一批里有一个还没发过版 → 明细里点名，别写成「读不到」
  code=0
  KUBECTL="$fakes/kubectl" SILENCE_CMD="$fakes/silence.sh" SMOKE_CMD="$fakes/smoke.sh" \
    CURL="$fakes/curl" FAKE_LOG="$tmp/batch-c.log" FAKE_EMPTY_APP=point-service \
    "$0" --application order-service --for 30m --order http://127.0.0.1:1 \
    --report-dir "$rdir" --alert-url http://127.0.0.1:18085 --ticket "$tmp/ticket-batch-c.md" \
    --batch order-service,point-service >"$tmp/batch-c.out" 2>&1 || code=$?
  assert_contains "还没发过的点名" "$tmp/ticket-batch-c.md" "point-service 还没发过"
  # D：用法错误——--batch 不含自己要发的那个最危险（记的是别人那一批），必须拦住
  code=0
  KUBECTL="$fakes/kubectl" SILENCE_CMD="$fakes/silence.sh" SMOKE_CMD="$fakes/smoke.sh" \
    CURL="$fakes/curl" FAKE_LOG="$tmp/batch-d.log" \
    "$0" --application point-service --for 30m --order http://127.0.0.1:1 \
    --report-dir "$rdir" --alert-url http://127.0.0.1:18085 --ticket "$tmp/ticket-batch-d.md" \
    --batch order-service,stock-service >"$tmp/batch-d.out" 2>&1 || code=$?
  assert_eq "--batch 不含 --application 退出 2" "$code" "2"
  assert_contains "说清记错批了" "$tmp/batch-d.out" "要包含 --application"
  code=0
  KUBECTL="$fakes/kubectl" CURL="$fakes/curl" FAKE_LOG="$tmp/batch-e.log" \
    "$0" --status --batch order-service,stock-service --alert-url http://127.0.0.1:18085 \
    >"$tmp/batch-e.out" 2>&1 || code=$?
  assert_eq "--batch 配 --status 退出 2" "$code" "2"
  assert_contains "指路 --services" "$tmp/batch-e.out" "看一组状态请用 --services"
  code=0
  KUBECTL="$fakes/kubectl" CURL="$fakes/curl" FAKE_LOG="$tmp/batch-f.log" \
    "$0" --application order-service --rollback --batch order-service,stock-service \
    --alert-url http://127.0.0.1:18085 >"$tmp/batch-f.out" 2>&1 || code=$?
  assert_eq "--batch 配 --rollback 退出 2" "$code" "2"
  assert_contains "说清只用在发布上" "$tmp/batch-f.out" "只用在发布上"
  # E：没配 --alert-url 就没记录可读 → 这一行不写（发布照常成功，不编数）
  code=0
  KUBECTL="$fakes/kubectl" SILENCE_CMD="$fakes/silence.sh" SMOKE_CMD="$fakes/smoke.sh" \
    CURL="$fakes/curl" FAKE_LOG="$tmp/batch-g.log" \
    "$0" --application order-service --for 30m --order http://127.0.0.1:1 \
    --report-dir "$rdir" --ticket "$tmp/ticket-batch-g.md" \
    --batch order-service,stock-service >"$tmp/batch-g.out" 2>&1 || code=$?
  assert_eq "没配监控也照常发布" "$code" "0"
  assert_eq "读不到记录就不写这行" "$(grep -c '同批版本' "$tmp/ticket-batch-g.md")" "0"

  echo "== 自检 50/50：批次号（--batch-no）进单子、进上报、收尾说「这一批到哪了」"
  # A：这一批里 stock 还没发 → 一句点名，单子写批次号，上报也带批次号
  code=0
  KUBECTL="$fakes/kubectl" SILENCE_CMD="$fakes/silence.sh" SMOKE_CMD="$fakes/smoke.sh" \
    CURL="$fakes/curl" FAKE_LOG="$tmp/bno-a.log" FAKE_BATCH_MODE=partial \
    "$0" --application order-service --for 30m --order http://127.0.0.1:1 \
    --report-dir "$rdir" --alert-url http://127.0.0.1:18085 --ticket "$tmp/ticket-bno-a.md" \
    --batch order-service,stock-service --batch-no CHG-20261222-01 \
    >"$tmp/bno-a.out" 2>&1 || code=$?
  assert_eq "带 --batch-no 发布退出 0" "$code" "0"
  assert_contains "单子写批次号" "$tmp/ticket-bno-a.md" "- 批次：CHG-20261222-01"
  # 断言落在 POST /release/report 那一行上：按批查的 URL 里也有 batchNo，混着看会假绿
  assert_eq "上报带批次号" "$(grep '/release/report' "$tmp/bno-a.log" | grep -c 'batchNo=CHG-20261222-01')" "1"
  assert_contains "收尾点名还没发的那个" "$tmp/bno-a.out" \
    "== 这批（CHG-20261222-01）：2 个服务 1 个已发、1 个还没发（stock-service）"
  assert_contains "按批查也拼了环境" "$tmp/bno-a.log" \
    "release/batch?batchNo=CHG-20261222-01&applications=order-service%2Cstock-service&environment=athena-prod"
  # B：整批都发完 → 一句话，不点名
  code=0
  KUBECTL="$fakes/kubectl" SILENCE_CMD="$fakes/silence.sh" SMOKE_CMD="$fakes/smoke.sh" \
    CURL="$fakes/curl" FAKE_LOG="$tmp/bno-b.log" \
    "$0" --application order-service --for 30m --order http://127.0.0.1:1 \
    --report-dir "$rdir" --alert-url http://127.0.0.1:18085 --ticket "$tmp/ticket-bno-b.md" \
    --batch order-service,stock-service --batch-no CHG-20261222-01 \
    >"$tmp/bno-b.out" 2>&1 || code=$?
  assert_contains "都发完就说都发完了" "$tmp/bno-b.out" "== 这批（CHG-20261222-01）：2 个服务都发完了"
  # C：都发了但有一个没过 → 别把「发完」说成「没事」
  code=0
  KUBECTL="$fakes/kubectl" SILENCE_CMD="$fakes/silence.sh" SMOKE_CMD="$fakes/smoke.sh" \
    CURL="$fakes/curl" FAKE_LOG="$tmp/bno-c.log" FAKE_BATCH_MODE=failed \
    "$0" --application order-service --for 30m --order http://127.0.0.1:1 \
    --report-dir "$rdir" --alert-url http://127.0.0.1:18085 --ticket "$tmp/ticket-bno-c.md" \
    --batch order-service,stock-service --batch-no CHG-20261222-01 \
    >"$tmp/bno-c.out" 2>&1 || code=$?
  assert_contains "发完了但没过要说出来" "$tmp/bno-c.out" "== 这批（CHG-20261222-01）：2 个服务都发完了，其中 1 个没过"
  # D：只给 --batch-no 不给 --batch → 只上报、不打「这批」那句（不知道本该有谁就不能说都发完了）
  code=0
  KUBECTL="$fakes/kubectl" SILENCE_CMD="$fakes/silence.sh" SMOKE_CMD="$fakes/smoke.sh" \
    CURL="$fakes/curl" FAKE_LOG="$tmp/bno-d.log" \
    "$0" --application order-service --for 30m --order http://127.0.0.1:1 \
    --report-dir "$rdir" --alert-url http://127.0.0.1:18085 --ticket "$tmp/ticket-bno-d.md" \
    --batch-no CHG-20261222-02 >"$tmp/bno-d.out" 2>&1 || code=$?
  assert_eq "只给批次号也照常发布" "$code" "0"
  assert_eq "只给批次号也上报" "$(grep '/release/report' "$tmp/bno-d.log" | grep -c 'batchNo=CHG-20261222-02')" "1"
  assert_eq "没有清单就不打这批那句" "$(grep -c '== 这批' "$tmp/bno-d.out")" "0"
  assert_eq "没清单就别去查整批" "$(grep -c '/release/batch' "$tmp/bno-d.log")" "0"
  # E：读不到 / 回执没带清单 → 只 warn，发布照样算成功
  code=0
  KUBECTL="$fakes/kubectl" SILENCE_CMD="$fakes/silence.sh" SMOKE_CMD="$fakes/smoke.sh" \
    CURL="$fakes/curl" FAKE_LOG="$tmp/bno-e.log" FAKE_BATCH_CURL_EXIT=1 \
    "$0" --application order-service --for 30m --order http://127.0.0.1:1 \
    --report-dir "$rdir" --alert-url http://127.0.0.1:18085 --ticket "$tmp/ticket-bno-e.md" \
    --batch order-service,stock-service --batch-no CHG-20261222-01 \
    >"$tmp/bno-e.out" 2>&1 || code=$?
  assert_eq "读不到整批也照样成功" "$code" "0"
  assert_contains "读不到只提醒" "$tmp/bno-e.out" "这批到底发全没有读不到"
  assert_eq "读不到就不编这句" "$(grep -c '== 这批' "$tmp/bno-e.out")" "0"
  code=0
  KUBECTL="$fakes/kubectl" SILENCE_CMD="$fakes/silence.sh" SMOKE_CMD="$fakes/smoke.sh" \
    CURL="$fakes/curl" FAKE_LOG="$tmp/bno-f.log" FAKE_BATCH_MODE=thin \
    "$0" --application order-service --for 30m --order http://127.0.0.1:1 \
    --report-dir "$rdir" --alert-url http://127.0.0.1:18085 --ticket "$tmp/ticket-bno-f.md" \
    --batch order-service,stock-service --batch-no CHG-20261222-01 \
    >"$tmp/bno-f.out" 2>&1 || code=$?
  assert_eq "老服务端回执也照样成功" "$code" "0"
  assert_contains "回执没清单就说跳过" "$tmp/bno-f.out" "回执里没有应有的服务清单"
  # F：用法错误——三种都不许悄悄放过
  code=0
  KUBECTL="$fakes/kubectl" CURL="$fakes/curl" FAKE_LOG="$tmp/bno-g.log" \
    "$0" --status --batch-no CHG-20261222-01 --alert-url http://127.0.0.1:18085 \
    >"$tmp/bno-g.out" 2>&1 || code=$?
  assert_eq "--batch-no 配 --status 退出 2" "$code" "2"
  assert_contains "指路 --services" "$tmp/bno-g.out" "看一组状态请用 --services"
  code=0
  KUBECTL="$fakes/kubectl" CURL="$fakes/curl" FAKE_LOG="$tmp/bno-h.log" \
    "$0" --application order-service --rollback --batch-no CHG-20261222-01 \
    --alert-url http://127.0.0.1:18085 >"$tmp/bno-h.out" 2>&1 || code=$?
  assert_eq "--batch-no 配 --rollback 退出 2" "$code" "2"
  assert_contains "说清只用在发布上" "$tmp/bno-h.out" "只用在发布上"
  code=0
  KUBECTL="$fakes/kubectl" CURL="$fakes/curl" FAKE_LOG="$tmp/bno-i.log" \
    "$0" --application order-service --for 30m --order http://127.0.0.1:1 \
    --report-dir "$rdir" --alert-url http://127.0.0.1:18085 --ticket "$tmp/ticket-bno-i.md" \
    --batch-no "$(printf 'x%.0s' $(seq 1 65))" >"$tmp/bno-i.out" 2>&1 || code=$?
  assert_eq "批次号超 64 字符退出 2" "$code" "2"
  assert_contains "说清那是变更单号不是备注" "$tmp/bno-i.out" "变更单号，不是备注"

  echo "== 自检 51/51：值班按批看一组（--status --services 带 --batch-no，汇总下多说一句）"
  # A：这一批里 stock 还没发 → 汇总下面点它的名；仍是只读，不许上报、不许建静默
  code=0
  KUBECTL="$fakes/kubectl" CURL="$fakes/curl" FAKE_LOG="$tmp/sbno-a.log" FAKE_BATCH_MODE=partial \
    "$0" --status --services order-service,stock-service --batch-no CHG-20261222-01 \
    --alert-url http://127.0.0.1:18085 >"$tmp/sbno-a.out" 2>&1 || code=$?
  assert_eq "按批体检退出 0" "$code" "0"
  assert_contains "汇总下面点名还没发的" "$tmp/sbno-a.out" \
    "   - 这批（CHG-20261222-01）：2 个服务 1 个已发、1 个还没发（stock-service）"
  # 清单来自 --services（去重后），地址要按编码后的样子比——逗号会被 url_encode 编成 %2C
  assert_contains "按批查拼的是这一组服务" "$tmp/sbno-a.log" \
    "release/batch?batchNo=CHG-20261222-01&applications=order-service%2Cstock-service&environment=athena-prod"
  assert_eq "按批体检不上报" "$(grep -c '/release/report' "$tmp/sbno-a.log")" "0"
  # 顺序：这批那行要在「汇总」之后、也要在「版本对不齐」之前（有对不齐时才有意义，这里先钉汇总）
  assert_eq "这批那行在汇总之后" \
    "$(awk '/^== 汇总/{a=NR} /- 这批（/{b=NR} END{print (a && b && a < b) ? "在" : "不在"}' "$tmp/sbno-a.out")" "在"
  # B：整批都发完 → 一句话，不点名
  code=0
  KUBECTL="$fakes/kubectl" CURL="$fakes/curl" FAKE_LOG="$tmp/sbno-b.log" \
    "$0" --status --services order-service,stock-service --batch-no CHG-20261222-01 \
    --alert-url http://127.0.0.1:18085 >"$tmp/sbno-b.out" 2>&1 || code=$?
  assert_contains "都发完就一句话" "$tmp/sbno-b.out" "   - 这批（CHG-20261222-01）：2 个服务都发完了"
  # C：读不到整批 → 写算不出、退出 0（和其它读数一个口径）
  code=0
  KUBECTL="$fakes/kubectl" CURL="$fakes/curl" FAKE_LOG="$tmp/sbno-c.log" FAKE_BATCH_CURL_EXIT=1 \
    "$0" --status --services order-service,stock-service --batch-no CHG-20261222-01 \
    --alert-url http://127.0.0.1:18085 >"$tmp/sbno-c.out" 2>&1 || code=$?
  assert_eq "读不到也退出 0" "$code" "0"
  assert_contains "读不到写算不出" "$tmp/sbno-c.out" \
    "   - 这批（CHG-20261222-01）：算不出（读不到 /release/batch）"
  # D：不给 --batch-no → 一个字都不多说，也不去查整批
  code=0
  KUBECTL="$fakes/kubectl" CURL="$fakes/curl" FAKE_LOG="$tmp/sbno-d.log" \
    "$0" --status --services order-service,stock-service \
    --alert-url http://127.0.0.1:18085 >"$tmp/sbno-d.out" 2>&1 || code=$?
  assert_eq "不看批次也退出 0" "$code" "0"
  assert_eq "没给批次就不打这批" "$(grep -c '这批（' "$tmp/sbno-d.out")" "0"
  assert_eq "没给批次就不查整批" "$(grep -c '/release/batch' "$tmp/sbno-d.log")" "0"

  echo "== 自检 52/52：这批里有人重发过，就把次数说到那句上"
  # A：order 同批发过两次、stock 一次 → 句尾点名 order，一次就成的 stock 不提
  code=0
  KUBECTL="$fakes/kubectl" SILENCE_CMD="$fakes/silence.sh" SMOKE_CMD="$fakes/smoke.sh"     CURL="$fakes/curl" FAKE_LOG="$tmp/retry-a.log" FAKE_BATCH_MODE=retry \
    "$0" --application order-service --for 30m --order http://127.0.0.1:1 \
    --report-dir "$rdir" --alert-url http://127.0.0.1:18085 --ticket "$tmp/ticket-retry-a.md" \
    --batch order-service,stock-service --batch-no CHG-20261222-01 \
    >"$tmp/retry-a.out" 2>&1 || code=$?
  assert_eq "带重发也照常发布" "$code" "0"
  assert_contains "句尾说清谁发过两次" "$tmp/retry-a.out" \
    "== 这批（CHG-20261222-01）：2 个服务都发完了；发过不止一次：order-service 2 次"
  assert_eq "一次就成的不提" "$(grep -c 'stock-service 1 次' "$tmp/retry-a.out")" "0"
  # B：回执里没有 attempts（老服务端 / 没重发）→ 一个字都不多说
  code=0
  KUBECTL="$fakes/kubectl" SILENCE_CMD="$fakes/silence.sh" SMOKE_CMD="$fakes/smoke.sh" \
    CURL="$fakes/curl" FAKE_LOG="$tmp/retry-b.log" \
    "$0" --application order-service --for 30m --order http://127.0.0.1:1 \
    --report-dir "$rdir" --alert-url http://127.0.0.1:18085 --ticket "$tmp/ticket-retry-b.md" \
    --batch order-service,stock-service --batch-no CHG-20261222-01 \
    >"$tmp/retry-b.out" 2>&1 || code=$?
  assert_eq "没这个数就不多说" "$(grep -c '发过不止一次' "$tmp/retry-b.out")" "0"
  # C：值班同一句——两边都走 batch_state_text，不许一边有一边没有
  code=0
  KUBECTL="$fakes/kubectl" CURL="$fakes/curl" FAKE_LOG="$tmp/retry-c.log" FAKE_BATCH_MODE=retry \
    "$0" --status --services order-service,stock-service --batch-no CHG-20261222-01 \
    --alert-url http://127.0.0.1:18085 >"$tmp/retry-c.out" 2>&1 || code=$?
  assert_contains "值班那句也带重发" "$tmp/retry-c.out" \
    "   - 这批（CHG-20261222-01）：2 个服务都发完了；发过不止一次：order-service 2 次"
  # D：既有没发的、又有重发的 → 先说完缺谁，再把重发挂在尾巴上
  code=0
  KUBECTL="$fakes/kubectl" CURL="$fakes/curl" FAKE_LOG="$tmp/retry-d.log" FAKE_BATCH_MODE=retrypartial \
    "$0" --status --services order-service,stock-service --batch-no CHG-20261222-01 \
    --alert-url http://127.0.0.1:18085 >"$tmp/retry-d.out" 2>&1 || code=$?
  assert_contains "缺人与重发一起说" "$tmp/retry-d.out" \
    "   - 这批（CHG-20261222-01）：2 个服务 1 个已发、1 个还没发（stock-service）；发过不止一次：order-service 2 次"

  echo "== 自检 53/53：拼错的服务名当场拒绝（别让它一路走到建静默）"
  code=0
  KUBECTL="$fakes/kubectl" SILENCE_CMD="$fakes/silence.sh" SMOKE_CMD="$fakes/smoke.sh" \
    CURL="$fakes/curl" FAKE_LOG="$tmp/svc1.log" \
    "$0" --application order-servic --dry-run --skip-rollout \
    --report-dir "$tmp/reports-svc53" >"$tmp/svc1.out" 2>&1 || code=$?
  assert_eq "拼错的服务名退出 2" "$code" "2"
  assert_contains "点名拼错的是哪个、认的是哪些" "$tmp/svc1.out" \
    "不认识的服务名：order-servic（--application）—— 认的是：alert-service"
  assert_eq "一条 kubectl 都没跑（拒绝在建静默之前）" \
    "$(cat "$tmp/svc1.log" 2>/dev/null | wc -l | tr -d ' ')" "0"

  echo "== 自检 54/54：--services 里混一个拼错的也拒，全对才放行"
  code=0
  KUBECTL="$fakes/kubectl" SILENCE_CMD="$fakes/silence.sh" SMOKE_CMD="$fakes/smoke.sh" \
    CURL="$fakes/curl" FAKE_LOG="$tmp/svc2.log" \
    "$0" --status --services order-service,order-servic \
    --alert-url http://127.0.0.1:18085 >"$tmp/svc2.out" 2>&1 || code=$?
  assert_eq "组状态里混一个拼错的退出 2" "$code" "2"
  assert_contains "指向 --services 那个入参" "$tmp/svc2.out" "不认识的服务名：order-servic（--services）"
  code=0
  KUBECTL="$fakes/kubectl" SILENCE_CMD="$fakes/silence.sh" SMOKE_CMD="$fakes/smoke.sh" \
    CURL="$fakes/curl" FAKE_LOG="$tmp/svc3.log" \
    "$0" --status --services order-service,stock-service \
    --alert-url http://127.0.0.1:18085 >"$tmp/svc3.out" 2>&1 || code=$?
  assert_eq "两个都对退出 0" "$code" "0"
  assert_contains "两个都进了汇总" "$tmp/svc3.out" "== 汇总：2 个服务"

  echo "== 自检 55/55：平台服务的 Deployment 名走表，不靠后缀推导"
  code=0
  KUBECTL="$fakes/kubectl" SILENCE_CMD="$fakes/silence.sh" SMOKE_CMD="$fakes/smoke.sh" \
    CURL="$fakes/curl" FAKE_LOG="$tmp/svc4.log" \
    "$0" --application eureka-server --dry-run --skip-rollout \
    --report-dir "$tmp/reports-svc55" >"$tmp/svc4.out" 2>&1 || code=$?
  assert_eq "eureka-server 退出 0" "$code" "0"
  assert_contains "落点是 athena-eureka（不是 athena-eureka-server）" "$tmp/svc4.out" "deploy=athena-eureka，"
  code=0
  KUBECTL="$fakes/kubectl" SILENCE_CMD="$fakes/silence.sh" SMOKE_CMD="$fakes/smoke.sh" \
    CURL="$fakes/curl" FAKE_LOG="$tmp/svc5.log" \
    "$0" --application admin-server --dry-run --skip-rollout \
    --report-dir "$tmp/reports-svc55" >"$tmp/svc5.out" 2>&1 || code=$?
  assert_eq "admin-server 退出 0" "$code" "0"
  assert_contains "落点是 athena-admin（不是 athena-admin-server）" "$tmp/svc5.out" "deploy=athena-admin，"

  rm -rf "$tmp"
  echo "== 自检结果：通过 ${PASS}，失败 ${FAIL}"
  [ "$FAIL" -eq 0 ]
}

if [ "$STATUS" -eq 1 ]; then
  [ -n "$APPLICATION" ] || [ -n "$SERVICES" ] || die_usage "--status 需要 --application 或 --services"
  [ "$ROLLBACK" -eq 1 ] && die_usage "--status 只做只读体检，不能和 --rollback 一起用"
  run_status
  exit $?
fi

if [ "$ROLLBACK" -eq 1 ]; then
  [ -n "$APPLICATION" ] || die_usage "--rollback 需要 --application"
  run_rollback
  exit $?
fi

if [ "$SELF_CHECK" -eq 1 ]; then
  self_check
  exit $?
fi

[ -n "$APPLICATION" ] || die_usage "缺 --application"
run_release
exit $?
