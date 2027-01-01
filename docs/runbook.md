# 值班手册：告警怎么处置

这份手册按告警名分节，只回答三件事：**这条告警到底在说什么、第一眼看哪里、什么情况下必须停机**。
手册里最关键的四段写操作（归档失败恢复、库存归档触发、积分过期触发、死信重投）由 `scripts/drill.sh` 端到端演练，改过端点或开关后先跑它。规则定义在 `deploy/monitoring/prometheus/rules/*.yml`，面板在 `deploy/monitoring/grafana/provisioning/dashboards/`，通知模板在 `deploy/monitoring/alertmanager/templates/`。
告警名与规则文件一一对应：每条规则都带 `annotations.runbook_url` 指向本文对应小节（锚点 `#alert-<小写告警名>`），通知正文里会直接给出这个链接（见第 8 节）。`scripts/verify.sh` 的 `[runbook]` 与 `[alertmanager]` 会检查这一点，`scripts/drill.sh alert-notify` 会用真 Alertmanager 验证通知正文里确实带链接。

## 0. 通用步骤

收到任何告警，先按顺序做这四步，不要直接重启：

1. **确认告警是不是真的**：`[runbook]` 不校验，但要自己看一眼告警的 `for` 时长和面板曲线。
   counter 类告警（`increase(...[5m]) > 0`）在实例重启后会因计数器回绕误报一次，重启完等 10 分钟再看。
2. **看面板**：`athena 运行时`（uid `athena-runtime`）看资源与 5xx；`athena 拒绝与失败`（uid `athena-rejections`）
   看业务拒绝、outbox、积分过期。
3. **看端点**：服务自己的管理端点给的是「读数」，不用连数据库就能判断任务是否在跑、上一轮删了多少、
   下一轮什么时候。端点 id 与开关见第 6 节。
4. **看日志和库**：日志关键字在每个小节里给了原文；确认结论后再动数据。

**通用判断：要不要停机**

| 情况 | 处置 |
| --- | --- |
| 后台任务失败/停摆，但业务写入正常（归档、巡检、对账） | 不停机。这些任务只影响清理与发现问题的速度，不影响下单 |
| 消费失败导致消息被丢、死信堆积 | 不停机，但要按 messageId 补；先止血（下游恢复）再补数据 |
| 订单说库存不足、库存服务没记录 | 先查网关；可能是请求根本没到库存服务，不要先去改库存 |
| 余额与流水不一致 | 不停机，禁止手工 `UPDATE` 余额，走 `/point/adjust` 的 `REPAIR` 且必须留人工记录 |
| 5xx 比例高且流量大 | 看是否单实例；必要时从网关摘掉该实例，不要整服务重启 |

## 1. 订单/库存幂等表归档

规则文件：`athena-order-request.yml`、`athena-stock-deduct.yml`、`athena-outbox-archive.yml`。

### AthenaOrderRequestArchiveFailed（下单幂等表归档在失败） <a id="alert-athenaorderrequestarchivefailed"></a>

- **含义**：最近 1 小时出现归档失败轮次。失败轮也会排下一轮，所以它会持续触发而不是报一次就停。
- **第一眼看**：`GET /actuator/order-request-archive` 的 `failedRounds`、`lastRunMillis`、`nextRunAt`；
  面板「归档任务 → 归档失败轮数」。
- **常见原因**：`order_request` 表被删/改名；数据库连不上或从库只读；连接池被打满。
  日志关键字：`下单幂等表归档失败`。
- **处置**：先修数据库连通性；表在但不是预期结构时按 `docs/sql/order.sql` 对齐。
  确认修好后 `POST /actuator/order-request-archive` 手动跑一轮，`success=true` 且 `deleted` 有值即恢复。
- **不要做**：不要把 `admin.enabled` 当成修复手段——端点只是手动跑一轮，绕不过数据库问题。

### AthenaOrderRequestTableGrowing（下单幂等表行数偏大） <a id="alert-athenaorderrequesttablegrowing"></a>

- **含义**：`order_request` 超过 500 万行且持续 6 小时。行数每轮归档后采样一次，不是实时 `COUNT(*)`。
- **第一眼看**：面板「归档任务 → 幂等表行数」的趋势；`ATHENA_ORDER_REQUEST_ARCHIVE_ENABLED` 是否为 `true`。
- **常见原因**：归档没开（默认就是关的）；`retention` 被调到几百天；调用方每次生成新的 `requestNo`
  （双击、重发本该带同一个号，用新号等于绕过幂等）。
- **处置**：确认归档开启后看「订单归档删除行数」是否 > 0；删除量为 0 但失败轮数也在 0 → 窗口内本来就没积压，
  去查调用方；两者都为 0 → 任务没跑，按 `AthenaOrderRequestArchiveFailed` 排查。
- **不要做**：不要为了让行数掉下来调小 `retention` 到 1 天以内（构造器会拒绝），也不要手工 `DELETE`
  ——删掉的键等于不再去重，迟到的重发会再下一单、再扣一次库存。

### AthenaStockDeductArchiveFailed（库存幂等表归档在失败） <a id="alert-athenastockdeductarchivefailed"></a>

- **含义/看哪里**：同上，换 `GET /actuator/stock-deduct-archive`，日志关键字 `库存扣减幂等表归档失败`。
- **处置**：先修数据库；恢复后 `POST /actuator/stock-deduct-archive` 验证，返回 `deleted` 有值即恢复。

### AthenaStockLedgerArchiveFailed（库存账本归档在失败） <a id="alert-athenastockledgerarchivefailed"></a>

- **含义**：`athena_stock_ledger_archive_total{result="failed"}` 最近一小时在涨，持续 30 分钟。
  账本只长不缩，对账本身不受影响，但这张表迟早会撑到没法全表扫。
- **第一眼看**：`GET /actuator/stock-ledger-archive`（需要 `athena.stock.ledger-archive.admin.enabled=true`
  且 exposure 里带 `stock-ledger-archive`）；日志关键字 `库存账本归档失败`。
- **常见原因**：表名不存在（新库没跑 `docs/sql/stock.sql`）；数据库不可用；归档被 DBA 锁表挡住。
- **处置**：先修数据库，再 `POST /actuator/stock-ledger-archive` 验证，`deleted` 有值或 `success=true` 即恢复；
  回执里的 `protected` 是这一轮因「对账点名过」而放过的行数（读的是对账缓存里最近一个成功轮）。
- **不要做**：不要手工 `TRUNCATE stock_ledger` 或写 SQL 清旧账——每个商品的最后一行是「账实对账」的
  基准，删光了它就从「账实一致」掉进「从未记账」，对账开始满屏误报。要清就用归档，它天然保住末笔；
  对账刚点名的断点行归档也不会删（`protected` 大于 0 就是在说这件事），别为了「删干净」把它手工删掉。

### AthenaStockDeductTableGrowing（库存幂等表行数偏大） <a id="alert-athenastockdeducttablegrowing"></a>

- **第一眼看**：面板「归档任务 → 幂等表行数」；`ATHENA_STOCK_DEDUCT_ARCHIVE_ENABLED`。
- **常见原因**：归档没开；`deductNo` 没按订单生成（订单侧约定是 `order-<id>`，写错就永远不重复）。
- **不要做**：同订单侧，不手工删、不调小窗口。

### AthenaOutboxArchiveFailed（outbox 表归档失败） <a id="alert-athenaoutboxarchivefailed"></a>

- **含义**：最近 1 小时本地消息表归档失败。日志关键字：`outbox 表归档失败`。
- **第一眼看**：`GET /actuator/outbox` 的归档读数（上一轮删除量、表行数、下一轮时间）。
- **常见原因**：`outbox_message` 表未建、从库只读、数据库抖动。
- **处置**：修连通性后等一轮；`AthenaOutboxTableGrowing` 会跟着恢复。归档只删 `SENT` 且超窗口的行，
  不影响未投递消息——不必因为这条告警停投递。

### AthenaOutboxTableGrowing（outbox 表行数持续偏高） <a id="alert-athenaoutboxtablegrowing"></a>

- **含义**：表超过 200 万行且持续 6 小时。按「日发送量 × 保留窗口」估算是否合理。
- **第一眼看**：`GET /actuator/outbox` 的 `rows`；`ATHENA_RELIABLE_MESSAGE_OUTBOX_ARCHIVE_ENABLED`。
- **常见原因**：归档没开、`retention` 过长、消息量确实涨了（这时该加分区/换存储，不是调窗口）。
- **不要做**：不要为了让告警消失把 `retention` 调到 1 天——未投递消息不会被归档，但已投递的行删早了会让
  重放失去依据。

## 2. outbox 投递与巡检

规则文件：`athena-outbox.yml`、`athena-outbox-patrol.yml`。

### AthenaOutboxDeadLetters（本地消息表出现死信） <a id="alert-athenaoutboxdeadletters"></a>

- **含义**：死信 ≥ 1 条持续 30 分钟。死信是重试耗尽仍失败的消息，不会再自动投。
- **第一眼看**：`GET /actuator/outbox` 的死信条数与最老死信年龄；面板「outbox 滞留/死信」。
- **处置**：按 `messageId` 查日志里的失败原因（下游 4xx 还是序列化错误）；下游修好后
  `POST '/actuator/outbox?replayAllDead=true'` 重投（完整命令见第 6.1 节；参数是查询参数，不是 JSON body）。
  重投是幂等的（消费侧按 messageId 去重），
  但**必须先确认下游能接**，否则只是把死信再打一遍。
- **不要做**：不要直接 `DELETE` 死信行，丢的是业务消息。

### AthenaOutboxBacklog（本地消息表积压） <a id="alert-athenaoutboxbacklog"></a>

- **含义**：`PENDING` 超过 1000 条持续 10 分钟。
- **第一眼看**：`athena_outbox_pending` 曲线与「按 topic」分布；`MessageSender` 是否可用；Kafka 是否在。
- **处置**：下游 MQ 恢复后积压会自动消化；持续不降看投递线程日志（`dispatch` 相关）与
  `athena.reliable-message.dispatch-enabled`。

### AthenaOutboxStalePending（outbox 消息长期未被投递） <a id="alert-athenaoutboxstalepending"></a>

- **含义**：`PENDING` 超过 `pending-stale`（默认 10m）没被动过——比积压更严重，通常意味着**投递定时器没跑**。
- **第一眼看**：该服务的 `athena.reliable-message.dispatch-enabled`；`OutboxDispatchScheduler` 是否启动。
- **常见原因**：配置里把 dispatch 关了；实例被缩容到没有定时任务；调度线程被异常打死（这一版不会，
  但要看日志有没有反复 ERROR）。
- **处置**：恢复定时任务后消息会被重新捞起；确认没有重复投递（消费侧按 messageId 去重）。

### AthenaOutboxStaleSending（outbox 存在僵死锁） <a id="alert-athenaoutboxstalesending"></a>

- **含义**：`SENDING` 超过 `sending-stale`（默认 5m）仍被锁住。这些消息既不会重试也不会转死信，是最隐蔽的一种。
- **第一眼看**：`GET /actuator/outbox` 的 `stale.sending`；数据库与应用服务器的时钟差。
- **常见原因**：`lock-timeout` 大于 `sending-stale`；应用机器时钟漂移；进程在发送中被 kill -9。
- **处置**：等 `lock-timeout` 过期后它们会被重新捞起；若持续，先把 `lock-timeout` 调到小于 stale 窗口，
  再看该实例是否频繁重启。

### AthenaOutboxDeadAged（死信超过一天没人处理） <a id="alert-athenaoutboxdeadaged"></a>

- **含义**：最老死信年龄 > 86400 秒。`AthenaOutboxDeadLetters` 的升级版，说明没人管。
- **处置**：必须当天处理，流程同上（查原因 → 修下游 → `replayAllDead`）；处理不了就升级到业务负责人。

### AthenaOutboxPatrolSlow（outbox 巡检单轮耗时过长） <a id="alert-athenaoutboxpatrolslow"></a>

- **含义**：最近一轮巡检 > 30s（默认 interval 1m 的一半）。巡检慢会挤占下一次巡检。
- **第一眼看**：`GET /actuator/outbox` 的 `lastRunMillis`；`athena_outbox_message` 的
  `idx_status_updated` 是否还在；表有多大。
- **处置**：索引被删就补；表太大先让归档跑起来（第 1 节）；改过 `patrol.interval` 的话这条阈值要同步改。

### AthenaOutboxPatrolStalled（outbox 巡检停摆） <a id="alert-athenaoutboxpatrolstalled"></a>

- **含义**：最近 5 分钟零轮次。**最危险的一种**：stale / dead.age / 耗时这些 Gauge 会停在最后一轮的值上，
  面板看起来一切正常。
