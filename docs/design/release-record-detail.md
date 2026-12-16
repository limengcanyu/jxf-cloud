# 单条发布记录详情：按 id 取回整份冒烟报告

`/release/history` 一页十行，每行只够回答「这次过没过、红了几条」——不带 `report_json`，
因为十份原文会把响应撑到几百 KB。原文只有 `/release/last` 给，且**只给最近一条**。

于是复盘的断层在这里：

> 周二那单红了，`failed=2`。红的是哪两条？是网关 5xx 还是库存对不上？
> 最新的这单是绿的，`/release/last` 给的已经是它的报告了。

`report_json` 存了、写了、谁也没法按需读。这一件把读取口补上。

## 1. 接口

**`GET /release/record?id=`**

| 参数 | 取值 | 不传 / 越界 |
| --- | --- | --- |
| `id` | 正整数，`release_record.id` | 不传或 `<=0` → `code="400"` |

```json
{"code":"0","message":"ok","data":{
  "id":42,"application":"order-service","kind":"release",
  "startedAt":"2026-12-14T09:29:00Z","finishedAt":"2026-12-14T09:30:12Z","ok":false,
  "requestNo":"R-20261214-3","orderId":"SO-77201","passed":5,"failed":2,
  "ticketPath":"docs/release/2026-12-14-order.md","imageTag":"registry/athena/order:1.4.0","revision":"43",
  "receivedAt":"2026-12-14T09:30:13Z",
  "reportJson":"{\"checks\":[{\"name\":\"gateway 5xx\",\"ok\":false,\"detail\":\"5xx=17\"}]}"}}
```

`reportJson` 是**上传时的原样**（`report_json` 列，服务端不解析、不改写、不重排键序）——
报告就是证据，服务端碰一下就少一分可信。

## 2. 配套：`/release/history` 每行带 `id`

详情接口单独存在没用，得能从历史里点到它。`ReleaseHistoryItem` 补第一个字段 `id`：

```json
{"id":42,"application":"order-service","kind":"release","finishedAt":"2026-12-14T09:30:12Z","ok":false,
 "requestNo":"R-20261214-3","orderId":"SO-77201","passed":5,"failed":2,
 "ticketPath":"docs/release/2026-12-14-order.md","imageTag":"registry/athena/order:1.4.0","revision":"43",
 "receivedAt":"2026-12-14T09:30:13Z"}
```

流程因此闭环：`history` 看哪条红 → 拿 `id` → `record?id=` 看原文。
`/release/last` 返回的 `ReleaseRecordDetail` 同样带上 `id`（它原本就有全部字段，只差这个）。

## 2.1 第二个入口：按 `requestNo` 取

`id` 是「我先查了 history」的用法。但值班手上往往**没有** id：冒烟输出里是
`requestNo=smoke-1728899-3`，工单里抄的是订单号，人不会为了一条记录先去翻 history。

**`GET /release/record?requestNo=smoke-1728899-3`**

| 参数 | 取值 | 不传 / 越界 |
| --- | --- | --- |
| `id` | 正整数 | 与 `requestNo` **二选一** |
| `requestNo` | 冒烟报告里的请求号，≤128，拒控制字符，空白当没传 | 与 `id` 二选一 |

- 两个都给 → `400`（「只能给一个」）：`id` 命中 A、`requestNo` 命中 B 时按谁都是猜；
- 两个都不给（或 `requestNo` 是空白）→ `400`「`id` 或 `requestNo` 至少给一个」；
- **同一 `requestNo` 有多条**（重发、补传过）时取 `received_at` 最新的那条
  （再按 `id` 兜底，`received_at` 撞秒时顺序才稳）：问的是「最近一次这个请求号的结论」；
- 回滚记录没有 `requestNo`（该列为 `NULL`），所以按它查永远查不到回滚单——这是对的，
  回滚本来就不是一次冒烟；
- 查不到 → `404`「没有这个 requestNo 的发布记录」（与按 `id` 的 `404` 文案分开，好定位）。

## 3. 口径

- **`id` 与 `requestNo` 不许同时给**：两个坐标各自能命中不同的行，同时给等于让服务端猜。
  想「确认这条就是这个请求号的」就分两次查，别让一次请求有两个答案。
- **按 id 而不是按「服务 + 时间」**：`finished_at` 只到毫秒，同一秒并发两张单（手工补发、
  重复上报）时间定位不到唯一一条；`id` 是自增主键，天然唯一，不需要再拼条件。
- **缺 id / id 非正数 → `400`，不是 `404`**：「你没给 id」和「这条不存在」是两回事，
  混成一个码，调用方分不清是自己写错了还是记录被清理了。找不到才是 `404`。
  因此参数类型用 `Long`（不传即 `null`），不能交给框架的默认值兜。
- **不按 `application` 过滤**：`id` 全局唯一，再加一个 `application` 只会让人怀疑
  「是不是跨服务的记录查不到」。这是内网只读接口，不做租户隔离。
- **不加分页 / 不做批量**：一次要一条。要看清单用 `history`，要看汇总用 `stats` / `versions`。
- **`report_json` 仍不进 `history`**：这条约束没变，理由也没变（一页十份原文几百 KB）。
- **`ReleaseRecord`（上报的返回体）也带 `id`**：这一点后来改了。原本的理由是「回执只是一次写入的确认」，
  但 `release.sh` 上传完要把「这次报告在哪」打给人看，而 `/release/last` 按 `finished_at` 排序——
  补传一份时间早的报告时它会指向别人。回执自带主键才能拼出「就是这一份」的地址
  （见 [报告原文的地址](release-report-pointer.md)）。

## 4. 实现要点

- 仓储：`DETAIL_COLUMNS = "id, " + COLUMNS + ", report_json"`，`HISTORY_COLUMNS = "id, " + COLUMNS`；
  `findLatest` 等走 `ReleaseRecord` 的查询仍用原 `COLUMNS`，返回体形状不动。
- 仓储新增一条 `findDetailById(long id)`：`SELECT DETAIL_COLUMNS … WHERE id = ?`，`queryForList` 取首行，
  空则 `Optional.empty()`（和 `findLatestDetail` 同一种写法，不引 `queryForObject` 的异常分支）。
- 服务：`detail(Long id)` —— `null` 或 `<=0` 抛 `ReleaseReportException("400", "id 必须是正整数")`；
  查不到抛 `("404", "没有这条发布记录")`。校验放服务层，和其它接口的 `requireApplication` 一致。
- 控制器：`GET /release/record`，`@RequestParam(value = "id", required = false) Long id`；
  类注释从「八个接口」改「九个接口」。

## 5. 验收清单

1. `ReleaseReportServiceTest`：`detail` 命中时原样返回（含 `reportJson` 与 `id`）；
   `null` / `0` / `-1` → `400` 且不碰仓储；查不到 → `404`。
2. `ReleaseReportServiceTest`：`history` 每行带 `id`（透传仓储，不乱编）。
3. `ReleaseReportIntegrationTest`：真库真 HTTP —— 上报一条失败报告（带原文），
   `GET /release/history?application=order-service` 取到非空 `id`，
   用它 `GET /release/record?id=` 拿回的 `reportJson` 与上传原文逐字相等；
   `id=999999` → `404`；`id=0` → `400`；`id=abc` → 框架 `400`（不作为用例断言）。
4. `verify.sh --no-k8s` 全绿，`[docs]` 数字对账不变（本件不加 curl 示例，runbook 只多一段说明）。
5. 文档同步：`docs/design/README.md` 索引、`docs/runbook.md` 第 9 节、`README.md`、`TESTING.md`。
