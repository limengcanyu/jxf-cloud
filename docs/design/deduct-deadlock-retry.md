# 死锁撞在幂等插入上，别把重复请求报成 500

## 为什么做

第 79 件第一遍全量，唯一失败是 `PointDeductServiceTest.concurrentSameDeductNo`：

```
CannotAcquireLockException: SQL [INSERT INTO point_flow(message_id, point_code, count, order_id, created_at) …];
Deadlock found when trying to get lock; try restarting transaction
```

两个线程用同一个 `deductNo` 并发扣减，第一条语句就是往 `point_flow` 插 `point-deduct:<deductNo>`（撞 `uk_message_id` 即幂等命中）。死锁就打在这条 `INSERT` 上。

**先取证，别猜成因**。三种可能：① 唯一键并发插入本身就会死锁；② 应用层两条语句的加锁顺序有问题；③ 跨测试类的干扰。实测排掉了 ①：

- **单类单跑 6 遍**（`-Dtest=PointDeductServiceTest`）：6 次 `EXIT=0`、9 条全绿，**0 次复现**。
- **SQL 级实验**（REPEATABLE-READ 的 MySQL 8.4，两连接各自 `BEGIN` 后插同一个 `message_id`，`SLEEP(0.05)` 后再 `COMMIT`）：**20 轮里 20 轮都是干净的 `Duplicate entry`，0 次 `Deadlock found`**——后插入的那个等前一个提交，然后明确报重复键，不成环。

所以「并发插同一个唯一键必然死锁」不成立，②/③ 也没能坐实：第 79 件的现场是「全量、同 JVM、前一个类 `PointDeductHttpTest`（`RANDOM_PORT`）的 Tomcat 线程还在写 `point_flow`」，而那个容器早已被清理，拿不到 `SHOW ENGINE INNODB STATUS` 里的环。

**成因不坐实，也不该把这条路留着**：

1. InnoDB 死锁是**暂时的**——它只回滚其中一个事务，重试就是官方建议的处置。当前代码不重试，于是整个扣减对调用方变成 500。
2. 死锁撞在**幂等插入**这一步，语义上等价于「另一个事务正在插同一条 `message_id`」。回滚后重试一次，恰好会拿到明确的 `Duplicate entry`，于是走现成的幂等分支返回 `applied=false`——一次重复请求不该被报成 500。

## 在哪跑

`services/athena-point-service` 的 `PointDeductService.deduct`，每次扣减都走。

## 判据与口径

- **捕哪一类**：`PessimisticLockingFailureException`。Spring 把 MySQL 1213 译成 `CannotAcquireLockException`，把 Postgres 的 40P01 译成 `DeadlockLoserDataAccessException`，两者都是它的子类——只捕 `CannotAcquireLockException` 会漏掉一半。
- **只重试一次**。第二次还死锁就原样抛出：那说明不是「撞了一下」，而是持续争用，继续重试只会把线程拖住。
- **重试的范围是整个事务**（`transactionTemplate.execute`），不是单条语句。死锁时 InnoDB 已经回滚了整个事务，从插入重来才干净；只重试 `insertFlow` 会留下半截状态。
- **计数只在最终结果上加一次**。原来 `applied` / `duplicate` 计数在 `deduct` 里按结果自增，重试后仍只加一次，不会因为多跑一次事务把数字算重。
- **重试要留痕**：`log.warn` 带 `deductNo` 与最具体的原因。这类日志是判断「这个环境到底有多爱死锁」的唯一线索，不能静默。

## 验收

- **注入式两条**（不靠概率，靠 `insertFlow` 子类按次数抛异常）：
  - 首次抛死锁、第二次正常 → 返回 `applied=true`、余额 100→80、流水合计 80、`point_flow` 里该 `deductNo` 只有 1 条（证明重试没有重复扣）。
  - 两次都抛 → 抛出 `PessimisticLockingFailureException`、余额仍是 100、流水合计仍是 100（证明不吞、不重复扣）。
- **反向**：把 `executeOnce` 里的 `catch` 去掉，第一条应立即红（异常直接冒到断言）；把 `failTimes` 改成 1 却删掉重试，第一条也会红。
- **原有真库并发用例不回归**：`concurrentSameDeductNo` 与 `concurrentDifferentDeductNoNeverNegative` 仍绿。
- 全量 `verify.sh --no-k8s`。

## 不做

- **不改隔离级别**。READ-COMMITTED 能少掉一批 gap 锁、把这类死锁概率压低，但那是全局行为变更（影响对账、批次 FIFO 的可见性），不该为一个未坐实的偶发去动。
- **不动批次与余额的加锁顺序**。`point_flow` → `point_lot` → `point_tbl` 是刻意的（先拿幂等、再动账），换了顺序会把幂等语义弄乱。
- **不在测试里加重试**。测试要是也重试，就把抖动藏起来了。
- **不加 `@DirtiesContext`** 去关掉前一个类的上下文。能让全量多起一次 Spring 上下文（十几秒），而且治的是表征不是成因。
- **不新增指标**。`point.deduct.result` 已经能看出「有没有失败」，死锁次数用 WARN 日志查就够，先不往指标门禁里再加一条。
- **不无限重试**，也不做退避——一次就够说明问题；真持续争用，红出来比拖住好。