- **第一眼看**：日志 `outbox 补偿巡检已启动`；`athena.reliable-message.patrol.enabled`；
  `GET /actuator/outbox` 的 `nextRunAt` 是否停在过去。
- **常见原因**：patrol 被关；实例缩容到 0 副本或只剩一个不做定时任务的实例；线程池被别的任务占死。
- **处置**：恢复 patrol 后等一轮，`nextRunAt` 往前推进即恢复；这期间 stale 数据不可信，要手工查库确认。

### AthenaOutboxPatrolFailing（outbox 巡检自己失败） <a id="alert-athenaoutboxpatrolfailing"></a>

- **含义**：最近 10 分钟巡检失败。日志关键字：`outbox 巡检失败`。
- **第一眼看**：`GET /actuator/outbox` 的 `nextRunAt` 有没有推进；`stale` / `dead.age` 这些读数是不是
  还停在失败前那一轮——巡检失败时它们不会更新，看起来「一切正常」。
- **常见原因**：`outbox_message` 表未建、数据库不可用或从库只读。
- **处置**：修连通性，等一轮 `nextRunAt` 推进即恢复。巡检失败**不代表投递失败**：投递是独立线程，
  这期间照样在发消息，不要因为这条告警去停投递。

## 3. 积分任务

规则文件：`athena-point-expiry.yml`、`athena-point-reconcile.yml`。

### AthenaPointExpireStalled（积分过期任务停摆） <a id="alert-athenapointexpirestalled"></a>

- **含义**：近 2 小时零轮次（默认 interval 1h，本应有 2 轮）。窗口是 interval 的两倍，改 interval 要同步改规则。
- **第一眼看**：`GET /actuator/point-expiry` 的 `nextRunAt`、`runs`；日志 `积分过期任务已启动`；
  `athena.point.expiry.enabled`。
- **处置**：恢复后 `POST /actuator/point-expiry` 手动跑一轮；停摆期间积分不会过期，恢复后会把积压一次性清掉，
  注意看 `expiredBatches` 和数据库压力。

### AthenaPointExpireRoundFailed（积分过期任务整轮失败） <a id="alert-athenapointexpireroundfailed"></a>

- **含义**：近 1 小时有轮次整体抛异常，过期不推进。日志关键字：`积分过期任务失败`。
- **第一眼看**：`failedRounds`；表 `point_lot` 是否存在、数据库是否可用。
- **注意**：单批失败（余额不足等业务原因）只记 `athena_point_expire_failed_total`，**不会**触发这条；
  触发了就是整轮挂了。

### AthenaPointExpireSlow（积分过期单轮耗时过长） <a id="alert-athenapointexpireslow"></a>

- **含义**：单轮 > 1800s（默认 interval 的一半）。
- **第一眼看**：`lastRunMillis`；`point_lot` 的到期索引；表量级。
- **处置**：索引缺失先补；量太大先确认 `batchSize`/`maxBatches` 没被调得过大。

### AthenaStockReconcileMismatch（库存账本与余额不一致） <a id="alert-athenastockreconcilemismatch"></a>

- **含义**：对账发现八类问题之一，持续 10 分钟。这是**账不平**，不是任务故障。八类分别是：
  账实不符（余额与账本末笔快照对不上）、账链断裂（本笔快照 ≠ 上一笔快照 + 本笔变动）、
  扣减有记录但没账、有库存但从未记账、**有账没货**（账本有、`stock_tbl` 里没有这个商品）、
  调整凭据有但对不上账本（凭据无账 / 账无凭据 / 两边都在但商品、变动量、调整后余额有一项不符）。
- **第一眼看**：`curl -s 'http://127.0.0.1:8031/stock/reconciler'`——**不带参数读的是最近一轮调度记录**
  （`source=CACHED` + `ageMinutes` + `round`），那才是告警当时看到的东西；`data.report` 里八栏各带
  `commodityCode` / 账本 `id` / `deductNo` / `adjustNo` 与差额；再看 stock-service 日志里同名的 ERROR 行。
  账链断裂给的是**出问题那一行**的 `id`，直接 `SELECT * FROM stock_ledger WHERE id = ?`。
  要「现在到底平不平」加 `live=true`（现查）；缓存里是失败轮时返回 200 但 `success=false` +
  `failureMessage`，那说明那一轮根本没查成，Gauge 上的数是上一轮留下的。
- **注意（库存侧特有）**：账本归档（180 天窗口）只留每个商品末笔，**断点那一行会被删掉**——
  告警第二天再查可能什么都看不到，那不是修好了，是证据没了；所以先读缓存，再决定要不要归档。
  同理「扣减无账」依赖 `stock_deduct`，它也有幂等归档，窗口一过这一栏自动清零。
- **处置**：先分类再动手——
  - 账实不符：查这一笔之后的余额是谁改的（`stock_ledger` 末笔之后有没有手工 `UPDATE stock_tbl`）；
    确认余额错就补一条 `ADJUST` 账（带真实差额），不要只 `UPDATE` 余额，否则账实永远差一截。
  - 账链断裂：看那一行的 `balance_after` 是不是被直接改过；错的是快照就改回来，错的是变动就补 `ADJUST`。
  - 有账没货：`orphanLedger` 一件商品一行（`ledgerRows` 是账本行数、`lastId` 是最后一笔）。先查商品是不是
    真该删：该删就把这件商品的账本一起清掉（归档只管窗口外的，手工删的得手工清），是误删就把商品行与余额补回去，
    **别只补商品行**——余额得跟账本末笔快照对齐，否则下一轮账实又对不上；
  - 扣减无账：`deductNo` 在 `stock_deduct` 里有行但账本没有——只可能是扣减走了别的路径或事务边界写错；
    查代码，不要手工补账（补了也对不上，因为不知道当时的余额）。
  - 从未记账：新商品建了库存没走开账。跑 `docs/sql/stock.sql` 末尾的开账语句即可（幂等）。
  - 调整凭据无账（`adjustsWithoutLedger`）：`stock_adjust` 有凭据、账本里找不到 `ref_no = 'adjust-<adjustNo>'`
    的 `ADJUST` 行。**先看 `createdAt` 是不是落在账本覆盖范围之外**——账本留 180 天、凭据留 365 天，
    这条检查已经自动按账本最早一行设下界，能报出来的就是覆盖范围内真丢的账：查 `applyAdjust` 的事务
    有没有在写账本前失败，或者有没有人手工删过账本行。补账要带 `balance_after`（凭据里有），补完跑一轮 `live=true` 复核。
  - 调整账无凭据（`orphanAdjustLedger`）：账本里有 `ADJUST` 行、凭据表里没有，或者 `ref_no` 不是
    `adjust-` 前缀。后者说明有人绕开调整接口直接往账本塞了行——先查是谁写的，别急着删。
  - 调整配对字段不符（`adjustMismatches`）：两边都在但 `commodityCode`/`delta`/`balanceAfter` 有一项不一致，
    报告里两边的值都给出来了。以凭据为准改账本（凭据是业务单据、账本是派生物），改完余额也要跟着核对，
    下一轮 `live=true` 确认三项全对上。
- **不要做**：不要自动重算余额、不要批量补账——这一版只报警，人工确认后才动账；
  也不要把开账之前的扣减当漏账处理，那些补不出来（没有余额快照）。
- **注意**：失败轮不更新 `last.mismatch`，所以这里的数可能是**几小时前那次成功**的。先看
  `AthenaStockReconcileFailed` 有没有在响——在响就先修失败，别拿一个冻住的数下结论。

### AthenaStockReconcileFailed（库存对账连续失败） <a id="alert-athenastockreconcilefailed"></a>

- **含义**：1 小时内库存对账失败轮数 > 0，持续 30 分钟。**这不是「账都平」，是这一轮压根没查成**。
  最常见的原因是 `stock_ledger` / `stock_deduct` 表没建（上线漏跑 `docs/sql/stock.sql`）或库不可用；
  前者探针不红、对账永远 0 条不一致，长得和「账都平」一模一样，这条告警就是为它加的。
- **第一眼看**：`curl -s 'http://127.0.0.1:8031/stock/reconciler'` 默认读缓存——上一轮失败时它回
  **200**，`success=false`、`report` 为 `null`、`failureMessage` 就是原因（截断 200 字符）；
  stock-service 日志里有同一时间的 `库存对账失败`。再看 `SHOW TABLES LIKE 'stock_%'` 与库连通性。
- **处置**：表缺就按 `docs/sql/stock.sql` 建表（含末尾的开账语句）；库不可用先修库。修好后
  `curl -s 'http://127.0.0.1:8031/stock/reconciler?live=true'` 手工跑一轮，拿到的是现在的结论。
- **注意**：这条告警用的是 1 小时滑动窗口，**失败一次之后 1 小时它会自己恢复**——恢复只说明
  「最近一小时没有新的失败」，不说明「下一轮跑成了」（下一轮在 24h 后）。别把自动恢复当修好。
- **不要做**：不要因为这条告警把 `AthenaStockReconcileMismatch` 静默掉；也不要拿 `last.mismatch`
  当现在的结论——失败轮不更新它，那个数是上一轮的。

### AthenaOrderFulfillmentMismatch（订单履约与库存扣减不一致） <a id="alert-athenaorderfulfillmentmismatch"></a>

- **含义**：订单侧对账最近一轮发现不一致，持续 10 分钟。三类：缺扣（订单落了、库存没有对应扣减，
  **有超卖风险**）、数量不符（两边都在但数量不同）、未记账（扣了但库存账本没有 `OUT` 行）。
- **第一眼看**：`curl -s 'http://127.0.0.1:8011/order/reconciler'`。**默认读的是定时器最近跑的那一轮**
  （`source=CACHED`、`ageMinutes` 说多久以前、`round` 说第几轮），那才是告警那个时点的现场：
  `data.report` 里三类各带 `orderId` / `deductNo` / `count`。日志里同一时间段有同名的 ERROR 行。
  `unclassified` 是加 `kind` 列之前的历史单数，**不是问题数**，别把它的涨落当告警。
  读数里的 `sweepFromId` 是**下一轮从哪个订单 id 往下扫**（定时对账一圈一圈从新往旧扫，扫到底再回到最新）：
  `null` 表示下一轮从最新开始；它是非空且 `nextRunAt` 又很靠后时，说明这一圈还要走很久——
  老单的不一致只能等它扫到，别拿 `live` 去补这一段。`sweptOrders` / `roundsSinceWrap` 是**这一圈**已经
  扫了多少笔、跑了几轮（回卷后归零），`wraps` 是累计跑完过几圈；拿 `sweptOrders ÷ roundsSinceWrap` 就是
  每轮速度，乘一下还剩几轮就有个数。`lastLapAt` 是**最近一次完整跑完一圈**的时刻，判断「这份结论够不够新」看它：
  它比 `checkedAt` 早几小时是正常的（`checkedAt` 只是这一轮），比 `checkedAt` 还新、或者 `wraps=0` 却有值，
  那才是异常。
- **要看现在**：加 `live=true`，`curl -s 'http://127.0.0.1:8011/order/reconciler?live=true'`。
  它与缓存那一轮不一致是正常的（中间有人补过扣、或者又下了几百笔单把老的挤出扫描窗口）——
  **解释告警以缓存那一轮为准**，`live` 只回答「现在还有没有」。
- **缓存是进程内存**：order-service 重启过就空了，这时只能看现查，并回去翻日志里同一时段的 `orderId`。
  缓存空不等于问题没了。
- **处置**：按 `deductNo`（`order-<id>`）去 `stock_deduct` 与 `stock_ledger` 各查一次，先确认是哪一步断的——
  - 缺扣：查这一单的下单日志与库存侧日志，确认当时是超时、被熔断挡掉、还是根本没过 Feign。
  - 数量不符：以订单为准还是以库存为准要人判（库存少扣了补扣会超卖，要人工确认库存实际出货量）。
  - 未记账：库存扣了但账本没行，属库存侧事务问题，按库存对账那节的办法处置。
- **不要做**：不要自动补扣、不要批量改 `stock_tbl`；也不要因为这条告警就把熔断关掉，
  熔断响的时候对账是「没结论」而不是「一切正常」（那时会熔 `AthenaOrderReconcileFailed`）。

### AthenaOrderReconcileFailed（订单履约对账连续失败） <a id="alert-athenaorderreconcilefailed"></a>

- **含义**：1 小时内对账失败轮数 > 0，持续 30 分钟。**这不是「账都对」，是这一轮压根没查成**。
- **第一眼看**：`curl -s 'http://127.0.0.1:8011/order/reconciler'` 默认读缓存：上一轮失败时它回 **200**，
  `success=false`、`report` 为 `null`、`failureMessage` 就是原因（这就是「那一轮为什么没结论」）；
  日志里有同一时间的 `订单履约对账失败`。`live=true` 现查才会回 503「本轮对账没有结论」，
  两者都是「没查成」，区别只在于答案来自哪一轮。再看 stock-service 是否可用。
