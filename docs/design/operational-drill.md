# 运维演练脚本：手册里的操作真能救回来吗

## 1. 为什么做

`docs/runbook.md` 写了三条关键操作：修好数据库后手动跑一轮归档、手动触发积分过期、以及「失败轮也会排下一轮」。
这些操作此前只在单件开发时各自验证过一次，靠的是手工起容器、手工 curl。**手册本身没有被执行过**：
改坏一个参数、端点改名、开关名写错，手册里的步骤就悄悄失效了。

这一件做 `scripts/drill.sh`：用 Docker + 打好的 `*-execute.jar` 把手册里最危险的几段操作端到端跑一遍，
每条断言都对应手册里的一句话，失败了直接非 0 退出。后续又补了告警链路的段（回执 / 通知 / 静默）和发布记录的段，
现在共八段：前四段是写操作，后三段是「告警到底有没有送出去、有没有人接」，第八段是「发布结论有没有进监控」。

## 2. 演练内容

| # | 演练 | 制造的故障 | 按手册操作 | 断言 |
| --- | --- | --- | --- | --- |
| 1 | `order-archive-recovery` | 启动前把 `order_request` 改名，归档必然报「表不存在」 | `POST /actuator/order-request-archive` 先失败；改名恢复后再 `POST` | 第一次 `success=false` 且 `failedRounds>=1`；恢复后 `success=true`、`deleted=1`；库里只剩窗口内一行与占号未回填一行；`athena_order_request_archive_total{result="failed"}>=1` |
| 2 | `stock-archive-trigger` | 无（正常路径） | 直接 `POST /actuator/stock-deduct-archive` | `deleted=1`、`rows=1`；库里只剩 10 天前那一行 |
| 3 | `point-expire-trigger` | 无（正常路径） | `POST /actuator/point-expiry` | `expiredBatches=1`；批次 `remaining=0`、余额 `0`、多出一条 `count=-60` 的过期流水 |
| 4 | `outbox-replay` | 直接插一条 `FAILED` 死信（`retry_count=3`） | `POST /actuator/outbox?replayAllDead=true`，等投递线程跑完再重投一次 | 首次 `requested=1`、`replayed=1`，随后 `sent=1`/`failed=0`、库里状态 `SENT`；第二次 `requested=0`、`replayed=0`；Kafka 上 `order.created` 正好 1 条消息 |
| 5 | `alert-receipt` | 无（正常路径） | `POST /alertByAlertmanager` 发一条与 Alertmanager 原样同构的 webhook，再 `POST /alert/ack` 确认，最后补一条 `resolved` | webhook 返回文本 `alert ok`、`alert_event` 1 行且状态 `FIRING`、手册链接落库；重复投递仍 1 行；`/alert/pending` 里有它、`athena_alert_pending=1`；确认后 `code=0`、`alert_ack` 1 行、pending 清空且指标回 0、`athena_alert_ack_total=1`；`resolved` 复用同一行变 `RESOLVED` 并写 `ends_at` |

| 8 | `release-report` | 无（冒烟换成桩，`DRILL_SMOKE_OK` 决定过不过） | `SMOKE_CMD=<桩> release.sh --application order-service --skip-rollout --skip-silence --alert-url <alert>` 跑两遍（通过 / 失败） | 通过：退出码 0、输出 `[ok] 报告已进监控`、`release_record` 1 行且 `smoke_ok=1`、`passed/failed=11/0`、`GET /release/last` 取回 `ok=True`、`athena_release_smoke_ok{service}=1`；失败：退出码 1、报告照样落库（2 行）、最新一条 `smoke_ok=0/failed=2`、指标变 0；不带 `application` 取到全局最新、`history` 倒序 2 条与 `limit=1`、未知服务 `history` 给空数组、latest 带 `reportJson`；`application` 带空格 → `code=400` 且不落库、没上报过的服务 → `code=404` |

演练 4 额外起一个单节点 KRaft Kafka（`apache/kafka:3.9.1`），**双 listener**：容器内用
`localhost:29092` 自测，宿主机用 `127.0.0.1:19092` 给服务连。用单 listener 把 advertised 写成
`127.0.0.1:19092` 时，容器里的 `kafka-topics.sh` 会被元数据指回一个容器内不存在的地址，命令挂住不返回——
这是本次踩到的第二个坑。

## 3. 脚本约定

- 一条命令：`./scripts/drill.sh`；可 `./scripts/drill.sh outbox-replay` 只跑一段。
- 写操作统一带 `Content-Type: application/json`：Spring Boot 4 下带参数的写操作缺这个头直接 415
  （`Content-Type 'null' is not supported`），演练第一次跑就撞上了。
- **命令只有一个来源**：手册第 6.1 节每条写命令带 `# drill: <tag>` 标记，演练按标记取原文执行；
  手册改坏，演练立刻红。读操作（快照）仍在脚本里用 `get()`，因为它们只是取 JSON 断言字段。
- 端口固定为 18401（MySQL）、18011（order）、18031（stock）、18021（point）、18085（alert），与日常探针错开；
  启动前先删同名容器，退出时（含失败）清理容器、进程、`logs`。
- 前置：本机有 Docker 与 Java 21+，且 `services/*/target/*-execute.jar` 已构建（脚本会检查并提示
  `./scripts/verify.sh -m ...` 或 `mvn -pl ... package`）。
- MySQL 只起一个容器，建 `seata_order`/`seata_stock`/`seata_point`/`alert` 四个库，省三次初始化时间。
- 每条断言打印 `[ok]` / `[FAIL]` 并计数，最后打印 `N 段演练、M 条断言`；有任何失败退出码 1。
- 断言读的数据来自 MySQL 与应用端点，**不看日志文本**——日志措辞会改，数据不会。

## 4. 验收

- 八段演练全部通过（94 条断言），退出码 0；单跑 `./scripts/drill.sh alert-receipt` 是 18 条、`./scripts/drill.sh release-report` 是 30 条；
- 有效性实测：把演练 1 的「恢复改名」注释掉 → 6 条断言红；把积分演练的过期时间改成未来 →
  4 条断言红；把死信行状态插成 `SENT` → 4 条断言红；把 `release.sh` 上传地址里的 `?application=` 改成 `?app=` → 报告段 8 条断言红（输出没有「报告已进监控」、`release_record` 0 行、`GET /release/last` 返回 404）；四处都以 1 退出。
- 跑完 `git status` 干净（脚本自己清理 `logs` 与容器）。
