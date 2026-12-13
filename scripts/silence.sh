#!/usr/bin/env bash
#
# 发布/维护静默：滚动重启那两分钟别让假告警把真告警淹了。
#
# 用法：
#   ./scripts/silence.sh start order-service --for 30m [--comment "发 1.4.0"]
#   ./scripts/silence.sh list
#   ./scripts/silence.sh stop order-service
#   ./scripts/silence.sh stop --id 8f3c...
#
# 环境变量：ALERTMANAGER_URL，默认 http://127.0.0.1:9093（compose 里的 alertmanager）。
#   本机同时跑着别的 compose 时**一定显式指定**——先 `curl $ALERTMANAGER_URL/api/v2/status`
#   确认是不是这个栈的实例，否则静默会建到别人的告警系统里。
#
# 约定：
#   - 只按 application 匹配（不问告警名）：发布影响的是一个服务，不是某一条规则。
#   - 建出来的静默 comment 以 [silence.sh] 开头，`stop` 只删自己建的，
#     不会误删别人在 Alertmanager UI 上手工加的静默。
#   - 默认 30 分钟，最长 4 小时；超过要显式 --force，否则直接拒绝（长期静默等于把告警关掉）。
#
# 退出码：0 成功，1 连不上/请求失败，2 用法错误或被护栏拦下。

set -uo pipefail

ALERTMANAGER_URL="${ALERTMANAGER_URL:-http://127.0.0.1:9093}"
MARK="[silence.sh]"
MAX_SECONDS=14400

usage() {
  awk 'NR > 2 && /^#/ { sub(/^# ?/, ""); print; next } NR > 2 { exit }' "${BASH_SOURCE[0]}"
}

die_usage() {
  echo "$*" >&2
  echo "用法：$0 start <application> [--for 30m] [--comment \"…\"] | list | stop <application> | stop --id <id>" >&2
  exit 2
}

# 30s / 30m / 2h / 45（纯数字按分钟）→ 秒
parse_duration() {
  local raw="$1" num unit
  unit=m
  case "$raw" in
    *s) unit=s; num="${raw%s}" ;;
    *m) unit=m; num="${raw%m}" ;;
    *h) unit=h; num="${raw%h}" ;;
    *) num="$raw" ;;
  esac
  case "$num" in
    ''|*[!0-9]*) return 1 ;;
  esac
  case "$unit" in
    s) echo "$num" ;;
    m) echo $((num * 60)) ;;
    h) echo $((num * 3600)) ;;
  esac
}

# 所有 HTTP 都走这里，免得 curl + jq 再引一个依赖
alertmanager_api() {
  python3 - "$1" "$2" "${3:-}" <<'PYSILENCE'
import json
import sys
import urllib.error
import urllib.request

action, url, payload = sys.argv[1], sys.argv[2], sys.argv[3]
data = payload.encode("utf-8") if payload else None
request = urllib.request.Request(url, data=data, method=action.upper())
if data:
    request.add_header("Content-Type", "application/json")
try:
    with urllib.request.urlopen(request, timeout=10) as response:
        print(response.read().decode("utf-8"))
except urllib.error.HTTPError as exc:
    sys.stderr.write(exc.read().decode("utf-8", "replace"))
    sys.exit(1)
except urllib.error.URLError as exc:
    sys.stderr.write("连不上 Alertmanager（%s）：%s\n" % (url, exc.reason))
    sys.exit(1)
PYSILENCE
}

cmd="${1:-}"
[ $# -gt 0 ] && shift

case "$cmd" in
  -h|--help|help) usage; exit 0 ;;
  "")
    usage
    exit 0
    ;;
  start) ;;
  list) ;;
  stop) ;;
  *) die_usage "未知命令：$cmd" ;;
esac

if [ "$cmd" = "start" ]; then
  app=""
  duration="30m"
  comment="发布/维护静默"
  force=0
  while [ $# -gt 0 ]; do
    case "$1" in
      --for)
        [ $# -ge 2 ] || die_usage "--for 后面要跟时长，例如 30m"
        duration="$2"
        shift 2
        ;;
      --comment)
        [ $# -ge 2 ] || die_usage "--comment 后面要跟说明"
        comment="$2"
        shift 2
        ;;
      --force)
        force=1
        shift
        ;;
      -*) die_usage "未知参数：$1" ;;
      *)
        [ -z "$app" ] || die_usage "只接受一个 application"
        app="$1"
        shift
        ;;
    esac
  done
  [ -n "$app" ] || die_usage "缺 application（要静默哪个服务）"
  seconds="$(parse_duration "$duration")" || die_usage "时长写法不认识：${duration}（用 30s / 30m / 2h）"
  [ "$seconds" -gt 0 ] || die_usage "时长要大于 0"
  if [ "$seconds" -gt "$MAX_SECONDS" ] && [ "$force" -eq 0 ]; then
    echo "拒绝：发布会话最多静默 4 小时（当前 ${duration}）。长时间静默等于把告警关掉；" >&2
    echo "确实需要请加 --force，并在交接里写清原因。" >&2
    exit 2
  fi
  payload="$(python3 - "$app" "$seconds" "$MARK" "$comment" <<'PYBUILD'
