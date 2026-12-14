# 发布回滚超时提醒：静默到期了还没回滚，得有人被叫醒

## 1. 为什么做

冒烟失败时 `release.sh` 的策略是「留下静默、打印 `rollout undo`、退出 1」——静默默认 30 分钟、最长 4 小时。
这条策略本身没问题：留静默是为了让回滚过程中的真异常不淹掉人。但它有个空白：
**静默会自己到期，而「有没有人真的回滚」没人知道。**

`AthenaReleaseSmokeFailed` 只在冒烟红的那 10 分钟里响一次；如果当时没人看，
30 分钟后静默失效、坏版本继续跑，告警记录里只剩一条早就被人点过的「已确认」。
最后变成「发布单上写着失败，线上还在跑失败版本，谁也没发现」。

这一件加一条 `AthenaReleaseRollbackOverdue`：**最近一次冒烟失败，且已经过了 30 分钟还没有新发布**，就再叫一次。
30 分钟取的是 `release.sh` 的默认静默时长——静默到期那一刻，正好该有人确认回滚了。

## 2. 规则

```yaml
- alert: AthenaReleaseRollbackOverdue
  expr: |
    (max by (service) (athena_release_smoke_ok) == 0)
      and on (service)
    (time() - max by (service) (athena_release_finished_timestamp) > 1800)
      unless on (service)
    (athena_release_rollback_timestamp > on (service) athena_release_finished_timestamp)
  for: 5m
```

- 只用 Gauge，不加定时任务：Prometheus 本来就有时间维度，算「多久没新发布」是它擅长的事。
  起初只用两个 Gauge；后来补了 `athena_release_rollback_timestamp`，这里加 `unless` 认「回滚也算动作」
  （见 [回滚也进监控](release-rollback-record.md)）。
- 指标名没有 `_seconds` 后缀：Micrometer 只给 Timer/Summary 加单位后缀，Gauge 不加。
- `for: 5m`：给「刚过 30 分钟、正在回滚」留缓冲，不是一到点就炸。
- `and on (service)` 而不是 `and`：两个 Gauge 的标签集合一致（都只有 `service`），显式写 `on` 是防止以后谁给其中一个加标签就悄悄不再匹配。
- 用 `max by (service)`：多副本抓取时同名 Gauge 会被抓多份，取最大值即「最近一次发布的结论」，不会被旧副本的 0 拉低。

## 3. 通知里给什么

告警里**不放发布单路径**：`ticketPath` 每次发布都变，塞进标签会让时间序列无限增长（标签爆炸），
而「路径」这种信息 Prometheus 也不该承担。通知给的是**取它的入口**：

- `summary`：哪个服务、上次发布冒烟失败后已经多久没有新发布；
- `description`：`GET /release/last?application=<service>` 能一次拿到 `failed`、`reportJson` 与 `ticketPath`；
  回滚命令与「回滚完再 `silence.sh stop`」照旧写在手册对应小节里；
- `runbook_url` 指向手册 `#alert-athenareleaserollbackoverdue`。

## 4. 什么时候不该响

- 失败后**又发了一版**（不管成功与否）：`finished_timestamp` 被刷新，时间差归零，本条件不再成立。修完前进比回滚更常见。
- 真的回滚了但没重新发布：Gauge 仍停在失败那次上——**这时它还会响**。这是有意的：
  「回滚了但没记录」和「没回滚」在监控里长得一样，靠人确认（点确认或在发布单里写清楚）比靠猜安全。
  要消掉它，重新发布一版成功的即可（这也是手册里一直要求的收尾动作）。

## 5. 验收

- `promtool test rules deploy/monitoring/prometheus/tests/release-rollback-overdue.test.yml`：
  三组用例——失败且超 30 分钟要报、失败但刚 10 分钟不报、失败后又发了一版（时间戳刷新）不报；
- `./scripts/verify.sh --no-k8s`：`[runbook]` 告警 33 → 34 条（新小节必须带锚点、正文 ≥100 字），
  `[alertmanager]` 同步 34 条，`amtool check-config` 通过；
- `./scripts/drill.sh alert-notify`：通知正文里的 `runbook_url` 能渲染出来（本段不新增断言，只验证既有链路没被新规则打断）。
