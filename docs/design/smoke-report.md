# 冒烟结果留痕：给每次发布留一份 JSON

## 1. 为什么做

`smoke.sh` 现在只在终端打 `[ok]` / `[FAIL]`，关掉窗口就没了。发布出问题时能拿出来的
只有「我点了，是好的」和一张聊天截图——截图里没有时间、没有请求号、没有具体哪条断言红。

这一件让冒烟在跑的同时**写一份机器可读的记录**：`--report <文件>`，内容固定为一个 JSON。
`release.sh` 默认把它写到 `logs/release-<application>-<UTC 时间>.json`，
所以「这次发布冒烟过没过」变成仓库里可以 `cat`、可以进发布单、可以后续做统计的文件。

## 2. 记录内容

```json
{
  "startedAt": "2026-12-13T12:00:00Z",
  "finishedAt": "2026-12-13T12:00:03Z",
  "requestNo": "smoke-20261213T120000Z-12345",
  "orderId": "1001",
  "targets": {"order": "http://127.0.0.1:8011", "stock": "http://127.0.0.1:8031", "prometheus": "..."},
  "assertions": {"passed": 11, "failed": 0},
  "ok": true,
  "results": [{"result": "ok", "detail": "下单 code = 0"}, {"result": "fail", "detail": "..."}]
}
```

- `orderId` 与 `requestNo` 是排障入口：拿着它们能直接找到那一单、那一批库存扣减记录；
- `results` 保留每条断言的原文，失败时不用回翻终端；
- 失败也写：先写文件再返回退出码，所以失败报告同样落在目录里；
- `targets` 只写给了的地址，没给的不出现——避免记录里出现一堆空字符串假装查过。

## 3. 与发布编排的配合

`release.sh` 新增 `--report-dir`（默认仓库下 `logs/`），冒烟调用固定带
`--report logs/release-<application>-<UTC>.json`；成功时打印路径，失败时也打印，
提醒「这份报告要和回滚记录放在一起」。

`logs/` 加进 `.gitignore`：报告是运行产物，不进版本库，但目录名固定、位置可预期。

## 4. 约定

- 报告只由冒烟写，`release.sh` 不二次加工，避免两份格式；
- JSON 用 python 的 `json.dump` 生成，不手拼字符串（断言文本里有引号、括号）；
- 报告写入失败算一条失败断言：没有记录的冒烟等于没跑；
- `--report` 缺省不写文件，交互式手动冒烟不强制留痕。

## 5. 验收

- `./scripts/smoke.sh --self-check`：好桩报告 `ok=true`、`failed=0`；坏桩报告 `ok=false`、`failed>=1`（13 条自检断言）；
- `./scripts/release.sh --self-check`：冒烟调用参数里含 `--report .../logs/release-order-service-...json`（16 条自检断言）；
- 本地真跑一次 `./scripts/smoke.sh --report /tmp/x.json ...`（服务不可达）也要落一份 `ok=false` 的报告；
- `[smoke]`、`[release]` 两段随 `./scripts/verify.sh --no-k8s` 一起跑。
