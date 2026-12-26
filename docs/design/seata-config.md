# 同一段 seata 配置，三份文件各写一遍

第 61 件把 k8s 侧的 seata 定死了：显式开关 + `file` 注册 + 直连 `athena-seata:8091`。但
dev 侧还留着原来那段「通过 Nacos 发现 seata-server」，于是同一个事实在两处各写一套：

- `application.yml`（三个服务各一份，`registry.type: nacos`）
- `application-k8s.yml`（三个服务各一份，`registry.type: file`）
- `components/athena-component-seata/src/main/resources/application-seata.yml`（`seata` profile 里再来一份 nacos）

第 61 件实测已经证明 nacos 那条路**在 dev 也从未通过**：`NoClassDefFoundError:
com/alibaba/nacos/api/NacosFactory`——nacos 客户端不在 classpath 里。三个服务能跑起来，只
因为 `drill.sh` 和全部 IT 都加了 `--seata.enabled=false`。

所以这不是「两套配置都能用、只是环境不同」，而是：一份从来不通，另一份靠 k8s profile 兜着。
收口的动作是把不通的那份删掉，而不是留着当历史。

## 1. `seata` 这个 profile 从来没生效过

`spring.profiles.active: dev,eureka-client,seata`，`seata` 指向
`athena-component-seata` 里的 `application-seata.yml`。看起来是「把 seata 配置模块化」，
实际上：

- 该文件的内容与 `application.yml` 末尾那段 seata 配置**重复**（同一个 `tx-service-group`、
  同一个 `registry.type: nacos`），谁生效取决于 profile 是否激活，而写了之后没有人验证过；
- `application-k8s.yml` 一旦激活（`SPRING_PROFILES_ACTIVE=k8s`），上面三个 profile 全被覆盖，
  这份文件在 k8s 里根本不参与；
- 它里面的 `logging.level.io.seata: debug` 用的是**旧包名**——`seata-all:2.5.0` 实际类是
  `org.apache.seata.**`，所以这一行从来没有让任何一条 seata 日志变成 debug。

一个既不通、又重复、还没起作用的 profile，删掉比留着解释便宜。`application-seata.yml` 已
删除，三个服务的 `spring.profiles.active` 收成 `dev,eureka-client`。

## 2. 一份事实：`application.yml` 说清楚「是什么」，`application-k8s.yml` 只说「地址不一样」

```yaml
# application.yml（order / point / stock 三份逐字一致，门禁校验一致）
seata:
  enabled: ${SEATA_ENABLED:false}
  tx-service-group: default_tx_group
  service:
    vgroup-mapping:
      default_tx_group: default
    grouplist:
      default: ${SEATA_SERVER_ADDR:127.0.0.1:8091}
  registry:
    type: file
```

```yaml
# application-k8s.yml：只覆盖地址
seata:
  service:
    grouplist:
      default: ${SEATA_SERVER_ADDR:athena-seata:8091}
```

分工的理由：**开关、事务分组、注册中心类型**在哪个环境都一样，写两遍就会出现
「k8s 改了 `registry.type`、dev 忘了改」这种漂移；**唯一真正随环境变的只有 TC 在哪**。
所以 k8s profile 只允许覆盖 `enabled` 与 `service.grouplist` 两项，其余一律报错。

dev 的默认地址是 `127.0.0.1:8091`，正好是本机 `seata-server` 的 `service-port`
（默认 `server.port + 1000`）。要本机真跑分布式事务：起一个 seata-server，然后
`SEATA_ENABLED=true java -jar ...`。

## 3. 判据

`scripts/check_seata_config.py`（`--root` / `--selftest`，第 61 件的 `check_seata_k8s.py`
改名并扩成两侧都管）：

| # | 判据 | 为什么 |
| --- | --- | --- |
| 1 | 依赖 `athena-component-seata` 的服务，`application.yml` 必须有 seata 段且**显式**写 `enabled` | 省略就是让 Spring 默认 true；`globalTransactionScanner` 是启动期 bean，连不上 TC 服务起不来 |
| 2 | seata 段里不许出现 `nacos`；写了 `registry.type` 就必须是 `file` | nacos 客户端不在 classpath 里，写了就是 `NoClassDefFoundError`。这一条**与开关无关**——反向验证时踩到过：开关是 `false` 时先只校验寻址，结果把 `registry` 改回 `nacos` 门禁不响，等于把下一件要修的东西放过去 |
| 3 | `tx-service-group` 的 `vgroup-mapping` 必须给出集群名，该名字在 `grouplist` 里有条目，地址剥掉 `${VAR:默认值}` 后是 `host:port` | 集群名对不上时 seata 拿到空列表，**一句话都不报** |
| 4 | `application-k8s.yml` 的 seata 段只能覆盖 `enabled` 与 `service.grouplist` | 同一个事实写两遍，改一处忘一处 |
| 5 | 三个服务的 `application.yml` 里 seata 段必须逐键相同 | 现在是手工复制的三份，最容易漂移 |
| 6 | `spring.profiles.active` 不许再激活 `seata` | 文件已删，留着就是启动时找不到配置 |
| 7 | 清单 ConfigMap 必须有 `SEATA_ENABLED`；为 true 时必须同时有 `SEATA_SERVER_ADDR` | 开关要摆在部署面上；只开开关不给地址必然 CrashLoop |

