# 发布单路径进监控：让「这次发布单在哪」跟结论存在一起

## 1. 为什么做

上一件让 `release.sh --ticket` 在本地写了一份发布单，但那份文件只活在构建机/笔记本的磁盘上：
换个班次、换台机器再问「那次发布冒烟红的发布单长什么样」，只能去翻机器或者聊天记录。
结论（`release_record`）、报告原文（`report_json`）都已经进库了，缺的只是「发布单在哪」这一个指针。

这一件把它补上：`POST /release/report` 多认一个可选的 `ticketPath`，落进 `release_record.ticket_path`，
`GET /release/last` 原样回显。**只存路径，不存内容**——发布单是给人读的 Markdown，
把正文塞进库里既撑大表，又要跟着模板改表，而结论与断言明细本来就在 `report_json` 里。

## 2. 接口变化

```bash
curl -X POST 'http://127.0.0.1:8085/release/report?application=order-service&ticketPath=logs%2Frelease-order-service.md' \
  -H 'Content-Type: application/json' --data-binary @logs/release-order-service-20261214T080000Z.json
```

- `ticketPath` 可选。不传就是 `null`（老调用方、手敲 curl 都不受影响）。
- 校验：去空白后最长 512 字符；含控制字符（换行、制表符等）直接 400——路径里出现换行只可能是拼错了。
- 不做「文件是否存在」的校验：alert-service 和构建机不是同一台机器，它没有资格判断这个路径对不对。
- `GET /release/last` 的 `data.ticketPath` 回显；`/release/history` 的摘要也带（只多一个短字符串，
  换来「最近几次各自的发布单在哪」一次看全，见 [发布记录历史](release-history.md)）。

## 3. 实现要点

- `release_record` 加一列 `ticket_path VARCHAR(512) NULL`（`docs/sql/alert.sql`），老库手工 `ALTER TABLE` 即可，
  没有默认值也没有索引：没人按路径查，只按它展示。
- `ReleaseRecordWrite / ReleaseRecord / ReleaseRecordDetail` 各加一个 `ticketPath` 字段，
  Repository 的 `INSERT` 与列清单同步；历史摘要的 `RowMapper` 不读它（多取一列不影响映射）。
- 校验放在 Service 里，跟 `application` 的六类拒绝同处一地：Controller 只负责把参数递进来。
- `release.sh` 只有在传了 `--ticket` 且非 `--dry-run` 时才拼 `&ticketPath=`，做 URL 编码（路径可能带中文或空格）。

## 4. 验收

- 单测：`ticketPath` 缺省为 `null`；超 512 字符 400；含换行 400；合法值原样落进 `ReleaseRecordWrite`；
- 集成测试（真实 MySQL + 真实 HTTP）：带 `ticketPath` 推报告 → 库里 `ticket_path` 有值、`/release/last` 与
  `/release/history` 都回显；不带 → 都是 `null`；
- 自检：`release.sh --self-check` 27 → 28 条（带 `--ticket` 时上传 URL 必须带 `ticketPath=`）；
- 演练 `release-report` 段 28 → 31 条（库里落到了发布单路径、`/release/last` 与 `/release/history` 都能取回同一个值）。
