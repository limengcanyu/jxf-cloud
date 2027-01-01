# 抑制规则兜多大：注释说一条，matcher 说全部

## 一句话

`alertmanager.yml` 里那条抑制，注释写的是「同一服务的**单条下游失败**」，matcher 写的是
「**全部** warning/critical」。两边各自都合法，`amtool check-config` 也过——抑制规则的 matcher
只要能编译，就没人再看它兜多大。

```yaml
# 服务整体 5xx 已经报了，就别再报同一服务的单条下游失败：同源，看一条就够
- source_matchers: ['alertname="AthenaHttpServerErrorRateHigh"']
  target_matchers: ['severity=~"warning|critical"']
  equal: [application]
```

## 后果是实的

`AthenaHttpServerErrorRateHigh` 是**任意服务**的 5xx 比例告警（`sum by (application)`）。它一响，
该服务名下**所有** warning 告警全部被静默，包括：

| 被一起吞掉的告警 | 它本来要说什么 |
| --- | --- |
| `AthenaStockReconcileFailed` | 库存账不平 |
| `AthenaPointExpireStalled` | 积分过期任务停摆 |
| `AthenaReleaseSmokeFailed` | 发布冒烟没过 |
| `AthenaOrderFulfillmentMismatch` | 订单履约与库存对不上 |

而服务 5xx 的那十分钟，恰恰是账最可能不平、任务最可能停摆、发布最可能没过的时候。值班看到的
是「只有一个 5xx 告警」，实际四五个问题同时发生。

换成 `alertname` 维度兜住也不自动安全：`alertname=~".*"` 与「不写 alertname」等价，
`alertname=~".+"` 同样兜住全部。所以要判的不是「有没有写 alertname」，而是「写了之后选中了几条」。

## 判据

1. **硬**：每条 `inhibit_rules` 都有非空的 `source_matchers` 与 `target_matchers`。
2. **硬**：`target_matchers` 里必须有一个 `alertname` 维度的正向 matcher（`=` / `=~`）。
3. **硬**：`target_matchers` 的 `alertname` 条件选中的告警数必须**小于**告警总数（选中全部就是
   `=~".*"` 换了个写法），且必须大于 0（名字写错 = 抑制永远不触发）。
4. **硬**：`source_matchers` 里的 `alertname` 必须选中至少一条真实告警。

读数：

```
[inhibit-scope] 抑制规则 1 条、target 选中 4 条、source 命中 1 条
[inhibit-scope] OK
```

改之前这条读数是 `target 选中 0 条` + 一条 FAILED：`target_matchers 没有 alertname 维度……
本仓这条当前会吞掉全部 45 条规则`。

## 修：把抑制范围收窄到网关那一层

```yaml
- source_matchers: ['alertname="AthenaHttpServerErrorRateHigh"']
  target_matchers: ['alertname=~"AthenaGateway.+"']
  equal: [application]
```

只让 gateway 的四条（`DownstreamUnavailable` / `DownstreamTimeout` / `RouteTimeouts` /
`RouteUnknownFailure`）在网关自己 5xx 高时让位，其余 41 条照常发。

顺带修一处：`AthenaGatewayRouteTimeouts` 原来写 `sum by (route)`，聚合把 `application` 丢了，
于是 `equal: [application]` 对它永远匹配不上（抑制漏掉它）。改成 `sum by (application, route)`。

这一条由 promtool 用例钉住（`gateway-route-timeout.test.yml`），因为它验的正是「label 还在不在」：

```
# 把规则改回 sum by (route) 后真跑
FAILED:
  alertname: AthenaGatewayRouteTimeouts, time: 25m,
    exp:[ Labels:{... application="gateway", route="stock", severity="warning"} ]
    got:[ Labels:{... route="stock", severity="warning"} ]
```

## 反向验证

| 改什么 | 报什么 |
| --- | --- |
| 还原成 `severity=~"warning|critical"` | 1 条：没有 alertname 维度，会吞掉全部 45 条 |
| `alertname=~".*"` | 1 条：用 alertname 兜住全部，与不写等价 |
| `alertname=~"AthenaGatewayDownstream.?"` | 1 条：一条规则都匹配不到 |
| source 名字少写几个字母 | 1 条：source 匹配不到 |
| 删掉 `target_matchers` | 1 条：没有 target_matchers |
| `sum by (route)`（promtool 侧） | 用例红：`got` 里没有 `application` |

自测 7 种全过。

## 明确不做

- **不判 `equal` 的 label 是否真被两侧携带**：那要做 PromQL 的 label 推导（`sum(` 与
  `sum by (x)` 保留的 label 不同、recording rule 还要递归），收益不抵脆弱度。本仓用
  `gateway-route-timeout.test.yml` 一条用例钉住最关键的这处。
- **不判抑制的「同源」语义**：`AthenaGatewayDownstreamUnavailable` 到底算不算 gateway 自身故障，
  是人的判断。门禁只保证抑制范围是**显式列举**的。
- **不查 `for` / `group_wait` 这类时序**：第 96 件与 `[alert-for-duration]` 管。

## 本件结论

真实仓库**改之前报 1 条**（真问题，不是补门禁）：`severity=~"warning|critical"` 把 45 条全兜住。
修完报 0 条，`target` 精确选中 gateway 四条；`amtool check-config` 与 promtool 全量用例仍绿。
