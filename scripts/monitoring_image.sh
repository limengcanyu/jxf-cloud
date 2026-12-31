#!/usr/bin/env bash
#
# 监控栈镜像名：只从 deploy/monitoring/docker-compose.yml 读，别在脚本里写死 tag。
#
# 为什么：compose 里那个 tag 升级之后，脚本里写死的旧 tag 还在用旧版本的 amtool 去 check-config，
# 校验的是旧版本的行为——配置里用了新版本才有的字段会「假红」，用了新版本已废弃的字段会「假绿」，
# 而这两种都不会有人发现，因为脚本本身没报错。
#
# 用法：
#   ./scripts/monitoring_image.sh prometheus     # → compose 里 prometheus 的 image（含 tag）
#   ./scripts/monitoring_image.sh alertmanager   # → compose 里 alertmanager 的 image
#   ./scripts/monitoring_image.sh grafana        # → compose 里 grafana 的 image
#
# 环境变量：MONITORING_COMPOSE 换一份 compose（自测用）。

set -uo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
COMPOSE="${MONITORING_COMPOSE:-$ROOT_DIR/deploy/monitoring/docker-compose.yml}"

if [ "$#" -ne 1 ]; then
  echo "用法: $(basename "$0") <prometheus|alertmanager|grafana>" >&2
  exit 2
fi

python3 - "$COMPOSE" "$1" <<'PY'
import sys

try:
    import yaml
except ImportError:
    print("需要 PyYAML：pip3 install pyyaml", file=sys.stderr)
    sys.exit(2)

compose, service = sys.argv[1], sys.argv[2]
try:
    with open(compose, encoding="utf-8") as handle:
        data = yaml.safe_load(handle) or {}
except OSError as error:
    print(f"读不到 compose：{compose}（{error}）", file=sys.stderr)
    sys.exit(1)

image = ((data.get("services") or {}).get(service) or {}).get("image")
if not image:
    print(f"compose 里没有 {service}.image：{compose}", file=sys.stderr)
    sys.exit(1)
print(image)
PY
