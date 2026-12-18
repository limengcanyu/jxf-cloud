# 按人看发布统计

## 问题

`release_record.operator` 已经能落库、能看、能筛（`?operator=`），但**看不出谁发得稳**：

- 「这个季度谁发得多、谁老红」——只能一个人一个人去查，查完自己拿纸算；
- 值班交接想说「最近一周发布集中在两个人身上，其中一个人的成功率明显低」，没有数据支撑，只能是印象；
- 老板问「发布失败是不是都来自同一个人/同一个脚本」，得手工翻 history。

数据都在一条 SQL 能算的范围里，缺的是一个按人分组的聚合口。

## 做法

新增端点，**不动 `/release/stats` 的返回结构**：

```
GET /release/operator-stats?days=7
GET /release/operator-stats?days=30&application=order-service
```

返回数组，每人一行：

| 字段 | 含义 |
| --- | --- |
| `operator` | 名字；`null` 表示「这些记录没记下人」 |
| `releases` | 窗口内发布次数（`kind=release`） |
| `failed` | 其中冒烟失败次数 |
| `rollbacks` | 窗口内回滚次数（`kind=rollback`） |
| `successRate` | `(releases - failed) / releases`，两位小数；没有发布时为 0 |
| `lastFinishedAt` | 这个人窗口内最后一条记录的时间（发布或回滚） |

排序：`releases` 倒序 → 未记录（`null`）排最后 → 名字正序。前两个键定了绝大多数顺序，第三个只为「次数相同」时不抖。

### 为什么不塞进 `/release/stats`

`/release/stats` 现在返回的是**数组**，一行一个服务。要再加一维人，只能二选一：

- 把返回改成 `{services: [...], operators: [...]}` —— 现有调用方（值班手册里的 `curl`、脚本、看板）全部要改，而它们要的往往只是服务那一半；
- 在一行里塞 `byOperator` 数组 —— 嵌套结构，读的人要写两层循环，SQL 也要多一条。

多一个端点，各自返回一维数组，代价是一次 HTTP；改结构的代价是所有人一起改。选前者。

### `null` 单独一档，不编名字

`operator IS NULL` 的记录（加这一列之前发的、脚本解析不出名字时没传的）会聚成一组，`operator` 字段是 `null`，前端/值班可以显示成「(未记录)」，但**服务端不返回这个字符串**。

理由和上一件（按人筛不命中 NULL）一致：不知道是谁，就不属于任何人，也不该被安一个假名字混进真名字里排序。单独一档能让人看到「有多少记录其实不知道是谁发的」——这个数字本身有价值（脚本没配 `--operator`、或者跑在没身份信息的机器上）。

### 和 `/release/stats` 用同一个窗口口径

`days` 默认 7、上限 30、非正数按默认；校验与 `stats` 共用 `clampDays` / `requireApplication`。两个口看同一个时间窗，数字才对得上——「服务侧说这周发了 20 次、按人加起来只有 19」，只可能是口径分叉，不该由使用方去猜。

## 不做

- **不算 `reboots` / 存活时长**：这两个维度的样本本来就小（同一镜像重复发布、能找到配对回滚的），再按人切一次，一档里常常只有 1~2 条，读出来的「平均存活 8 分钟」更像噪声。真要看，先按服务看，再点进 history。
- **不做分页**：一档一个人，团队规模下就是几十行；分页会让人以为「还有更多」。
- **不加索引**：同上一件，记录量级是「每次发布一行」，窗口已经把扫描范围收窄了。
- **不按人算「连续失败」**：那是告警该干的事（已有 `AthenaReleaseSmokeFailed`），统计口不该再定义一套失败判定。

## 测试

1. `ReleaseReportServiceTest`：成功率由 `releases/failed` 算出（2 发 1 红 → 0.5）；`days` 非正数按 7 天、超 30 夹到 30（复用 `clampDays`，用 `ArgumentCaptor` 抓 `since`）；`application` 非法（空白/超长/控制字符）400 且不查库；空窗口返回空列表而不是 null。
2. `ReleaseReportIntegrationTest`：四条记录（zhang.san 2 发其中 1 红、ci.bot 1 发、无 operator 1 回滚）→ `?days=7` 三档；zhang.san 排第一（releases 2）、成功率 0.5、rollbacks 0；`null` 档 `rollbacks=1` 且排在最后；`&application=point-service` 隔离到另一服务时只剩它自己的档。
3. 有效性验证：把排序里的 `releases DESC` 去掉（只按名字排）→ IT 的首行断言红；把 `SUM(kind = ? AND smoke_ok = 0)` 改成 `SUM(kind = ?)`（失败数恒等于发布数）→ 成功率断言红。