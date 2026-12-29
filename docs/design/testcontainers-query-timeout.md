# 库不响应的时候，测试会一直等下去

## 为什么做

第 75 件把「容器在测试执行期间被删」钉成了秒级失败：连接被拒，每条用例 0.01～0.08 秒就报错，12 条加起来 15 秒。但那是**连接被拒**。容器还在、只是不响应的时候，形状完全不同。

同一个类、同样的准备，把容器冻住：

```
$ docker pause <mysql 容器>
（10:27:27 暂停）
… 82 秒 …
日志行数：64 → 64      ← 一行没涨
失败条数：0            ← 一条都没失败
$ docker unpause
10:29:01 … 库存调整凭据归档完成：table=stock_adjust, deleted=300   ← 5 秒后自己接着跑
```

**零进展、零失败、解冻即恢复**。这不是「慢」，是真的在等，而且读的等待没有上限。

### 为什么会无限等

测试里连库用的是 `DriverManagerDataSource` + `MYSQL.getJdbcUrl()`：

```java
DriverManagerDataSource dataSource = new DriverManagerDataSource();
dataSource.setUrl(MYSQL.getJdbcUrl());
```

全仓库 `socketTimeout`、`connection-timeout`、`connectionTimeout` **0 处**。MySQL 驱动的默认值是 `socketTimeout=0`——**无限等**。而根 `pom.xml` 里也没有 `maven-surefire-plugin` 的 `forkedProcessTimeoutInSeconds`，所以 JVM 这一侧同样没有闸门。

两层都没有兜底，结果就是：容器冻结 → 查询挂住 → 用例不结束 → 类不结束 → 构建不结束。

**但「挂住」有两种，代价不一样，本件只能治其中一种**——这是做的时候拿探针撞出来的，不是一开始就知道的：

| 挂在哪儿 | 谁在等 | 改之前 | 改之后 |
| --- | --- | --- | --- |
| **读**：查询已发出，等结果回来 | `socket.read()` | `socketTimeout=0` = **永不超时** | 60 秒抛 `CommunicationsException` |
| **写**：查询包还没发完，对端窗口归零 | `socket.write()` | TCP 重传兜底，约 15 分钟 | 同样约 15 分钟（`SO_TIMEOUT` 只管读） |

探针实测（`socketTimeout=5000`，精度比 60 秒高一个量级，机制相同）：

```
PROBE 首次查询 OK（容器未暂停）
PROBE 已暂停容器，开始第二次查询
PROBE 第二次查询失败 10061ms：CommunicationsException / Communications link failure
The last packet successfully received from the server was 10,180 milliseconds ago.
```

两次读超时（连接校验一次 + 查询一次）× 5 秒 = 10 秒，与观察一致。而测试类里那次 pause 挂到 347.9 秒才因解冻而失败，正是因为它当时在批量 `INSERT` 的写阶段——**如果只看测试类那一次实验，会误以为 `socketTimeout` 没生效**。写阶段没有上限这件事由操作系统兜底（`tcp_retries2` 默认 15 次重传），不是被我们的配置治好的，设计文档里必须写清，免得下次有人以为「加了超时就万无一失」。

### 为什么第 75 件救不了它

`should_auto_rerun` 的触发点是「**构建失败之后**看失败日志」。挂住的构建永远不会失败，也就永远不会走到那一步。两件事解决的是同一类抖动的两个面：

| 抖动形状 | 症状 | 第 75 件 | 本件 |
| --- | --- | --- | --- |
| 容器被删 | 连接被拒，0.02 秒一条 | 命中，自动重跑 | — |
| 容器冻结 / VM 卡住 | 查询挂住，无进展无失败 | 不触发（没有失败） | 超时抛错 → 变成上一种 |
| 容器起不来 | `ExceptionInInitializerError` | 命中（`Could not start container`） | — |

### 顺带查出的第二层：Docker VM 磁盘满了

本件第一次实验没跑起来，MySQL 启动直接报：

```
[ERROR] [MY-012888] [InnoDB] Cannot resize redo log file ./#innodb_redo/#ib_redo17_tmp to 3 MB (Failed to set size)
[ERROR] [MY-010020] [Server] Data Dictionary initialization failed.
```

`Cannot resize ... Failed to set size` 是**写不进去**，不是内存不够。查 VM：

```
$ docker run --rm --entrypoint sh mysql:8.4 -c "df -h /"
Filesystem      Size  Used Avail Use% Mounted on
overlay          59G   56G  128M 100% /
```

59G 用了 56G、只剩 128M。而本机磁盘有 451G 空闲——**满的是 Docker 的虚拟磁盘**（`Docker.raw` 60G），不是宿主。清掉构建缓存 16.5GB 之后回到 66%、剩 19G，容器立刻能起。

这一条不是本件要修的东西（它是环境状态，不是仓库缺陷），但它解释了一部分历史抖动：**容器起不来时，症状是 MySQL 自己的 `Data Dictionary initialization failed`，与「容器被删」（`Communications link failure`）和「内存不足」（`Killed`）都不是一回事**。以后见到 `Failed to set size`，先 `df -h /` 而不是加内存。

## 在哪跑

48 处 `new MySQLContainer(...)`——测试连库的 URL 全部从这里出发（`getJdbcUrl()` 在仓库里被引用 81 处，没有一处自己拼参数）。

## 落地了什么

48 处容器构造统一补两行：

