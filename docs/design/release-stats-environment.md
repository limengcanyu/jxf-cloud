# 按环境看统计

## 1. 问题

同一服务在 staging 与 prod 各有一套时，`/release/stats` 按服务聚合会把两边混成一格：

- 一次 staging 冒烟红，会把这服务「这周成功率」从 100% 拉到 67%——线上其实一次没红。
- 「最后一条什么性质」也可能是 staging 那条，prod 的实际状态被盖住。
- `/release/operator-stats` 同理：「ci.bot 发了 12 次红 5 次」分不清是哪台机器的账。

库里的 `environment` 已经有了（[环境与触发落库](release-environment-trigger-store.md)），
统计却一直没用它。索引过滤、告警标签都按服务粒度，这件事只能在读口补。

## 2. 改法

`/release/stats` 与 `/release/operator-stats` 各加可选参数 `environment`：

```
GET /release/stats?application=order-service&days=7&environment=athena-prod
GET /release/operator-stats?application=order-service&sinceHours=24&environment=athena-prod
```

- 精确匹配；不传或 trim 后为空即不过滤（与 `history` 同一套 `optionalEnvironment`）。
- 超长（120）与含控制字符仍是 `400`，在查库之前拦下。
- 与 `application` 可以同时给，两个条件都生效。

`stats` 一行的数字来自**四条**查询，必须同一口径，否则同一行里互相打架：

| 字段 | 查询 |
|---|---|
| `releases` / `failed` / `rollbacks` | `countByApplication` |
| `lastFinishedAt` / `lastOk` / `lastKind` | `findLatestInWindow` |
| `reboots` | `findImageRuns` |
| `rollbackSamples` / `avg` / `max` | `findRollbackRuns` |

仓储这五个方法（含 `countByOperator`）各扩一档签名，多一个 `environment`；旧签名原样保留并委托到新签名，
既有调用方与测试不用改。

## 3. 回滚存活：只筛回滚单，不筛配对

`findRollbackRuns` 里那个相关子查询（找「被撤的那一版」）**不加**环境条件：

- 老记录的 `environment` 是 `NULL`，在子查询里加 `x.environment = ?` 会让它们全配不上，
  存活时长整片变空——而这恰恰是拿环境筛之前的历史数据。
- 这个数回答的是「那版活了多久」，与从哪个集群撤回无关。

代价：一个服务在两个环境都发过同一版本时，配到的「前一版」可能来自另一个环境。这种数据本身就不该出现
（同服务同镜像在两套集群各发一次，`revision` 也是各自独立的），先不管；等真出现了再考虑把环境纳入配对键。

## 4. 读不到就是空

老记录两列为 `NULL`，任何 `environment=` 条件都匹配不到它们（与 `history` 同一口径）：
拿 `environment=athena-prod` 查到的「发了 1 次」老数据不计入。不带 `environment` 时照旧全量。

## 5. 不做

- **不新增端点**：`/release/stats/by-environment` 只会让调用方多记一个地址。
- **不改告警**：告警按 `service` 打标签，环境是发布侧的事；跨环境告警该由两套 `--alert-url` 各自负责。
- **脚本侧「近期表现」还没带**：单子上那行现在仍是混着的，下一件把 `&environment=` 拼进
  `/release/stats`、`/release/operator-stats` 的读口（与上报用的是同一个 `prepare_labels` 值）。