- **处置**：先修库存服务的可用性（或是 Feign 超时配置），对账不需要处理——下一轮会自动恢复；
  如果库存长期不可用，这段时间的订单要人工抽查，别等对账恢复了才发现攒了一批缺扣。
- **不要做**：不要把这轮失败当成「0 条不一致」写进值班记录；也不要拿缓存里更早那一轮的数
  当成现在的结论（`ageMinutes` 会说话：几小时前的那一轮只是一个基线）。

### AthenaPointBalanceMismatch（积分余额与流水不一致） <a id="alert-athenapointbalancemismatch"></a>

- **含义**：对账发现账户余额 ≠ 流水合计，持续 10 分钟。这是**账不平**，不是任务故障。
- **第一眼看**：point-service 日志里的 `pointCode/balance/flowTotal/diff`；`GET /point/flow?pointCode=...`。
- **处置**：先判断是流水缺还是余额错（流水与业务单据对得上 → 余额错；流水本身缺 → 查写入方）。
  确认后用 `POST /point/adjust` 的 `REPAIR`（以流水为准修余额），不要在数据库里 `UPDATE`。
  上线前的批次回填没执行也会长期报这条，见 README「上线前必须执行 `docs/sql/point.sql` 末尾脚本」。
- **不要做**：不要自动修复、不要批量调账——这一版刻意只报警，人工确认后才动账。

## 4. 消费与 Kafka

规则文件：`athena-consumer.yml`、`athena-kafka-lag.yml`。

### AthenaConsumerFailed（消费失败，消息在丢） <a id="alert-athenaconsumerfailed"></a>

- **含义**：5 分钟内失败 > 0。重试 3 次后被 `DefaultErrorHandler` 丢弃——**这条最急**。
- **第一眼看**：日志里按 `consumer` 与 `messageId` 找失败原因；面板「下游与消息」。
- **处置**：先修原因（下游、反序列化、约束冲突），再按 messageId 补发；补发走原始业务入口，
  不要直接写库。
- **不要做**：不要只把日志级别调高让它不报——丢弃是真实的。

### AthenaConsumerDuplicateSpike（重复消息占比过高） <a id="alert-athenaconsumerduplicatespike"></a>

- **含义**：近 10 分钟重复消息占比过高。
- **常见原因**：上游投递重复（outbox 重投、Kafka 至少一次）；实例反复重启导致 offset 回退。
- **处置**：消费侧按 messageId 去重是设计内的，重复本身不丢数据；要查的是**为什么变多**：
  看 `athena_outbox` 的重投记录与实例重启历史。

### AthenaConsumerSlow（消费处理变慢） <a id="alert-athenaconsumerslow"></a>

- **含义**：平均单条处理时间持续 15 分钟偏高。
- **第一眼看**：数据库慢查询、下游调用耗时；分区数是否不够（同一 group 内并行度）。
- **处置**：慢 SQL 先优化；下游慢先限流/降级；确实是量涨了再加分区（加分区要评估顺序性要求）。

### AthenaConsumerStalled（消费停摆：有积压但没有活着的消费者） <a id="alert-athenaconsumerstalled"></a>

- **含义**：group 有积压但成员数为 0。
- **第一眼看**：消费者容器是否在跑；是否卡在重平衡；订阅是否失败（日志里的 `Rebalance` / `subscribed`）。
- **处置**：把消费者拉起来即可，积压会自己消化；不要删 topic 或重置 offset。

### AthenaConsumerLagHigh（消费积压持续偏高） <a id="alert-athenaconsumerlaghigh"></a>

- **含义**：group 的积压 15 分钟没降下来，但消费者还活着（活着的判断见 `AthenaConsumerStalled`）。
- **第一眼看**：`athena_kafka_consumer_lag` 的斜率；对应消费者的处理耗时（`AthenaConsumerSlow`）；
  这段时间是否有流量突增或重放。
- **常见原因**：单条处理变慢（数据库/下游）；消息量确实涨了；分区数太少，实例加再多也用不上。
- **处置**：慢就先修慢；量大先加实例，实例数到分区数上限后再加分区（加分区前确认该 topic 是否要求顺序性，
  需要顺序的只能在分区内有序）。

### AthenaConsumerLagCollectFailed（lag 采集失败，积压数据不可信） <a id="alert-athenaconsumerlagcollectfailed"></a>

- **含义**：最近一次采集失败持续 10 分钟，停摆/积压告警被自动抑制——**这段时间的 lag 数据全是旧的**。
- **第一眼看**：broker 连通性、ACL、消费组名是否写错。
- **处置**：修好后等一次采集成功；期间判断积压只能用 `kafka-consumer-groups.sh` 手工看。

## 5. 网关、5xx 与两端对账

规则文件：`athena-gateway-downstream.yml`、`athena-gateway-route-timeout.yml`、`athena-runtime.yml`、
`athena-rejection-cross-check.yml`。

### AthenaGatewayDownstreamUnavailable（网关连不上下游） <a id="alert-athenagatewaydownstreamunavailable"></a>

- **含义**：5 分钟内网关把若干请求转成 503。日志关键字：`下游调用失败，已转成 503`，后面带 path。
- **第一眼看**：日志里的 path → 哪个服务；注册中心里该服务有没有实例；`GET /actuator/gateway-routes` 与
  `/actuator/health` 的路由健康分量。
- **处置**：服务没起来就先拉起；起了但没注册看注册中心配置；只有一个实例挂了从网关摘掉它。

### AthenaGatewayDownstreamTimeout（网关等下游响应超时） <a id="alert-athenagatewaydownstreamtimeout"></a>

- **含义**：5 分钟内转成 504（全局 `response-timeout=10s`）。日志里同样带 path。
- **第一眼看**：该服务 P95；是否慢 SQL、线程池打满、单实例卡住。
- **处置**：先定位是全局慢还是单实例；单实例摘掉，全局慢优化下游。**不要**直接把超时调大掩盖问题。

### AthenaGatewayRouteTimeouts（网关路由 X 持续超时） <a id="alert-athenagatewayroutetimeouts"></a>

- **含义**：某条路由 10 分钟超时 > 5 次，`route` 标签给出路由 id。
- **第一眼看**：该路由的 per-route 超时（stock/user 是 3s，其余 10s）是否过紧；下游 P99。
- **处置**：下游确实变慢先修下游；确认是超时值过紧再调 per-route，改完要在网关配置里留注释说明原因。

### AthenaGatewayRouteUnknownFailure（有请求在路由匹配前就失败） <a id="alert-athenagatewayrouteunknownfailure"></a>

- **含义**：失败拿不到 route id（`route="unknown"`）。
- **第一眼看**：注册中心是否缺服务、路由表是否为空（`GET /actuator/gateway-routes`）。
- **处置**：补路由配置或拉起服务；这类失败对调用方是 404/503，不会进任何服务日志，只能从网关看。

### AthenaHttpServerErrorRateHigh（服务 5xx 比例超过 5%） <a id="alert-athenahttpservererrorratehigh"></a>

- **含义**：近 5 分钟 5xx 占比 > 5% 且流量 > 0.2 req/s（低于阈值不报，避免 1/3 这种噪声）。
- **第一眼看**：`athena 运行时`的 5xx 与 P95 → 哪个 uri；再用网关「下游失败（按 type）」区分自身异常与下游透传。
- **处置**：自身异常看该服务日志堆栈；下游透传看被调服务。必要时先从网关摘实例，不要整服务重启。

### AthenaStockInsufficientNotMatching（订单说库存不足，库存服务却没记录） <a id="alert-athenastockinsufficientnotmatching"></a>

- **含义**：订单侧 `stock-insufficient` 比库存侧 `insufficient` 每秒多 > 0.2 次，持续 10 分钟。
  说明有一批下单请求**根本没到库存服务**就被判成库存不足。
- **第一眼看**：`athena_gateway_downstream_failure_total`（503/504）、库存服务实例数与熔断状态、
  订单日志里的 `下游服务已熔断/暂不可用`。
- **处置**：按网关链路查——服务挂了拉起、熔断半开等自愈、连接池打满扩池；**不要**去改库存数据，
  库存侧的账是平的。
- **口径**：这条只报「订单多、库存少」单向；反向（库存拒绝多于订单记录）是订单侧回滚/重试造成的，不告警。

## 6. 管理端点速查

端点默认都不暴露，需要两把锁都开：装配开关 + `management.endpoints.web.exposure.include` 里加端点 id。
仓库默认只放行 `health,info,metrics,prometheus`（`common/athena-common-web/src/main/resources/athena-common.yml`），
所以下表每一行都要自己把对应 id 加进去——只开装配开关、不加 exposure 的话，请求是 **404**，
和「端点根本不存在」长得一模一样，很容易被当成服务没起来。加 id 的写法见第 6.1 节开头。

| 端点 | 两把锁（装配开关 + exposure 里要加的 id） | 读什么 | 写什么 |
| --- | --- | --- | --- |
| `GET/POST /actuator/outbox` | `athena.reliable-message.admin.enabled` + exposure 加 `outbox` | outbox 滞留/死信、巡检与归档读数、`nextRunAt` | `?replayAllDead=true` 重投死信 |
| `GET/POST /actuator/point-expiry` | `athena.point.expiry.admin.enabled` + exposure 加 `point-expiry` | 轮数、失败轮、耗时、下一轮时间 | 手动跑一轮过期 |
| `GET/POST /actuator/stock-deduct-archive` | `athena.stock.deduct-archive.admin.enabled` + exposure 加 `stock-deduct-archive` | 删除量、失败轮、表行数、下一轮时间 | 手动跑一轮归档 |
| `GET/POST /actuator/order-request-archive` | `athena.order.request-archive.admin.enabled` + exposure 加 `order-request-archive` | 同上（订单侧） | 手动跑一轮归档 |
| `GET/POST /actuator/point-conflict-archive` | `athena.point.conflict-archive.admin.enabled` + exposure 加 `point-conflict-archive` | 删除量、失败轮、明细表行数、下一轮时间 | 手动跑一轮归档 |
| `GET/POST /actuator/stock-ledger-archive` | `athena.stock.ledger-archive.admin.enabled` + exposure 加 `stock-ledger-archive` | 删除量、失败轮、账本行数、下一轮时间 | 手动跑一轮归档（每个商品恒留末笔） |
| `GET/POST /actuator/stock-adjust-archive` | `athena.stock.adjust-archive.admin.enabled` + exposure 加 `stock-adjust-archive` | 删除量、失败轮、凭据行数、下一轮时间 | 手动跑一轮归档（窗口 365 天） |
| `GET /actuator/gateway-routes` | bean 默认装配，`athena.gateway.routes-endpoint.enabled=false` 可关（默认**不在** exposure 里，排障时临时加，用完撤掉） | 每条路由生效的响应/连接超时、目标实例数 | 无 |
| `GET /actuator/health`、`/metrics`、`/prometheus` | 内建 | 健康分量（含路由健康）、指标 | 无 |

触发类操作有两个共同约束：**已有轮次在跑时返回 `skipped=true`（不排队）**；**失败返回 `success=false`
而不是 5xx**。看到 `skipped=true` 不是故障，等当前轮跑完再触发。

### 6.1 可直接复制的命令

下面的命令就是 `scripts/drill.sh` 实际执行的命令（演练按 `# drill:` 标记取用），改端点或参数时两边一起变。
`${PORT}` 换成目标服务端口（order 8011、stock 8031、point 8021；演练里用 18011/18031/18021）。

**先打开 exposure，不然下面全是 404。** 这些端点不在默认的 `management.endpoints.web.exposure.include` 里
（默认只有 `health,info,metrics,prometheus`），起服务时要把它连同手上要用的 id 一起放行。
`scripts/drill.sh` 就是这么起演练服务的：它按段传 `MANAGEMENT_ENDPOINTS_WEB_EXPOSURE_INCLUDE`，
跑订单归档那一段传的是 `...,order-request-archive`，看 outbox 那一段传的是 `...,outbox`。
自己在本地起服务同理，以订单服务为例：

```bash
# 可执行 jar 在各服务 target 下；跑归档加 order-request-archive，看 outbox 加 outbox
MANAGEMENT_ENDPOINTS_WEB_EXPOSURE_INCLUDE=health,info,metrics,prometheus,order-request-archive,outbox \
  java -jar athena-order-service-1.0.0-SNAPSHOT-execute.jar --server.port=8011
```

命令行参数 `--management.endpoints.web.exposure.include=...` 等价。改完必须**重起**：
路由是启动时按 include 注册的，不是每次请求现查——改配置文件不重起，看到的一直是 404。

读快照：

