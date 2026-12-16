# 报告里的两个自由字段：写入侧也要挡住

`POST /release/report` 的 `application`、`ticketPath`、`image`、`revision` 都有一档长度与控制字符校验，
唯独 `requestNo` 与 `orderId` 只 `trim` 就进库 —— 它们来自**报告体**，而报告体是构建机上的脚本写的，
也可以是人手工 `curl` 补的。

后果很具体：`request_no VARCHAR(128)`、`order_id VARCHAR(64)`，超一位 MySQL 抛
`Data too long for column 'request_no'`，被全局异常处理器兜成 `500`，脚本只看到「上传失败」，
既不知道是哪个字段太长，也不会去删那一行（因为压根没写进去）。

## 1. 规则

| 字段 | 上限 | 依据 | 超限 / 含控制字符 |
| --- | --- | --- | --- |
| `requestNo` | 128 | `request_no VARCHAR(128)`，与查询侧 `MAX_REQUEST_NO_LENGTH` 同一档 | `code="400"`，不落库 |
| `orderId` | 64 | `order_id VARCHAR(64)` | `code="400"`，不落库 |

- 空白（含全空白）仍然当「没填」，存 `NULL` —— 与已有的 `startedAt` 等可缺字段一致；
- 控制字符（`\n`、`\t`…）一律拒：它们只能是脚本拼接出错或有人在塞脏数据，
  放进 `request_no` 之后会让人按 `?requestNo=` 永远查不到；
- **写入侧与查询侧用同一个 `requestNo` 规则**（同一个方法），否则「写得进去、查不出来」这种
  自相矛盾的组合迟早出现；
- `orderId` 没有查询入口（现在按订单号查没有需求），但仍然要卡长度：它照样进列。

## 2. 为什么现在才补

前面几件都在补「读」：`history` / `stats` / `versions` / `record`。写入侧一直是
`application` 一个字一个字校验过来的，`requestNo` 与 `orderId` 是从报告体里「顺手」取的，
当时报告体只有自己脚本写，长度天然可控。现在多了两条入口（`release.sh` 补传、手工 `curl`），
假设不成立了。

## 3. 实现要点

- `ReleaseReportService.optionalRequestNo`：由「仅查询用」改为**写入与查询共用**，javadoc 写明；
  `MAX_REQUEST_NO_LENGTH = 128` 保持不变（正好等于列宽）。
- 新增 `optionalOrderId` 与 `MAX_ORDER_ID_LENGTH = 64`，形态与 `optionalImage` 一致。
- `record(...)` 里 `trim(report.requestNo())` / `trim(report.orderId())` 换成这两个方法；
  `ReleaseRecordWrite` 与返回的 `ReleaseRecord` 都取校验后的值（回执里看到的就是库里那份）。

## 4. 验收清单

1. `ReleaseReportServiceTest`：`requestNo` 129 字符 → 400 且 `insert` 一次都没调；
   `orderId` 65 字符 → 400；两者带 `\n` → 400；合法值落库是去空白后的原文。
2. `ReleaseReportIntegrationTest`：真库真 HTTP —— `requestNo` 129 与 `orderId` 65 各返回 400 且表里 0 行；
   128 字符的 `requestNo` 能落库，并可用 `?requestNo=` 原样查回（写入/查询同档）。
3. `verify.sh --no-k8s` 全绿；`[docs]` 数字对账不变。
4. 文档同步：`docs/design/README.md` 索引、`docs/runbook.md` 第 9 节、`README.md`、`TESTING.md`。
