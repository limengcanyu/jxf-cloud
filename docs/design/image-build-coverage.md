# 清单声明 9 个镜像，CI 只构建 3 个

## 1. 现象

`deploy/kubernetes/*.yaml` 里声明了 **9 个** `athena/*` 镜像：

| 清单文件 | 镜像 |
| --- | --- |
| `20-eureka.yaml` | `athena/athena-eureka-server` |
| `30-gateway.yaml` | `athena/athena-gateway` |
| `40-business-services.yaml` | `athena/athena-user-service`、`athena/athena-order-service`、`athena/athena-stock-service`、`athena/athena-point-service` |
| `50-monitor-services.yaml` | `athena/athena-api-docs`、`athena/athena-admin-server`、`athena/athena-alert-service` |

CI 的 `Build runtime images` 步骤里硬编码了 **3 个**：`gateway`、`user-service`、`alert-service`。

差的 6 个——**eureka-server、api-docs、order-service、stock-service、point-service、admin-server**——它们的 Dockerfile 用法与打包产物从来没被验证过。哪天 `*-execute.jar` 改名、某个服务的 `spring-boot-maven-plugin` 配置被改掉、或者 Dockerfile 的 `COPY` 路径不再匹配，CI 一路绿，直到 `kubectl apply` 之后 Pod 起不来。

## 2. 硬编码列表一定会漂移

原注释写得很坦白：挑「三个代表性模块」——网关（WebFlux）、普通业务服务、依赖最重的告警服务。这是个合理的抽样，但抽样有个致命属性：**它不会跟着清单长**。

`40-business-services.yaml` 后来加了 order / stock / point 三个服务，清单里有了，CI 的列表没动。这不是谁忘了改，而是「两处维护同一份事实」的必然结果。

而且漂移方向是单向的：清单新增服务 → CI 没跟上。反过来（CI 验了个清单里没有的服务）只是浪费，不危险。所以问题永远是「清单里有、CI 没验」。

## 3. 做法：清单当真相源

新增 `scripts/build-images.sh`：从 `deploy/kubernetes/*.yaml` 里抓 `image: athena/<name>`，去重得到服务名集合，再按名字找产物。

```bash
services="$(grep -hoE 'image:[[:space:]]+athena/[a-z0-9-]+' deploy/kubernetes/*.yaml \
  | sed -E 's|.*athena/||' | sort -u)"
jar="$(find . -maxdepth 4 -name "${name}-*-execute.jar" | head -1)"
```

三件事因此自动成立：

- **清单加服务，CI 自动跟上**，不需要改 workflow。
- **清单里的服务找不到产物 → 直接失败**，报「清单里有，但找不到 `xxx-*-execute.jar`（打包没跑？模块改名了？）」。这正好盖住「模块改名了但清单没改」和「打包产物没生成」两种漂移。
- 服务名与清单完全一致（`athena-gateway` 而不是 `gateway`），日志里看到的名字就是 `kubectl get pods` 里的名字。

`--list` 只打印推导结果、不碰 docker，离线也能查「现在会构建什么」。

## 4. build 过 ≠ 能跑

只验 `docker build` 成功是不够的：Dockerfile 的 `COPY` 路径写错、Boot 4 的 `tools extract --layers` 布局变了，build 照样过，容器起不来才炸。

所以每个镜像多跑一条结构断言：

```bash
docker run --rm --entrypoint sh "athena/${name}:${TAG}" -c \
  'test -f /app/app.jar && test -d /app/lib && test "$(id -u)" = 10001'
```

三件事一起验：入口 jar 在、依赖目录在（Boot 4 的瘦 jar 结构里 `lib/` 是独立一层，Class-Path 指向它）、运行用户是 10001 而不是 root。

这条断言的代价是每个镜像多 2 秒，收益是把「镜像能跑」从「build 成功」里拆出来。

## 5. 镜像名统一

CI 原来建的是 `athena/gateway:ci`、`athena/user-service:ci`，而清单里是 `athena/athena-gateway:1.0.0-SNAPSHOT`。同一个服务两个名字，看日志时容易对不上。

本件统一到清单的名字：`athena/athena-gateway:ci`。冒烟步骤与 `docs/design/ci-timezone-red.md` 里那条复现命令跟着改。

## 6. 明确不做

- **不启动 9 个服务做冒烟。** 只有网关能在「Eureka 指向死端口」的情况下起来并给 readiness 200；业务服务要 MySQL、point 要 Kafka、admin-server 与 api-docs 要 Eureka。全起来就是一套集成环境，不是 CI 该干的事。冒烟仍然只做网关，结构断言覆盖全部。
- **不推镜像。** CI 只验「能从当前产物构建出来」，推送属于发布链路（`release.sh`），不在这里。
- **不把 `athena/` 之外的镜像纳入。** `45-point-backfill.yaml` 里有 `mysql:8.4`，那是外部镜像，构建它没有意义；正则只认 `athena/` 前缀就是为了排除它。
- **不给 `--list` 加非零退出。** 它是诊断工具，缺产物时应该在列表里显示「（缺产物，构建时会失败）」而不是让调用者以为命令坏了。

## 7. 实测记录

| 项 | 命令 | 结果 |
| --- | --- | --- |
| 推导 | `./scripts/build-images.sh --list` | 9 个服务，产物路径全部命中 |
| 构建 + 结构断言 | `./scripts/build-images.sh` | `OK 9 个镜像都构建且结构正确` |
| 反向验证（清单里有、产物没有） | 临时加一个声明 `athena/athena-not-exist:1.0.0-SNAPSHOT` 的 yaml 后跑 | 精确报出该服务，`rc=1`；删掉后回到 9 个 |
| 冒烟（新镜像名） | `athena/athena-gateway:ci` + `k8s` profile + Eureka 死端口 | readiness `200` `{"status":"UP"}`，聚合端点 `503`（预期 DOWN） |
| workflow 语法 | `yaml.safe_load` 解析并列步骤 | 7 步，`Build runtime images` 调脚本 |

9 个镜像全部一次构建成功——**说明当前产物与 Dockerfile 是匹配的，本件没有修掉一个正在流血的伤口**。它的价值全在防复发：把「6 个服务没人验」这个状态改成「9 个都验，且清单加一个自动多验一个」。

这一点值得写清楚，因为它决定了本件的验收方式：不是「修好了什么」，而是**反向验证**——造一个清单里有、产物没有的服务，脚本必须红。这条红不起来，整件就白做。
