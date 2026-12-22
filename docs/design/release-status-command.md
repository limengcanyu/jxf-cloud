# 值班先看状态：`release.sh --status` 只读体检

相关代码：`scripts/release.sh` 的 `run_status()`、`status_last_release()`、`status_ledger()`、`human_age()`，
复用 `read_recent_stats()`、`versions_hit()`、`read_check_habit()`；自检第 46 种剧本。

## 1. 问题

要判断「现在该不该动手」，值班的人得自己拼三条命令：

```bash
curl ".../release/history?application=order-service&kind=release&limit=1"   # 现在是哪一版
curl ".../release/stats?application=order-service&days=7"                    # 最近稳不稳
curl ".../release/rollback-targets?application=order-service&days=7"         # 最近撤过几次、填没填目标
```

三样都得自己记地址、自己拼参数、自己算「3 小时前」是多久。更要紧的是**口径**：这三处读口
在第 119–121 件里陆续改成了按环境筛（`&environment=<kubectl context>`），谁手抄地址就很容易漏掉
其中一处，于是拿到的数属于另一个集群，看着合理、其实不是这台机器上的事。

还有更糟的一种：想看一眼状态，顺手把 `--application` 打全、参数抄错一个，就成了发布或回滚。
**看状态这个动作必须是只读的，而且必须便宜到随时敢敲。**

## 2. 设计

新增 `--status`，输出六行，一句话一件事：

```
== 状态：order-service（ns=athena）
   - 环境：athena-prod
   - 最近一次发布：order:1.4.0（revision 42）成功，3 小时前
   - 近 7 天：近 7 天发了 5 次，2 次没过（成功率 60%），撤过 1 次
   - 台账（30 天）：order:1.4.0 上次发布成功（发过 3 次，1 次失败）；还能再退 2 个版本
   - 回滚核对：近 7 天撤过 5 次，3 次填了目标（上次漏填 2 天前）
   - 结构体检：OK（idx_release_image 在位）
   （只读：没发布、没建静默、没上报、没写单子）
```

四条读口全部复用既有函数，**不新写一份取数逻辑**：

| 那行 | 复用 | 读的接口 |
| --- | --- | --- |
| 环境 | `env_name()`（`kubectl config current-context`） | 本地 kubeconfig，不打网络 |
| 最近一次发布 | `status_last_release()`（新，只取 `limit=1` 那一条） | `/release/history` |
| 近 7 天 | `read_recent_stats()`（发布单同一份文案） | `/release/stats` |
| 台账 | `status_ledger()`（内部调 `versions_hit()`） | `/release/versions` |
| 回滚核对 | `read_check_habit force` | `/release/rollback-targets` |
| 结构体检 | `status_schema()`（新） | `/release/schema` |

四个读口都经 `env_param()` 拼环境：体检看到的数必须和发布单、和 `/release/stats` 面板是同一个数，
否则「面板说 60%、体检说 80%」比没有体检更坏。

### 2.1 为什么台账单独拆一个函数

`versions_hit()` 的输出是 `描述|earlier|候选` 三段，回滚单要的是三段一起，体检只要前两段
（第三段是「候选版本」列表，属于回滚决策，不属于「现在什么状态」）。`status_ledger()` 就做这一层裁剪：
`earlier` 是 0 时说「已经是最早的一版，再退 undo 会失败」——这句话决定了「还能不能退」，
是值班第一个要问的问题。

### 2.2 `read_check_habit` 加 `force`

这个函数原本有一条守卫：**本次没进监控（`UPLOAD_STATE` 空）就别读**——回滚单里那次读是给
「刚发生的这次回滚」配读数，没进库就读到上一次的，会张冠李戴。体检没有「本次」这个概念，
读的就是历史，所以加一个 `force` 参数跳过这条守卫；默认行为不变，回滚单那侧一个字符都没动。

### 2.3 「多久以前」单独算

`human_age()` 只到「分钟 / 小时 / 天」三档，算不出就空着。不写「刚刚」冒充新鲜：
`finishedAt` 读不到时，说「刚刚」等于撒谎，说「3 小时前」才是那时候发生的事。

### 2.4 结构体检那一行

第六行来自 [结构体检接到能看见的地方](release-schema-endpoint.md)：脚本改了、没人跑 `ALTER` 时，
按镜像查记录会退回全表扫，而这件事在业务上完全无声。它有三种写法：

| 结论 | 这行长什么样 |
| --- | --- |
| `OK` | `结构体检：OK（idx_release_image 在位）` |
| `MISSING` | `结构体检：缺 idx_release_image（按镜像查记录会退回全表扫）；粘这句：ALTER TABLE release_record ADD KEY idx_release_image (image_tag, kind);` |
| `UNKNOWN` | `结构体检：没查成（release_record 表不存在），表可能还没建` |
| 读不到 | `结构体检：算不出（读不到 /release/schema）` |

**这条读口故意不按环境筛**（`check_release_reads.py` 的名单里写着理由）：索引结构是库级事实，
一个库一份表结构；按 kubectl context 筛只会筛出「同一张表在两个集群里结构不同」这种假差异。
自检里专门有一条断言钉住它——谁顺手补个 `$(env_param)` 就会红，第 46 种剧本里「四个读口都按环境筛」
那条也会一起红。

「查不动」不摆 `ALTER`：表都没建就叫人去 `ALTER` 一张不存在的表，是把人往更坏的方向带。

一次看一组服务（`--services a,b,c`）走的是另一条路，见
[一次看一组服务](release-status-services.md)；单服务这六行一个字都不改。

## 3. 边界

