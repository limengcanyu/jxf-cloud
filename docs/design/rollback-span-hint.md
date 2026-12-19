# 回滚当场就报跨度（release.sh --rollback）

## 要解决什么

[回滚跨度告警](release-rollback-wide.md) 让「一把退回三个以上版本」在监控里亮起来，但它有 1 小时的窗口，
而且要看 Prometheus / Alertmanager 那条链路通不通。回滚的人此刻就在终端上，
他最该看到的一句话是「你这次退了几版」——而不是事后从告警里知道。

对照已有的两个就地提示：`release.sh` 发版收尾会查近 7 天的快速回滚（`hint_fast_rollback`），
回滚时会算「这版活了多久」（`measure_survival`）。跨度和它们是同一类信息：**当场能看，就别等人去查**。

## 怎么拿「这一次」的跨度

直觉做法是复用 `/release/rollback-targets?days=1` 的 `maxHops`，但那是**窗口内最大值**：
今天早上退过 5 版、刚才只退 1 版，读出来还是 5，脚本就会喊「你退了 5 版」——报错的是读数，不是事故。

所以给这个端点每行加一个 `lastHops`：窗口内**最近一次**回滚的跨度。
`findRollbackTargets` 本来就按 id 升序返回，最后处理到的那条就是最近一条；
没填目标版本的那条也算「最近」，此时 `lastHops` 是 `null`（算不出，不拿更早的值冒充）。

- `lastHops`：这一次退了几版（脚本用）；
- `maxHops`：窗口内最狠的一次（复盘用）。

两个都在同一行里，读的人不用自己去比时间。

## 为什么不让脚本自己算

脚本手里有被撤的镜像和回滚后的镜像，但**没有版本序列**。要自己算就得先拉 `/release/history`
再数「这两个镜像之间隔了几版」，而那里最容易错的就是把「同一版发三次」数成三版——
位次去重的口径在服务端（`ReleaseVersionSpans`），脚本再写一遍就是第二个真相。

## 脚本怎么做

`hint_rollback_span`，在 `upload_rollback` 之后调（此刻回滚单已落库，`days=1` 一定查得到这一次）：

```text
GET /release/rollback-targets?application=<app>&days=1
  → lastHops >= 3：三行 [warn]，说明中间版本的迁移还在环境里、逐版确认向后兼容
  → lastHops 0~2：一行普通输出「这次退了 N 版」，正常回滚不多话
  → lastHops 为 null：不输出（算不出就是没结论，不猜）
```

阈值 3 与 alert-service 的 `ReleaseReportMetrics.WIDE_ROLLBACK` 必须一致，改一处要改两处——
和 `hint_fast_rollback` 的 30 分钟同一条约定。

任何失败（没配 `--alert-url`、读不到、alert-service 返回非 0、字段缺失）都只 `[warn]` 或静默，
**不改回滚结论、不影响退出码**：跨度是提醒，不是回滚的一部分。

## 不做

- 不在回滚**前**提示：回滚前还不知道会退到哪一版，`rolledBackTo` 是回滚单落库时才有的；
- 不阻止回滚：跨度大不等于不该退，退回去通常仍比留在坏版本上强；
- 不写进回滚单正文：单子是给人看结论的，跨度由端点随时可查；
- 不做「跨度 ≥3 才给提示、否则完全静默」：正常回滚给一行「这次退了 1 版」是有用的对照，
  否则没人知道这个提示到底是没触发还是没实现。
