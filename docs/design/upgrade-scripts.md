# 代码期望的 schema：老库没有可执行的升级路径

## 一句话

服务里有一类「结构体检」组件，启动时查库并告诉值班「这条 `ALTER TABLE` 还没跑」：`StockSchemaCheck` 盯库存三张表的 3 条约束 + 3 条索引，`ReleaseSchemaCheck` 盯 `release_record` 的 1 条索引，`OrderKindAudit` 盯 `order_tbl` 的 1 条 CHECK。这些 DDL 都写进了基线建表脚本，新库开箱即用；但 `docs/sql/upgrade/` 里只有一份脚本（`2026-12-24-archive-index.sql`，覆盖库存的 3 条索引），**另外 5 条在老库上没有任何可执行的脚本**——只能靠服务启动时把 SQL 打进日志，值班从日志里抄。

## 后果是实的

1. **抄错不会被发现**。`ReleaseSchemaCheck` 专门比对了索引的列顺序（`(image_tag, kind)` 对横跳史有用，`(kind, image_tag)` 对 `?image=` 完全没用——最左前缀），说明「索引在但顺序反了」是真实踩过的坑。手抄一条 `ADD KEY` 时把列换个位置，体检会继续报 MISSING，而库里多了半条索引。
2. **老库与体检组件各说各话**。`StockSchemaCheck` 的类注释自己写了「加之前建好的库不会因为重跑脚本而获得它」——那就该有一份能重复执行的升级脚本，而不是让每个环境各抄一次。
3. **发布窗口没有可审计的动作**。「跑没跑过升级脚本」目前无法回答：`docs/sql/upgrade/` 目录的存在本身是「老库升级路径」的约定，约定只兑现了 3/8。
4. **方向相反的失效也存在**：有人往 `upgrade/` 里加一条代码根本不检查的 DDL，跑完没人验证，也没人知道它该不该在基线里——两个方向都没有门禁。

基线脚本这一侧是齐的（`docs/sql/stock.sql`、`docs/sql/order.sql`、`docs/sql/alert.sql` 都含各自的约束与索引），所以**新库永远不会暴露这个问题**：只有「建表早于这些 DDL 的库」才缺，而那正是生产库。

## 判据

`scripts/check_upgrade_sql.py` 四条：

1. **硬**：`src/main/java` 里出现的每一条 `ALTER TABLE <表> ADD CONSTRAINT|KEY|INDEX <名字>` 都必须是**基线**脚本里的对象。缺了说明新库建完就缺，体检组件会一直报。
2. **硬**：同一条也必须在 `docs/sql/upgrade/*.sql` 里出现（表名 + 对象名一致）。缺了说明老库没有可执行路径。列顺序与表达式按原文比对，`(image_tag, kind)` 与 `(kind, image_tag)` 不算同一条。
3. **硬**：反向——`upgrade/*.sql` 里的每一条 `ALTER TABLE ... ADD ...` 都必须是代码里检查过的对象，否则就是一条没人验证的野脚本。
4. **硬**：`upgrade/*.sql` 里每条 `ALTER TABLE` 都要有 `information_schema` 判存 + `PREPARE`/`EXECUTE` 的幂等外壳（MySQL 8 不支持 `ADD INDEX IF NOT EXISTS`，重跑必须不报错）。判据是「`SET @exists` 的条数 ≥ `ALTER TABLE` 的条数」。

Java 侧的字面量要先合并 `"..." + "..."` 拼接（`OrderKindAudit` 与 `chk_ledger_delta` 都是两段拼的），并剥掉注释——`ReleaseSchemaCheck` 的 javadoc 里就有一句 `{@code ALTER TABLE ... ADD KEY}`，按原文扫会把它当成一条期望。

## 修

- 新增 `docs/sql/upgrade/2027-01-01-schema-objects.sql`：补齐 5 条（`ck_order_kind`、`chk_stock_count`、`chk_ledger_kind`、`chk_ledger_delta`、`idx_release_image`），沿用 `2026-12-24-archive-index.sql` 的幂等写法（`information_schema` 判存 + `PREPARE`）。约束查 `TABLE_CONSTRAINTS`，索引查 `STATISTICS`。
- 新增 `scripts/check_upgrade_sql.py`：上面四条判据 + `--selftest`；接进 `scripts/verify.sh` 与 `.github/workflows/maven.yml`。
- 文档：`README.md` 门禁段、`TESTING.md` 逐件说明与基线读数、`docs/design/README.md` 索引。

## 反向验证

| 动作 | 期望 |
| --- | --- |
| 从新脚本里删掉 `chk_ledger_delta` 那段 | 报 1 条「老库没有可执行脚本」，点名 `stock_ledger.chk_ledger_delta` |
| 把新脚本里的 `(image_tag, kind)` 改成 `(kind, image_tag)` | 报 1 条，且提示列顺序与代码期望不同 |
| 把 `ReleaseSchemaCheck.ALTER_STATEMENT` 里的索引名改成 `idx_release_image2` | 基线、升级两侧同时报（新库缺 + 老库缺），证明两侧判据都活着 |
| 往 `upgrade/` 里加一条 `ALTER TABLE ghost_tbl ADD KEY idx_ghost (x)` | 报「野脚本：代码里没有检查这个对象」 |
| 删掉某段的 `SET @exists` 判存 | 报「没有幂等外壳」 |
| 实跑新脚本两次 | 两次都退出 0，第二次一条 DDL 都不执行（判存命中），后置校验 8 个对象齐全 |

## 明确不做

- **不让服务在启动期执行 DDL**：锁表、多实例撞车，`StockSchemaCheck` 与 `ReleaseSchemaCheck` 的类注释都写死了这个立场。体检只查、只报。
- **不解析 SQL 语义**：只比「表名 + 对象名 + 列/表达式原文」，不做等价改写判断（`CHECK (count >= 0)` 与 `CHECK (0 <= count)` 会报，改成人能看懂的那一种即可）。
- **不判基线脚本里的对象有没有被体检组件检查**：有些 DDL（如 `idx_received_at`）是性能索引，不需要体检；只从代码往两侧对账，不从基线往代码要。
- **不做版本顺序/校验和**：本仓没有迁移框架，`upgrade/` 是「按需手工执行」的脚本集合，不引入 Flyway/Liquibase。

## 本件结论

体检组件证明了「这条 DDL 老库可能没有」，升级脚本回答「那怎么补上」。两边各写一半，就变成「知道缺、但没有统一动作」——值班抄日志。把 8 条 DDL 收成一份可重复执行的脚本，再用门禁盯住两个方向，这条链才算闭合。
