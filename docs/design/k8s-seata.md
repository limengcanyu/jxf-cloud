# 连不上 TC 不是「事务降级」，是 Pod 起不来

`OrderServiceImpl` 上有 `@GlobalTransactional`，order / point / stock 三个服务都依赖
`athena-component-seata`。它们的 `application.yml` 写的是「通过 Nacos 发现 seata-server」：

```yaml
seata:
  registry:
    type: nacos
    nacos:
      server-addr: ${NACOS_ADDR:127.0.0.1:8848}
```

而 k8s 清单里既没有 Nacos、也没有 seata-server——9 个 Service 全是 `athena-*` 业务服务。
`SPRING_PROFILES_ACTIVE=k8s` 又把 `dev,eureka-client,seata` 三个 profile 一并覆盖掉，于是
k8s 下生效的正是上面这段 nacos 配置。

## 1. 我原先判断错了一半

第 60 件里我写的是「Pod 会一直连不上它，全局事务从未成功过」，隐含假设是：**服务能起来，
只是事务不生效**。实测把这个假设打掉了。

`globalTransactionScanner` 是**启动期 bean**。TC 连不上时：

```
WARN  ConfigServletWebServerApplicationContext : Exception encountered during context
      initialization - cancelling refresh attempt:
      BeanCreationException: Error creating bean with name 'globalTransactionScanner'
      defined in class path resource [.../SeataAutoConfiguration.class]:
      can not connect to [127.0.0.1:18091]
```

上下文初始化被取消，进程退出，Pod **CrashLoopBackOff**。不是「静默失效」，是响亮的失效——
只不过没人真的 apply 过这份清单，所以没人看见。

## 2. 更硬的发现：nacos 这条路本来就不通

按改之前的行为起一次（`--spring.profiles.active=dev,eureka-client`，`NACOS_ADDR=athena-nacos:8848`）：

```
INFO  RegistryFactory : use registry center type: nacos
WARN  ... cancelling refresh attempt: BeanCreationException: ... : com/alibaba/nacos/api/NacosFactory
```

`NoClassDefFoundError: com/alibaba/nacos/api/NacosFactory`——**nacos 客户端根本没在
classpath 里**。`spring-cloud-starter-alibaba-seata` 排除了 `io.seata` 的 starter，换成了
`org.apache.seata:seata-spring-boot-starter`，而 nacos 客户端从来不是它的传递依赖。

所以 `registry.type: nacos` 这段配置**在 dev 环境也从来没工作过**：不是「连不上 Nacos」，
是连 nacos 的类都不存在。三个服务能跑起来，是因为 `drill.sh` 和全部 IT 都加了
`--seata.enabled=false`——分布式事务在这些场景里一直是被关掉的。

这也解释了为什么 `registry.type: file` 是对的选择：file 注册中心是 seata 自带的，不需要
额外依赖。改完之后 `SEATA_ENABLED=true` 起服务，日志里是：

```
INFO  RegistryFactory : use registry center type: file
INFO  NettyClientChannelManager : will connect to 127.0.0.1:18091
```

注册中心不再报错，只剩下「那个端口没人听」——一旦环境真的提供 seata-server，就能连上。

## 3. 解法：清单显式表态

当时这一件把开关和寻址都写进了 `application-k8s.yml`；第 62 件收口后，开关、事务分组、
`file` 注册都挪回 `application.yml`（三份逐字一致），`application-k8s.yml` 只覆盖地址：

```yaml
# application-k8s.yml（order / point / stock 三份一致）
seata:
  service:
    grouplist:
      default: ${SEATA_SERVER_ADDR:athena-seata:8091}
```

为什么这么分工、dev 侧那段 nacos 怎么收的，见 [同一段 seata 配置，三份文件各写一遍](seata-config.md)。

清单 `athena-env` 对应给出：

```yaml
SEATA_ENABLED: "false"
SEATA_SERVER_ADDR: athena-seata:8091
```

默认关掉是因为**这份清单不含 TC**。关掉不是偷偷降级：开关写在清单上，`kubectl get cm` 就能
看见；要开就两步一起做——`SEATA_ENABLED: "true"` + 一个真实的 `SEATA_SERVER_ADDR`。

端口是 seata-server 的 `service-port`（默认 `server.port + 1000` = 8091），不是它的 Web
端口 7091。这个数字在 `docs/Seata/application.yml` 里，写错了连不上且不报「端口错」。

## 4. 判据

`scripts/check_seata_config.py`（`--root` / `--selftest`；第 62 件从 `check_seata_k8s.py`
改名并扩到 dev 与 k8s 两侧都管）：

