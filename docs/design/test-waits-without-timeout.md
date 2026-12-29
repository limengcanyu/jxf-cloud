# 测试里的等待没有上限，失败就变成挂死

## 为什么做

第 76 件治的是「等数据库」：给 48 处测试容器加了 `connectTimeout` / `socketTimeout`。但测试里还有一类等待，和数据库无关、完全由测试自己安排——`CountDownLatch.await()`。

`await()` 不带参数，语义就是**永远等**。而这类等待的 `countDown()` 往往也由测试自己安排：起跑线（等所有线程就位）、或「让另一个线程持着锁」（`ReentrantLock` 可重入，同一个线程 `lock` 之后 `tryLock` 仍会成功，必须换线程占锁）。于是有一个很坏的失败模式：**前一步本该失败的时候，用例不报错，而是永远不结束**。

仓库里两种写法并存：

| 写法 | 处数 |
| --- | --- |
| `latch.await()`（无上限） | **8** |
| `latch.await(5, TimeUnit.SECONDS)` / `await(10, TimeUnit.SECONDS)` | 8 |

按「谁在等」分三类，代价不同：

| 谁在等 | 处数 | 挂住之后 |
| --- | --- | --- |
| 测试主线程 | 2 | 用例永不结束，构建停在这一条 |
| 非 daemon 后台线程 | 4 | 线程永不结束，**JVM 不退出**，surefire fork 卡住 |
| daemon 后台线程 | 2 | 主线程结束后 JVM 仍能退出，影响最小 |

第 76 件已经量过「挂住」的代价：容器冻住时 82 秒里日志一行没涨、一条用例都没失败。而第 75 件的自动重跑是在**构建失败之后**才触发的——挂住的构建永远不失败，也就永远走不到重跑那一步。

## 在哪跑

8 个测试文件，8 处：

| 文件 | 位置 | 谁在等 |
| --- | --- | --- |
| `AlertNotifyRetrySchedulerTest` | `locked.await()` | 主线程（等 holder 拿到锁） |
| `AlertNotifyRetrySchedulerTest` | `release.await()` | 非 daemon holder 线程 |
| `JdbcOutboxStoreTest` | `gate.await()`（`claimAfterGate` 里） | 主线程 |
| `RedisIdempotentStoreTest` | `startLine.await()` | 非 daemon worker |
| `RedisRateLimitStoreTest` | `startLine.await()` | 非 daemon worker |
| `StockReconcileRoundsTest` | `start.await()` | 非 daemon worker |
| `StockReconcilerControllerTest` | `lockRelease.await()` | **daemon** holder |
| `StockReconcilerTest` | `release.await()` | **daemon** holder |

## 落地了什么

8 处全部加上限，按角色分两档：

- **主线程** 5 秒，并断言它真的等到了：
  ```java
  assertTrue(locked.await(5, TimeUnit.SECONDS), "holder 线程没在 5 秒内拿到锁");
  ```
  `JdbcOutboxStoreTest` 那处在 helper 里，用抛异常代替断言（helper 没有测试方法的上下文）：
  ```java
  if (!gate.await(5, TimeUnit.SECONDS)) {
      throw new IllegalStateException("gate 没在 5 秒内打开");
  }
  ```
- **后台线程** 30 秒，只为「不永久占着」：正常路径由主线程 `countDown()` 立即放行，30 秒是主线程异常退出后的兜底。这里不能改成断言——后台线程里抛异常不会让用例失败，只会打印堆栈。

新增 `scripts/check_test_waits.py`（`--root` / `--selftest`）两条：

| 判据 | 拦的是什么 |
| --- | --- |
| `src/test/java` 下的 `.await()` 必须带超时参数 | 新写的并发测试照抄一句 `latch.await()` 就又是一处永久等待——默认写法合法，不会有任何地方报错 |
| 超时值不得超过 60 秒 | `await(300, TimeUnit.SECONDS)` 名义上有上限，实际等于没有；口径与第 76 件一致 |

`--selftest` 六种：无参 → 红 / 带超时 → 绿 / 超时过大 → 红 / 主代码里的 `await()`（不在 `src/test/java`）不查 / 注释里的 `await()` 不算 / 多个文件混着写各报各的。

## 验收

**反向**：把 `RedisIdempotentStoreTest` 的一处改回 `startLine.await();` → 门禁报 `…:106 的 await() 没有超时（线程会永远等下去）`；改成 `await(300, TimeUnit.SECONDS)` → 报「超过 60 秒」；还原 → `OK`。

**正向**：三个受影响模块（`athena-alert-service`、`athena-component-reliable-message`、`athena-component-idempotent`、`athena-component-ratelimit`、`athena-stock-service`）用例全绿；全量 `./scripts/verify.sh --no-k8s` 1000 条绿。

**这条判据抓不抓得住真问题**：把主线程那处的 `locked.await(5, …)` 改成 1 毫秒（模拟「holder 还没拿到锁就超时」），用例应当**红**而不是**挂**——这才证明它把「挂死」换成了「失败」。

## 不做

- **不查 `Future.get()` / `join()`**。全仓 `.get()` 有 143 处，绝大多数是 `Map.get()`、`Optional.get()`、`Result.getData()`，静态分辨要类型推断，误报率会高到让人关掉这个门禁——第 56 件 `placeholders` 把 `<`/`>` 塞进片段表那次的教训。
- **不查自旋 `while (true)`**。3 处里 2 处是注释掉的示例代码，剩 1 处是 CAS 重试（有 `break` 条件），静态判断「退出条件是否可达」不可靠。
- **不引入 Awaitility**。它解决的是「条件轮询」，仓库里已经手写了带 deadline 的版本（`OrderCreatedConsumerIntegrationTest.await(condition, message)` 用 `System.nanoTime()` 算 60 秒），为 8 处手写等待引入一个依赖不划算。
- **不改主代码里的等待**。`ConsumerLagMonitor` 的 `awaitTermination(5, TimeUnit.SECONDS)` 已经带超时，运行期语义与测试不同，一并管会把门禁的边界搞糊。
- **不给 `await` 统一成一个工具方法**。8 处分布在 5 个模块，没有共享测试模块（第 74 件确认过不建），为一个 5 秒的超时值动 reactor 不划算。
