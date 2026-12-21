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

## 5. 还没做（下一件）

脚本侧还没把这两项传上去：`scripts/release.sh` 里拼 `&operator=`、`&image=` 的那几处要补
`&environment=`（来自 `kubectl config current-context`，读不到就不传）与 `&trigger=`。
注意 `--trigger` 的自由文本可能含 `#`、`&`、`=`、`?`、`+` 与空格，直接拼进 URL 会被当成 fragment 截断，
必须先做百分号编码，并补一组自检剧本钉住「带 `#` 的触发在 `/release/history` 里查得回来」。