第 3 条只在 `enabled` 为 true 时校验——`enabled=false` 时地址写错也无害，逼着校验只会让人把
开关也删掉。但第 2 条不行：`registry.type: nacos` 是一个**结构错误**，跟这次要不要连 TC 无关，
留着它就是在给下一件埋雷。

第 5 条的实现是把三份 seata 段 deep 比较：键集合不同报「哪些键不一致」，键相同但值不同报
「统一成一份」。三份文件现在逐字相同，连注释都一样，将来要改就三处一起改（或者抽成
`athena-common.yml` 的 import，那是另一件事）。

## 4. 实测

临时 MySQL（`mysql:8.4`，跑完即删）+ `order` 的 execute jar，四个场景：

| 场景 | profile | `SEATA_ENABLED` | `SEATA_SERVER_ADDR` | 结果 |
| --- | --- | --- | --- | --- |
| 改之前 | `dev,eureka-client` | 未设（默认 true） | — | `use registry center type: nacos` → `NoClassDefFoundError: NacosFactory` → 起不来 |
| A 改之后 | `dev,eureka-client` | 不设（默认 false） | 不设 | `Started ... in 20.772 seconds`、readiness 200、日志 **0** 处 `NacosFactory`，`load Configuration from :FileConfiguration` |
| B 改之后 | `dev,eureka-client` | `true` | `127.0.0.1:18091`（无人听） | `use registry center type: file` → `will connect to 127.0.0.1:18091` → 4 处 `Connection refused` → `Application run failed`，`exit=1` |
| C 改之后 | `k8s` | 不设（清单默认 false） | 不设 | `Started ... in 11.383 seconds`、readiness 200、**0** 次连 TC |
| D 改之后 | `k8s` | `true` | `athena-seata:8091` | `use registry center type: file` → `will connect to athena-seata:8091` → `UnknownHostException: athena-seata` → `exit=1` |

场景 A 是本件的核心证据：**改之前 dev profile 一启动就死，改之后能正常起来**。B 和 D 证明
开关真的接在配置上——不是「配了但没用」，而是开了就一定去连、连不上就一定退出。C 是清单
的默认路径，第 61 件验过一次，这次连同新的 profile 结构再验一次。

`--selftest` 十二种情形：齐全 / 缺 seata 段 / 省略 enabled / 还是 nacos / 开关关着却写 nacos /
集群名对不上 / 地址没端口 / k8s 重复覆盖 / 三份不一致 / 还激活 seata profile / 清单缺开关 /
清单开关无地址。

真实仓库反向验证七条，各改一处跑完还原：① order 的 `registry.type` 改回 `nacos` → 红；
② order 删掉 `enabled` → 红；③ order 的 k8s profile 加回 `registry` → 红；④ point 的地址默认值
改成 `8099`（三份漂移）→ 红；⑤ stock 的 `profiles.active` 加回 `seata` → 红；⑥ 清单删掉
`SEATA_ENABLED` → 红；⑦ 清单 `SEATA_ENABLED: "true"` 又删掉 `SEATA_SERVER_ADDR` → 红。还原后
`rc=0`。①在改之前是**不响的**（当时校验寻址还挂在开关上），这正是把第 2 条提成无条件的原因。

顺便记一笔：改之前真实仓库 `rc=1`、报 6 条——三份都还激活 `seata`、三份都没显式 `enabled`。

## 5. 明确不做

- **不改 dev 默认值的语义边界**：`enabled` 默认 `false`，意味着 `java -jar` 直接起服务时
  分布式事务是关的。这和清单默认一致，也和「本机没有 seata-server」的事实一致；不为了
  「看起来像在用分布式事务」把默认值翻成 true。
- **不把 seata 配置抽成 `athena-common.yml`**：三个服务的 seata 段现在逐字一致，但抽公共
  import 会牵动 `check_health_groups.py`、`check_k8s_shutdown.py` 的 yml 解析链路（它们已经
  在读 import 链），属于另一件事。
- **不引入 nacos 客户端依赖**：那不是「补个 jar 就行」——seata 的 nacos 注册中心要一套
  Nacos 集群、命名空间、分组约定，而清单里连 Nacos 都没有。`file` 注册是这个仓库的定位。
- **不校验 seata-server 是否真在跑**：门禁要离线可跑，探活是部署后的 smoke 的事。
- **不删 `drill.sh` / IT 里已有的 `--seata.enabled=false`**：那些是显式关闭，比依赖默认值清楚。

## 6. 要开分布式事务时

```bash
# 本机 dev：起一个 seata-server（service-port 8091），然后
SEATA_ENABLED=true SEATA_SERVER_ADDR=127.0.0.1:8091 \
  java -jar services/athena-order-service/target/athena-order-service-1.0.0-SNAPSHOT-execute.jar \
  --spring.profiles.active=dev,eureka-client

# k8s：开关和地址一起改（见 k8s-seata.md 第 7 节）
kubectl -n athena patch cm athena-env --type merge \
  -p '{"data":{"SEATA_ENABLED":"true","SEATA_SERVER_ADDR":"athena-seata:8091"}}'
```

关掉期间，跨服务一致性靠库存扣减的幂等键（`deductNo`）+ 订单侧履约对账 + outbox 补偿兜底。
