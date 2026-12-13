# 运维演练脚本：手册里的操作真能救回来吗

## 1. 为什么做

`docs/runbook.md` 写了三条关键操作：修好数据库后手动跑一轮归档、手动触发积分过期、以及「失败轮也会排下一轮」。
这些操作此前只在单件开发时各自验证过一次，靠的是手工起容器、手工 curl。**手册本身没有被执行过**：
改坏一个参数、端点改名、开关名写错，手册里的步骤就悄悄失效了。

这一件做 `scripts/drill.sh`：用 Docker + 打好的 `*-execute.jar` 把手册里最危险的三段操作端到端跑一遍，
每条断言都对应手册里的一句话，失败了直接非 0 退出。

## 2. 演练内容

| # | 演练 | 制造的故障 | 按手册操作 | 断言 |
| --- | --- | --- | --- | --- |
| 1 | `order-archive-recovery` | 启动前把 `order_request` 改名，归档必然报「表不存在」 | `POST /actuator/order-request-archive` 先失败；改名恢复后再 `POST` | 第一次 `success=false` 且 `failedRounds>=1`；恢复后 `success=true`、`deleted=1`；库里只剩窗口内一行与占号未回填一行；`athena_order_request_archive_total{result="failed"}>=1` |
| 2 | `stock-archive-trigger` | 无（正常路径） | 直接 `POST /actuator/stock-deduct-archive` | `deleted=1`、`rows=1`；库里只剩 10 天前那一行 |
| 3 | `point-expire-trigger` | 无（正常路径） | `POST /actuator/point-expiry` | `expiredBatches=1`；批次 `remaining=0`、余额 `0`、多出一条 `count=-60` 的过期流水 |

**没有覆盖 `replayAllDead`**：它需要真的 Kafka 与一条死信消息，起一套环境的成本远超这一件，
按「一次只做一个组件」留到下一次单独做（届时加 `outbox-replay` 演练）。

## 3. 脚本约定

- 一条命令：`./scripts/drill.sh`；可 `./scripts/drill.sh order-archive-recovery` 只跑一段。
- 端口固定为 18401（MySQL）、18011（order）、18031（stock）、18021（point），与日常探针错开；
  启动前先删同名容器，退出时（含失败）清理容器、进程、`logs`。
- 前置：本机有 Docker 与 Java 21+，且 `services/*/target/*-execute.jar` 已构建（脚本会检查并提示
  `./scripts/verify.sh -m ...` 或 `mvn -pl ... package`）。
- MySQL 只起一个容器，建 `seata_order`/`seata_stock`/`seata_point` 三个库，省两次初始化时间。
- 每条断言打印 `[ok]` / `[FAIL]` 并计数，最后打印 `N 段演练、M 条断言`；有任何失败退出码 1。
- 断言读的数据来自 MySQL 与应用端点，**不看日志文本**——日志措辞会改，数据不会。

## 4. 验收

- 三段演练全部通过，退出码 0；
- 有效性实测：把演练 1 的「恢复改名」注释掉，脚本必须在第二次 `POST` 处失败并以 1 退出；
  把积分演练的过期时间改成未来，`expiredBatches` 断言必须失败。
- 跑完 `git status` 干净（脚本自己清理 `logs` 与容器）。