```bash
curl -s "http://127.0.0.1:${PORT}/actuator/order-request-archive"
curl -s "http://127.0.0.1:${PORT}/actuator/stock-deduct-archive"
curl -s "http://127.0.0.1:${PORT}/actuator/stock-ledger-archive"
curl -s "http://127.0.0.1:${PORT}/actuator/stock-adjust-archive"
curl -s "http://127.0.0.1:${PORT}/actuator/point-expiry"
curl -s "http://127.0.0.1:${PORT}/actuator/point-conflict-archive"
curl -s "http://127.0.0.1:${PORT}/actuator/outbox"
curl -s "http://127.0.0.1:${PORT}/actuator/gateway-routes"
```

手动跑一轮（写操作必须带 `Content-Type`，Spring Boot 4 下缺了直接 415）：

```bash
# drill: order-request-archive POST
curl -s -X POST -H 'Content-Type: application/json' "http://127.0.0.1:${PORT}/actuator/order-request-archive"
```

```bash
# drill: stock-deduct-archive POST
curl -s -X POST -H 'Content-Type: application/json' "http://127.0.0.1:${PORT}/actuator/stock-deduct-archive"
```

```bash
# drill: point-expiry POST
curl -s -X POST -H 'Content-Type: application/json' "http://127.0.0.1:${PORT}/actuator/point-expiry"
```

```bash
# drill: point-conflict-archive POST
curl -s -X POST -H 'Content-Type: application/json' "http://127.0.0.1:${PORT}/actuator/point-conflict-archive"
```

库存账本与调整凭据的归档（这两条演练不跑，手工验时照抄）：

```bash
curl -s -X POST -H 'Content-Type: application/json' "http://127.0.0.1:${PORT}/actuator/stock-ledger-archive"
curl -s -X POST -H 'Content-Type: application/json' "http://127.0.0.1:${PORT}/actuator/stock-adjust-archive"
```

```bash
# drill: outbox POST
curl -s -X POST -H 'Content-Type: application/json' "http://127.0.0.1:${PORT}/actuator/outbox?replayAllDead=true"
```

重投指定消息用 `?messageIds=id1,id2`（与 `replayAllDead` 二选一，同时给会 400）；
`limit` 可选，默认取 `athena.reliable-message.admin.replay-limit`，上限 200。

### 6.2 动手前先看一眼状态（发布 / 回滚）

```bash
./scripts/release.sh --application order-service --status --alert-url "$ALERT_SERVICE_URL"
```

只读，六行：环境、最近一次发布、近 7 天、台账、回滚核对、结构体检。设计见
[值班先看状态](design/release-status-command.md)。

一组服务（这次故障牵到的几个）一次看完：

```bash
./scripts/release.sh --status --services order-service,stock-service,point-service --alert-url "$ALERT_SERVICE_URL"
```

每个服务六行，末尾一行汇总「几个读到、几个还没发过、几个算不出」。结构体检只查一次（组内同库），
缺索引时 `ALTER` 只在汇总里给一次——同一句打三遍会让人以为要跑三次。设计见
[一次看一组服务](design/release-status-services.md)。

怎么用它决定下一步：

- 「最近一次发布」是失败 → 先看那条记录（`/release/record?id=…`），别在当前状态上叠新版本。
- 「近 7 天」里撤过、没过偏多 → 这次发布先按 [快速回滚提醒](design/release-fast-rollback-hint.md)
  的思路准备好回滚命令，而不是等到冒烟失败再找。
- 「台账」说已经是最早的一版 → 这次出事没有退路，只能前滚发修复版。
- 「回滚核对」里上次漏填 → 这次回滚记得带 `--rolled-back-to`（核对率算的是填了的单子）。
- 「结构体检」说缺 `idx_release_image` → 把那一行里的 `ALTER` 直接跑一次（不重启就会变 OK）；
  这条读完不刷新也没关系，服务端每次调用都现查。
- 汇总里「还没发过」不为 0 → 先确认那个服务是不是本该有发布记录（新加的服务没发过是正常的，
  老服务「发过但记录为空」说明上报断了）。
- 汇总下多出「版本对不齐」→ 有一次发布漏了落后的那个服务：按它的六行走一遍，别整组一起重发。

发布时把这一批一起写进单子（「同批版本」）：

```bash
./scripts/release.sh --application stock-service --for 30m \
    --batch order-service,stock-service,point-service \
    --alert-url "$ALERT_SERVICE_URL" --ticket logs/release-stock-service.md
```

单子「版本变化」下会多一行：整批同版就一句「这批 3 个服务都是 1.4.0」，不一致就逐一列出
「服务 版本（revision）」——漏发那个服务一眼看得出来。读的是监控记录、不是集群实时，
刚发完还没上报就是旧值，所以当快照看。设计见 [同批版本](design/release-ticket-batch.md)。

再给一个变更单号，第二天复盘才查得到「这一批发全了没有」：

```bash
./scripts/release.sh --application point-service --for 30m \
    --batch order-service,stock-service,point-service \
    --batch-no CHG-20261222-01 \
    --alert-url "$ALERT_SERVICE_URL" --ticket logs/release-point-service.md
```

- 上报带上批次号，单子多一行 `- 批次：CHG-20261222-01`；
- 发布成功后多一行判读：
  - `== 这批（CHG-…）：3 个服务 2 个已发、1 个还没发（point-service）` → 去补发 point；
  - `== 这批（CHG-…）：3 个服务都发完了，其中 1 个没过` → 都发过，但有服务冒烟没过，去看那张单子；
  - `== 这批（CHG-…）：3 个服务都发完了` → 齐了；
  - 句尾多一句 `；发过不止一次：order-service 2 次` → 这几个服务在这批里重发过（第一次没过、改完重发）。
    一次就成的不提；回执里没有这个数（老服务端）时这句不出现，其它判读不变。
- 只给 `--batch-no` 不给 `--batch` 时只上报、不打这句（不知道本该有谁）；
- 随时想查：`curl "$ALERT_SERVICE_URL/release/batch?batchNo=CHG-20261222-01&applications=a,b,c&environment=athena-prod"`。
  想知道「这批里谁重发过、几点发的」，看历史那一侧：`GET /release/history?batchNo=CHG-20261222-01&kind=release&limit=20`
  （可再叠 `&application=`、`&environment=`；每行带 `batchNo`，平时翻「最近十次」也能看出哪几条是同一次上线）。
  设计见 [批次落库](design/release-batch-record.md)。

读不到的那行会写「算不出（读不到 …）」并仍然退出 0——这不是故障，是监控没答上来；
该修的是 alert-service 或网络，不是重试这条命令。

## 7. 明确不要做的事

- 不要手工 `DELETE` 幂等表（`order_request`、`stock_deduct`）——删键等于放弃去重。
- 不要为了让告警消失调小 `retention` 到 1 天以内（构造器会拒绝）或关掉归档开关。
- 不要手工 `UPDATE point` 余额；调账只走 `/point/adjust`，`REPAIR` 也要留原因。
- 不要用重启掩盖 `AthenaOutboxPatrolStalled` 与 `AthenaPointExpireStalled`：重启后要看 `nextRunAt`
  是否推进，否则 30 分钟后还会报。
- 不要把 `AthenaConsumerLagCollectFailed` 期间的 lag 当真实数据做扩缩容决策。

## 8. 告警通知长什么样（和这份手册怎么连起来）

每条规则都带 `annotations.runbook_url`，指向本手册里该告警的小节锚点；
Alertmanager 用 `deploy/monitoring/alertmanager/templates/athena.tmpl` 把它写进通知正文。
所以收到告警时的第一屏长这样（`演练注入` 是演练脚本填的假数据，真实告警是规则的 `description`）：

```text
[FIRING 1] AthenaOutboxDeadLetters @order-service
告警：AthenaOutboxDeadLetters
级别：warning
服务：order-service
摘要：本地消息表出现死信
说明：演练注入的死信告警
处置手册：https://github.com/limengcanyu/jxf-cloud/blob/2025.1.x/docs/runbook.md#alert-athenaoutboxdeadletters
时间：2026-12-13 07:51:28
```

三点用法：

- **点「处置手册」直接跳到本文对应小节**（锚点 `#alert-<小写告警名>`），不用再搜告警名。
- 标题里的 `[FIRING n]` 是这一组里在响的条数；`@order-service` 是 `application` 标签。
  分组按 `alertname + application`，`critical` 走另一条路由（10s 后发、每小时重提），
  warning 是 30s 后发、每 4 小时重提。
- 恢复通知的正文一样带手册链接（`恢复：<告警名>`），不用另找地方。

联动关系（改任何一处，`./scripts/verify.sh --k8s-only` 会拦）：

| 改了什么 | 谁会发现 |
| --- | --- |
| 新增/改名告警，但没写 `### 小节` + 锚点 | `[runbook]` 报「没有 ### 小节」/「小节缺锚点」 |
| 规则里漏了 `runbook_url`，或链接指错锚点 | `[alertmanager]` 报「没有 annotations.runbook_url」/「手册里没有这个锚点」 |
| 模板里「处置手册：」那行被换成别的字段 | `[alertmanager]` 报「没有渲染 .Annotations.runbook_url」 |
| 上面都对，但通知实际发不出来 | `./scripts/drill.sh alert-notify` 用真容器 + 真 webhook 断言正文里有链接 |

## 9. 发布时先静默（`scripts/silence.sh`）

滚动重启那两分钟，`AthenaHttpServerErrorRateHigh`、`AthenaConsumerStalled` 这类会照常报。
假告警把人训练两三次，人就学会忽略真告警了——所以**发布前先静默这个服务**，发布完解除。

```bash
# 本机同时跑着别的 compose 时，先确认这个地址是你这个栈的 Alertmanager
export ALERTMANAGER_URL=http://127.0.0.1:9093
curl -s "$ALERTMANAGER_URL/api/v2/status" | head -c 120

./scripts/silence.sh start order-service --for 30m --comment "发 1.4.0"
./scripts/silence.sh list
./scripts/silence.sh status order-service   # 0 = 没静默，1 = 还有（并列出是谁的）
./scripts/silence.sh stop order-service
```

三条约束，都不是建议：

- **按 `application` 匹配，不问告警名**：发布影响的是一个服务，不是某一条规则。
  静默期内这个服务的新老告警都不发，别的服务照常发（演练里专门断言了这一点）。
- **默认 30 分钟、最长 4 小时**：超过要显式 `--force`，否则脚本直接拒绝。
  长期静默等于把告警关掉，而且没人记得回来解除。
- **`stop` 只删自己建的**：只处理 `comment` 以 `[silence.sh]` 开头的静默，
  别人在 Alertmanager UI 上手工加的不动。所以发布完放心 `stop <application>`；
  `list` 会给每条标 `[本脚本]` / `[手工]`，末尾汇总「有几条不归 `stop` 管」。
- **`start` 是幂等的**：同一服务已有本脚本建、且到期不早于这次的静默时直接复用（不会叠出第二条）；
  已有但更早到期时先建新的再撤旧的。同一次发布重跑、或想延长静默，都只会有一条。
  撤完自己的还有别人的静默挂着时，`release.sh` 会在 stderr 提示（不替你撤、也不判发布失败）。

