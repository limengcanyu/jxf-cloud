# 订单的腿不许写歪（`order_tbl.kind` 加 CHECK）

## 1. 目标

把 `order_tbl.kind` 的取值收口到数据库：只允许 `STOCK`、`POINT` 和 `NULL`（历史单）。现在这条规则只活在 Java 常量里。

为什么值得做：`kind` 决定了「这张单要不要判、怎么判」。写歪一个值不会报错，只会让检查**悄悄跳过**——

- 对账只认 `STOCK`（`OrderReconciler`），写歪的单不判，只进 `unclassified` 的一个计数里；
- 单笔体检认 `STOCK`/`POINT`，其他一律 `UNKNOWN_KIND`（`OrderDeductChecker`）；
- 于是「这张单货没扣」这种事，在两边都变成「判不了」，而没人会去看那个计数。

## 2. 现场

`docs/sql/order.sql`：

```sql
kind VARCHAR(16) NULL COMMENT 'STOCK 扣库存 / POINT 走积分；NULL 是加列前的历史单'
```

没有任何约束。写入点只有 `OrderServiceImpl` 两处 `setKind(KIND_STOCK)` / `setKind(KIND_POINT)`；但**能绕开它的路径很多**：手工 SQL 修数据、将来别的生产者直接写表、测试里手拼 `INSERT`。这些路径写进 `stock`（小写）、`STOCKY`、`股票` 都照样成功。

## 3. 口径

**建表 DDL 里加一条 CHECK，给新库**：

```sql
kind VARCHAR(16) NULL COMMENT 'STOCK 扣库存 / POINT 走积分；NULL 是加列前的历史单',
-- BINARY 让比较大小写敏感：列是 utf8mb4_0900_ai_ci，不加的话 'stock' 也会被放行
CONSTRAINT ck_order_kind CHECK (BINARY kind IN ('STOCK', 'POINT'))
```

**已经建好的库执行一次**（先找脏值，再加约束）：

```sql
-- 1) 先把脏值找出来：非空且不是那两个值
SELECT kind, COUNT(*) AS rows FROM order_tbl
WHERE kind IS NOT NULL AND kind NOT IN ('STOCK', 'POINT')
GROUP BY kind;

-- 2) 加约束；报 1826（Duplicate check constraint name）说明已经加过了
ALTER TABLE order_tbl ADD CONSTRAINT ck_order_kind
    CHECK (BINARY kind IN ('STOCK', 'POINT'));
```

**`BINARY` 不能省**：列用的是 MySQL 8 默认排序规则 `utf8mb4_0900_ai_ci`，`IN` 比较大小写不敏感，`'stock'` 会被当成合法值放行——而 Java 那边 `"STOCK".equals("stock")` 是 `false`，脏值照样能进来，两边对同一个值的判断不一致，这正是本件要防的缝。`BINARY` 只依赖 SQL 标准操作符；换成 `kind COLLATE utf8mb4_0900_as_cs IN (...)` 也管用，但把排序规则名钉进约束里，换库或换默认排序规则就得跟着改。

三条规则：

1. **`NULL` 必须继续放行**。MySQL 的 CHECK 在表达式结果为 `UNKNOWN`（也就是 `NULL`）时**不拦**，`NULL IN ('STOCK','POINT')` 结果是 `UNKNOWN`，所以历史单不受影响——这条不是巧合，是要求，加约束前先确认语义。
2. **不回填历史单**。`kind IS NULL` 是有意义的状态（加列之前不知道走哪条腿），把它猜成 `STOCK` 会让对账开始判一批本来就判不了的单。`NULL` 的语义不动。
3. **不加 `NOT NULL`、不给默认值**。默认值会让「新写入忘了写 kind」变成一条看起来合法的 `STOCK` 单，比报错更坏。

## 4. 为什么不改成 ENUM，为什么不在 Java 里加个枚举就够了

- **ENUM**：取值变更要 `ALTER TABLE` 重建（大表锁），排序与隐式转换还有一串坑；而这一列只有两个值、未来可能加第三个业务腿，改 CHECK 只是换一条约束。列类型不动，也不碰存量数据。
- **Java 枚举**：只能管住 `OrderServiceImpl` 这条路径。本件的价值恰恰在「绕开 service 的写入」——手工修数据、别的生产者、脚本。约束必须落在库里。

## 5. 边界

- 只管 `kind` 一个列：不加 `commodity_code`、`count` 的约束（那属于下单参数校验，已经在 service 里做了）；
- 不写迁移框架：仓库现在没有版本化迁移，一条 `ALTER` 写在本文第 3 节，够用；
- 不做脏值自动清理：第 3 节第 1 步那条 `SELECT` 就是给人看的，怎么改由人定（可能要把单挪到正确腿上，而不是简单删）；
- 不加指标、不加告警：撞约束是写入方 bug，会在下单/修数据那一刻就暴露，不需要监控去发现。

## 6. 谁读谁写

- 写：`OrderServiceImpl`（唯一正常写入点，两个常量）；
- 读：`OrderReconciler`（只认 `STOCK`）、`OrderDeductChecker`（`STOCK`/`POINT`，其余 `UNKNOWN_KIND`）；
- 约束保护的是「不在这两个类里」的写入。

