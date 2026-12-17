# 发布记录带「是谁发的」

## 问题

上一件把「操作人」写进了本地的发布单 / 回滚单，但**只有那一份文件里有**。真实场景里最先丢的就是这份文件：

- 发版在构建机上跑，单子在 `/tmp/athena-release-order-service.md`，机器回收或重启就没了；
- 换个人接手，`/release/history` 只告诉他「order-service 在 10:20 发过一版、冒烟红了」，不告诉他是谁发的；
- 想知道「这个服务最近都是谁在发」，只能一个个翻单子，翻不到就等于没有。

`release_record` 已经有 `request_no`、`image_tag`、`revision`、`ticket_path`，唯独没有「人」。

## 做法

`release_record` 加一列，两个上报接口加一个可选参数，把名字一路带到读口：

```
operator VARCHAR(128) NULL COMMENT '发版/回滚的人（release.sh 解析后的名字），可空'
```

- `POST /release/report?operator=zhang.san`、`POST /release/rollback?operator=zhang.san`；
- 落库后在 `ReleaseRecord` / `ReleaseHistoryItem` / `ReleaseRecordDetail` 三个读口都能看到；
- `release.sh` 上传时把已经解析好的名字带上（解析链在上一件，见 [谁发的](release-operator.md)）。

### 为什么存名字、不存「来源」

单子上写的是 `zhang.san（--operator）`，来源那一半是**给人看的判断依据**；库里存的是**这个人是谁**。

如果把 `--operator` / `git config` 这种来源也塞进库，就多一列，而这一列唯一用途是让人重新判断可信度——真到需要判断的时候，人会回来看单子或问人，不会拿 SQL 查。多一列换不来一次真实的查询，先不加。

代价要讲清楚：库里分不出「本人声明」和「`whoami` 猜的」。要分就得加列，等真有人按人做审计再说。

### 可空，且老调用方不受影响

- 列 `NULL`；老记录、老调用方不传就是 null，和加这一列之前完全一样；
- `release.sh` 解析不出名字（`未知`）时**不传**——存一个「未知」等于把四种完全不同的情况（没配、读不到、机器没身份、名字就叫未知）糊成一格，不如留空；
- Service 保留旧重载：`record(app, ticket, body)`、`record(app, ticket, image, revision, body)`、`recordRollback(app, ticket, rolledBackTo)`、`recordRollback(app, ticket, rolledBackTo, image, revision)` 全部继续可用，内部委派 null。

### 校验与别的字段一个口径

`operator` 走和 `ticketPath` / `revision` 同一套：`trim` → 空白当没给 → 长度 >128 报 400 → 含控制字符报 400。

原因和那两个字段一样：超标就是 MySQL 的 `Data too long` → 500，脚本只会看到「上传失败」，不知道该删哪一项；错因得落在调用方身上。控制字符只可能是拼错或注入。

`VARCHAR(128)` 与 `MAX_OPERATOR_LENGTH = 128` 是同一条线，改一处要改两处。

## 不做

- **不按人聚合**：`/release/stats` 现在回答「发得顺不顺」，加 `byOperator` 是另一个问题（要不要按人比、比什么指标都没定）。有数据之后随时能加。
- **不加索引**：没有任何查询按 `operator` 过滤，加了只是多一份写放大。
- **不校验人是否存在**：没有人员目录，查了也会误伤外包和临时账号。
- 不动看板：Gauge 的标签只到 `application`，多一个人维度会让 series 数量翻几倍。

## 测试

1. `ReleaseReportServiceTest`：`operator` 前后空白被 trim；超 128 字符报 400；带换行报 400；不传落 null；`未知` 由脚本侧拦住（服务端不特判）。
2. `ReleaseReportIntegrationTest`：带 `operator=zhang.san` 上报 → `history` 与 `record?id=` 都读得到；不带 → 两处都是 null（老调用方行为不变）。
3. `release.sh --self-check` 剧本 21 追加两条：上报 URL 里带 `operator=zhang.san`（不是环境变量里那个 `ci.bot`）；只给环境变量时带 `operator=ci.bot`。

设计要点：这一列是**只读事实**，不参与任何判断——冒烟过不过、要不要告警，都不看它。所以测试只验「存得进、读得出、脏值拒收」，不验业务分支。