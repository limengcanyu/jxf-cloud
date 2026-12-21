# 环境与触发：从单子进到库里

## 1. 问题

`- 环境：athena-prod（ns=athena）` 与 `- 触发：ci/gitlab#1234` 现在只写在本地那张 `.md` 单子上
（[环境写进单子](release-ticket-environment.md)、[触发进单子](release-trigger.md)）。
单子是给人看的，会被贴进工单、发到群里，但它回答不了这几类问题：

- 「staging 这一周红了几次？」——`/release/history` 只认 `application` / `kind` / `image` / `operator`，
  环境不在库里，没法按环境拉一段。
- 「这条 pipeline 最近发的几次过没过？」——触发同样不在库里。
- 换台机器、单子丢了，环境与触发就只剩「当时那个人记得」。

`operator` 已经走过同一条路（[记录里带人](release-operator-record.md)、[历史按人筛](release-history-operator-filter.md)），
环境与触发照同一套口径补齐即可。

## 2. 改法

### 2.1 表

`docs/sql/alert.sql` 的 `release_record`，在 `operator` 之后加两列：

```
environment  VARCHAR(120) NULL COMMENT '发布/回滚所在环境（kubectl context 名），可空'
trigger_note VARCHAR(200) NULL COMMENT '这次是怎么发起的（CI pipeline / cron / 一条命令），可空'
```

列名用 `trigger_note` 而不是 `trigger`：`TRIGGER` 在 MySQL 里是保留字，`alert.sql` 会被整份执行，
少一处反引号就会在某个 MySQL 版本上炸。

### 2.2 写入

`POST /release/report` 与 `POST /release/rollback` 各多两个可选查询参数 `environment`、`trigger`，
与 `ticketPath` / `image` / `revision` / `operator` 并列，`ReleaseReportService` 里统一归一化：

- 前后空白 trim；trim 后为空即 `null`（老调用方不传就是 `null`，不是空串）。
- 超长（环境 120、触发 200）与控制字符（`\n` / `\t` 等）各报 `400`，在落库之前拦下——
  否则真库会把它兜成 `Data too long` 的 500，和当初 `requestNo` 那个坑一样。
- 内容不折叠、不截断：库里存的是**调用方给的原文**（截断是脚本写单子时的事，120 字那条规则只作用于单子）。

### 2.3 读

- `GET /release/history` 多两个过滤条件 `environment`、`trigger`，都是精确匹配；不传或空白即不过滤。
- `GET /release/history`、`GET /release/record?id=`、`GET /release/last` 的响应里带上这两个字段。
- 老记录这两列是 `NULL`，任何 `environment=` / `trigger=` 都查不到它们——和 `operator` 同一口径：
  「当时没记」不该被算进某一个环境的账上。

## 3. 为什么不做

- **不加索引**：`release_record` 是「每次发布一行」的量级，`operator` 也没加索引，加了反而多一份要维护的东西。
- **不做模糊/多值匹配**：环境名与触发串都是人写得出来的短串，模糊匹配会让「athena-prod」和
  「athena-prod-canary」混在一起；要多值就查两次。
- **不加新端点**：过滤条件长在既有 `history` 上，`/release/records-by-environment` 这种端点只会让调用方多记一个地址。

## 4. 存量库

```sql
ALTER TABLE release_record
    ADD COLUMN environment  VARCHAR(120) NULL COMMENT '发布/回滚所在环境（kubectl context 名），可空' AFTER operator,
    ADD COLUMN trigger_note VARCHAR(200) NULL COMMENT '这次是怎么发起的（CI pipeline / cron / 一条命令），可空' AFTER environment;
```

加完重启 `athena-alert-service`；老记录的这两列是 `NULL`，读口是 `null`，不影响任何既有查询。

## 5. 脚本侧（同批做完）

`scripts/release.sh` 的 `upload_report` 与 `upload_rollback` 各自在 `&operator=` 之后补两项：

- `&environment=`：取 `kubectl config current-context`，trim 后为空或等于「未知」就**不传**
  （库里留 `null`，比攒一列「未知」诚实）；`--dry-run` 下不读 context，预演仍然一个外部命令都不执行。
- `&trigger=`：用单子上那句清洗后的值（换行→空格、压空白、超 120 字截断）。上报用原文是不行的：
  服务端对控制字符与超长一律 `400`，会把整条报告挡在门外，这个代价比库里字符串短一点大。

两项都过 `url_encode`（`python3 urllib.parse.quote(safe="")`，缺 python3 时退化成不编码）。
`#` 不编码的后果很具体：`ci/gitlab#1234` 里 `#` 之后会被当成 fragment 截掉，服务端只收到 `ci/gitlab`。

「读 context」与「清洗触发」收在 `prepare_labels`（幂等：有值就不重算），写单子与上报共用同一份，
不会出现「单子上写 staging、库里记 prod」这种自相矛盾。

自检第 38 种剧本钉住：`&environment=athena-prod`、`&trigger=ci%2Fgitlab%231234` 都在；
读不到 context 时 `&environment=` 出现 0 次；不给 `--trigger` 时 `&trigger=` 出现 0 次；
回滚上报同样带这两项，且不多发一条 `/release/report`。