| # | 判据 | 为什么 |
| --- | --- | --- |
| 1 | 依赖 seata 的服务，`application.yml` 必须有 seata 段且**显式**写 `seata.enabled` | 省略就是让 Spring 默认 true，然后连不上 TC CrashLoop |
| 2 | 清单 ConfigMap 必须有 `SEATA_ENABLED` | 开关要摆在部署面上，不能藏在 jar 里 |
| 3 | `SEATA_ENABLED` 为 true 时清单必须同时有 `SEATA_SERVER_ADDR` | 只开开关不给地址 = 必然 CrashLoop |
| 4 | `seata.enabled` 解析为 true 时校验 TC 寻址 | `vgroup-mapping` 的集群名必须在 `grouplist` 里有条目；地址剥掉 `${VAR:默认值}` 后必须是 `host:port` |
| 5 | seata 段里不许出现 `nacos`、写了 `registry.type` 就必须 `file`（**与开关无关**） | 结构错误，不是「要不要连 TC」的问题；第 62 件反向验证时发现，把它挂在开关上会让「改回 nacos」在默认配置下不被拦 |

第 4 条里最容易漏的是集群名：`vgroup-mapping` 写 `default`、`grouplist` 写 `default2`，
seata 会拿到一个空列表，然后**一句话都不报**（`getGroupListFromConfig` 找不到就返回空）。

判据 3 和第 60 件的门禁联动：`SEATA_SERVER_ADDR: athena-seata:8091` 会被
`check_k8s_endpoints.py` 扫到，`athena-seata` 必须登记在 `external-services.txt`——改名只改
一边会立刻红。

## 5. 实测

用临时 MySQL（`mysql:8.4`，跑完即删）+ `order` 的 execute jar，四个场景：

| 场景 | profile | `SEATA_ENABLED` | 结果 |
| --- | --- | --- | --- |
| 改之前 | `dev,eureka-client` | 未设（默认 true） | `use registry center type: nacos` → `NoClassDefFoundError: NacosFactory` → 上下文取消 |
| 改之前 | `k8s` | — | k8s profile 没有 seata 段，同样落到 nacos 分支，同上 |
| 改之后 | `k8s` | `false`（清单默认值） | `Started ... in 9.44 seconds`，readiness 200，日志里 0 处连 TC 的动作 |
| 改之后 | `k8s` | `true` + `127.0.0.1:18091`（无人听） | `use registry center type: file` → `will connect to 127.0.0.1:18091` → Connection refused → CrashLoop |

反向验证九条在 `--selftest` 里：齐全 / 缺 k8s profile / 省略 enabled / 开开关却还是 nacos /
缺 grouplist / 集群名对不上 / 地址没端口 / 清单缺开关 / 清单开关无地址。（第 62 件扩到十一
种，见 [seata-config.md](seata-config.md) 第 3 节。）

三条真实仓库反向验证：① 删掉 order 的 seata 段 → 红（回落 nacos）；② stock 的
`registry.type` 改回 `nacos` → 红；③ 清单把 `athena-seata` 写成 `athena-seata-tc`
（改名只改一边）→ 第 60 件门禁红、本件门禁绿，说明两件各管一段。

## 6. 明确不做

- ~~不擅自改 dev 的 seata 配置~~：第 62 件已经收口——dev 侧那段 nacos 一起就
  `NoClassDefFoundError`，收成与 k8s 同一套（`application.yml` 说明「是什么」，
  `application-k8s.yml` 只说「地址不一样」），见
  [同一段 seata 配置，三份文件各写一遍](seata-config.md)；
- 不把 seata-server 加进清单：有状态、要 store、要 TC 集群配置，和这份「参考清单」的定位不符；
- 不因为 `enabled=false` 就给 `@GlobalTransactional` 加告警：关掉是清单上写明的事实，不是意外；
- 不校验镜像里的 seata 版本与 TC 版本是否匹配（静态判断不了）。

## 7. 要开启分布式事务时

```bash
# 1. 确认集群里有一个真的 TC，例如 Service athena-seata:8091
# 2. 两个变量一起改，缺一个都会被门禁拦下
kubectl -n athena patch cm athena-env --type merge \
  -p '{"data":{"SEATA_ENABLED":"true","SEATA_SERVER_ADDR":"athena-seata:8091"}}'
# 3. 滚动重启三个服务
kubectl -n athena rollout restart deploy/athena-order deploy/athena-stock deploy/athena-point
```

关掉期间，跨服务一致性靠库存扣减的幂等键（`deductNo`）+ 订单侧履约对账 + outbox 补偿兜底，
这也是这些组件先于分布式事务落地的原因。