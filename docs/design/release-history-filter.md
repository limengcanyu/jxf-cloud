# 发布记录的过滤：按类型取回滚单，按时间窗取最近几次

## 1. 为什么做

[发布记录历史](release-history.md) 让 `/release/history` 能往回翻，但只有两个条件：
`application` 和 `limit`。两个真实场景用起来别扭：

- **复盘问「这个服务撤过几次」**。发布与回滚混在一页里，每条都要靠肉眼认 `kind`；
  一页 10 条里可能只有 1 条 rollback，翻三页才凑齐。
- **复盘问「这周发过几次」**。表只追加不清理，`limit=50` 拿到的是最近 50 条，
  不一定是「这周」——上周的红记录会把窗口挤满，还得自己比对时间。

两个都是**在查询里过滤**比「捞出来再筛」更该做的事：条件都在 `release_record` 的索引前缀上，
加进 WHERE 就走了索引，也不用把没用的行搬到应用里。

## 2. 接口

**`GET /release/history?application=&limit=&kind=&sinceHours=&image=`**

新增两个都可空的参数，和原有参数正交（`image` 是后加的精确匹配条件，见
[按镜像翻记录](release-history-image-filter.md)）：

| 参数 | 取值 | 不传 / 越界 |
| --- | --- | --- |
| `kind` | `release` / `rollback`，大小写不敏感 | 不传取两类；**拼错直接 400** |
| `sinceHours` | 正整数，单位小时，上限 720（30 天） | 不传或 `<=0` 不限；超上限夹到 720 |

`kind` 拼错为什么不像 `limit` 那样「按默认继续」：`limit` 取错只是多少几条，
`kind` 取错会让人以为**「这个服务没回滚过」**——把 `rollback` 敲成 `rollbak` 却拿到一页发布记录，
这个误判会直接误导复盘结论。宁可 400 让它改对。

`sinceHours` 则相反，采用和 `limit` 一致的「夹一下继续」：要 100 天是在要一段历史，
不是在犯语法错，给 30 天比报错有用。

```bash
# 这个服务回过几次滚（只要 kind=rollback）
curl -s "$BASE/release/history?application=order-service&kind=rollback&limit=20" | python3 -m json.tool

# 最近 24 小时发了几次、几次红
curl -s "$BASE/release/history?application=order-service&sinceHours=24" | python3 -m json.tool

# 两个一起：最近 7 天这个服务撤过几次
curl -s "$BASE/release/history?application=order-service&kind=rollback&sinceHours=168"
```

## 3. 实现要点

- **SQL 按需拼 WHERE**：`application` / `kind` / `finished_at >= ?` 三个条件用得上才拼，
  参数按同序进 `Object[]`。没有用「`(? IS NULL OR application = ?)`」这类写法——
  那种写法会让优化器放弃索引，而这三个条件都在 `idx_release_app_finished` / `idx_release_finished` 上。
- `sinceHours` 在服务层换算成 `Instant`（`Instant.now().minus(...)`），仓储只认「截止时刻」；
  换算留在服务层，单位与上限的规则就不必渗到 SQL 里。
- 上限 `MAX_HISTORY_SINCE_HOURS = 720`，理由和 `limit` 上限 50 一样：
  在线接口不是归档查询入口，更远的去查库。
- `kind` 归一化用 `Locale.ROOT` 转小写——土耳其语环境下 `ROLLBACK` 才不会变成 `rollbacı` 这种坑。

## 4. 不做

- 不加 `page` / offset 翻页：翻页需要稳定排序键与总数，两样都没有；真要导出直接查库。
- 不加 `orderId` / `requestNo` 过滤：那是「查一次具体发布」的需求，该由 `GET /release/last` 与
  构建机上的报告文件承担，塞进历史接口只会让它变成万能查询。
- 不加 `from`/`to` 双时间点：`sinceHours` 覆盖「最近 N 小时」这个真实问题；
  要精确区间的人本来就在查库。
- 不改表结构：`kind` 与 `finished_at` 都已有（前者在 `release_record` 里，后者有索引），
  不为了过滤新增索引——`kind` 基数只有 2，单独建索引不如让 `application + finished_at` 前缀先过滤。

## 5. 验收

- 单测：`kind` 大小写归一、空白当不传、拼错 400 且不落库；`sinceHours` 非正数不限、
  N 小时按 N 小时算、超上限夹到 720（用 `ArgumentCaptor` 抓换算出的截止时刻比对）。
- 集成测试（真实 MySQL）：发布 + 回滚交替时 `kind=rollback` 只回滚滚那条、`kind=RELEASE` 只回发布的；
  `sinceHours=1` 裁掉 6 小时前的记录、`sinceHours=0` 又全回来；`kind=deploy` 返回 400。
- 手册 `[runbook]` 段：新增的 curl 示例会被计入条数（19 → 20），端点速查表仍对得上。
- 全量 `./scripts/verify.sh --no-k8s` 全绿（alert 模块 48 → 52 用例）。
