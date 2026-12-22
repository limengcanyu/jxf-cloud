# 冲突明细按幂等键精确查：排障时手里只有那把钥匙

> 状态：设计（未开发）。业务侧第八件，`athena-point-service`。
> 上一件补了归档，这一件补查询口唯一剩下的硬缺口：按 `biz_key` 精确查。

## 1. 问题

查询口现在只能按 `kind` 倒序翻页（`GET /point/idempotency-conflict?kind=&limit=&beforeId=`）。
但真实排障现场，手上拿到的是**一把钥匙**而不是一个类别：

- 用户投诉「我这单扣了两次」→ 日志里是 `deductNo=D-2024…`；
- 对账发现金额不对 → 审计里是 `adjustNo=A-…`；
- 消费链路的 `WARN` 里是 `messageId=…`。

要知道「这把钥匙被复用过几次、每次换成了什么」，现在只能按 `kind` 翻页去捞，
而明细表可能已经有几万行、归档还在按窗口删——翻页捞既不快也不可靠。

## 2. 口径

| 项 | 取值 | 理由 |
| --- | --- | --- |
| 参数 | `bizKey`，可选 | 与 `kind`、`limit`、`beforeId` 同级 |
| 匹配方式 | 精确 `=` | 走 `idx_biz_key`；`LIKE '%D-1%'` 用不上索引，还会把 `D-1` 和 `D-10` 混在一起 |
| 空白 | trim 后为空等于没传 | 与 `kind` 的 `hasText` 处理一致，前端清空筛选框不该 400 |
| 长度 | 上限 128 | 就是列宽 `VARCHAR(128)`；超了 400，不静默截断——截断后查到的是另一把钥匙的数据 |
| 回显 | 不回显 | `kind` 回显是因为它要归一化大小写；`bizKey` 原样匹配，调用方自己知道传了什么，加字段等于改契约 |
| 组合 | 与 `kind`、`beforeId` 可任意组合 | SQL 里按条件拼接，优化器自己选 `idx_biz_key` 或 `idx_kind_created` |
| 分页 | 不变 | 仍是倒序 + `beforeId` 键集翻页，`hasMore` 语义一致 |

## 3. 为什么不加时间范围

「查最近 24 小时的这把钥匙」听起来顺手，但代价不小：

- 排序是 `ORDER BY id DESC`，时间区间是另一维；两者混用要么让优化器放弃索引回表排序，
  要么得引入「时间 + id」复合游标，把现在这套简单契约弄复杂；
- 真正的需求（「这把钥匙到底出过几次」）用 `beforeId` 一路翻到底就能回答，量级是「一把钥匙的冲突次数」，
  天然很小；
- 归档已经把「翻不到太老的数据」这件事变成了明确的保留窗口，再加时间过滤是重复表达。

所以第八件只加一个参数，不加时间维度。真需要时段分析，Prometheus 那边按 `kind` 聚合更合适。

## 4. 改动面

- `PointIdempotencyConflictRepository#recent` 多一个 `bizKey` 参数，命中时拼 `AND biz_key = ?`；
- `PointIdempotencyConflictService#conflicts` 多一个 `bizKey` 参数，负责 trim、空白忽略、长度校验；
- `PointIdempotencyConflictController` 多一个 `@RequestParam(value = "bizKey", required = false)`；
- 返回体 `PointIdempotencyConflictSummary` **不变**（`kind`/`conflicts`/`hasMore`）。

## 5. 不做

- 不做模糊匹配 / 前缀匹配：索引与「不同键被混在一起」两个问题都躲不掉；
- 不做按 `expected_code`/`actual_code`（账户）查：排查入口是钥匙，账户维度用 `point_flow` 更直接；
- 不做聚合计数端点：仍是 Prometheus 的活，上一件已定过口径；
- 不改排序与分页语义。

## 6. 验证计划

`PointIdempotencyConflictQueryTest` 加 4 条：

1. `bizKey` 精确命中：同一把钥匙的两条冲突都返回，别的钥匙不混进来；
2. 与 `kind` 组合：钥匙对但 `kind` 不匹配时返回空（两个条件都得满足，不是「或」）；
3. `bizKey` 传空白：当作没传，退回全量倒序；
4. `bizKey` 超过 128 字符：400。

另在 HTTP 层复用 `PointAdjustHttpTest` 已有的端到端链路，加一条「409 之后按 `bizKey` 能直接查到那一行」。
## 7. 已开发并测过

- 代码：`PointIdempotencyConflictRepository#recent` 多一个 `bizKey`（命中才拼 `AND biz_key = ?`）、
  `PointIdempotencyConflictService#conflicts` 多一个 `bizKey`（trim、空白忽略、128 字符上限）、
  `PointIdempotencyConflictController` 多一个 `@RequestParam bizKey`；返回体与分页语义没动。
- 测试 +5：`PointIdempotencyConflictQueryTest` 6 → 10（精确命中、与 `kind` 组合、空白忽略、超长 400），
  `PointAdjustHttpTest` 8 → 9（HTTP 上按 `bizKey` 一步定位，并另造一条别的钥匙证明过滤生效）。
- 变异两条都被抓住：① 去掉 `AND biz_key = ?` → 精确命中期期望 2 实得 3；
  ② 超长改成静默截断 → 越界用例红。
