# 回填 SQL 只在集群里跑一次

## 一段 SQL，一份 DDL，中间没有任何东西

`deploy/kubernetes/45-point-backfill.yaml` 的 ConfigMap 里存着回填脚本：

```sql
INSERT INTO point_lot(point_code, message_id, count, remaining, expire_at, created_at)
SELECT p.point_code, CONCAT('point-backfill:', p.point_code), p.count, p.count, NULL, NOW(3)
FROM point_tbl p
WHERE p.count > 0
  AND NOT EXISTS (SELECT 1 FROM point_lot l WHERE l.point_code = p.point_code);
```

列名对不对、`NOT NULL` 的列有没有漏，全看 `docs/sql/point.sql` 里 `point_lot` 怎么建的。这两处
各自都对，但它们之间**没有任何检查**：

- `[k8s]` 只做清单结构校验 + 客户端 dry-run，看不懂 SQL 语义；
- MySQL 要到真正执行时才报 `Unknown column` / `Field 'x' doesn't have a default value`；
- 这个 Job 是上线时手动跑一次的（`backoffLimit: 0`，失败就停、`ttlSecondsAfterFinished: 3600`），
  跑的时候 CI 早就绿了。

`point_lot` 是会演进的那张表（第 23 件引入批次模型，之后加过索引、改过语义注释）。今天没人加
`NOT NULL` 列，不代表明天不会——「给批次加个批次号」是最自然的一次改动。

## 实测：加一列，回填当场炸

给 `point_lot` 加 `lot_no VARCHAR(32) NOT NULL`，起一个 `mysql:8.4` 容器按新 DDL 建库、造一条余额，
再跑清单里的那段 SQL：

```
--- 执行回填（DDL 已加 lot_no 列） ---
ERROR 1364 (HY000) at line 2: Field 'lot_no' doesn't have a default value
退出码=1
```

去掉那一列、重建库、同一段 SQL 再跑：

```
--- 对照：恢复后的 DDL 再跑同一段回填 ---
退出码=0
point_code  count  remaining  expire_at
u1          100    100        NULL
```

也就是说门禁报的那一条，正是 MySQL 真会拒绝的那一条。

## 门禁判据

1. **硬**：`INSERT INTO <表>(…)` 的目标表必须在 `docs/sql/*.sql` 里有 `CREATE TABLE`。
2. **硬**：`INSERT` 列清单里的每个列必须在该表里存在（写错 = 运行时 `Unknown column`）。
3. **硬**：该表里「`NOT NULL`、没有 `DEFAULT`、不是 `AUTO_INCREMENT`」的列，必须全部出现在
   `INSERT` 列清单里（漏一个 = `Field 'x' doesn't have a default value`）。
4. **硬**：`<别名>.<列>` 形式引用的列（`FROM point_tbl p` 之后的 `p.count`）必须存在于该别名
   指向的表里。

列清单里一旦有拼错的列名，就不再连带报「漏了必填列」——那只会把同一条错误说两遍。

读数：

```
[backfill-sql] SQL 块 2 个、建表 18 张、INSERT 1 条、列引用 10 处；报出 0 条
```

## 反向验证

| 改什么 | 报什么 |
| --- | --- |
| 给 `point_lot` 加 `lot_no VARCHAR(32) NOT NULL` | 1 条：INSERT 漏了 `point_lot` 的必填列 `lot_no` |
| `INSERT` 里 `remaining` 写成 `remain` | 1 条：列 `remain` 在 `point_lot` 里不存在 |
| `INSERT` 去掉 `total` 这类必填列 | 1 条：漏必填列 |
| `SELECT p.count` 写成 `p.balanc` | 1 条：`point_tbl` 里没有这一列 |
| `INSERT INTO point_lots(…)` | 1 条：没有这张表 |
| 可空列（`expire_at`）与带默认值的列不写 | 0 条 |
| 注释里写 `-- INSERT INTO …` | 0 条（注释先剥掉） |

自测 8 种全过。

## 明确不做

- **不校验类型匹配与 SQL 函数**（`CONCAT`、`NOW(3)` 这些静态判不准）。
- **不校验 `WHERE` 语义**（「只补没有批次的账户」这类逻辑对不对只有真跑才知道）。
- **不连库**：这是静态检查；真实执行靠 `docs/runbook.md` 里的手工步骤。
- **不管 `docs/Kubernetes/` 下的历史导出清单**：只作参考的旧文件，第 63 件已归入 vendored。

## 本件结论

真实仓库 **0 条报红**——现在这段 SQL 与 DDL 是一致的（`point_lot` 的必填列是 `point_code`、
`message_id`、`count`、`remaining`、`created_at`，INSERT 全覆盖）。这一件不是修 bug，是把
「加一列就静默炸」这条路堵上；两个方向的反向验证各精确报 1 条，且真库实测复现了同一条错误。
