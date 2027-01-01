# 这条断言永远为真

## 一份「等多久才 firing」，写在两个文件里

`deploy/monitoring/prometheus/rules/*.yml` 写规则，`deploy/monitoring/prometheus/tests/*.test.yml`
写用例。一条告警「什么时候该响」由规则的 `for:` 决定，用例里每一个 `eval_time` 都在说「到这一刻它
应该/不应该在 firing」。

```
rules/athena-stock-reconcile.yml      for: 30m
tests/stock-reconcile-failed.test.yml eval_time: 15m, exp_alerts: []
```

两者各自合法，promtool 也跑得绿。问题是：`for: 30m` 意味着告警先 PENDING 三十分钟，而
`eval_time: 15m` 那一刻，它必然还在 PENDING——**不管输入数据长什么样**。

## 「不许报」的证明，其实什么都没证明

那条用例的注释写着「失败后只过了 10 分钟：可能只是滚动重启那一分钟，不许报」。把同一份数据
（第 5 分钟失败一次后不再涨）的 `eval_time` 从 15m 推到 36m，promtool 立刻翻脸：

```
FAILED:
  alertname: AthenaStockReconcileFailed, time: 36m,
      exp:[],
      got:[ Labels:{alertname="AthenaStockReconcileFailed", severity="warning"} ]
```

也就是说规则的真实语义是「1 小时内失败过就报，只是晚 30 分钟」，滚动重启那一分钟的失败同样会被
报出来。注释和规则是反的，而落在 `for` 之前的空断言让这个矛盾永远看不出来——把 expr 换成
`vector(1)`、把阈值改错、把窗口改错，这条用例都照样通过。

第二个更静默：把空断言的 `alertname` 改成规则里根本不存在的名字，promtool 仍是 `SUCCESS`：

```
alertname: AthenaStockNoSuchAlert, eval_time: 34m, exp_alerts: []   → SUCCESS
```

它只比对「这一刻 firing 的告警」，名字对不上就等于期望空、实际空。改规则名时用编辑器批量替换
漏掉测试，这份用例从此空跑，而 `[prometheus]` 的「用例 34 段 OK」还亮着。

（对照：非空断言在 `for` 之前会红——期望 firing、实际 PENDING，promtool 自己会报。所以危险的
只有空断言这一支。）

## 门禁判据

1. **硬**：每条 `alert_rule_test` 的 `alertname` 必须在它 `rule_files` 载入的规则里存在。
2. **硬**：`exp_alerts` 为空且 `eval_time <= for` → 恒真断言，报出来；报错里把规则真实的 `for:`
   打出来。
3. **硬**：`rule_files` 里的每个路径必须存在。

要测 `for` 的等待期，就写成成对的两条：`for` 之前空、`for` 之后非空——这样边界才被钉住。要测
「不该报」，取 `eval_time > for`。

读数：

```
[rule-test-times] 用例 34 组、断言 37 条、规则里告警 45 条；报出 0 条
```

## 反向验证

拿修复前的两份用例跑（`stock-reconcile-failed.test.yml` 的 15m、`point-expiry-stalled.test.yml`
的 30m），报 2 条：

```
[rule-test-times] FAILED point-expiry-stalled.test.yml 第 1 组用例第 1 条断言（AthenaPointExpireStalled）：
    exp_alerts 为空、eval_time=30m，而规则的 for: 30m——那一刻告警必然还在 PENDING……
[rule-test-times] FAILED stock-reconcile-failed.test.yml 第 2 组用例第 1 条断言（AthenaStockReconcileFailed）：
    exp_alerts 为空、eval_time=15m，而规则的 for: 30m——……
```

自测 9 种：跨过 `for` 放行 / 落在 `for` 之前报 / 正好等于 `for` 报 / 非空断言在 `for` 之前不管 /
`alertname` 写错报 / 无 `for` 的告警放行 / `rule_files` 缺文件报 / 多条断言只挑恒真的那条 /
复合时长 `1h30m` 认得。

## 本件修掉的两处

- `stock-reconcile-failed.test.yml` 用例 2：原来是一条恒真的 15m 空断言，注释还说「不许报」。
  改成同一份数据在两个时刻成对断言——34m 空（`for` 没走满）、36m firing；头注释改成准确说法，
  并写明「没有『只失败一次不许报』这条用例，因为规则不是那个语义，要做就得先改规则」。
- `point-expiry-stalled.test.yml` 用例 1：删掉 `eval_time: 30m` 那条空断言（`for` 也是 30m，恒真），
  同 alertname 的 60m 断言保留覆盖。

改完 9 份用例 34 段仍全 SUCCESS。

## 明确不做

- **不查「非空断言在 `for` 之前」**：promtool 自己会红，显式失败不需要第二道门禁。
- **不查用例是否覆盖全部 45 条告警**：很多告警「响了就代表有问题」，值不值得写用例是人的判断。
- **不比对 `exp_annotations` 文案**：`verify.sh` 的 `[alertmanager]` 在查 runbook_url 与手册锚点，
  `for:` 与手册「持续 N」由 `[alert-for-duration]` 管。
- **不改规则的 `for:`**：本门禁只判测试；规则语义要不要改是另一件事。