## 7. 看得见吗

撞约束时 MySQL 报 `ERROR 3819 (HY000): Check constraint 'ck_order_kind' is violated.`——**约束名出现在错误里**，所以起名要有意义（`ck_order_kind`，不是 `order_tbl_chk_1`）。绕过 service 的写入方拿到的就是这个错误，直接能定位到是哪个约束、哪一列。

正常下单链路看不到任何变化：两个常量本来就合法。

## 8. 测试与验收

`OrderKindConstraintTest`：真 MySQL，4 条：

1. `STOCK`、`POINT`、`NULL` 三个值都能插进去（历史单不能被误伤）；
2. `stock`（小写）被拒：`SQLException`，错误码 3819；
3. `STOCKY`（长度 6，不会被截断成 `STOCK`）被拒；
4. **`UPDATE` 也拦**：先插一条 `STOCK`，再 `UPDATE ... SET kind = 'stock'`，同样 3819——只测 `INSERT` 会漏掉改数据的路径。

反向变异：把 `docs/sql/order.sql` 里那两行（注释 + 约束）删掉 → 第 2、3、4 条必须红。

验收：`./scripts/verify.sh -m athena-order-service` 通过（order 101 → 105）；其余模块不受影响（`docs/sql/order.sql` 只被订单侧初始化用）。

## 9. 不做的事

- 不改列类型（不换 ENUM）、不加 `NOT NULL`、不加默认值、不回填历史单；
- 不写迁移框架、不做脏值自动清理、不加指标与告警；
- 不顺手给 `order_request` 或 `stock_*` 加同类约束（那是各自的件，一次只做一件）。

## 10. 开发记录

### 10.1 落地

- `docs/sql/order.sql`：`order_tbl` 建表里加 `CONSTRAINT ck_order_kind CHECK (BINARY kind IN ('STOCK', 'POINT'))`。
- `OrderKindConstraintTest`：4 条，真 MySQL、纯 JDBC，不起 Spring 上下文（21 s 里大约 18 s 是容器启动）。

### 10.2 与设计的偏差

1. **必须加 `BINARY`（设计第一版漏了）**。第一版按原设计写 `CHECK (kind IN ('STOCK','POINT'))`，跑起来 `rejectsLowercase` 直接红：「Expected SQLException to be thrown, but nothing was thrown」。原因是列排序规则 `utf8mb4_0900_ai_ci` 大小写不敏感，`'stock'` 在 SQL 眼里就是 `'STOCK'`；而 Java 里 `"STOCK".equals("stock")` 是 `false`——两边对同一个值的判断不一致，脏值照样能进来。改成 `BINARY kind` 后三条脏值用例全绿。顺手实测了 `kind COLLATE utf8mb4_0900_as_cs IN (...)`：同样拦得住，但约束里钉了排序规则名，换库还得改，选了 `BINARY`。同一轮实测确认 `'POINT '`（尾空格）在 `BINARY` 下也被拒——本来也算脏值。
2. **测试辅助方法分两套**：`execute()` 把 `SQLException` 包成 `IllegalStateException`（准备与清表用），`executeThrowing()` 原样抛（`assertThrows` 用）。只有一套的话，要么断言不到异常类型，要么每个用例都得 `throws`。
3. **测试放在 `service` 包而非 `reconcile`**：它验的是库上的约束，不属于对账，也不起 Spring 上下文。

### 10.3 变异验证

把 `docs/sql/order.sql` 里那两行删掉再跑：`Tests run: 4, Failures: 3`——`rejectsLowercase`、`rejectsLongerValue`、`rejectsUpdate` 三条红（19.01 s，BUILD FAILURE），`acceptsLegalKinds` 仍绿。改完从 `/tmp/an38_order.sql.good` 还原。

### 10.4 验收数字

- `mvn -o -pl :athena-order-service test`：**105 条全绿**（101 → 105）。
- 既有用例没被误伤：`OrderReconcilerTest` 里 24 条 `insertOrder(..., "STOCK")`、1 条 `"POINT"`，`OrderDeductCheckHttpTest` 里那条 `NULL` 单都照常通过——`NULL` 放行靠的是 SQL 语义，不是运气。
- 新增类单独跑 21.14 s。

### 10.5 踩坑

- **等容器就绪别看 `mysqladmin ping`**：初始化阶段的临时实例也会「通」，要等 `mysql -e "select 1"` 成功（本次实测里 `-h127.0.0.1` 在 ready 之前一律 `Can't connect`，ready 之后才通）。
- **`BINARY` 的副作用是尾空格也敏感**：`'POINT '` 会被拒。这是想要的（Java 那边同样不认），但以后有人往列里写带空格的值，错误会是 3819 而不是「莫名其妙匹配不上」。
- **别写 `io.open(p,'w').write(io.open(p).read())`**：`'w'` 一打开就把文件截断了，读回来的只有空串——这份设计稿第一版就是这么被清成 1 字节的，`git add` 还把空文件提交了一次，后面单独补一个提交把正文写回来。
