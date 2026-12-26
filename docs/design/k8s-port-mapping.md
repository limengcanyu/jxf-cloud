# 清单的端口与服务端口对不上

`deploy/kubernetes/*.yaml` 里每个 Deployment 都写了一遍 `containerPort`，每个模块的
`application.yml` 又写了一遍 `server.port`。同一个事实存在两处，靠人同步。

## 1. 漂移会怎么发生

最普通的两次改动：

- 服务要换端口，改了 `application.yml` 的 `server.port`，忘了改清单；
- 或者反过来，先改清单，回头忘了改 yml。

两边单独看都「合法」：yml 是合法的 Spring 配置，清单是合法的 YAML。只有拿在一起
比才看得出不对。

## 2. 现有校验挡不住

`scripts/verify.sh` 的 `check_k8s` 已经验了「三条探针的端口落在 `containerPort` 里」。
那是清单**内部**自洽，不是正确。把 `containerPort` 和 `startupProbe` /
`readinessProbe` / `livenessProbe` 的端口一起从 8011 改成 9099，探针照样落在
`containerPort` 里，校验全绿——而服务还在 8011 上监听，Pod 永远起不来。

这类改动在实际操作里很自然：看到端口不对，手一抖把同一段里的四处一起替换了。

## 3. 更糟的一层：这段校验平时根本不跑

原来的 `check_k8s` 结构是：

```
没装 kubectl        → echo 跳过; return 0     ← 一行都不验
集群可达            → 只做 kubectl apply --dry-run=server
集群不可达          → 才跑那段 python 结构校验
```

两个后果：

1. 本地开发机大多没装 kubectl，于是清单校验在日常验收里等于不存在，只在 CI 那种
   有集群的环境才可能生效（而 CI 目前并不跑 `verify.sh`）；
2. 即使装了 kubectl 且集群可达，走的也是 server 端 dry-run，静态那几条（停机窗口、
   探针接线、超时）反而不跑了。

也就是说：这条校验的生效条件，恰好是「你有一台连得上集群的机器」——而那是最不需要
它的时候。

## 4. 对账口径

镜像名即模块名，这是仓库里已经在维持的约定（`scripts/build-images.sh` 与 CI 的
`Build runtime images` 都按它推服务集）：

```
image: athena/athena-gateway:1.0.0-SNAPSHOT
       └─ athena/ ─┘└─ 模块名 ─┘
```

于是：

| 清单 | 镜像 | 模块目录 | `server.port` | `containerPort` |
| --- | --- | --- | --- | --- |
| `20-eureka.yaml` | `athena/athena-eureka-server` | `platform/` | 8761 | 8761 |
| `30-gateway.yaml` | `athena/athena-gateway` | `platform/` | 8091 | 8091 |
| `40-business-services.yaml` | `athena/athena-user-service` | `services/` | 8041 | 8041 |
| 同上 | `athena/athena-order-service` | `services/` | 8011 | 8011 |
| 同上 | `athena/athena-stock-service` | `services/` | 8031 | 8031 |
| 同上 | `athena/athena-point-service` | `services/` | 8021 | 8021 |
| `50-monitor-services.yaml` | `athena/athena-api-docs` | `monitor/` | 8061 | 8061 |
| 同上 | `athena/athena-admin-server` | `monitor/` | 8762 | 8762 |
| 同上 | `athena/athena-alert-service` | `monitor/` | 8085 | 8085 |

`mysql:8.4`（`45-point-backfill.yaml` 里那个 Job）不带 `athena/` 前缀，跳过——外部
镜像在仓库里没有对应模块，无从对账。Deployment 名与镜像名不同（`athena-gateway` vs
`athena/athena-gateway`），所以必须从 `image:` 推导，不能用 `metadata.name`。

## 5. 实现

新增 `scripts/check_k8s_ports.py`（标准库 + PyYAML，带 `--root` / `--selftest`）：

- 扫 `deploy/kubernetes/*.yaml` 里所有 `kind: Deployment` 的容器；
- `image` 不是 `athena/` 前缀就跳过；
- 按模块名找 `*/<module>/src/main/resources/application.yml`（也兼容两层），读
  `server.port`；
- 与每个 `containerPort` 比较，不等就报「清单 containerPort=X 但 <模块> 的
  server.port=Y（改了哪边忘了另一边？）」，点名两边。

四种失败都单独报，不含糊：

