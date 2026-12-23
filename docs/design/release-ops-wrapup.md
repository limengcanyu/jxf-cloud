# 发布与回滚运维链路：现在能回答什么

> 状态：收口（2026-12-22）。这条链路从「发布人自己记」做到「库里、接口里、值班命令里都能问到」，
> 到这里先停一停——再加字段是给值班多挤一句舒适度，收益不如把力气挪到业务侧。

## 1. 一句话

发布这件事原来只在发布人的终端里发生过：发没发、冒烟过没过、这批齐不齐、上次是谁发的、还能退几个版本，
全靠人记和翻聊天记录。现在这些都落进 `release_record` 一张表，读侧是 13 个只读口 + 一段值班命令。

## 2. 问题 → 入口 → 答案

| 想知道 | 问谁 | 答案长什么样 |
| --- | --- | --- |
| 这次发成了没有、冒烟过没过 | `POST /release/report`（`release.sh` 自动上报） | 落库一条 `kind=release`，`ok`/失败原因进 `report_json` |
| 最近十次都有谁、发了什么镜像 | `GET /release/history` | 倒序行：`application`/`kind`/`image`/`revision`/`environment`/`trigger`/`operator`/`batchNo` |
| 按条件翻历史 | `/release/history?application=&kind=&image=&operator=&environment=&trigger=&batchNo=&sinceHours=&limit=` | 条件精确匹配，空白当没给 |
| 某个服务发了几个版本、这版是第几格 | `GET /release/versions?application=` | 台账：每 tag 一行，`releases`/`failed`/`earlier` |
| 各服务近期表现 | `GET /release/stats`、`/release/operator-stats` | 次数、成功率、同镜像重启、回滚存活、按人 |
| 这一批到底发全了没有 | `GET /release/batch?batchNo=&applications=` | `expected`/`reported`/`failed`/`missing` + 每服务 `state ∈ ok\|failed\|missing` |
| 这批里谁重发过 | 同上，每项 `attempts` | 记录条数；`missing` 是 0。脚本那句会补「发过不止一次：order-service 2 次」 |
| 值班怎么一眼看一组 | `release.sh --status --services a,b [--batch-no CHG-…]` | 只读体检；带批次号时汇总下多一行「这批（…）：…」 |
| 还能退几个版本、退回哪里 | `GET /release/rollback-targets`、`release.sh --rollback` 当场提示 | 目标版本发过没有、跨度几格、候选版本、若回滚预演 |
| 回滚撤的是哪一版 | `GET /release/record?id=` | `rolledBackFrom` / `rolledBackBy` 双侧关联 |
| 发布单本身 | `release.sh --ticket`（`logs/release-<app>.md`） | 批次、环境、触发、跨度、报告链接、体检结论 |
| 表攒了多少、能删多少 | `GET /release/retention`（含四档 `tiers`）、`POST /release/retention/cleanup` | 总量/超期/可删/被钉住；清理结果带删掉的区间 |
| 索引结构对不对 | `GET /release/schema`、启动时 `ReleaseSchemaCheck` | `OK`/`MISSING`（带可粘的 ALTER）/`UNKNOWN` |

写口只有两个：`/release/report` 与 `/release/rollback`。其余全是只读，读不到就说「算不出」，不改退出码。

## 3. 三条贯穿全链的口径

- **环境**：`environment` 是可选筛选，不是必填。13 个口里 11 个收它；`record`、`retention`、
  `retention/cleanup`、`schema` 在 `EXPLAINED` 名单里写明为什么不筛（按 id 查、库级容量、库级结构）。
  名单由 `ReleaseReportControllerEnvironmentTest` 用反射钉住，新增读口不表态就红。
- **批次**：批次号是**人给的变更单号**（`--batch-no`），不是自动生成、没有批次表、没有状态机。
  「齐了没有」靠清单与记录比对算，不靠额外状态。老记录 `batch_no IS NULL`，天然不进任何批次。
- **kind**：`release` 与 `rollback` 分开存，回滚单只带 `kind` 与 `rolledBackTo`，不带冒烟计数。

## 4. 刻意不做

不做批次表 / 批次状态机 / 按批回滚 / 自动生成批次号；`/release/record` 不显示批次；
不按 `attempts` 排序或筛选；不给 `--status` 加 `--json`；不接 `/actuator/health`；
不做分布式发布锁、发布记录自动清理定时任务、Grafana annotation 画回滚事件；
`operator`/`environment` 不加索引，不做按人模糊匹配。理由都写在各篇设计里，不在这里复述。

## 5. 回归基线（2026-12-22）

