# 发布 / 回滚时间线：一眼看出「红了 → 撤了 → 有没有再发」

## 1. 为什么做

「最近发布冒烟」和「最近发布是多久以前」两块 stat 回答的是**此刻**：现在是 0 还是 1、多久以前。
它们答不出顺序问题——一个服务连着两次发布都红，中间有人回滚过一次又发了新版，
两块 stat 只看得到最后那个红（或绿），**过程全丢了**。

值班要判断的其实是顺序：

1. 先红了（坏版本上了）；
2. 多久之后被撤（有人管了没）；
3. 撤完有没有再发一版通过的（问题真解决了没）。

这三步在时间轴上一排就是一条可读的线，比对着两个数字反复刷新强。所以加一块
state-timeline 面板：「发布 / 回滚时间线」。

## 2. 面板怎么画

`deploy/monitoring/grafana/provisioning/dashboards/athena-runtime.json`，接在「最近发布」行后面（id 28）。

| 元素 | 查询 | 颜色 |
| --- | --- | --- |
| 冒烟背景 | `max by (service) (athena_release_smoke_ok{job=~"$job"})` | 1 绿「通过」/ 0 红「失败」 |
| 回滚标记 | `(time() - max by (service) (athena_release_rollback_timestamp{job=~"$job"})) < bool 600` | 1 蓝「回滚」/ 0 透明 |

几个刻意的选择：

- **`< bool 600` 而不是直接画时间戳**。`athena_release_rollback_timestamp` 是个一直存在的 Gauge，
  直接画它等于画一条斜线，看不出「哪一刻发生过回滚」。用「距现在不到 10 分钟」把它变成一个
  只亮 10 分钟的标记块——10 分钟和 `AthenaReleaseRollbackOverdue` 的 `for: 5m` 同量级，肉眼能对上。
- **`bool` 而不是普通比较**。普通比较在没有样本时返回空，state-timeline 会留一段空白；
  `bool` 保证有序列时永远返回 0 或 1，空白只出现在「这个服务从来没有回滚记录」的正常情况。
- **映射按图例前缀分流**（`byRegexp: "冒烟 .*"` / `"回滚 .*"`）。同一块面板里两种语义的 0 不能共用一套颜色：
  冒烟的 0 是「失败」（红），回滚标记的 0 是「这会儿没回滚」（透明）。
- **不画「刚发布」标记**。发布的时间点已经在冒烟背景的颜色切换处（红↔绿翻转就是发布时刻），
  再叠一层只会让图例变长；真要精确时间，上面那块「多久以前」和 `GET /release/history` 更直接。

## 3. 怎么读

- **一整条绿**：最近一次发布通过，正常。
- **红块 → 蓝块 → 绿块**：坏了、撤了、再发一版好了。教科书式收尾。
- **红块 → 蓝块 → 还是红**：撤了但没发新版。`AthenaReleaseSmokeFailed` 会一直响，这是设计如此。
- **红块一直不变蓝**：没人回滚。静默到期后 `AthenaReleaseRollbackOverdue` 会叫。
- **红块之后直接变绿、没有蓝**：有人直接覆盖发布修好了，没走回滚。也合理，不必补记录。

## 4. 不做

- 不加「回滚次数」stat：次数不是决策依据，顺序才是；真要统计查 `release_record` 里 `kind='rollback'` 的行。
- 不把发布单路径画进面板：路径是标签杀手（见 [发布回滚超时](release-rollback-overdue.md) 第 3 节），
  面板只给入口，细节点 `GET /release/last`。
- 不引 Grafana annotation：annotation 用的是「样本被采到的时刻」而不是「记录里的时间」，
  Gauge 常驻会让 annotation 连成一片，反而看不清。

## 5. 验收

- `python3 -m json.tool` 通过；面板 27 → **28** 个，`[monitoring]` 校验里面板引用的每个 `athena_*` 指标
  都能在代码里找到（`athena_release_smoke_ok`、`athena_release_rollback_timestamp` 都是 `ReleaseReportMetrics` 里声明的）。
- 面板类型 `state-timeline`、`gridPos` 完整、`datasource.uid=prometheus` 与 provisioning 一致；
  `job` 变量沿用看板级 `label_values(up, job)`，默认 All。
- 两条 expr 都能在真实 `/actuator/prometheus` 输出上求值：`smoke_ok` 恒有值，
  `rollback_timestamp` 在没有回滚记录时是 `NaN`（`< bool` 对它返回 0，不会把面板染蓝）。
