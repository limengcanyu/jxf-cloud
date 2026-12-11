# 积分批次查询（point-service）

## 1. 目标与边界

积分有了批次模型与有效期之后，账面上「余额 120」看不出多少要过期、什么时候过期。对客服与运营来说，用户问「我的积分什么时候过期」目前只能翻库。

这个接口回答三件事：**还剩哪些批次、每一批什么时候过期、有多少已经过期但还没清掉**。

边界：

- 只读。不改余额、不改批次剩余，也不触发过期清理。
- 不返回已消耗完的批次（`remaining = 0`）：它们只有审计价值，审计走流水。
- 不做任意时间点回溯（「上周五他还有多少积分」）：那需要流水重放或快照表，是另一个东西。
- 不做分页游标：单个账户的批次数量由入账次数决定，`limit` 截断 + 汇总字段足够。

## 2. 接口

```
GET /point/lot?pointCode=U1&limit=50&includeExpired=false
```

| 参数 | 必填 | 默认 | 约束 | 说明 |
| --- | --- | --- | --- | --- |
| `pointCode` | 是 | — | 1~64 | 积分账户 |
| `limit` | 否 | 50 | 1~200 | 明细条数，越界直接 400，不静默截断 |
| `includeExpired` | 否 | false | — | 是否带上「已过期但仍有剩余」的批次 |

响应 `data` 为 `PointLotSummary`：

| 字段 | 类型 | 说明 |
| --- | --- | --- |
| `pointCode` | String | 账户 |
| `balance` | int | 余额，读 `point_tbl` |
| `lotTotal` | int | 该账户所有批次剩余合计（含已过期未清的） |
| `availableTotal` | int | 未过期批次的剩余合计 |
| `availableLots` | int | 未过期且有剩余的批次数（不受 `limit` 影响） |
| `expiredRemaining` | int | 已过期但仍有剩余的合计 |
| `nextExpireAt` | String | 最近一次到期时间，无则 null |
| `lots` | List | 批次明细，见下 |

`lots` 每项 `PointLotView`：`messageId`（来源消息，即建批的幂等键）、`count`（原始入账量）、`remaining`（剩余）、`expireAt`（永久批次为 null）、`createdAt`、`expired`。时间统一格式化成 `yyyy-MM-dd HH:mm:ss.SSS`（Asia/Shanghai），与其他查询接口一致，避免客户端各自理解 `LocalDateTime`。

## 3. 三个口径

**① 默认只返回可用批次。** `remaining > 0` 且（`expire_at IS NULL` 或 `expire_at > now`）。已过期的批次在正常情况下已经被 `PointExpirer` 清零，默认视图里还出现说明清理没跑——这种异常现场单独用 `includeExpired=true` 看，不污染常规查询。

**② 排序和扣减顺序一致。** `ORDER BY expire_at IS NULL, expire_at, id`，与 `consumeFifo` 完全同一句：返回的第一条就是下一笔扣减会先消耗的批次。两边排序一旦不同，运营按返回顺序解释「先用哪批」就会得出错误结论。

**③ 余额与批次合计放在同一个响应里。** 对账的第三条检查就是「`point_tbl.count` 是否等于批次剩余合计」，两个数字放进同一次响应，等于把这条检查搬到了接口上：`balance != lotTotal` 时调用方一眼能看出来，不用等第二天对账任务。`balance` 读余额表而不对批次求和，就是为了让这个比较有意义。

## 4. 校验

与 `/point/flow` 完全一致，都在 service 层做（controller 只转发），缺参也返回统一结构的 `Result`：

- `pointCode` 为空/空白 → 400；超过 64 字符 → 400；
- `limit` 小于 1 或大于 200 → 400。

## 5. 已知取舍

- `expiredRemaining > 0` 本身不是错误状态，只说明过期任务没在跑或刚跑完还没清理；查询接口只暴露数字，不做判断，也不自动触发清理（读接口有副作用是更坏的设计）。
- `nextExpireAt` 只取最早的一个，不返回「30 天内到期的积分合计」这类派生指标：业务口径（多少天算临期）各产品不同，放在调用方算更灵活。
- 存量账户如果没跑过回填脚本，`lotTotal` 会小于 `balance`，接口如实反映，由对账那条记录解释原因，不在这里兜底造批次。

## 6. 验收

```bash
./scripts/verify.sh -m athena-point-service

# 手工看
curl -s 'localhost:8021/point/lot?pointCode=U1&limit=10' | jq
```

用例覆盖：参数校验三处（空、超长、limit 越界）、默认 limit、排序与扣减顺序一致、过期批次默认隐藏 / `includeExpired=true` 才出现、`balance` 与 `lotTotal` 同时返回、永久批次 `expireAt` 为 null。