发布流程里插在哪：`start` → 滚动重启 → 冒烟 `./scripts/smoke.sh --order <订单地址> --stock <库存地址> --prometheus <Prom 地址>`（下单、同一 `requestNo` 重发、库存侧确认已扣、近 10 分钟 5xx）→ `stop`。
四步固化成一条命令（动手前会先看这个 deployment 是不是已经有滚动在跑，有就拒绝、连静默都不建；确要覆盖加 `--force`，见 [并发发布互斥](design/release-concurrency-guard.md)）：`./scripts/release.sh --application order-service --order <订单地址> --stock <库存地址> --prometheus <Prom 地址> --alert-url http://127.0.0.1:8085`（默认 `--for 30m`、`--namespace athena`，deploy 名按 `order-service` → `athena-order` 推导）。跑发布带上 `--ticket logs/release-order-service.md`，结束时（成功或失败）写一份发布单：结论、版本与版本变化（`rollout restart` 不改镜像，单子会写清「镜像已切换 a → b」还是「同一镜像重启」，见 [版本对比](design/release-version-diff.md)）、每步耗时、冒烟报告路径、报告有没有进监控、失败时的回滚命令（冒烟失败时还会提前算出「若回滚：退到哪一版」，见 [若回滚预演](design/release-rollback-option.md)）；把这份文件贴进发布单/群，别贴终端截图（见 [发布单](design/release-ticket.md)）。**冒烟失败时它不会撤静默**，而是打印一键回滚命令（`./scripts/release.sh --application <服务> --rollback`）与手动三步；静默建不上时它不动集群直接退出。先看它要干什么用 `--dry-run`（见 [发布编排](design/release-orchestration.md)）。回滚是它的第二个动作：`--rollback` 做 `rollout undo` → `rollout status` → 回滚后自查 → 撤静默，前两步任一失败都**保留静默**并写一份回滚单；带 `--order`（可加 `--prometheus`）时第 3 步会跑 `smoke.sh --rollback-check`——只验健康 UP 与近 10 分钟无新增 5xx、**不下单**（回滚跑的是旧版本，整条冒烟会误判），自查失败仍撤静默并退出 1（见 [一键回滚](design/release-rollback.md) 与 [回滚后自查](design/rollback-post-check.md)）。每次冒烟都会落一份 JSON（`logs/release-<application>-<时间>.json`，失败也写），里面有请求号、订单号与逐条断言，发布单里贴这个路径而不是截图（见 [冒烟报告](design/smoke-report.md)）。冒烟没过时单子还会多一行「卡在哪」——
从报告里第一条失败断言原样搬一句（`下单 code 期望 0，实际 500（第 2 条断言，共 2 条没过）`），
先修第一个，后面的多是它的连锁反应；同一句也打在现场屏幕上（紧跟「冒烟没过：静默先留着」、带「详见 报告路径」），
不用为这一句先去开单子。回滚后自查（`--rollback --order …`）也落报告（`release-<app>-rollback-<ts>.json`），
自查未通过时回滚单与屏幕同样是这套「卡在哪」。带 `--ticket` 时报告会复制一份到单子旁边
（`<单子名>.smoke.json`），单子里写 `- 报告副本：…（…，sha256 <前 12 位>）`——贴单子时把两个一起带走，
报告才不会被清掉，两个文件各算一遍 sha256 就能确认是不是同一次。
单子头部（「时间」之下）还有一行 `- 环境：<kubectl context>（ns=…）`，
staging 与 prod 的单子因此一眼能分开，读不到就写「未知」（见 [环境写进单子](design/release-ticket-environment.md)）。
CI 触发时给 `--trigger 'ci/gitlab#1234'`（或 `cron`），单子在「操作人」下多一行 `- 触发：…`——
「谁」与「什么发起的」分开记；自由文本会压成一行、超过 120 字截断，不给就不写这行
（见 [触发进单子](design/release-trigger.md)）
（见 [冒烟没过写卡在哪](design/smoke-failure-pinpoint.md)、[报告跟着单子走](design/ticket-report-copy.md)）。配了 `--alert-url` 就把这份报告 POST 给 alert-service（成功失败都传），面板与告警因此能看到「最近一次发布」的结论；上传失败只会打 `[warn] 报告没进监控`，不改变发布结论（见 [最近一次发布](design/release-record.md)）。
如果冒烟没过要回滚，**先回滚再 `stop`**：静默留到回滚结束，否则回滚过程中的真异常也被吞掉。
静默到期时间到了会自动失效，忘了 `stop` 也只是最多多静 4 小时。

验证这条链路：`./scripts/drill.sh silence-window`（9 条断言：8 小时被拒、建静默、list 可见、
静默期内同服务不投递、别的服务照常投递、解除、解除后恢复投递）。

## 10. 告警回执：这条有没有人接

前面九节解决「收到了怎么处理」，这一节解决**「有没有人收到、谁在处理」**。
链路很短：Alertmanager 每次通知都 `POST /alertByAlertmanager`，alert-service 把每条告警写一行
`alert_event`（`docs/sql/alert.sql`）；值班的人看一眼 `/alert/pending`，处理完 `POST /alert/ack` 认领。
表只追加，`(fingerprint, starts_at)` 是唯一键，所以 Alertmanager 重投同一条告警不会写出两行，
恢复通知会复用同一行把状态改成 `RESOLVED`。

「未确认」的定义只有一句话：**这条告警最新一轮是 FIRING，且这一轮之后没人确认过**。
旧的一轮已经恢复、或者已经被确认过，都不算——否则半夜报过一次早上没人管，十天以后还在亮。

```bash
BASE=http://localhost:8085

# 看现在有几条没人接（默认 50 条，最多 200）
curl -s "$BASE/alert/pending" | python3 -m json.tool

# 认领：by 必填（谁在处理），note 选填
curl -s -X POST "$BASE/alert/ack" -H 'Content-Type: application/json' \
  -d '{"fingerprint":"<pending 里的 fingerprint>","by":"rock","note":"在看库连接"}'

# 交接班：最近 24 小时发生过什么（since 是 ISO-8601，limit 默认 50）
curl -s "$BASE/alert/events?since=2026-12-12T00:00:00Z&limit=100" | python3 -m json.tool

# 事件表攒大了：先预演会删多少（deletable 已恢复且超期、firing 永远不会被删）
curl -s "$BASE/alert/events/retention" | python3 -m json.tool

# 确认数字合理再立即清一轮（定时器默认 24h 自己也会跑）
curl -s -X POST "$BASE/alert/events/purge" -H 'Content-Type: application/json'
```

返回统一是 `Result`：`code=0` 成功，`400` 参数不对（缺 `by`、`since` 不是 ISO-8601），
`404` 没有可确认的 FIRING 告警（已经恢复或被确认过的新一轮）。`/alertByAlertmanager` 始终返回文本
`alert ok`，写库失败时返回 500——这是故意的，Alertmanager 收不到 200 会重投。

### AthenaAlertUnacknowledged（有告警 15 分钟没人确认） <a id="alert-athenaalertunacknowledged"></a>

- **含义**：`athena_alert_pending > 0` 持续 15 分钟。说明此刻至少有一条告警在响、没人认领。
  15 分钟是留给「正在处理但还没空去点确认」的，不是失职判定。
- **第一眼看**：`GET /alert/pending`，每条都带 `runbook_url`，直接点进对应小节；
  再看 `GET /alert/events?limit=20` 判断是同一条在重复提，还是一批新告警一起进来了。
- **处置**：按各条自己的小节处理，处理完（或确认在别人手上）再 `POST /alert/ack`。
  这条链路有演练：`./scripts/drill.sh alert-receipt`（18 条断言，含重复投递收敛、确认后指标归零、恢复复用同一行）。
  确认只对「当前这一轮」有效，同一告警再起一轮会重新变成待确认——这是刻意的：
  确认的是这一轮，不是永久静音。要真正压掉一阵子用第 9 节的 `scripts/silence.sh`。
- **不要**为了让它灭掉而确认：确认动作本身没有副作用，但它会污染交班判断。

### AthenaAlertReceiptWriteFailed（告警回执写库失败） <a id="alert-athenaalertreceiptwritefailed"></a>

- **含义**：近 10 分钟 `athena_alert_event_total{status="failed"}` 有增长，即 webhook 落库失败。
  这时候回执表是缺行的，**上一条告警可能永远不会亮**，所以这条比上一条更急。
- **第一眼看**：alert-service 日志里 `alertmanager webhook` 前后的 SQL 异常；alert 库是否可连
  （`GET /actuator/health` 的 `db` 分量）；`alert_event` 表是否还在、结构是否和 `docs/sql/alert.sql` 一致。
- **处置**：先恢复数据库连通性；表被误删就按 `docs/sql/alert.sql` 重建（建表是 `IF NOT EXISTS`，可以直接跑）。
  不需要补历史数据：Alertmanager 会按 `repeat_interval`（warning 4h、critical 1h）重投仍在响的告警，
  恢复后自然补上；已经恢复的告警补不回来也不影响判断——它已经不在响了。
- **常被忽略的一点**：这条告警本身也要靠回执表记账，如果库一直连不上，它也不会出现在待确认列表里，
  所以它配的是 `critical`，走第 8 节里等得最短的那条子路由。

### AthenaAlertNotifyRetryStuck（有告警通知卡在重投队列 20 分钟还发不出去） <a id="alert-athenaalertnotifyretrystuck"></a>

- **含义**：`athena_alert_notify_retry_pending > 0` 持续 20 分钟。webhook 发不出去的通知会入队按
  10s→20s→40s→80s 重投，5 次之内要么发成功（行删掉）、要么转死信；能卡 20 分钟说明对端挂了不止一轮。
  **这段时间群里一条告警都收不到**，别把「安静」当成「没问题」。
- **第一眼看**：`GET /alert/notify/retries?status=pending`（每条带 `last_error`，能直接看出对端是 404 还是连不上）；
  `GET /alert/notify/retries/summary` 的 `pending`/`dead`/`nextRunAt`/`inFlight`；
  对端 webhook 自己的健康页或网关 5xx。
- **常见原因**：告警接收服务（webhook 对端）挂了或换了地址；`athena.alert.notify.webhook.url` 配错；
  网络策略挡了 alert-service 的出向请求；`secret` 对不上导致对端一直回 401/403。
- **处置**：先修对端或配置；恢复后 `POST /alert/notify/retries/run` 手动跑一轮，`pending` 清零即恢复。
  **不要**手工 `UPDATE status='DEAD'` 让告警「消失」——那就是把没送达的通知扔掉。
- **要不要停机**：不停机。这是告警链路的问题，业务照常；但如果一直不修，下一次真故障你收不到通知。

```
curl -s 'http://127.0.0.1:8085/alert/notify/retries?status=pending'
```

### AthenaAlertNotifyDeadLetters（有告警通知彻底没送达） <a id="alert-athenaalertnotifydeadletters"></a>

- **含义**：`athena_alert_notify_retry_dead > 0`。这些通知重投到上限（默认 5 次）仍未送达，
  已经放弃重发——**某条告警群里永远收不到**，而它可能正是「订单服务 5xx」那种。
- **第一眼看**：`GET /alert/notify/retries?status=dead`，看 `fingerprint`、`alertname`、`kind`（firing/resolved）、
  `attempts` 与 `last_error`；再回 `alert_event` 里查同一 `fingerprint` 当时到底是什么故障。
- **常见原因**：对端挂了超过 5 次退避的总时长（约 2 分半）；对端一直 5xx 或一直回 4xx（配置错）；
  webhook 地址被改但没重启 alert-service。
- **处置**：对端恢复后 `POST /alert/notify/retries/{id}/replay` 逐条补发（`id` 从列表里拿），
  发成功后行会删掉、这条告警随之消失。确认已经过时不想补发的，不用管——它会在 30 天后按保留窗口被清掉。
- **要不要停机**：不停机。但**必须补**：这条死信对应的故障当时没人知道，补发是让值班知道「曾经响过」。

```
curl -s -X POST 'http://127.0.0.1:8085/alert/notify/retries/12/replay' -H 'Content-Type: application/json'
```

### AthenaAlertNotifyPurgeFailed（死信清理在失败） <a id="alert-athenaalertnotifypurgefailed"></a>

- **含义**：近 1 小时 `athena_alert_notify_retry_archive_failed_total` 有增长，即死信清理整轮失败。
  清理只删 `status='DEAD'` 且超过保留窗口（默认 30 天）的行，**不影响发送**，失败只是表会一直涨。
- **第一眼看**：alert-service 日志关键字「死信清理这一轮失败」（带堆栈）；alert 库连通性；
  `alert_notify_retry` 是否还在、结构是否与 `docs/sql/alert.sql` 一致。
- **常见原因**：数据库连不上或只读；表被改名/删掉；`DELETE ... ORDER BY id LIMIT` 被某个只读账号挡住。
- **处置**：修连通性/权限后 `POST /alert/notify/retries/purge` 手动跑一轮，看 `deleted` 与
  `GET /alert/notify/retries/summary` 的 `lastPurged`。
- **要不要停机**：不停机。`PENDING` 永远不会被清理，发送链路不受这条影响。

```
curl -s -X POST 'http://127.0.0.1:8085/alert/notify/retries/purge' -H 'Content-Type: application/json'
```

#### 事件表攒大了怎么看

`alert_event`（每条告警一行）与 `alert_ack`（每个告警指纹一行）也没有免费的增长空间：
`athena_alert_pending` 每次 Prometheus 抓取都要 count 一遍前者，表越大抓取越慢。

清理规则只有一句：**删 `status='RESOLVED'` 且 `received_at` 早于保留窗口（默认 180 天）的行**。
`FIRING` 一行都不动——它不是历史，是「现在还在响」的事实，`/alert/pending` 与恢复通知的去重都靠它。
事件删干净之后，`alert_ack` 里对应的那行就成了孤儿（对应不上任何一次触发，`/alert/pending` 也不会再用），
跟着一起清；但 `ack_at` 本身也早于窗口才清，避免把人刚点的确认抹掉。

- **先预演**：`GET /alert/events/retention` 给 `deletable`（会删多少）、`orphanAcks`、`firing`（永远不会被删，用来放心）、
  `days`、`cutoff`、`nextRunAt`、`lastPurged`。`firing` 是 0 才说明没有告警在响，不是「没数据」。
