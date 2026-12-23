# 群里只推该吵的：按严重度过滤出站通知

> 状态：已开发并测过（第 7 节）。`athena-alert-service` 第十五件，接在[重投与死信的告警](alert-notify-alerting.md)之后。

## 1. 问题

现在只要 `webhook.enabled=true`，**每一条**告警都会推到群里：critical、warning、info 一视同仁。
规则里 warning 占多数（归档失败、巡检变慢、表在长），一天下来群里几十条，
真正的「订单 5xx」被夹在中间——这就是报警疲劳的起点。

但也不能简单关掉 warning 通知：warning 往往是最早的征兆，值班需要它出现在**某个地方**。
两件事要分开：

- **落库**：所有告警都进 `alert_event`，`GET /alert/pending` 永远看得到全量，不筛；
- **推群**：按配置的最小严重度决定推不推，默认不过滤（行为不变）。

## 2. 配置

```yaml
athena:
  alert:
    notify:
      webhook:
        min-severity: none      # none（默认，全推）/ warning / critical
```

- `none`：不过滤，与现在完全一致——默认值，升级不改变行为；
- `warning`：`warning` 与 `critical` 推，`info` 不推；
- `critical`：只有 `critical` 推。

值写错（不是这三个之一）**启动时失败**，不要静默当成 `none`——「以为配了降噪，其实一条没筛」比不配更糟。

## 3. 三条放行规则（比等级比较更重要）

| 情况 | 处理 | 为什么 |
| --- | --- | --- |
| `kind=resolved` | **永远推** | 一条 critical 恢复却不通知，大家会以为还在响，比不推 firing 更危险 |
| `severity` 缺失或不是已知词 | **永远推** | 不知道多严重就当严重处理，宁可多一条也不要漏 |
| 其余 `firing` | 按等级比较 | critical > warning > info |

未过滤的都不是「错误」，跳过时记 `athena.alert.notify{result=skipped}` 并打一行
`INFO`（带 `alertname`、`severity`、`min-severity`），排查「为什么这条没进群」时有据可查。

## 4. 与重投的关系

被过滤掉的通知**不入重投队列**：它没有「发送失败」，是我们主动不发。
否则降噪就变成了「先攒着，等对端恢复再一起推」，等于没降噪。

## 5. 不做

- 不按 application / alertname 白名单过滤：那是 Alertmanager 的 route 该干的事，我们只按严重度；
- 不改 `alert_event` 的落库：过滤只发生在出站这一层；
- 不给 `resolved` 单独配阈值：恢复必须通知，不给配置留出错的空间；
- 不做「同一批里只推最严重的那条」：聚合是 Alertmanager `group_by` 的事。

## 6. 验证计划

单测 5 条（`AlertWebhookNotifierTest`，桩 HTTP）：

1. `min-severity=none`：`warning` 照推（现状不变）；
2. `min-severity=critical`：`warning` 的 firing 不推、记 `skipped`、**不入队**；
3. `min-severity=critical`：`critical` 的 firing 照推；
4. `min-severity=critical`：`resolved`（severity=warning）照推；
5. `min-severity=critical`：`severity` 缺失照推。

变异 1 条：把「`resolved` 永远推」去掉 → 第 4 条红。构造期校验 1 条：`min-severity=high` 抛异常。

## 7. 已开发记录

**改动面**：`AlertNotifyProperties.Webhook.minSeverity`（默认 `none`）；`AlertWebhookNotifier` 构造期把
`min-severity` 折算成等级（`none`/空 → 0 不过滤，只认 `warning`/`critical`，`info` 与未知词一律
`IllegalStateException`），`fire()` 在开关之后、序列化之前判 `belowMinSeverity`，跳过时记
`notify{result=skipped}` 并打一行 `INFO`（带 `alertname`/`severity`/`min-severity`）；`application.yml`
补 `min-severity: none`。

**踩到的一个坑**：第一版 `lower()` 对 null 返回 null，`SEVERITY_RANK` 是 `Map.of(...)`（不可变 Map 不接受
null 键查询），于是「severity 缺失」的场景直接 `NullPointerException` ——正好是这条设计里最该放行的那种
输入。改成 null → `""` 后 20 条全绿。这也说明第 5 条用例（缺 severity 照推）不只是走个流程。

**测试**：alert-service 252 → **258**（单测 167 → 173，IT 不变）。`AlertWebhookNotifierTest` 14 → 20：
`none` 时 warning 照推；`critical` 时 warning 的 firing 不推、记 `skipped`、**不入重投队列**；
`critical` 时 critical 照推；`resolved`（severity=warning）照推；`severity` 缺失照推；
`min-severity=high` 构造期抛。

**变异**（1 条，被抓住）：去掉「`resolved` 永远推」→ `alwaysPushesResolved` 红（`expected: <1> but was: <0>`）。
