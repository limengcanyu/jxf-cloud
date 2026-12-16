# 按镜像翻发布记录：这个 tag 到底发过几次

有了 `image_tag` 之后，值班最常见的问题从「最近一次发布什么结论」变成：

> 「`registry/athena/order:1.4.0` 这个镜像上线几次了？每次都过了吗？」

现在的 `GET /release/history` 只能按服务、类型、时间窗翻，答案只能靠人眼看 `imageTag` 一列——
一屏 10 条时还行，找一个跨了三天的 tag 就得反复调 `limit`/`sinceHours`。

这一件加一个 `image` 条件。

## 1. 参数

```
GET /release/history?image=registry%2Fathena%2Forder%3A1.4.0
GET /release/history?application=order-service&image=registry%2Fathena%2Forder%3A1.4.0&kind=release
```

- **精确匹配** `image_tag`，大小写敏感（镜像引用本来就区分大小写，退化成模糊匹配会给出错误答案）；
- `trim` 后为空按「没传」处理（和 `application` 一致，不报错）；
- ≤512 字符、拒控制字符——和上报时 `image` 用同一个校验函数（`optionalImage`），
  一套口径：能存进去的才查得出来，存不进去的查询时就 400；
- 可以和 `application` / `kind` / `sinceHours` / `limit` 任意叠加（SQL 里是 `AND`）。

## 2. 两个刻意的取舍

- **不做前缀或模糊匹配。** `repo:1.4` 与 `repo:1.40` 只差一个字符，前缀匹配会把人引到错误版本上；
  需要「这个仓库都发过什么」的正确做法是先按 `application` + `sinceHours` 翻，再在结果里看。
- **不加索引。** 这张表是「每次发布一行」，一年也就几千行，全表扫几毫秒；`image_tag` 最长 512，
  建普通索引占空间、建前缀索引又只能支持前缀查——而我们已经决定不支持前缀查了。

## 3. 老数据

`image_tag` 是这一版才加的列。加列之前写进去的记录这一列是 `NULL`，任何 `image` 条件都匹配不到它们
（不是「匹配不到就报错」，就安静地查不到）。想按镜像查历史，只有「加列之后发生过发布」的那部分能查，
`/release/last` 仍能看最新一条的版本。

## 4. 落点

- `ReleaseReportController.history` 多一个可选 `@RequestParam image`；
- `ReleaseReportService.history(application, limit, kind, sinceHours, image)`，保留四参重载给其它调用方；
- `ReleaseReportRepository.findHistory(..., image)` 在条件列表里多一项，仍走「用到才拼」的写法。

## 5. 验收

- 单测（`ReleaseReportServiceTest`）：`image` 含换行/制表符 → `400`；超 512 → `400`；空串当未传
  （repository 收到 `null`）；正常值原样透传（大小写、`@sha256:` 长串不折叠）。
- 集成测试（`ReleaseReportIntegrationTest`，真 MySQL + 真 HTTP）：三条不同镜像的发布 + 一条不带镜像的，
  `?image=<第二个>` 只回那一条且带正确的 `imageTag`；叠加 `&kind=release` 仍只有它；
  不存在的镜像 → `data` 为空数组而不是报错；`image` 带换行 → `code=400`。
- 文档：`docs/runbook.md` 第 9 节的端点说明补 `&image=`（curl 示例数不变，只加参数）。