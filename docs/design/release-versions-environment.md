# 台账也按环境看

## 1. 问题

`/release/stats` 与脚本读口都按环境筛了（[按环境看统计](release-stats-environment.md)、
[读口也按环境筛](release-read-environment.md)），`/release/versions` 还是全量：

```
GET /release/versions?application=order-service&days=7
```

这张台账是回滚决策的第二个数据源——「退回去的版本上次成功吗」「还能再退几个」
「候选版本里挑哪个」都读它。同一镜像在 staging 与 prod 各发过一次时：

- 「发过 2 次、1 次失败」其实是两台机器的账。staging 那次红会被记到 prod 这版头上，
  人看到「上次失败」就把一个线上从来没红过的版本排到候选末尾。
- 「还能再退 2 个」也不对：位次是按**全量序列**编的，staging 发过的镜像占了一格，
  prod 这边看起来比实际更「深」，人以为还能退两版，`rollout undo` 只退得动一版。

## 2. 改法

`/release/versions` 加可选参数 `environment`：

```
GET /release/versions?application=order-service&days=7&environment=athena-prod
```

- 精确匹配；不传或 trim 后为空即不过滤（`optionalEnvironment`，与 `history`、`stats` 同一套）。
- 超长（120）与含控制字符是 `400`，在查库之前拦下。
- 与 `application`、`days` 可以同时给，三个条件都生效。

**位次也按环境编**——这是这一件真正的坑。`earlier`（「还能再退几个版本」）来自
`ReleaseVersionSpans.imagePositions(序列)`，序列原本取全量（`findReleaseSequence()`）。
只筛台账行、不筛位次序列的话，`earlier` 会把另一个集群发过的镜像算进去：

```
全量序列：staging 1.3.5 → prod 1.3.0 → prod 1.4.0 → staging 1.4.0
prod 1.4.0 的 earlier：全量算 2（1.3.5、1.3.0），按 prod 算 1（只有 1.3.0）
```

所以 `environment` 非空时序列也按环境取（`findReleaseSequence(null, env)`）。

## 3. 仓储

两个方法各扩一档签名，旧的重载原样保留并委托 `(…, null)`：

| 方法 | 新签名 | 用途 |
|---|---|---|
| `findReleaseSequence` | `(String application, String environment)` | 位次用的序列；`application` 为空时仍按 `application, id` 排序 |
| `findVersionRuns` | `(String application, Instant since, String environment)` | 台账的原始行 |

`findReleaseSequence()` 无参版本改成委托 `((String) null, null)`——避免与单参版本在
`null` 实参上产生歧义。

## 4. 边界

- 回滚跨度（`hops`）用的 `findReleaseSequence(application)` 仍是全量：跨度是「这次退了几个
  revision」，与集群无关，按环境筛反而会把中间版本抹掉。
- 指标（`ReleaseReportMetrics`）同样不动：它是全局面板，看的是所有集群。
- 老记录 `environment` 为 `NULL`，任何环境条件都查不到——按环境看时它们不出现在台账里，
  与 `history`、`stats` 一个口径。
- 脚本侧读台账的那一路（`versions_hit`）同样带 `environment`，见第 6 节。

## 5. 测试

- 单测 `versionsFiltersByEnvironment`：序列与行都按 `athena-prod` 取，`releases=1`（不是两台机器
  合起来的 2）、`earlier=1`；并 `verify(never())` 确认没走全量分支。
- 单测 `versionsRejectsBadEnvironment`：空白串不过滤（不把 `"  "` 传给仓储）、121 字与含 NUL 都是 `400`。
- IT `versionsFiltersByEnvironment`（真库）：staging 先发 1.3.5、prod 发 1.3.0 → 1.4.0、staging 再发
  1.4.0。不传环境 `1.4.0` 是 `releases:2 failed:1`；`?environment=athena-prod` 是 `releases:1 failed:1`
  且 `earlier:1`（位次按 prod 序列）；`?environment=athena-staging` 里 1.4.0 是 `earlier:1`、1.3.5 是 `0`；
  两边的行都不串；121 字是 `400`。

有效性实测：把位次那行改回 `repository.findReleaseSequence()`（只筛行不筛位次）→ IT 的
`earlier` 变 2，`位次按 prod 的序列算` 那条红；还原后单测 102 条、IT 45 条全绿。

## 6. 脚本侧

`release.sh` 读 `/release/versions` 只有一个入口 `versions_hit()`——回滚单的「退回去的版本」
「还能再退」「候选版本」「处置建议」，以及发布失败时的「若回滚」，都从它拿 `HIT`：

```bash
local url="$ALERT_URL/release/versions?application=$(url_encode "$APPLICATION")&days=30$(env_param)"
```

`env_param` 与「近期表现」那几个读口是同一个（[读口也按环境筛](release-read-environment.md)）：
读不到 context 就什么都不拼——拼了会按 `environment = '未知'` 查，永远 0 条，单子会写
「监控里没有这个镜像的发布记录」，把一次正常发布写成「这版从没发过」。

`--dry-run` 那支仍只打印 URL；`prepare_labels` 在 dry-run 下不读 context，所以打印出来的
地址不带 `&environment=`，与「预演一个外部命令都不执行」一致。

## 7. 脚本自检

第 40 种剧本（5 条断言）：

- A：默认 `FAKE_CONTEXT=athena-prod` 跑一次 `--rollback --rolled-back-to 41` →
  假 curl 日志里 `release/versions?application=order-service&days=30&environment=athena-prod` 出现 1 次，
  且回滚单里真写上了 `- 退回去的版本：order:1.4.0`（证明参数拼在「已经能读到数」的那条路上）。
- B：`FAKE_CONTEXT=""` → 整份日志里 `&environment=` 出现 0 次，退出码仍 0。

有效性实测：去掉 `$(env_param)` → A 组「期望 1，实际 0」红（363 通过 1 失败）；还原后 364 条全绿。

自检 359 → 364 条、39 → 40 种剧本。