| 情形 | 报法 |
| --- | --- |
| 端口不一致 | 两个数字都打出来，指到具体 Deployment |
| 清单写了服务，仓库没这个模块 | `仓库里找不到模块 <x> 的 application.yml` |
| 模块有 yml 但没有 `server.port` | `<相对路径> 里没有 server.port` |
| `server.port` 不是字面量（如 `${PORT:8091}`） | 明确说无法静态对账，不假装通过 |

最后一条是刻意的：占位符形式的端口静态比不了，与其猜一个默认值糊过去，不如让人知道
这条服务退出了静态校验，需要靠别的办法确认。

`scripts/verify.sh` 的 `check_k8s` 同时被重排成三段：

1. 端口对账 + 自测（无条件）；
2. 结构校验（无条件）——原来是「集群不可达」分支里的，现在提到最前；
3. `kubectl apply --dry-run=server`（仅在装了 kubectl 且集群可达时）。

「没装 kubectl」不再是提前 return 的理由，只是不跑第 3 段。

这里有个必须显式接住的细节：`verify.sh` 是 `set -uo pipefail`，**没有 `-e`**。heredoc
那段 python 的退出码如果不接，后面 dry-run 成功就会把前面的 FAILED 覆盖成 OK。所以
heredoc 之后单独取 `$?` 再 `return 1`。

CI 另加一步 `Check k8s port mapping`（放在 `Check reactor coverage` 之后、构建之前），
显式 `pip install pyyaml` 保证 runner 上有依赖，几秒内失败。

## 6. 明确不做

- 不校验 Service 的 `targetPort`：它跟 `containerPort` 的对应关系在同一个文件里、
  同一次改动，且第 7 节的反向验证显示这类内部一致性问题由结构校验兜着更自然。
- 不推导 `application-<profile>.yml` 的覆盖：`server.port` 只写在 `application.yml`
  （`application-dev.yml` 里只有 Sentinel transport 的 8719，不是服务端口），本轮
  只读主配置。
- 不改任何端口值：当前 9 个服务全部一致，本件是防漂移，不是修正在流血的伤口。
- 不把 `check_k8s` 整段搬进独立脚本：结构校验那段与集群无关但改动面大，本轮只把
  它提到无条件执行，搬家留到真有需要时。

## 7. 实测记录

### 正向

```
$ python3 scripts/check_k8s_ports.py --root .
[k8s-ports] 对上 9 个 containerPort，跳过 0 个非 athena 镜像
[k8s-ports] OK      rc=0

$ python3 scripts/check_k8s_ports.py --root . --selftest
[k8s-ports] 自测 OK（一致 / 不一致 / 外部镜像 / 模块缺失 / 缺 server.port 五种都判对）
```

### 反向验证一：清单内部自洽，但服务端口对不上（本件的核心）

把 `40-business-services.yaml` 里 athena-order 的 `containerPort`、三条探针、Service
的 `port`/`targetPort` 一起从 8011 改成 9099——清单内部完全自洽：

```
$ python3 /tmp/an53_oldcheck.py        # 旧判据：探针端口 ∈ containerPort
旧判据（探针端口 ∈ containerPort）：errors=0 []      rc=0

$ python3 scripts/check_k8s_ports.py --root .
[k8s-ports] 对上 8 个 containerPort，跳过 0 个非 athena 镜像
[k8s-ports] FAILED athena-order: 清单 containerPort=9099 但 athena-order-service 的 server.port=8011（改了哪边忘了另一边？）
      rc=1
```

旧判据绿、新判据红，这就是本件唯一的价值证明。

### 反向验证二：改 yml 忘改清单

`services/athena-point-service/src/main/resources/application.yml` 的 `server.port`
8021 → 8022，清单不动：

```
[k8s-ports] FAILED athena-point: 清单 containerPort=8021 但 athena-point-service 的 server.port=8022（改了哪边忘了另一边？）
      rc=1
```

还原后回到「对上 9 个、OK」。

### 反向验证三：没有 kubectl 的机器

造一个只含 `python3` 软链的 PATH，让 `command -v kubectl` 失败：

```
$ ./scripts/verify.sh --k8s-only
[k8s-ports] 对上 9 个 containerPort，跳过 0 个非 athena 镜像
[k8s-ports] OK
[k8s-ports] 自测 OK（…）
[k8s] 结构校验（字段、探针接线、停机窗口）
[k8s] 解析 23 个对象，其中 Deployment 9 个
[k8s] OK
[k8s] 未安装 kubectl，跳过 server 端 dry-run（静态校验已通过）
      rc=0
```

改之前这个场景是 `[k8s] 未安装 kubectl，跳过清单校验（仅 Java 侧已验证）` + `return 0`，
一行都没验。