import datetime
import json
import sys

app, seconds, mark, comment = sys.argv[1], int(sys.argv[2]), sys.argv[3], sys.argv[4]
now = datetime.datetime.now(datetime.timezone.utc)
print(
    json.dumps(
        {
            "matchers": [{"name": "application", "value": app, "isRegex": False, "isEqual": True}],
            "startsAt": now.strftime("%Y-%m-%dT%H:%M:%SZ"),
            "endsAt": (now + datetime.timedelta(seconds=seconds)).strftime("%Y-%m-%dT%H:%M:%SZ"),
            "createdBy": "silence.sh",
            "comment": "%s %s" % (mark, comment),
        },
        ensure_ascii=False,
    )
)
PYBUILD
)" || { echo "构造静默请求失败" >&2; exit 1; }

  created="$(alertmanager_api POST "${ALERTMANAGER_URL}/api/v2/silences" "$payload")" || exit 1
  python3 - "$app" "$payload" "$created" <<'PYOUT'
import datetime
import json
import sys

app, payload, created = sys.argv[1], json.loads(sys.argv[2]), json.loads(sys.argv[3])
ends = datetime.datetime.strptime(payload["endsAt"], "%Y-%m-%dT%H:%M:%SZ")
local = ends + datetime.timedelta(hours=8)
minutes = int((ends - datetime.datetime.strptime(payload["startsAt"], "%Y-%m-%dT%H:%M:%SZ")).total_seconds() // 60)
print("== 静默已生效（%s）" % app)
print("   id      : %s" % created.get("silenceID", ""))
print("   匹配     : application=%r" % app)
print("   结束     : %s（%d 分钟后，北京时间）" % (local.strftime("%Y-%m-%d %H:%M:%S"), minutes))
print("   解除     : ./scripts/silence.sh stop %s" % app)
PYOUT
  exit 0
fi

if [ "$cmd" = "list" ]; then
  raw="$(alertmanager_api GET "${ALERTMANAGER_URL}/api/v2/silences")" || exit 1
  python3 - "$raw" <<'PYLIST'
import json
import sys

items = json.loads(sys.argv[1])
active = [item for item in items if item.get("status", {}).get("state") == "active"]
if not active:
    print("（当前没有生效中的静默）")
    sys.exit(0)
print("当前生效中的静默 %d 条：" % len(active))
for item in sorted(active, key=lambda one: one.get("endsAt", "")):
    matchers = ", ".join(
        '%s%s"%s"' % (one["name"], "!" if one.get("isEqual") is False else "=", one["value"])
        for one in item.get("matchers") or []
    )
    comment = (item.get("comment") or "").replace("\n", " ")
    print("  %s  %s  到 %s  %s" % (item.get("id", "")[:8], matchers, item.get("endsAt", ""), comment))
PYLIST
  exit 0
fi

# stop
target=""
silence_id=""
while [ $# -gt 0 ]; do
  case "$1" in
    --id)
      [ $# -ge 2 ] || die_usage "--id 后面要跟静默 id"
      silence_id="$2"
      shift 2
      ;;
    -*) die_usage "未知参数：$1" ;;
    *)
      [ -z "$target" ] || die_usage "只接受一个 application"
      target="$1"
      shift
      ;;
  esac
done
[ -n "$target" ] || [ -n "$silence_id" ] || die_usage "要指定 application 或 --id"

raw="$(alertmanager_api GET "${ALERTMANAGER_URL}/api/v2/silences")" || exit 1
ids="$(python3 - "$raw" "$target" "$silence_id" "$MARK" <<'PYPICK'
import json
import sys

items, target, silence_id, mark = json.loads(sys.argv[1]), sys.argv[2], sys.argv[3], sys.argv[4]
picked = []
for item in items:
    if item.get("status", {}).get("state") != "active":
        continue
    if silence_id and item.get("id") != silence_id and not item.get("id", "").startswith(silence_id):
        continue
    if target and not any(
        one.get("name") == "application" and one.get("value") == target for one in item.get("matchers") or []
    ):
        continue
    if not silence_id and not (item.get("comment") or "").startswith(mark):
        # 不是本脚本建的（比如别人在 UI 上手工加的），不动
        continue
    picked.append(item["id"])
print("\n".join(picked))
PYPICK
)" || exit 1

if [ -z "$ids" ]; then
  echo "没有可解除的静默（只处理 comment 以 ${MARK} 开头的那些）"
  exit 0
fi

count=0
while IFS= read -r one; do
  [ -n "$one" ] || continue
  alertmanager_api DELETE "${ALERTMANAGER_URL}/api/v2/silence/${one}" >/dev/null || exit 1
  count=$((count + 1))
done <<< "$ids"
echo "== 已解除 ${count} 条静默（${target:-$silence_id}）"