| 情形 | 行为 |
| --- | --- |
| 没给 `--alert-url` | `die_usage` 退出 **2**，一次请求都不发（没有监控地址，六行里有好几行算不出，不如直接说缺什么） |
| 和 `--rollback` 同时给 | 退出 **2**：「不能和 --rollback 一起用」——体检和回滚是两件事，混在一起会让人以为「顺手撤一下」 |
| 某一处读不到 | 那一行写 `算不出（读不到 /release/xxx）`，**退出码仍是 0** |
| 一行都读不到 | 退出码仍 0：看状态失败不该像出错，值班要能反复敲 |
| 监控里没有发布记录 | 「还没发过（监控里没有发布记录）」，台账那行写「没读到最近一版，台账无从查」——不拿别的版本凑数 |
| `--dry-run` | 体检本身就是只读，`run_status()` 里把 `DRY_RUN` 归零后照常读；否则 `versions_hit()` 的 dry-run 分支只打印 URL，台账那行会变成「查不到（dry-run）」 |

**为什么退出码不是 1**：`--status` 是「问一句」，不是「断言一件事」。读不到是监控的问题，
不是这次体检发现的故障；用 1 表示「读不到」会让 `verify.sh` 或 CI 把网络抖动当成回归失败。

## 4. 为什么不新开一个 `/release/status` 接口

服务端已经有一份发布记录、一份统计、一份台账；再开一个「状态」接口就是把它们拼一遍，
多一份实现就多一处口径漂移，还要多写单测、IT 与文档。脚本侧拼四行输出更便宜，
也让「按环境筛」这条规矩继续只有一处（`env_param()`）。

## 5. 验证

第 46 种剧本（这一件之后是 425 条 / 47 种全绿），五组：

- **A 四行都通**：`FAKE_RELEASE_FINISHED=3h`、`FAKE_STATS_RELEASES=5 FAILED=2 ROLLBACKS=1`、
  `FAKE_VERSIONS_OK=1 EARLIER=2`、`FAKE_TARGET_ROLLBACKS=5 CHECKED=3 UNFILLED=2 LAST_UNFILLED=2d` →
  前五行文案逐字比对（第六行见 2.4 节）；假 `kubectl`/`silence`/`smoke` 日志里 `silence|smoke` 出现 **0 次**（体检不建静默、不冒烟）；
  假 `curl` 日志里 `&environment=athena-prod` 出现 **4 次**（四个读口都按环境筛）。
- **B 没配 `--alert-url`**：退出 2、输出含「--status 需要 --alert-url」。
- **C 三处读不到**：`FAKE_HISTORY_CURL_EXIT=1 FAKE_STATS_CURL_EXIT=1 FAKE_TARGET_CURL_EXIT=1` →
  退出码仍是 **0**，各行分别写「算不出（读不到 …）」，台账写「没读到最近一版，台账无从查」。
- **D 和 `--rollback` 同时给**：退出 2、输出含「不能和 --rollback 一起用」。
- **E `--status --dry-run`**：退出 0、台账那行照样写 `order:1.4.0 上次发布成功`
  （`run_status()` 里把 `DRY_RUN` 归零；不清掉的话 `versions_hit()` 走 dry-run 分支，
  台账变成「查不到（dry-run）」，六行少一行）。

有效性实测：

1. 把 `read_check_habit force` 的 `force` 去掉 → 「回滚核对读的是历史」与「四个读口都按环境筛」
   两条红（409 通过 2 失败）——`force` 旁路是这行数据的唯一入口。
2. 把 `status_ledger()` 里的 `versions_hit "$STATUS_IMAGE"` 换成 `HIT=""` → 台账那条红
   （408 通过 3 失败，另一条是「滚回记录核对」用同一个 `versions_hit`）。
3. `run_status()` 第一版把 `status_last_release` 写成 `echo "…：$(status_last_release)"` →
   台账那行固定是「没读到最近一版」：**命令替换是子 shell**，函数里存的 `STATUS_IMAGE` 带不出来。
   改成先调用、再打印 `${STATUS_TEXT}`，台账才拿到镜像。这条坑值得记住：
   bash 里「函数用 printf 返回文本、同时用全局变量返回状态」这两种返回方式不能混用。

第 47 种剧本（结构体检，12 条断言）：A 默认在位 → 那行是 `OK（idx_release_image 在位）`、
`/release/schema` 只问 **1 次**、请求里 `environment=` 出现 **0 次**；B `FAKE_SCHEMA_STATE=MISSING` →
那行说清「缺什么、会退化成什么样」并给出能直接粘的 `ALTER`；C `FAKE_SCHEMA_STATE=UNKNOWN` →
「没查成（release_record 表不存在），表可能还没建」，且**不出现「粘这句」**；D `FAKE_SCHEMA_CURL_EXIT=1` →
「算不出（读不到 /release/schema）」，退出码仍是 0。

有效性实测（第 47 种）：

4. 给这条读口补上 `$(env_param)` → 「这条读口不带 environment（库级事实）」红（期望 0、实际 1），
   第 46 种的「四个读口都按环境筛」也一起红（期望 4、实际 5）——两处口径互锁。
5. 把 `MISSING` 分支里给 `alter` 的那行删掉 → 「顺手给能直接粘的 ALTER」红。

## 6. 没做什么

- 不在体检里查 Prometheus（那是 `hint_fast_rollback` 的事，读的是另一套数据源，混进来会让一行输出依赖两个系统）。
- 不给 `--status` 加 `--json`：目前只有人看，`/release/*` 那四份原始 JSON 随时可拉；
  等真有谁来解析再加，否则就是没人用的格式约定。
- 不把体检读数写进指标、不进报表——统计口径仍只在 `/release/stats` 一处。
