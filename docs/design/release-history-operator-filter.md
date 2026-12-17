# 历史里按人筛

## 问题

上一件把 `operator` 落进了 `release_record`，`/release/history` 和 `/release/record` 都能看到「谁发的」。但**只能看到，不能筛**：

- 「order-service 最近都是谁在发」——得把最近 50 条全拉下来，人眼数；
- 出了问题问「我发的那版是不是红了」——只能一页页翻，翻到自己的名字为止；
- 按镜像能筛（`?image=`）、按类型能筛（`?kind=`）、按时间窗能筛（`?sinceHours=`），偏偏人不行。

数据已经在库里，缺的只是一个 `WHERE`。

## 做法

`GET /release/history` 加一个 `operator` 参数，与 `image` 完全同构：

```
GET /release/history?application=order-service&operator=zhang.san
GET /release/history?application=order-service&operator=zhang.san&kind=release
GET /release/history?application=order-service&operator=zhang.san&image=registry/athena/order:1.4.0
```

- 精确匹配 `operator = ?`，大小写敏感（`Zhang.San` 与 `zhang.san` 是两个人，宁可查不到也不要把两个人混成一笔账）；
- 多个条件用 `AND` 拼，和现有条件互不影响；
- 校验走和上报同一个 `optionalOperator()`：`trim` → 空白当没传 → 超 128 报 400 → 含控制字符报 400。**读和写必须同一套**，否则会出现「写得进、查不出」。

### 为什么 NULL 不命中

`operator IS NULL` 的老记录（加这一列之前发的、或者脚本解析不出名字时没传的）不会出现在任何 `?operator=` 的结果里。

这是故意的：「不知道是谁发的」和「是 zhang.san 发的」是两件事。把 NULL 算进某个人的账上，等于替他认领了一次发布；把 NULL 当成「其他人的」也不行——那会让人误以为「除了我还有人发过」。查询给了答案，就不该替人补一个。

想看这些记录，不传 `operator` 即可（它们照常出现在全量列表里）。

### 不新建端点

没有做 `/release/history/by-operator` 那种东西：`history` 已经是「按条件取一段记录」的入口，多一个参数就是多一个条件；新端点只会让「同一份数据两条路径」分叉，以后每加一个筛选条件都要加一个端点。

## 不做

- **不做模糊匹配 / 前缀匹配**：`?operator=zhang` 不匹配 `zhang.san`。名字是标识符不是搜索词，模糊匹配在这个场景只会制造「以为查全了」的错觉。
- **不做多值**（`operator=a,b`）：真需要看两个人的，各查一次拼起来；多值参数会让「参数是不是空」的判定、校验、URL 长度一起变复杂，收益却只有省一次请求。
- **不加索引**：`release_record` 是「每次发布一行」的量级，`application + finished_at` 的索引已经足够把扫描范围收窄到很小，单加 `operator` 索引换不来可测的收益（和 `image` 同理）。
- **不动 `/release/stats`**：按人聚合是另一个问题（要不要按人比、比什么指标都没定），先有筛选再谈聚合。

## 测试

1. `ReleaseReportServiceTest.historyFiltersByOperator`：前后空白被 `trim`（两次相同值用 `times(2)`）、全空白当没传、与 `image` 同时给时两个条件都透传、换行与超长各报 400 且一次都不查库；另有既有的 `historyClampsLimit` / `historyNormalizesKind` / `historyFiltersByImage` 全部从 5 参重载迁到 6 参。
2. `ReleaseReportIntegrationTest.historyFiltersByOperator`：三条记录（`zhang.san` / `ci.bot` / 不带人）→ `?operator=zhang.san` 只回一条且不含 `ci.bot`、不含 `operator:null`；`?operator=ci.bot` 回另一条；空串不过滤（三条）；`operator` 与 `image` 都不匹配时 0 条；换行 400。
3. 有效性验证：把 Repository 里 `if (operator != null)` 改成 `if (false && ...)` → IT 那条红（`expected: <1> but was: <3>`）；还原后 IT 33、单测 48 全绿。

**踩到的坑**：IT 里拼 URL 不能用 `get("/release/history?operator=zhang%0Asan")`——`RestClient` 对字符串 URI 会再编码一次，`%0A` 变成 `%250A`，服务端收到的是字面量 `%0A`，校验根本触发不到，测试假绿。必须用 `UriComponentsBuilder` 构造 URI 对象。同理 `?operator=%20%20` 那条也测不了「全空白」——这条改由单测的 `trim` 断言覆盖，并在代码注释里写明原因。