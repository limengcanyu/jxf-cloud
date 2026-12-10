# 积分流水查询接口（point-service）

## 1. 目标

[积分入账](point-credit-consumer.md) 已经在写 `point_flow`，但没有任何读的路径——账写进去了，人和对账程序都看不到。这一件补一个只读接口：

```
GET /point/flow?pointCode=U000001&limit=20
```

返回该账户的余额与最近若干条流水。范围刻意压到最小：**只读、只查单个账户、只取最近 N 条**。

## 2. 为什么不是「先做列表页 + 分页 + 搜索」

流水表是审计凭证，真正的查询需求有两类，差别很大：

- **用户看自己的积分明细**：单账户、按时间倒序、翻几页 → 这一件覆盖；
- **运营对账**：按时间段扫全表、按金额/订单筛 → 需要 `(created_at)` 维度索引和导出能力，是另一件事。

先做第一类，接口只依赖已有的 `idx_point_code_created (point_code, created_at)`，不需要新增索引。

## 3. 接口契约

```json
{
  "code": "0",
  "message": "ok",
  "data": {
    "pointCode": "U000001",
    "balance": 10,
    "flows": [
      {"messageId": "order-created:42", "count": 10, "orderId": 42, "createdAt": "2026-12-10 09:00:00.123"}
    ]
  }
}
```

| 参数 | 必填 | 默认 | 约束 |
| --- | --- | --- | --- |
| `pointCode` | 是 | - | 非空，最长 64（与表字段一致） |
| `limit` | 否 | 20 | 1~100 |

两个刻意的选择：

1. **`limit` 越界直接 400，不静默截断**。截断会让调用方以为拿到了全部流水，对账场景下这是比报错更坏的结果。
2. **一次返回余额和流水**。两者必须来自同一次请求：分成两个接口，调用方拼出来的「余额 + 明细」可能对不上（比如中间正好入账一笔），对账时最难解释的就是这种不一致。

`balance` 直接读 `point_tbl`，不复用流水求和——流水是永久表，求和会随数据量线性变慢；余额是 upsert 维护的当前值，两者不一致时（理论上不该发生）以余额为准，差异靠对账任务查。

## 4. 实现要点

- 查询：`SELECT message_id, count, order_id, created_at FROM point_flow WHERE point_code = ? ORDER BY created_at DESC, id DESC LIMIT ?`
  - 带上 `id DESC` 兜住 `created_at` 相同（同一毫秒两笔）时的排序不确定；
  - 只 `LIMIT`，不做 offset 翻页：深翻页在流水表上会越翻越慢，真需要时加 `beforeId` 键集分页，而不是 `offset`。
- 校验放在 service 层而不是 controller：这样不起 web 容器也能测到 400 的行为。
- 校验失败抛 `ApiException(400)`，走已有的 `ResponseControllerAdvice`，返回体仍是 `Result`。

## 5. 测试与验收

| 测试类 | 覆盖点 |
| --- | --- |
| `PointFlowQueryTest` | 单元：`pointCode` 空/空白 → 400；`limit` 为 0、101、负数 → 400；不传 → 20；边界 1 与 100 放行 |
| `PointFlowQueryIntegrationTest` | 真实 MySQL + 真实 HTTP：入账三笔 → 接口按时间倒序返回三条、余额正确；`limit=2` 只返回两条且是最新两条；缺 `pointCode` 返回 400 且响应体是 `Result` |

验收标准：

1. 返回顺序稳定（同毫秒也稳定），条数受 `limit` 约束。
2. 非法参数返回 400 而不是 500 或空列表。
3. 全量 `mvn -B -Pexamples,extensions clean install` 通过。

## 6. 不做的事

- 不做运营对账接口（按时间段全表扫描、导出）：需要新的索引与权限模型，单独做。
- 不做 `offset` 深翻页：需要翻页时用键集分页（`beforeId`）。
- 不改入账逻辑：这一件只读，`creditOnce` 一行不动。
