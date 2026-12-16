# 发布单：把终端里的过程写成一份能贴出去的记录

## 1. 为什么做

`release.sh` 跑完只在终端里留下一屏输出：静默建了多久、rollout 等了多久、冒烟哪一步过的、报告传没传进监控。
发版的人要把这些贴进发布单或群里，只能手工复制、经常漏项——「静默到底撤了没有」「报告进没进监控」
恰好是最容易漏、又最要紧的两项。

这一件加 `--ticket <文件>`：发布结束（成功或失败）写一份 Markdown 发布单，
内容就是这次发布的事实：结论、deployment 与版本（镜像 + revision，读不到写「未知」）、版本变化（镜像换没换、是不是只是重启，见 [版本对比](release-version-diff.md)）、每步耗时与结果、冒烟报告路径、上传回执、失败时的下一步。

## 2. 用法与口径

```bash
./scripts/release.sh --application order-service --order http://127.0.0.1:8011 \
  --alert-url http://127.0.0.1:8085 --ticket logs/release-order-service.md
```

- 不传 `--ticket` 就什么都不写，行为和现在完全一样（不改变既有用法）。
- `--dry-run` 不写发布单：什么都没发生，写出来的只是一份计划，容易被当成记录。
- **失败也写**，包括「静默建不上」「rollout 失败」这些在冒烟之前就退出的分支——
  失败时那份才最需要贴出去。
- 发布单只写事实，不写判断：结论取「成功 / 冒烟没过 / 静默建不上 / rollout 失败 / 撤静默失败」，
  下一步直接从脚本已有的提示文案里取，避免两处口径漂移。

## 3. 内容

```markdown
# 发布单：order-service

- 时间：2026-12-14T08:00:00Z
- 结论：成功
- deployment：athena-order（ns=athena）
- 静默：30m（已解除）/ 冒烟失败时是「保留中」
- 冒烟报告：logs/release-order-service-20261214T075959Z.json（4821 字节）
- 报告上传：已进监控（http://127.0.0.1:8085/release/last?application=order-service）

## 步骤

| 步骤 | 耗时 | 结果 |
| --- | --- | --- |
| 1/6 建静默 | 1s | 成功 |
| 2/6 滚动重启 | 0s | 成功 |
| 3/6 等 rollout | 42s | 成功 |
| 4/6 冒烟 | 18s | 成功 |
| 5/6 上传报告 | 0s | 成功 |
| 6/6 撤静默 | 0s | 成功 |

## 下一步

发布完成，把这份文件和冒烟报告路径贴进发布单即可。
```

失败时「下一步」就是脚本原本打印的回滚步骤（`rollout undo` + `silence.sh stop`），一字不差。

## 4. 实现要点

- 步骤耗时用 bash 内建 `SECONDS`（整秒）算差值：发布是分钟级操作，秒级精度够用，
  引入 `date +%s%N` 只会让 macOS/Linux 两套写法打架。
- 步骤表用三个并列数组（`STEP_NAMES/STEP_SECS/STEP_RESULTS`），macOS 自带 bash 3.2 没有关联数组。
- 单一出口：`write_ticket <结论> <下一步>` 在每个 `return` 之前调用一次，避免「某个分支忘了写」。
- 发布单不写进 `logs/` 的固定文件名——路径由调用方给，避免覆盖上一次的发布单。
- 路径同时以 `&ticketPath=` 上报（URL 编码），alert-service 存进 `release_record.ticket_path`，
  `GET /release/last` 能回显——换台机器也知道这次发布单在哪（见 [发布单路径进监控](release-ticket-path.md)）。

## 5. 验收

- `release.sh --self-check`：21 → 27 条，新增「成功剧本写了发布单」「结论=成功」「发布单里有冒烟报告路径与步骤耗时」
  「失败剧本的发布单结论=冒烟没过」「dry-run 不写发布单」；
- 演练 `release-report` 段用 `--ticket` 跑两遍（25 → 28 条断言），验成功剧本的发布单结论=成功且带冒烟报告路径、失败剧本的结论=冒烟没过；
- 手册第 9 节补一句：发布完把 `--ticket` 生成的发布单贴进发布单/群，别贴终端截图。