- **再定时器**：默认 `athena.alert.retention.enabled=true`、`days=180`、`interval=24h`、单批 500 行、最多 20 批。
  正常情况不用管；`POST /alert/events/purge` 只在「窗口刚从 365 改成 180、想立刻瘦一次」时手动跑。
- **失败怎么办**：日志关键字「告警事件留存这一轮失败」，指标 `athena_alert_event_retention_failed`；
  修好连通性后手动跑一轮，`lastPurged` 会更新。这件事不影响收告警、不影响发通知，**不用停机**。
- **别把窗口调太短**：下限 30 天，配更短启动即失败。事件是复盘与追责的依据，删了就没有第二份。

## 11. 最近一次发布：冒烟过没过、有没有人回滚，监控侧也要知道

`release.sh` 冒烟结束后把报告推到 alert-service，落进 `release_record` 表（`docs/sql/alert.sql`），
同时更新两个 Gauge。这一节只回答一个问题：**面板上这个数字是 1 还是 0，该做什么。**

```bash
BASE=http://localhost:8085

# 全局最近一次发布（不传 application）；看某个服务就加 ?application=order-service
curl -s "$BASE/release/last" | python3 -m json.tool

# 最近一次是什么时候、哪几条断言红了（reportJson 是报告原文，整份存着）
curl -s "$BASE/release/last?application=order-service" | python3 -m json.tool

# 是不是连续几次都红（默认 10 条、上限 50；不传 application 就是所有服务混排）
curl -s "$BASE/release/history?application=order-service&limit=5" | python3 -m json.tool

# 只要回滚单 / 只看最近 24 小时（kind=release|rollback，sinceHours 上限 720）
curl -s "$BASE/release/history?application=order-service&kind=rollback&sinceHours=24" | python3 -m json.tool

# 只看某个人发的（operator 精确匹配、大小写敏感；不传人的老记录不会被算进来，见 design/release-history-operator-filter.md）
curl -s "$BASE/release/history?application=order-service&operator=zhang.san" | python3 -m json.tool

# 这周每个服务发版顺不顺（次数 / 失败 / 回滚 / 成功率 / 最后一条性质；days 默认 7、上限 30）
curl -s "$BASE/release/stats?days=7" | python3 -m json.tool

# 谁发得多、谁老红（按人聚合；operator 为 null 的那一档是「没记下人」的记录，排最后）
curl -s "$BASE/release/operator-stats?days=7" | python3 -m json.tool

# 只看最近 6 小时（sinceHours 上限 720 = 30 天；和 days 同时给会 400，别写重）
curl -s "$BASE/release/operator-stats?sinceHours=6" | python3 -m json.tool

# 回滚是不是都滚回了发过的版本（命中 / 查不到 / 没填目标分开数；hitRate 为 null 表示一张都没核对；maxHops 是最大回滚跨度）
curl -s "$BASE/release/rollback-targets?days=7" | python3 -m json.tool

# 表长到什么程度了：每个服务多少行、超过 90 天的多少、真删会少多少（只读，不动数据）
curl -s "$BASE/release/retention?olderThanDays=90" | python3 -m json.tool

# 清理预演：不传 confirm 只报「会删多少」，库里一行不动；确认无误再加 &confirm=true
curl -s -X POST -H 'Content-Type: application/json' \
  "$BASE/release/retention/cleanup?olderThanDays=90" | python3 -m json.tool

# 回滚收尾也落一条记录（kind=rollback），release.sh --rollback 会自动调用；手工补记录用这条
curl -s -X POST -H 'Content-Type: application/json' \
  "$BASE/release/rollback?application=order-service&rolledBackTo=41&ticketPath=logs/rollback-order-service.md&image=registry%2Fathena%2Forder%3A1.3.9&revision=43" | python3 -m json.tool
```

请求可带 `&ticketPath=<发布单路径>`，落进 `release_record.ticket_path`，`/release/last` 与 `/release/history` 的摘要都会回显（`release.sh --ticket` 会自动带）。
还能带 `&image=<containers[0].image 原样>&revision=<deployment revision>` 记下「这版跑的是哪个镜像」（`image` ≤512、`revision` ≤64，都拒控制字符），`release.sh` 在滚动成功后自己读、读不到就留空；回滚记录里的 `revision` 是**回滚后**的。存量库要先补两列：`ALTER TABLE release_record ADD COLUMN image_tag VARCHAR(512) NULL AFTER ticket_path, ADD COLUMN revision VARCHAR(64) NULL AFTER image_tag;`（建表语句见 `docs/sql/alert.sql`）。
还能带 `&operator=<名字>` 记下「谁发的」（≤128、拒控制字符，`release.sh` 把解析好的名字自动带上，解析不出就不传、库里留 `NULL` 而不是「未知」），
`/release/history` 也认这个参数、精确匹配（加这一列之前的老记录是 `NULL`，任何 `operator=` 都查不到它们——「不知道是谁发的」不该算进某人账上）；存量库补一列：`ALTER TABLE release_record ADD COLUMN operator VARCHAR(128) NULL AFTER revision;`。
还能带 `&environment=<kubectl context>&trigger=<怎么起的>` 记下「在哪个集群、怎么发起的」（环境 ≤120、触发 ≤200，都拒控制字符；截断与清洗只发生在写单子那一侧，库里存原文）。`/release/history` 也认这两个参数、精确匹配：`?environment=athena-prod` 只看这个集群，`?trigger=ci/gitlab%231234` 只看这条 pipeline——后者必须按 URL 规则编码，`#` 不编码会被浏览器/客户端当成 fragment 截掉，服务端收到的就是半截。老记录两列是 `NULL`，任何过滤条件都查不到它们。存量库补两列：`ALTER TABLE release_record ADD COLUMN environment VARCHAR(120) NULL AFTER operator, ADD COLUMN trigger_note VARCHAR(200) NULL AFTER environment;`（见 [环境与触发落库](design/release-environment-trigger-store.md)）。`release.sh` 会自动带上这两项：环境取当前 kubectl context（读不到就不传）、触发取 `--trigger` 清洗后的那句；`--dry-run` 只打印、不读 context。
每条记录带 `kind`：`release` 是发布冒烟、`rollback` 是回滚收尾；回滚记录没有断言（`passed`/`failed` 都是 0），
`reportJson` 只有 `{"kind":"rollback","rolledBackTo":"41"}`。返回 `Result`：`/release/last` 有记录 `code=0`、没有 `404`（没配 `--alert-url`，或报告上传失败）；
`/release/history` 一条都没有时是 `code=0` + 空数组——「历史上有没有」的答案是空列表，不是 404。
`data.ok` 是结论，`data.passed` / `data.failed` 是断言计数，`/release/last` 的 `data.reportJson` 里能逐条看断言。
`/release/stats` 按服务给出窗口内的 `releases` / `failed` / `rollbacks` / `reboots` / `successRate`
（两位小数；一次没发时是 0 不是 1）与最后一条的 `lastKind` / `lastOk` / `lastFinishedAt`，
复盘「这周谁最不稳」不用翻 history 自己数（见 [发布统计](design/release-stats.md)）；
`reboots` 是「相邻两次发布用的是同一个镜像」的次数——发版很勤但版本没动，这个数会顶上来
（见 [同镜像重启计数](design/release-stats-reboots.md)）。
两个统计端点都认 `&environment=<kubectl context>`：同一服务 staging 与 prod 各一套时，不传是混着算的——一次 staging 冒烟红会把这服务「这周成功率」拉下去，`?environment=athena-prod` 只算这个集群的（`reboots` 与回滚存活同样按这个口径，四条查询一起筛，行内数字不会打架；见 [按环境看统计](design/release-stats-environment.md)）。

`release.sh` 的读口也跟着这个口径：发布单与回滚单的「近期表现」、发布后体检、近 7 天没发过时补的「最近一次」都带 `&environment=<当前 kubectl context>`（读不到就不带，避免筛出 0 条）。所以单子上的「近 7 天发了 5 次」与面板 `?environment=athena-prod` 是同一个数（见 [读口按环境筛](design/release-read-environment.md)）。
`rollbackSamples` / `avgRollbackAfterMinutes` / `maxRollbackAfterMinutes` 回答的是「撤掉的那版活了多久」：
「十分钟就被撤」是发布流程漏了检查，「跑了两周才撤」是另一种病，同一个回滚次数分得开（一位小数、
含回滚自身耗时；配不上前一版的回滚只进 `rollbacks` 不进样本，没有样本时是 `null` 不是 `0`——
见 [回滚存活统计](design/release-rollback-age-stats.md)）。
`/release/operator-stats?application=&days=` 把同一个窗口按人聚合：每人 `releases` / `failed` / `rollbacks` /
`successRate` / `lastFinishedAt`，按发布次数倒序、次数相同时按名字，没记下人的那一档（`operator` 是 `null`）
固定排最后——「谁发得多、谁老红」不用一个人一个人查 history 自己数（见 [按人看统计](design/release-operator-stats.md)）；
它和 `/release/stats` 共用 `days` 口径（默认 7、上限 30），两个口数字对不上就是口径分叉。
要按小时看（值班交接「这三小时是谁在发」）用 `sinceHours`（上限 720），它和 `days` **二选一**——
同时给 400，因为两个单位说的是同一件事，静默挑一个会让人以为自己的窗口生效了（见 [按小时看窗口](design/release-operator-stats-hours.md)）。
`/release/versions?application=&days=` 是版本台账：按镜像聚合，每个 tag 一行给 `releases` / `failed`
与首末次发布时间的 `firstFinishedAt` / `lastFinishedAt`、最近一次的 `lastOk` / `lastRevision`
（revision 可直接喂 `--rolled-back-to`），再给 `earlier`：这一版前面还发过几个别的版本（按镜像认，
同一镜像重发不改这个数；全历史口径，不受 `days` 影响），按末次时间倒序——「这周 6 次发布是 3 个版本各两次，
还是同一版折腾了 6 次」一眼看出来（见 [发布版本台账](design/release-version-ledger.md)）。

带 `&environment=<kubectl context>` 时只算这个集群的行，`earlier` 的位次也按这个集群的序列编（不传是全量，也不受 `NULL` 的老记录影响）：两个集群各跑一套时，staging 发过的镜像会白占一格，「还能再退 2 个」实际只退得动 1 个。`release.sh` 读台账（`versions_hit`）也带 `&environment=<当前 kubectl context>`，读不到就不带——回滚单的「退回去的版本」「还能再退」「候选版本」与发布失败的「若回滚」都走这一路。`earlier` 就是回滚单「还能再退：N 个版本」的来源；它是台账口径，不等于 k8s 还留着几个 `ReplicaSet`
（`rollout undo` 只退得动 `revisionHistoryLimit` 以内、默认 10 个），所以超过 10 时单子上会补一句提示
（见 [还能再退几个版本](design/release-version-earlier.md)）。
台账和集群是两套账：`rollout undo` 退的是集群里上一个 `ReplicaSet`，所以回滚单另有一行
「undo 落点」，写集群里那一版的镜像与 revision，并核对它跟台账最近候选、回滚后实读是否一致——
不一致时（手工 `set image`、候选超出保留数）它会直说，别照着候选猜 undo 会退到哪
（见 [undo 落点](design/rollback-undo-target.md)）。
回滚单还会核对「滚回记录」：`--rolled-back-to` 手填的值与落点对不上时直说，
并提醒上报已经发出、改不了——它在 `/release/rollback-targets` 里会计成核对过的错误版本
（见 [滚回记录核对](design/rollback-record-match.md)）。
没填 `--rolled-back-to` 的回滚，收尾时会在 stderr 提一句（核对率的分母不算它，
长期不填就一直没有样本），见 [没填目标当场提一句](design/rollback-unfilled-hint.md)。
回滚单上还有一行「核对习惯」，抄的是这个服务近 7 天的读数（`近 7 天撤过 5 次，3 次填了目标（上次漏填 2 天前）`）：
这一次的事在 stderr 当场说，一直填不填写进单子留给下一个人和复盘；这次没上报（或读不到端点）就整行不写，
见 [回滚单写核对习惯](design/rollback-check-habit.md)。
回滚单也有发布单那行「近期表现」（发了几次、几次没过、几次同镜像重启），但**不写「撤过 N 次」**——
那件事交给「核对习惯」，两个数按不同窗口算（发布记录 / 回滚记录），并排会像打架。
退一版救不了本来就不稳的服务，所以回滚单上这行比发布单更该先看，
见 [回滚单写近期表现](design/rollback-recent-stats.md)。
回滚单在「退回去的版本」下面还有一行「以前退回来过」（`2 次（最近一次 3 天前）`）：拿回滚后实读的镜像翻
`/release/history?kind=rollback&image=`，数这版历史上被退回来过几次。它专治「反复横跳」——
1.3.1 与 1.4.0 两边都「上次成功」，只看「退回去的版本」会一直以为是新问题；本次这条按「10 分钟内」排掉，
第一次退回来时整行不写（见 [以前退回来过](design/rollback-history-repeat.md)）。
同一个数也用在发布单的「若回滚」上：冒烟失败时先看候选版那一次成没成，再补一句「这版以前也被退回来过 N 次」——
反复横跳时两边都「上次成功」，只看单次成绩会把一个已经被打回过好几次的版本推荐出去
（见 [若回滚看横跳史](design/release-rollback-option-history.md)）。
`/release/rollback-targets?application=&days=` 是回滚目标的核对率：每个服务一行给 `rollbacks`（撤过几次）/
`checked`（其中填了目标、真核对过的）/ `known`（滚回发过的版本）/ `unknown`（填了目标但台账里查不到）/ `unfilled`（压根没填 `--rolled-back-to`，无从核对）/ `hitRate`
（`known/checked`，两位小数；`checked=0` 时是 `null`——0 是「全没命中」的意思）/ `lastUnknownAt` / `lastUnfilledAt`，按 `unknown` 倒序、查不到次数相同按名字，
最不可信的服务排最前（见 [回滚目标核对率](design/release-rollback-target-check.md)）。

