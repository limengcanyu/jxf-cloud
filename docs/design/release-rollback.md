# 一键回滚：`release.sh --rollback`

## 1. 为什么做

有了 `AthenaReleaseRollbackOverdue` 之后，告警能叫醒人，但醒来的人要做三件手工事：

```
kubectl -n athena rollout undo deployment/athena-order
kubectl -n athena rollout status deployment/athena-order --timeout=300s
./scripts/silence.sh stop order-service
```

三行命令本身不难，难在三处容易出错：漏掉第三行（静默一直挂到 4 小时上限，真异常全被压住）；
`rollout undo` 失败时照样把静默撤了（坏版本还在跑、告警又刚被放开）；
以及没人留下「什么时候、回滚了哪个版本、静默现在什么状态」的记录——发布有发布单，回滚没有。

这一件把回滚做成 `release.sh` 的第二个动作：**`--rollback`**。它复用发布流程已有的三样东西——
`do_cmd`（`--dry-run` 只打印）、`begin_step/end_step`（每步计时）、`write_ticket`（写单）——
所以回滚也有一条一条带耗时的步骤表和一份回滚单。

## 2. 行为

```
./scripts/release.sh --application order-service --rollback \
    [--deploy athena-order] [--namespace athena] [--timeout 300s] \
    [--ticket logs/rollback-order-service.md] [--rolled-back-to 41] [--dry-run] \
    [--order http://<地址> [--prometheus http://127.0.0.1:9090]] [--skip-check]
```

回滚成功后若配了 `--alert-url`，会 `POST /release/rollback` 落一条 `kind=rollback` 的记录，
让「冒烟红了 30 分钟没人管」那条告警停（`smoke_ok` 不动，`AthenaReleaseSmokeFailed` 继续响）。
字段与语义见 [回滚也进监控](release-rollback-record.md)。

四步，顺序写死：

| 步骤 | 命令 | 失败时 |
| --- | --- | --- |
| 1/4 | `kubectl -n <ns> rollout undo deployment/<deploy>` | **保留静默**、写「回滚失败」单、退出 1 |
| 2/4 | `kubectl -n <ns> rollout status deployment/<deploy> --timeout=<timeout>` | **保留静默**、写「回滚未就绪」单、退出 1 |
| 3/4 | `<smoke.sh> --rollback-check --order <order> [--prometheus <prom>]` | **照撤静默**、写「回滚完成但自查未通过」单、退出 1 |
| 4/4 | `<silence.sh> stop <application>` | 写「回滚完成但撤静默失败」单、退出 1 |
| 收尾 | `POST /release/rollback?application=&ticketPath=&rolledBackTo=`（配了 `--alert-url` 才发） | 只打 `[warn]`，不改结论 |

3/4 是[回滚后自查](rollback-post-check.md)：只验健康 UP 与近 10 分钟无新增 5xx，不下单。
没配 `--order` 或加了 `--skip-check` 就跳过（单子上写「自查：跳过（…）」）。
自查失败仍然撤静默——服务还没好就更不该把告警压着。

几条刻意的决定：

- **先撤静默放在最后**，和失败口径一致：静默的存在意义是「回滚过程中别让人被淹」，回滚没成功就不该放开。1/3 或 2/3 失败后静默原样保留，告警会继续按原节奏响——这是对的，因为线上还在跑坏版本。
- **3/3 不判断「本次进程有没有建过静默」**。发布失败和回滚往往是两次执行、两台机器、两个 shell，`SILENCED` 这种进程内状态在这里没有意义。回滚认定「该撤就撤」，`silence.sh stop` 找不到静默时自己会说明并退出 0，不会误报失败。
- **`--dry-run` 真的什么都不做**：只打印四条命令（含 `--rollback-check` 那条），不写回滚单（没发生的事写成记录会误导）。
- **`--deploy` 可省**，沿用发布时的推导规则（`order-service` → `athena-order`）。
- **回滚单是独立文件**，默认不进 `release_record`：回滚不产生冒烟报告，硬塞一条没有 `reportJson` 的发布记录会让 `/release/history` 的语义变糊。回滚事实写在单子上，`GET /release/last` 仍指向那次失败的发布。

## 3. 回滚单长什么样

标题 `# 回滚单：<application>`，与发布单共用 `write_ticket`，所以字段一致：

- 结论四选一：`回滚完成` / `回滚失败（静默保留中）` / `回滚未就绪（静默保留中）` / `回滚完成但撤静默失败`；
- 步骤表带每步耗时，3/3 之后还多一行「静默：30m（已解除）」；
- 「冒烟报告」一栏写「本次不产生，最近一次见 `GET /release/last`」；
- 「下一步」直接给下一条该跑的命令，包括**「回滚完还要再发一版成功的」**——`AthenaReleaseRollbackOverdue` 只认有没有新发布记录，不发就一直响。

## 4. 与告警、手册的衔接

- 冒烟失败时 `release.sh` 打印的 `rollback_hint` 改成先给一条能直接粘的命令：
  `./scripts/release.sh --application <svc> --rollback`，后面才是「想自己一步步来」的三行；
- 手册 `#alert-athenareleasesmokefailed` 与 `#alert-athenareleaserollbackoverdue` 两节的处置段都改成这条命令；
- 告警正文不动（仍然只给 `/release/last` 入口 + 手册锚点），避免规则与脚本耦合。

## 5. 验收

`./scripts/release.sh --self-check` 已是二十一种剧本（回滚相关四组 + 手工静默残留一组 + 发布侧并发保护一组 + 版本留痕/对比三组 + 报告地址一组 + 发布后体检三组 + [存活时长](release-survival-time.md)三组 + [单子写不进去](release-ticket-write-fallback.md)一组 + [谁发的](release-operator.md)一组）：

- **回滚全绿**：退出码 0；调用顺序 `rollout undo` → `rollout status` → `smoke --rollback-check` → `silence stop` → 上报；**全程没有 `silence start`**（回滚不该新建静默）；回滚单结论 `回滚完成` 且记「回滚后自查：通过」。
- **回滚自查失败**：假冒烟退出 1，断言退出码 1、**仍然撤了静默**、回滚单结论 `回滚完成但自查未通过`、单子里给了重跑自查的命令。
- **回滚失败**：让假 `kubectl` 在 `rollout undo` 上退出 1，断言退出码 1、**没有调用 `silence stop`**、**没有跑自查**、回滚单结论 `回滚失败`。

`verify.sh` 的 `[release]` 段同步：用法检查 3 条，自检基线 37 → 42 → 50 → 56 → 70 → 84 → **92**（[回滚也进监控](release-rollback-record.md) 加 `--rolled-back-to`，这一件加自查；之后依次是静默去重、并发互斥、[版本留痕](release-image-trace.md)、[版本对比](release-version-diff.md)）。回滚单同样写「版本变化」：`镜像已切回 A → B` 或 `同一镜像回到上一版`，一眼看出撤下去的到底是不是另一个镜像。