- **全仓**：24 个模块串行 `mvn -o -DskipITs -fae test` 全绿，15 个模块有用例，合计 **788** 条（2026-12-23 第九次复跑：三批 `-pl` 串行一次全绿——批1 十三个模块 268；批2 user 11 / order 40 / stock 42；批3 point 158 + alert 269。第八次也是三批一次全绿（777）。第六次跑时 order 与 point 各被一次容器故障（`Communications link failure`、`ContainerLaunchException: Container startup failed for image mysql:8.4`）挂掉、单跑复绿，见第 5 节末尾；此前 777、771、769、759、735、731、719、713 也全绿过）（含后续补的键复用用例：订单 1 单测 + 1 IT、库存 1 单测 + 1 IT、积分扣减 1 单测 + 1 HTTP、积分调账 3 单测 + 2 HTTP、积分入账 1 服务层复用 + 1 消费链重放、冲突明细 4 写入 + 6 查询 + 1 HTTP、冲突明细归档 3 真库 + 5 调度 + 3 端点、按 bizKey 精确查 4 查询 + 1 HTTP、冲突写入侧指标 4 单测 + 2 真库、告警出站 webhook 7 单测 + 5 真库、告警恢复通知 2 单测 + 2 真库、通知重投入队 5 单测 + 退避 3 单测 + 一轮 9 单测 + 真库 7、死信清理 4 单测 + 6 真库、按严重度过滤 6 单测、告警事件留存 4 单测 + 7 真库）。
  并行构建（`-T 1C`）时 `athena-point-service` 的 Kafka IT 会因容器同时启动抢资源而超时
  （`Wait strategy failed`），单跑 47 秒通过——这是环境，不是代码；回归请串行跑。
- **alert-service**：单测 **177**（发布报告服务 85、指标 15、留存 13、重投一轮 11（含 dead/pending 两个 Gauge）、
  回执服务 10、webhook 20（含 6 条按严重度过滤）、结构体检 6、读口表态 3、订单消费 3、重投退避 3、
  死信清理调度 4、事件留存调度 4），**IT 92**（发布报告 55 + 回执 8 + 恢复通知 7 + 重投 7 + 死信清理 6 +
  事件留存 7 + 订单消费 2，均真 MySQL 8.4 / 真 HTTP），合计 **269**。
- **脚本**：`release.sh --self-check` **516 条 / 五十二种剧本**全绿；`verify.sh --k8s-only` 各段 OK
  （docs 12 处数字、metrics 6 指标/87 查询、release-params 69 函数/225 局部变量、release-reads 16 地址）。
- Testcontainers 容器每次跑完都清，只清 `label=org.testcontainers=true`，**并且要带 `-v`**：
  `docker rm -fv $(docker ps -a --filter "label=org.testcontainers=true" --format "{{.ID}}")`。
  `mysql:8.4` 镜像声明了 `VOLUME /var/lib/mysql`，每个测试容器都会带一个匿名卷（~200 MB），
  不带 `-v` 就留在 Docker VM 里。跑十来轮攒到 240 个卷、31 GB，把 VM 写满后新建容器直接
  `InnoDB ... error number 28 (No space left on device)` 退出，表现成一批 mysql 容器起不来、
  测试连不上（`Communications link failure` / 等 `SELECT 1` 超时），很像代码或并发问题，其实是磁盘。
  真遇到了：先 `docker system df` 看 `Local Volumes` 的可回收量，再 `docker volume prune -f`
  清掉**无引用的匿名卷**（`LINKS=0`；用户的具名卷挂在运行中的容器上，不会被清）。
- **同一台 Docker 上不要并行跑两套 Testcontainers 用例**。清理命令是按标签一刀切的
  `docker rm -f $(docker ps -aq --filter "label=org.testcontainers=true")`，哪个会话执行都会把
  别人正在用的容器一起删掉；受害方看到的是测试跑到一半 `Communications link failure` /
  `Failed to obtain JDBC Connection`，而模块单独跑又全绿。2026-12-22 实际撞过：本仓全量回归与
  同时进行的另一仓回归互相清容器，`athena-alert-service` 的 IT 跑了 739 秒才因连不上报 25 个错误，
  单独跑只要 60 秒且全绿。判据是「失败点集中在数据库连接、且同时段有另一个构建在执行」——
  等对方跑完重跑即可，不要改代码。
  2026-12-23 又连撞四次，四种表现都指向同一个原因，记下来备查：
  ① 容器被删 `Container is removed`（point-service 批次表、积分消费两条 IT）；
  ② MySQL 连不上 `Communications link failure` / `Failed to obtain JDBC Connection`
  （idempotent 四个用例期望 200 得 503、order 幂等 IT 七连坐）；
  ③ Kafka IT `创建测试 topic 失败 … TimeoutException`（reliable-message-kafka）；
  ④ 上下文起不来 `ApplicationContext failure threshold` 导致整模块 55 个错误（alert-service）。
  四次挂的模块各不相同、逐个单跑全绿，就是被别的会话 `docker rm -f …org.testcontainers=true` 连坐。
  想拿到一次整仓数字，就把 `-pl` 拆成两批串行跑，缩短单次暴露窗口。


## 6. 下一步

这条链路收口后转业务侧，按「设计 → 开发 → 测试 → 验收」一件一件来；候选从订单幂等边界、
库存扣减与归档时序、outbox 补偿与巡检、网关超时与重试语义里挑一个真问题。挑之前先扫缺口，不空谈。
