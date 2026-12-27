# 服务读的变量，清单得真的给

第 66 件修的是一处具体的静默失效：`monitor/athena-alert-service` 读 `${DB_USER:root}`，清单只给了 `DB_USERNAME`——变量名读不到就退回默认值 `root`，而默认值恰好能用，于是它一直拿 root 连库，健康检查全绿、告警照常落库，没有任何东西报警。那一件只堵住了「连库账号」这一个变量名；这一类问题的形状是**服务读一个变量、清单没给、默认值顶上**，跟变量叫什么无关。这一件把整类一次对完账。

## 三类形态，三种后果

| 形态 | 运行时后果 | 判据 |
| --- | --- | --- |
| 没有默认值的 `${VAR}`，清单也没注入 | Spring 解析占位符抛 `IllegalArgumentException`，Pod 起不来 | 报错（硬） |
| 有默认值且指向 `localhost` / `127.0.0.1` / `0.0.0.0`，清单没注入 | 容器里的 localhost 永远不是任何依赖；只要开关一打开就静默连本机失败 | 报错（确定错，只是现在被开关挡着） |
| Deployment 的 `env[].name` 与它 `envFrom` 的 ConfigMap/Secret 同名 key 并存 | `env` 生效、共享那份对这个 Deployment 静默失效；改清单的人改的是没生效的那份 | 报错（一处静默失效） |

第三类的现实例子：`athena-env` 的 `SPRING_PROFILES_ACTIVE` 是 `k8s`，而 `athena-eureka` 自己的 `env` 写 `eureka-server,k8s`。这是刻意的——覆盖值是共享值的超集，不会丢掉 `k8s`——但「刻意」只存在于写的人脑子里，下一个人改 ConfigMap 时会以为对 eureka 生效了。所以这类要写豁免说明，让意图留在仓库里。

## 判据

`python3 scripts/check_k8s_vars.py --root .`：

1. 每个**清单里真的部署了**的服务（镜像 `athena/<name>:<tag>` ↔ `<services|monitor|platform>/<name>` 目录），读它的 `application.yml` 与 `application-k8s.yml` 两份（主配置与 k8s 覆盖都生效；`application-dev.yml` 不进集群，不查），抽出所有 `${VAR}` 与 `${VAR:默认}`；
2. 注入集合 = 该 Deployment `envFrom` 引用的 ConfigMap/Secret 的全部 key ∪ 它自己的 `env[].name`；
3. 上面三类形态分别判错；
4. 豁免写在 `deploy/kubernetes/vars-waivers.txt`（一行「Deployment 变量名 原因」），**双向校验**——豁免的组合不再触发任何判据时报「豁免过期」，否则清单只会越堆越长。

`components/`、`extensions/`、`examples/` 里的 `application-*.yml` 是组件库的可选 profile（consul / nacos / zookeeper / kafka / rabbitmq …），不在清单里跑，不查——对它们报「没人给变量」只会逼人往清单里塞一堆用不上的 key。

## 实测与反向

正向：`[k8s-vars] 9 个 Deployment、59 处变量引用（24 处靠默认值）、4 条豁免` + `OK`。24 处靠默认值的是那些「集群里就该用默认值」的：`ORDER_RECONCILE_*`、`STOCK_RECONCILE_*`、`ATHENA_STOCK_*_ARCHIVE_*`、logback 的 `CONSOLE_LOG_PATTERN` / `LOG_LEVEL_PATTERN` / `PID` 等。4 条豁免就是上面那三处 `KAFKA_BOOTSTRAP_SERVERS:localhost:9092`（order / point / alert）与 eureka 的 `SPRING_PROFILES_ACTIVE` 覆盖。

`--selftest` 十种：一致 / 没有默认值又没人给 / 清单给了就放行 / localhost 默认值 / localhost 默认值带豁免 / 普通默认值不报 / env 覆盖共享 key / 覆盖带豁免 / 镜像找不到模块目录 / 豁免过期。

真实仓库反向三条：

1. 把 `vars-waivers.txt` 挪走 → `rc=1`，4 条 FAILED（1 条 env 覆盖 + 3 条 Kafka `localhost:9092`）——这就是本件要显式化的事实；
2. 往 alert 的 `application.yml` 塞一行 `probe-unset: ${AN68_UNSET}` → `rc=1`，报「读 ${AN68_UNSET} 却没有默认值，清单也没给——Pod 起不来」；
3. 往 `athena-env` 加 `KAFKA_BOOTSTRAP_SERVERS: athena-kafka:9092`（清单补了）→ `rc=1`，三条 Kafka 豁免全部报「豁免过期了，删掉这一行」——证明豁免清单是活的，不是永久免责。

## 明确不做

- **不扫 Java 里的 `System.getenv`**：`common/athena-common-security` 的 `JwtConst` 直接读 `JWT_PRIVATE_KEY` / `JWT_PUBLIC_KEY` 环境变量，清单 Secret 也确实给了——但静态扫 `System.getenv("X")` 会把测试、日志文案、诊断端点一起带上，误报远多于收益，这类手工读取留人工 review。
- **不查 `components/` `extensions/` `examples/` 的 profile**：见上，那些配置不对应集群里的 Deployment。
- **不做反向（清单给了但没人读）**：`athena-env` / `athena-secret` 是共享的，一个 key 可能被别的 Deployment 读、也可能被 `System.getenv` 读，判「没人用」会误报。
- **不把 24 处「靠默认值」都改成清单给**：本机开发要靠这些默认值起服务（`DB_HOST:127.0.0.1` 之类），清单再给一遍就是两处维护同一份事实——只在集群里**确定错**时才要求清单给。
- **不覆盖 `application-{dev,k8s,consul,nacos,…}.yml` 之外的 profile 组合**：只认清单实际激活的两份，跟着 `SPRING_PROFILES_ACTIVE` 做动态解析会把门禁变成第二个 Spring。
