#!/usr/bin/env bash
#
# 按 k8s 清单构建运行时镜像。
#
# 清单是真相源：`deploy/kubernetes/*.yaml` 里声明了哪些 `image: athena/<name>:<tag>`，
# 这里就构建哪些。清单加一个服务、CI 自动跟着验，不用在两处各写一遍——硬编码的
# 服务列表一定会漂移，而且漂移的方向恰好是「清单里有、CI 没验」，最危险的那个方向。
#
# 光 build 成功不代表镜像能用：Dockerfile 的 COPY 路径写错、layers 布局变了，
# build 照样过，容器起不来才炸。所以每个镜像都跑一条结构断言：
#   /app/app.jar 在、/app/lib 在、运行用户是 10001（非 root）。
#
# 服务真正能不能起来（要 DB / Redis / Kafka / Eureka）不在这里验，那是 smoke 的事：
# 网关那条冒烟在 CI 里单独一步，故意把 Eureka 指向死端口。
#
# 用法：
#   ./scripts/build-images.sh                 # 构建 + 结构断言（tag 用 ci）
#   ./scripts/build-images.sh --tag an52      # 换 tag
#   ./scripts/build-images.sh --list          # 只打印会构建什么，不碰 docker（离线也能跑）
#
# 退出码：清单里的服务找不到构建产物 → 1；docker build 或断言失败 → 1。

set -uo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
TAG=ci
LIST_ONLY=0

while [ $# -gt 0 ]; do
  case "$1" in
    --tag) TAG="${2:-}"; shift 2 || shift ;;
    --list) LIST_ONLY=1; shift ;;
    -h|--help) sed -n '3,25p' "${BASH_SOURCE[0]}" | sed 's/^# \{0,1\}//'; exit 0 ;;
    *) echo "未知参数：$1（--help 看用法）" >&2; exit 2 ;;
  esac
done

if [ -z "$TAG" ]; then
  echo "FAILED --tag 不能为空" >&2
  exit 2
fi

manifests=("$ROOT_DIR"/deploy/kubernetes/*.yaml)
if [ ! -f "${manifests[0]}" ]; then
  echo "FAILED 没有 deploy/kubernetes/*.yaml" >&2
  exit 1
fi

# `image: athena/athena-gateway:1.0.0-SNAPSHOT` → athena-gateway
services="$(grep -hoE 'image:[[:space:]]+athena/[a-z0-9-]+' "${manifests[@]}" \
  | sed -E 's|.*athena/||' | sort -u)"

if [ -z "$services" ]; then
  echo "FAILED k8s 清单里没有 athena/* 镜像声明" >&2
  exit 1
fi

total="$(printf '%s\n' "$services" | wc -l | tr -d ' ')"
echo "[images] k8s 清单声明 $total 个 athena 镜像"

if [ "$LIST_ONLY" = "1" ]; then
  for name in $services; do
    jar="$(find "$ROOT_DIR" -maxdepth 4 -name "${name}-*-execute.jar" 2>/dev/null | head -1)"
    echo "[images] ${name} <- ${jar:-（缺产物，构建时会失败）}"
  done
  exit 0
fi

if ! docker version --format '{{.Server.Version}}' >/dev/null 2>&1; then
  echo "FAILED 连不上 docker daemon（Docker Desktop 没起？）" >&2
  exit 1
fi

failed=0
for name in $services; do
  jar="$(find "$ROOT_DIR" -maxdepth 4 -name "${name}-*-execute.jar" 2>/dev/null | head -1)"
  if [ -z "$jar" ]; then
    echo "[images] FAILED ${name}：清单里有，但找不到 ${name}-*-execute.jar（打包没跑？模块改名了？）" >&2
    failed=1
    continue
  fi
  echo "[images] ${name} <- ${jar#"$ROOT_DIR"/}"
  if ! docker build -t "athena/${name}:${TAG}" --build-arg JAR_FILE="${jar#"$ROOT_DIR"/}" "$ROOT_DIR"; then
    echo "[images] FAILED ${name}：docker build 失败" >&2
    failed=1
    continue
  fi
  # build 过 ≠ 能跑：验入口文件、依赖目录、非 root
  if ! docker run --rm --entrypoint sh "athena/${name}:${TAG}" -c \
      'test -f /app/app.jar && test -d /app/lib && test "$(id -u)" = 10001'; then
    echo "[images] FAILED ${name}：镜像结构不对（缺 /app/app.jar 或 /app/lib，或运行用户不是 10001）" >&2
    failed=1
    continue
  fi
done

if [ "$failed" != "0" ]; then
  echo "[images] FAILED 有服务没构建成功" >&2
  exit 1
fi
echo "[images] OK $total 个镜像都构建且结构正确"
