# 核对率与跨度也按环境看

## 1. 问题

`/release/rollback-targets` 是回滚这件事的两个读数源：

- 脚本「核对习惯」抄它的 `rollbacks/checked/unfilled`，回滚单上写「近 7 天撤过 5 次，3 次填了目标」；
- 脚本「当场报跨度」抄它的 `lastHops`，撤完当场说「这次一把退了 3 个版本」；
- `AthenaReleaseRollbackSpanWide` 告警看 `maxHops`。

同一服务 staging 与 prod 各一套时这些数全是合并的：

- staging 的人回滚常不填 `--rolled-back-to`，prod 的核对率被一起拉下去——「我们明明每次都填了」
  和单子上的 60% 对不上，人只会开始不信这个数。
- `maxHops` 把两个集群的跨度混着取最大：staging 一次退了 5 版，prod 告警响，而 prod 其实只退过 1 版。
- 更隐蔽的是 `hops` 本身：它按 **revision 位次**算，两个集群各有一套 revision 编号，
  混着编出来的位次不是任何一边的真实距离。

## 2. 改法

`/release/rollback-targets` 加可选参数 `environment`：

```
GET /release/rollback-targets?application=order-service&days=7&environment=athena-prod
```

- 精确匹配；不传或 trim 后为空即不过滤（`optionalEnvironment`）。
- 超长（120）与控制字符是 `400`，在查库之前拦下。
- 与 `application`、`days` 同时给，三个条件都生效。

三处配套：

| 位置 | 处理 |
|---|---|
| 回滚记录 `r.environment` | 加条件（这就是「只算这边」） |
| 配对子查询 `p`（撤之前那一版） | **不加**。老发布 `environment` 是 `NULL`，加了会让 `from_revision` 整片丢，跨度从「算得出」变「算不出」 |
| 跨度位次序列 | 按环境取（`findReleaseSequence(null, env)`）；两套 revision 混着编出来的跨度是错的 |

「填的目标版本发过没有」仍按全量判（`hasReleaseWithVersion` 不带环境）：同一镜像 tag 在哪个集群
发过都算发过——`--rolled-back-to` 校验的是「这个版本存在」，不是「这个集群发过」。按环境筛会把
老记录（`NULL`）的已核对单子变成「查不到」，指标直接倒挂。

## 3. 仓储

- `findRollbackTargets(app, since)` → 委托 `(app, since, null)`；
- 新增 `findRollbackTargets(app, since, environment)`，条件拼在 `r.` 上，配对子查询原样。

## 4. 脚本侧

两处读口都拼 `env_param`：

| 读口 | 请求 | 用途 |
|---|---|---|
| 核对习惯 | `/release/rollback-targets?…&days=7&environment=…` | 回滚单「近 7 天撤过几次、几次填了目标」 |
| 当场报跨度 | `/release/rollback-targets?…&days=1&environment=…` | 撤完当场说「这次退了几版」 |

读不到 context 就不拼（与前面几处同一理由：拼了会按 `environment = '未知'` 查，永远是 0 条，
单子会写「近 7 天撤过 0 次」，把一次真实回滚写成「从没撤过」）。

## 5. 边界

- 服务端的跨度告警（`AthenaReleaseRollbackSpanWide`）与指标仍看全量：告警是全局的，
  按环境拆告警要另做（当前环境没有标签位，见「不改告警按环境加标签」的取舍）。
- 老记录 `NULL` 在任何环境条件下都查不到，与 `history`/`stats`/`versions` 同一口径。

## 6. 测试

- 单测 `rollbackTargetsFiltersByEnvironment`：只算 `athena-prod` 那一次、`unfilled=0`、
  `hitRate=1.0`、`maxHops=1`（位次按 prod 序列），并 `verify(never())` 确认没走全量分支。
- IT `rollbackTargetsFiltersByEnvironment`（真库真 HTTP）：prod 发 1.3.0/1.4.0 后回滚到 revision `50`、
  staging 回滚一次没填目标 → 不传是 `rollbacks=2 unfilled=1`；`?environment=athena-prod` 是
  `rollbacks=1 unfilled=0 hitRate=1.0 maxHops=1`；`?environment=athena-staging` 是
  `rollbacks=1 unfilled=1 hitRate=null`；121 字 `400`。
- 脚本自检第 41 种剧本（5 条断言）：回滚时 `days=1` 与 `days=7` 两条请求都带
  `&environment=athena-prod`；`FAKE_CONTEXT=""` 时整份日志 `&environment=` 出现 0 次。

有效性实测：单测里 `--rolled-back-to` 一开始写的是短 tag `1.3.0`（台账 `image_tag` 是完整镜像），
`hops` 算不出来 → `maxHops` 断言红，改成 revision `50` 后过——这一条正好证明「两种写法认不认得出」
决定跨度是数字还是 `null`。脚本侧把 `days=7` 那处 `$(env_param)` 去掉 →
「核对习惯按环境读」期望 1 实际 0 红。还原后单测 103 条、IT 46 条、自检 369 条全绿。