带 `&environment=<kubectl context>` 时只算这个集群的回滚：staging 漏填 `--rolled-back-to` 不会再拉低 prod 的
`hitRate`，`maxHops` 也只在同一套 revision 里比（两个集群各有一套编号，混着算出来的跨度不是任何一边的真实距离）；
配对子查询（撤之前那一版）不加环境条件，否则老记录的 `NULL` 会让跨度从「算得出」变「算不出」
（见 [核对率与跨度也按环境看](design/rollback-targets-environment.md)）。
`lastUnknownAt` 与 `lastUnfilledAt` 都是「最近一次」的时间，和累计数配对看：`unfilled` 攒了 20 次，可能是三个月前的老账，
也可能是昨天又漏了两次——看 `lastUnfilledAt` 就知道还在不在漏，不用去翻单子
（见 [漏填还在不在继续](design/rollback-last-unfilled.md)）。
它和 `AthenaReleaseRollbackUnknownVersion` 用的是**同一个核对函数**，读数与告警不会分叉；`rollbacks - checked`
就是没填 `rolledBackTo`、根本无法核对的单子数——那个数大，说明补传回滚单的习惯还没落下来。
每行还有一个 `maxHops`：窗口内**最大**一次回滚跳过了几个版本（按该服务发布序列的位次差，同一版重发只算一版）——
`1` 是正常退一版，`3` 说明有过连退三版：中间的迁移、配置变更还留在环境里，复盘时该问一句「为什么不一版一版退」。
滚回一个从没发过的版本、或没填目标时算不出来，是 `null` 不是 `0`（0 是「原地回滚同一版」）
（见 [回滚跨度](design/release-rollback-span.md)）。
`/release/history` 的每一行都带 `id`，`/release/record?id=` 按它取回**这一条**的整份 `reportJson`
（手上只有冒烟输出的请求号时用 `?requestNo=<请求号>`，两个坐标**二选一**：同时给 400——两处各命中一行时
按谁都是猜；同一 `requestNo` 补传过多次则取最近入库那份）
报告体里那两个只由脚本填的自由字段也按列宽卡死：`requestNo` ≤128、`orderId` ≤64，超长或中间夹换行
直接 `400` 且一行不落——不卡的话 MySQL 的 `Data too long` 会被兜成 `500`，脚本只看到「上传失败」，
不知道该改哪个字段（见 [报告字段上限](design/release-report-field-limits.md)）。
（上传时什么样就什么样，服务端不解析不改写）：`failed=2` 但想知道红的是哪两条，就用这个，
不必去数据库里翻列（缺 `id` 或 `id<=0` 是 400，查不到 404——「你没给」和「这条没了」分开；
见 [单条发布记录详情](design/release-record-detail.md)）。
详情末尾还有一块 `rolledBackBy`：这条发布后来被哪张回滚单滚掉了——给回滚单的 `id` 与它记下的
`rolledBackTo`（没被回滚就是 `null`）。中间又发过一版的那张回滚单不算在你头上：`rollout undo` 撤的是
最后一次 rollout，只有最近那一版会被指向；回滚单自己永远是 `null`（见 [发布记录的回滚关联](design/release-record-rollback-link.md)）。
发布单 / 回滚单里有一行「操作人」，格式是 `名字（来源）`：`--operator` 与环境变量 `ATHENA_RELEASE_OPERATOR` 是声明，`git config user.name` 与 `whoami` 只是这台机器的身份，共用跳板机或 CI runner 上别把它当成人（见 [谁发的](design/release-operator.md)）。
「操作人」下面还有一行「近期表现」，抄的是这个服务近 7 天的发布读数（`近 7 天发了 5 次，2 次没过（成功率 60%），撤过 1 次，2 次同镜像重启`，后两个数大于 0 才写）：
冒烟红了先看这一行——一直不稳和这次才坏，处理方式完全不同；样本少于 3 次时不给百分比（`只发了 1 次，没过`），免得 `成功率 0%` 被读成一直失败（见 [近期表现](design/release-recent-stats.md)）。
近 7 天一条发布都没有时改成 `近 7 天一次没发（最近一次在 23 天前）`——空着分不清是「新服务第一次发」还是「这条线半个月没动、上报早断了」；
只查最近一条发布（`limit=1`），上次在 7 天内（与 stats 对不上）或读不到就不写（见 [近 7 天没发过时写上次](design/release-recent-gap.md)）。
发版收尾还会顺手看一眼 `release_record` 攒了多少（`GET /release/retention?olderThanDays=90`）：
总行数过 5000、或其中能删的过 1000，就往标准错误打一句 `[warn] release_record 攒了 6000 行（超期 4200 行，可删 4200 行）：该清了` 并给出预演命令——
`release.sh` 只提示不删，`confirm=true` 必须人自己按；这句话只出现在终端、不写进发布单（见 [收尾提一句该清了](design/release-retention-prompt.md)）。
发布单写不进磁盘（目录不可写、磁盘满）时脚本不会假装写好：打一行 `[warn] 发布单写不进去：<路径>` 并把整份内容打到标准错误，退出码不变（见 [单子写不进去](design/release-ticket-write-fallback.md)）。
回滚真的发生后，`athena_release_rollback_fast_timestamp` 会记下「发出去不到 30 分钟就被撤」的那一次：
它一亮就说明冒烟过了但线上不对，`AthenaReleaseRolledBackFast` 会在一小时内持续提醒
（见 [快速回滚告警](design/release-fast-rollback-alert.md)）。
回滚单的 `rolledBackTo` 在发布台账里查不到时，`athena_release_rollback_unknown_version_timestamp` 也会亮：
它说明有人绕过了 `release.sh` 或单子填错了版本，`AthenaReleaseRollbackUnknownVersion` 会在一小时内提醒
（见 [回滚到未知版本](design/release-rollback-unknown-version.md)）。
反过来，打开一张**回滚单**的详情能看到 `rolledBackFrom`：`{id, imageTag, revision, finishedAt}`，
就是它撤掉的那一版——「从 1.4.0 撤到 1.3.0」两个方向在同一张回滚单上读全，不用再翻 history 对时间
（之前一版都没发过时是 `null`；见 [回滚单的版本来源](design/release-rollback-source.md)）。
`POST /release/report` 的回执里带 `id`（`data.id`，回滚回执同样带）：`release.sh` 上传成功后就用它拼
`/release/record?id=` 打印出来、写进发布单，冒烟失败时那一行 `报告原文：<地址>` 直接点开就是这次的红在哪；
回执没带 `id`（驱动不给主键）才退回 `/release/last`——两者的区别在补传：`last` 按 `finished_at` 排序，
补一份时间早的报告时它指向的是别人（见 [报告原文的地址](design/release-report-pointer.md)）。
`/release/last` 也认 `&environment=<kubectl context>`（`release.sh` 的退路自己会拼）：staging 与 prod 各发各的时，
不带这个条件，prod 的单子点开会是 staging 的报告；按环境筛完查不到就给 `404`，不退回「全局最近一条」——
老记录的 `environment` 是 `NULL`，宁可让人知道自己这台机器没有记录。
`/release/retention` 是容量视图：`total` / `older` / `wouldDelete` / `pinned` 与每个服务一行，
`wouldDelete` 已经扣掉「每个服务最新一条」——那条永远不删（`/release/last` 与重启后回填 Gauge 都靠它），
最新一条也超期的服务标 `pinned: true`；`POST /release/retention/cleanup` 默认只预演，
`confirm=true` 才真删，`olderThanDays` 低于 30 天一律 400（见 [发布记录留存](design/release-retention.md)）。
回执里还有一个 `removed`：这次**会删/已删**的那段记录的时间范围（`{"oldest":…,"newest":…}`）。
`cutoff` 只是闸门——库里只到 8 月初、闸门在 9 月下旬时 `deleted` 那几十行全在 8 月之前，
按 `cutoff` 去复盘「哪天的记录没了」会找错方向；没有可删的行时两端是 `null`。
预演也给这一段，所以「改天数再预演一次」就能看出是不是这一段本来就空
（见 [清理结果带上删掉的那段](design/release-retention-removed-range.md)）。
同一个响应里还有 `tiers`：固定四档 `30 / 90 / 180 / 365` 天，每档 `older`（该窗口之前的行数）、`pinned`、`wouldDelete`——
「该清了」之后拿它挑窗口：横着看四档的数字，就知道清 90 天与清 180 天各能少多少行。
四档与请求里的 `olderThanDays` 无关（传 45 也还是这四档，主字段才按 45 算），是调参参考表（见 [按窗口分档](design/release-retention-tiers.md)）。
`/release/history` 还接受 `kind`（`release`/`rollback`，大小写不敏感，拼错 400）、`sinceHours`
（最近 N 小时，`<=0` 不限、上限 720）与 `image`（精确匹配该镜像 tag，大小写敏感、≤512、拒控制字符；
加列之前的老记录这一列是 NULL，查不到）：「这个服务撤过几次」「这周发过几次」
「`order:1.4.0` 这个 tag 上线几次、都过了吗」都直接带条件查，
别把一页捞出来自己筛（见 [发布记录的过滤](design/release-history-filter.md) 与 [按镜像翻记录](design/release-history-image-filter.md)）。
**排障顺序**：先 `/release/last` 看这一份红在哪，再 `/release/history` 看是不是连着几次都在红——
一次红可能是环境抖动，连着红就是坏版本在往前滚（见 [发布记录历史](design/release-history.md)）。
面板在「最近发布」行：结论与「多久以前」两块 stat，加一块**发布 / 回滚时间线**（`athena-runtime`，
绿=冒烟通过、红=失败、蓝块=10 分钟内有过回滚，读法见 [发布 / 回滚时间线](design/release-timeline-panel.md)）。

指标六条，都带 `service` 标签、都**没有 `_seconds` 后缀**（Micrometer 只给 Timer/Summary 加单位后缀）：
`athena_release_smoke_ok`（1 通过 / 0 失败）、`athena_release_finished_timestamp`（最近一次冒烟结束时间，面板算「多久以前」）、
`athena_release_rollback_timestamp`（最近一次回滚收尾时间）、`athena_release_rollback_fast_timestamp`（最近一次「快速回滚」收尾时间）、
`athena_release_rollback_unknown_version_timestamp`（最近一次「回滚到台账里没发过的版本」的收尾时间）、
`athena_release_rollback_wide_timestamp`（最近一次「一把退回 3 个以上版本」的回滚收尾时间）。
六条是一次性一起建的：没发生过的那几条值停在 `NaN`（不是没有 series），查面板要看值，别拿 `absent()` 判断。

### AthenaReleaseSmokeFailed（最近一次发布冒烟没过，已挂 10 分钟） <a id="alert-athenareleasesmokefailed"></a>

- **含义**：`athena_release_smoke_ok{service}` 为 0 持续 10 分钟。10 分钟是留给「冒烟红 → 回滚 → 再发一版」的：
  回滚并重新发布成功，这条不会响；还挂着说明这次发布停在坏版本上。
- **第一眼看**：`GET /release/last?application=<service>` 的 `failed` 与 `reportJson`，
  对照 [冒烟报告](design/smoke-report.md) 里的断言清单定位是下单失败、幂等没生效、库存侧没确认，还是 5xx；
  再看该服务的 `AthenaHttpServerErrorRateHigh` 面板确认线上是否还在出错。
