# 手册写 4 小时，配置是 12 小时

## 值班照着念的那几句话，是配置的人话版

`docs/runbook.md` 第 8 节：

```
分组按 `alertname + application`，`critical` 走另一条路由（10s 后发、每小时重提），
warning 是 30s 后发、每 4 小时重提。
```

对应 `deploy/monitoring/alertmanager/alertmanager.yml`：

```yaml
route:
  group_by: [alertname, application]
  group_wait: 30s          # ← 「30s 后发」
  repeat_interval: 4h      # ← 「每 4 小时重提」
  routes:
    - matchers: ['severity="critical"']
      group_wait: 10s      # ← 「10s 后发」
      repeat_interval: 1h  # ← 「每小时重提」
```

第 9 节「**默认 30 分钟、最长 4 小时**」对应 `scripts/silence.sh` 的 `duration="30m"` 与
`MAX_SECONDS=14400`。

两边各自都对，改一处不报错，`amtool check-config` 也只看语法。

## 失真之后，值班的预期是错的

- **`repeat_interval: 4h` → `12h`，手册没改**：「太吵了」最常见的处理就是把这个值拉大。
  值班看见一条响了两小时的告警，手册说「每 4 小时重提」，于是他以为再过两小时还会再提醒一次，
  实际上要等十小时——这段时间里他可能去做别的了。
- **反方向更险**：`12h` → `4h` 而手册还写「每 12 小时」。值班按「没再提就是已经恢复了」推断，
  而告警其实每 4 小时都在响。
- **静默上限被调小**：`MAX_SECONDS` 从 14400 收到 3600，手册还写「最长 4 小时」。发布时按 4 小时
  估静默，实际一小时后静默到期、告警发出来了，而发布窗口里没人盯着。
- **第 8 节那句被删**：手册不再说分组维度，新来的人会把「一个服务刷十几条」当成故障的一部分。

## 门禁判据

1. **硬**：手册「分组按 `…`」列的维度等于 `route.group_by`（顺序不管）。
2. **硬**：`route.group_wait` / `route.repeat_interval`（warning）与 critical 子路由的对应值，手册
   里必须写出对应文本；写法认多套（`4h` / `4 小时` / `四小时`、`1h` / `每小时`、`30m` / `30 分钟`）。
3. **硬**：手册里「`repeat_interval`（warning 4h、critical 1h）」那句的两个值，与配置一致。
4. **硬**：`silence.sh` 的 `MAX_SECONDS` 与默认时长，与手册「默认 30 分钟、最长 4 小时」一致。

**认不出就报，不静默跳过**——句式被删、写法变了都会红，否则「手册没写」会被当成「没有问题」。

读数：

```
[alert-routing] 分组 ['alertname', 'application']、warning 30/14400、critical 10/3600、
静默上限 14400 秒；报出 0 条
```

## 反向验证

| 改什么 | 报什么 |
| --- | --- |
| `repeat_interval: 4h` → `12h`，手册不动 | 2 条：手册没有「每 12 小时重提」；手册那句的 `warning=4h` 对不上 |
| `critical` 的 `group_wait: 10s` → `20s` | 1 条：手册没有「20s 后发」 |
| `group_by` 去掉 `application` | 1 条：手册写两个维度，配置只有一个 |
| 手册删掉「分组按 …」那句 | 1 条：手册里找不到这句 |
| `MAX_SECONDS=14400` → `3600` | 1 条：手册没有「最长 1 小时」 |
| 默认 `duration="30m"` → `"1h"` | 1 条：手册没有「默认 1 小时」 |
| 删掉 critical 子路由 | 2 条：子路由不存在；手册那句 `critical=1h` 没处对账 |
| 手册改成「1m 后发、每 2 小时重提」 | 2 条：配置是 30s/4h，两个字都对不上 |

自测 9 种全过（含「四小时」连写也认）。

## 明确不做

- **不解析手册的散文**：只认第 8/9 节那几句固定句式，其余描述不碰。
- **不查 `group_interval`**：手册没写这一项，硬加会逼出一句谁都不读的话。
- **不改 `alertmanager.yml`**：本门禁只判手册与脚本，调值是另一件事。
- **不查 `inhibit_rules`**：抑制的语义由 promtool 用例与本仓 `[alertmanager]` 管，这里只管数字。

## 本件的读数与结论

本件跑下来真实仓库 **0 条报红**——手册与配置当前完全一致（分组两项、warning 30s/4h、critical
10s/1h、静默 30m/4h）。这一件不是修 bug，是把「改配置忘了改手册」这条路堵上；两处反向验证
（改配置、改手册）各精确报 2 条，证明它真的会红。