```java
.withPassword("test")
.withUrlParam("connectTimeout", "5000")
.withUrlParam("socketTimeout", "60000");
```

`withUrlParam` 把参数拼进 `getJdbcUrl()`，于是**该类所有连接**（`DriverManagerDataSource`、`@SpringBootTest` 自动配置的 datasource、Testcontainers 自己的启动等待）都带上同一个读超时。

为什么不改 81 处 `getJdbcUrl()`：容器构造是一处定义、多处引用，改定义就是一处事实。

## 判据

新增 `scripts/check_test_timeouts.py`（`--root` / `--selftest`），三条：

| 判据 | 拦的是什么 |
| --- | --- |
| 每个 `new MySQLContainer` 的链上必须有 `connectTimeout` 与 `socketTimeout` 两个 `withUrlParam` | 新写的测试类漏配——这是最容易发生的一种，因为容器构造是复制来的模板 |
| 两个值必须是 `5000` / `60000` | 「我这条查询慢，写 300000」会把兜底废掉；口径要一致才谈得上「超过这个数就是环境不对」 |
| 不许用 `withUrl("jdbc:mysql://...")` 自己拼 URL 绕过 | 自己拼的 URL 里带不带超时无从检查，等于把判据一变成可绕过的 |

`--selftest` 六种：齐全 / 缺 socketTimeout / 缺 connectTimeout / 值被改大 / 自己拼 URL / 根本不是 MySQL 容器（Redis、Kafka 不要求）。

## 值为什么是 5000 / 60000

不是拍的，是拿真实用例分布对出来的：

- 仓库里 1000 条用例，**单条最慢 139.65 s**（`OutboxIntegrationTest.retryThenDeliver`）、103.20 s 与 78.28 s 各一条（`StockAdjustArchiveTest` 的批量删除）。但这三条的时间在**重试等待与分批轮询**上，单条 SQL 都是毫秒级——`socketTimeout` 约束的是「单次读」，不是「整个用例」。
- 60 秒对单条查询是极宽的余量：这个仓库里最重的 SQL 是「删 300 行」，实测毫秒级。
- 反过来，60 秒相对「无限」是决定性的差别：抖动最多让一个类多花 60 秒就失败，而不是让整条流水线停住。
- `connectTimeout` 5 秒是建连超时，本地容器端口，5 秒还没握上手一定是环境问题。

**误伤风险的实际验证**：改造后全量 1000 条跑完，0 条因 `Read timed out` 失败（见下面的验收）。

## 验收

三段：改造前的反向证据、单点探针、改造后的正常路径。

**① 改造前，冻结 82 秒（`/tmp/an76_pause2.log`）**：日志行数 64 → 64 不变、失败 0 条、`unpause` 后 5 秒继续（`deleted=300`）。

**② 单点探针（`socketTimeout=5000`，机制与 60 秒相同，只是更短）**：起一个 `mysql:8.4`，先 `SELECT 1` 确认通，`docker pause` 之后同一个连接再 `SELECT 1` → **10061 ms** 抛 `CommunicationsException / Communications link failure`，消息里带 `The last packet successfully received from the server was 10,180 milliseconds ago`。两次读超时（连接校验 + 查询）各 5 秒，与观察一致。

这一条顺带证明了另一件必要的事：**超时抛出的消息是 `Communications link failure`，正好是第 75 件 `failure_triage` 的判据之一**，所以两件能接上——连接层超时把「挂住」变成「失败」，自动重跑再把「失败」变成「一次重试」。

**③ 改造后，同一处 pause（`/tmp/an76_after.log`）**：`Tests run: 12, Errors: 4, Time elapsed: 347.9 s`，4 条 `Communications link failure`。347.9 秒不是因为超时没生效，而是因为那一刻卡在**写**阶段（见上面的两种挂法）——它把「完全冻结」这个最坏形状的代价量出来了：约 6 分钟，不是无限。

**④ 正常路径不受影响**：`StockAdjustArchiveTest` 12/12 绿；全量 `./scripts/verify.sh --no-k8s` 1000 条绿、0 条因 `Read timed out` 失败。

## 不做

- **不加 `forkedProcessTimeoutInSeconds`**。它能兜住写阶段阻塞（那 15 分钟），但那是进程级杀器：一个类挂住会杀掉整个 fork，同一 fork 里已经跑完的类结果一起丢（默认 `forkCount=1`）。而写阶段的代价已经有操作系统兜底（约 15 分钟），收益不足以换掉「失败时还能看到其他类结果」这件事。连接级超时能精确到「哪条用例、哪条 SQL」，信息量大得多。
- **不假装 `socketTimeout` 能治写阻塞**。「加了超时就万无一失」是最容易留下的误解，上表把两种挂法分开写就是为了防这个。
- **不改 `OutboxIntegrationTest` 那三条慢用例**。它们慢在重试与轮询，是业务语义需要的等待，不是缺陷。
- **不在测试里加重试**。「查询超时就重试」会把环境抖动藏起来，正好是仓库一直在治的那类静默失效。
- **不去修 Docker VM 磁盘**。那是本机环境状态（`docker builder prune` 已回收 16.5GB），仓库层面能做的是让症状可辨认，不是替用户管磁盘。
- **不给 Redis / Kafka 容器加同款**。它们的客户端超时语义不同（`timeout` / `request.timeout.ms`），要加得各自论证，不能顺手抄一个值。