- **处置**：先决定回滚还是前进。回滚一条命令：
  `./scripts/release.sh --application <application> --rollback --order <该服务地址>`——内部 `rollout undo` → `rollout status` → 回滚后自查 → 撤静默，
  失败时**保留静默**并写一份回滚单（见 [一键回滚](design/release-rollback.md)）；想逐步来也可以手动
  `kubectl -n athena rollout undo deployment/athena-<服务>`，再 `./scripts/silence.sh stop <application>`。
  修完重新发布成功，报告会把 Gauge 改回 1，本条自动消失。
  回滚**不会**让它消失：`smoke_ok` 说的始终是「最近一次发布过没过」，撤下去不等于它通过了。
- **报告没进监控时**：面板上这个服务一直没有值（不是 0），说明 `release.sh` 的上传段失败——
  输出里会有 `[warn] 报告没进监控`。先 `curl $BASE/actuator/health` 看 alert-service 与库，
  再确认 `release.sh` 的 `--alert-url` 指向的是这个栈。

### AthenaReleaseRolledBackFast（一小时内出现过「发出去不到 30 分钟就被回滚」） <a id="alert-athenareleaserolledbackfast"></a>

- **含义**：`athena_release_rollback_fast_timestamp{service}` 显示最近一次「快速回滚」在过去一小时内。
  「快速回滚」= 这张回滚单撤掉的那版发布，从发布结束到回滚结束不足 30 分钟（判定在 alert-service 里，
  与详情 `rolledBackFrom`、统计 `rollbackSamples` 同一个「前一版」口径）。
  它和 `AthenaReleaseSmokeFailed` 是**互补**的：那条盯「冒烟没过」，这条盯「冒烟过了但上线就不对」。
- **第一眼看**：`GET /release/history?application=<service>&kind=rollback&limit=5` 找那张回滚单，
  用它的 `id` 取 `GET /release/record?id=`，`rolledBackFrom` 是被撤那版（`imageTag`/`revision`），
  `rolledBackTo` 是滚回哪版；再 `GET /release/stats?application=<service>&days=7` 看
  `rollbackSamples` / `avgRollbackAfterMinutes` / `maxRollbackAfterMinutes` 是偶发还是常态。
  面板「最近发布」那一行的「最近一次快速回滚」显示这次距今多久。
  另外 `release.sh` 每次发版收尾都会自己查一遍这 7 天（`hint_fast_rollback`）：再发一版时就地能看到
  `[warn] 近 7 天有 N 次回滚，撤掉的那版活不到 30 分钟`，不必等告警。
  撤的那一版具体活了多久，就在回滚单的「存活时长」一行（`release.sh --rollback` 自己算：
  拿本环境最近一条发布记录的收尾时间，镜像对得上才算，对不上写「算不出（原因）」）。
  这条读口带 `&environment=<kubectl context>`：两个集群发过同一个 tag 时，混着读会拿另一个集群的
  发布时间凑数（差出几小时、`AthenaReleaseRolledBackFast` 就哑了）；筛完为空时单子写
  「算不出（`<context>` 上没有发布记录）」，看到这句先去 `GET /release/history?...` 确认这台机器是不是
  第一次用它，而不是怀疑上报断了（见 [这版活了多久](design/release-survival-time.md)）。
- **先分叉**：这条告警回的是「撤得快」，要不要按「检查漏项」处理，取决于这次回滚**跳了几个版本**
  （`GET /release/rollback-targets?application=<service>&days=7` 的 `maxHops`）。两个数交叉看：
  1. `maxHops=1`、撤前活不到 30 分钟——最典型的一种：刚上线就发现不对，退一版就好。问题在发布检查
     （配置项、依赖版本、数据迁移、灰度没开），逐项对着发布单补；
  2. `maxHops>=2`、活不到 30 分钟——「连发几版全坏、一把退回」：问题不只是检查漏项，而是**一次上了太多**。
     中间版本的数据库迁移、配置已经落在环境里，旧代码回滚后未必读得动，先按下面的「处置」确认线上可用，
     再回头改发布节奏（一次一版、每版之间留观察窗口）；
  3. `maxHops=1`、撤前活得很久——不是「发出去就不对」，是环境或依赖漂移（镜像、中间件版本、证书），
     这条告警不会响，看 `/release/stats` 的 `avgRollbackAfterMinutes`；
  4. `maxHops>=2`、活得很久——落后几个版本之后集中补发、又集中退，多半是「补丁堆着不发」，
     先解决发版频次，别把它当成单次事故。
- **处置**：不需要立刻动手（版本已经撤了），要的是**查漏**：对着被撤那版的发布单逐项看
  ——配置项有没有漏改、依赖版本有没有跟着升、有没有数据迁移没跑、灰度比例是不是一上就 100%。
  一天里出现两次，就先停发版，把 `release.sh` 的检查项补上（例如把冒烟断言加严、把「上线后再跑一轮
  只读校验」加进流程），再继续。指标在最后一次快速回滚一小时后自然变假，不需要手工确认。
- **常见的误判**：刚发完就发现冒烟报告本身写错了、手工补一条回滚记录——这也会点亮本告警。
  看一眼 `rolledBackFrom` 的 `revision` 就知道是不是同一版，是的话按上面的流程补检查项即可，不用回滚。

### AthenaReleaseRollbackOverdue（冒烟失败已超 30 分钟，没有新发布也没有回滚记录） <a id="alert-athenareleaserollbackoverdue"></a>

- **含义**：`athena_release_smoke_ok{service}` 仍为 0，而 `athena_release_finished_timestamp{service}`
  显示最近一次冒烟结束已经超过 30 分钟（`time() - finished > 1800`），**且没有比这次失败更晚的回滚记录**
  （`athena_release_rollback_timestamp` 不大于 `finished_timestamp`），持续 5 分钟。
  30 分钟取的正是 `release.sh` 的默认 `--for`：静默到期那一刻还没人收尾，就再叫一次。
  和上一条的区别是：`AthenaReleaseSmokeFailed` 只在刚红的那 10 分钟里响，响完被确认就安静了；
  本条盯的是「确认了但没做」——静默失效后坏版本继续跑才是真事故。
- **第一眼看**：`GET /release/last?application=<service>`——`failed` 与 `reportJson` 看红在哪，
  `ticketPath` 是那次发布单的路径（`release.sh --ticket` 写的），把它找出来对着回滚命令执行；
  `GET /release/history?application=<service>&limit=5` 确认是不是「失败后再也没发过新版本」，
  `&kind=rollback` 看有没有人撤过、`&sinceHours=24` 只看昨天以来。
- **处置**：`./scripts/release.sh --application <application> --rollback --rolled-back-to <revision> --order <地址>`（`rollout undo` →
  等就绪 → 撤静默 → 上报一条 `kind=rollback` 记录）。手动分步与失败口径见 [一键回滚](design/release-rollback.md)，
  回滚记录的字段见 [回滚也进监控](design/release-rollback-record.md)。
- **回滚之后**：本条会停（有比失败更晚的回滚记录），但 `AthenaReleaseSmokeFailed` 继续响——`smoke_ok` 还是 0。
  想让它彻底消失只有一条路：**再发一版冒烟通过的**。两条告警分工：一条盯「版本坏」，一条盯「没人管」。
- **手工回滚/没走脚本**：回滚记录不会自己出现，本条会继续响。补一条记录：
  `curl -X POST -H 'Content-Type: application/json' "$BASE/release/rollback?application=<服务>&rolledBackTo=<revision>"`。
- **要不要停机**：不要。这条是提醒收尾，不是线上正在出错；线上是否真在错看 `AthenaHttpServerErrorRateHigh` 与 5xx 面板。
- **不想被叫的话**：如果这次失败本来就是「已知问题、暂时接受、继续跑旧逻辑」，在发布单里写清楚并由值班点确认，
  同时把该服务从 `AthenaReleaseRollbackOverdue` 的评估里摘掉（`deploy/monitoring/prometheus/rules/athena-release.yml`
  加 `service!~"<服务>"`），别用长期静默盖住整条告警。

### AthenaReleaseRollbackUnknownVersion（一小时内出现过「回滚到台账里没发过的版本」） <a id="alert-athenareleaserollbackunknownversion"></a>

- **含义**：`athena_release_rollback_unknown_version_timestamp{service}` 显示最近一次「回滚目标在发布台账里查不到」的回滚发生在过去一小时内。
  判定发生在 alert-service：回滚单落库那一刻拿 `rolledBackTo` 反查 `release_record`（同服务、`kind=release`，`revision` 或 `image_tag` 命中一个就算发过），
  查不到才点亮；重启后会拿最近一张回滚单重新核对一遍，不会因为进程重启就失明。
  它和上面三条不是一类事：那三条盯「版本坏不坏、有没有人管」，这条盯「台账可不可信」——
  回滚单指向一个从没发过的版本，说明有人绕过了 `release.sh`，或者单子补传时填错了。
- **第一眼看**：`GET /release/history?application=<service>&kind=rollback&limit=5` 找那张回滚单，
  用它的 `id` 取 `GET /release/record?id=`，看 `rolledBackTo`（滚回哪个版本）与 `rolledBackFrom`（撤掉哪个版本，`revision`/`imageTag`）；
  再 `GET /release/versions?application=<service>` 对一遍这个服务真发过哪些版本。面板「最近发布」那一行的「最近一次「回滚到未知版本」」显示这次距今多久。
- **处置**：先分清两种情形——
  1. 确实有人绕开脚本手工 `kubectl rollout undo` 回到了一个没走过 `release.sh` 的版本：那版没有发布记录也没有冒烟结论，
     用 `release.sh` 重新发一次同版本（或补一条带证据的发布记录），把台账补齐；
  2. 补传回滚单时 `rolledBackTo` 填错了：按正确的版本号重传一张回滚单（`POST /release/rollback?application=<服务>&rolledBackTo=<正确版本>`），
     台账对上后新单子不再点亮。
- **常见的误报**：加 `revision` / `image_tag` 两列之前的老发布记录这两列是 `NULL`，按版本反查匹配不上，过渡期里对老版本的回滚会被点名一次——
  确认是过渡期老数据就按上面第 2 条补传，不用回滚。指标在最后一次「未知版本回滚」一小时后自然变假，不需要手工确认。
- 设计口径见 [回滚到未知版本](design/release-rollback-unknown-version.md)。

### AthenaReleaseRollbackSpanWide（一小时内出现过「一把退回 3 个以上版本」） <a id="alert-athenareleaserollbackspanwide"></a>

- **含义**：`athena_release_rollback_wide_timestamp{service}` 显示最近一次「跨度过大」的回滚发生在过去一小时内。
  跨度 = 这次回滚跳过了几个**版本**（不是几张单子），回滚单落库那一刻由 alert-service 算，
  与 `GET /release/rollback-targets` 的 `maxHops` 是同一套位次算法（同一版本只占一个位次，
  `revision` 与 `image_tag` 指向同一个位置）。
  它和 `AthenaReleaseRolledBackFast` 是**互补**的：那条盯「撤得快」（发出去就坏），这条盯「一次上了太多」
  （连发几版、每版都撑过 30 分钟、之后集中退）。两条都不响的时候它照样可能响，这正是它的用处。
- **为什么值得报**：回滚把代码退回去了，但中间几版的数据库迁移、配置、缓存结构**退不回去**。
  旧代码读新表能不能跑通要单独确认，不能因为「回滚成功」就当没事。
  跨度 2（连发两版后一把退回）是很普通的操作，不报；3 起才谈得上「一次上了太多」。
- **第一眼看**：`GET /release/history?application=<service>&kind=rollback&limit=5` 找那张回滚单，
  `GET /release/record?id=<id>` 看 `rolledBackFrom`（撤的是哪版）与 `rolledBackTo`（回到哪版）；
  再 `GET /release/versions?application=<service>` 对一遍这中间真发过哪些版本，
  `GET /release/rollback-targets?application=<service>&days=7` 看 `maxHops` 是不是每次都在涨。
  面板「最近发布」那一行的「最近一次「一把退回好几版」」显示这次距今多久。
- **处置**：按「新 → 旧」逐版确认迁移是否**向后兼容**——加非空列、改字段类型、删表/改名都不兼容，
  加可空列、加索引、加新表都兼容。不兼容又已经发了的那一版，把改动本身回退（补一个迁移把列改回可空），
  别继续往前发；确认全都兼容之后，剩下的只是发布节奏问题：一次一版、每版之间留观察窗口。
- **常见的误报**：加 `revision` / `image_tag` 两列之前的老发布记录这两列是 `NULL`，
  位次里认不出它，跨度会算成 `null` → 不点亮（少报，不会多报）；
  反过来，中间某个版本当时的镜像没传（`--image` 缺），它可能被并进相邻版本，跨度偏小。
  两种情况都只用告警兜底，真正的读数以 `/release/versions` 为准。
- 设计口径见 [回滚跨度告警](design/release-rollback-wide.md)。
