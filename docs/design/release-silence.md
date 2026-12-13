# 发布静默（silence.sh）

## 1. 要解决的问题

滚动重启两分钟里，三类告警会同时响：

- `AthenaHttpServerErrorRateHigh`：实例下线瞬间 5xx 占比冲到 50% 以上；
- `AthenaConsumerStalled` / lag 类：消费者容器重启，成员数掉到 0；
- `AthenaOutboxPatrolStalled` 一类 if 依赖定时任务的：任务线程还没起来。

这些是「预期内的例外」，不是故障。但如果不处理，值班的人要在一堆假告警里翻真告警，
翻几次之后就学会「发布时段的告警不用看」——下一次真故障也被这么忽略掉。所以发布前静默、
发布后解除，是让告警可信的必要动作。

## 2. 用法与约束

```bash
export ALERTMANAGER_URL=http://127.0.0.1:9093     # 本机有多个 compose 时必填
./scripts/silence.sh start order-service --for 30m --comment "发 1.4.0"
./scripts/silence.sh list
./scripts/silence.sh stop order-service
```

| 决定 | 原因 |
| --- | --- |
| 只按 `application` 匹配，不问告警名 | 发布影响的是一个服务。按告警名静默要列十几条，漏一条就白静了；而且新加的告警天然被覆盖 |
| 默认 30 分钟、最长 4 小时，超过要 `--force` | 长期静默等于把告警关掉，且没人记得回来解除。4 小时是「一次发布 + 一次回滚」的上限 |
| `comment` 固定前缀 `[silence.sh]` | `stop` 只删自己建的，别人在 Alertmanager UI 上手工加的不动 |
| 不落本地状态文件 | 静默的事实来源是 Alertmanager 自己（`GET /api/v2/silences`），脚本重启/换机器都不影响判断 |
| 纯 python3 标准库发 HTTP | 少一个 `jq` 依赖；`curl + jq` 在 macOS 上还得先装 jq |

匹配器是 `application="<app>"`、非正则、`isEqual=true`。想静默多个服务就跑多次 `start`——
静默可以叠加，`stop` 会一次清掉该服务的全部。

## 3. 时间窗

| 阶段 | 动作 |
| --- | --- |
| 发布前 | `start <app> --for 30m`，把 `id` 记在发布单里 |
| 滚动重启 | 静默期内告警不发通知，但仍会出现在 Alertmanager UI 与 Grafana 上看得到（silenced 状态） |
| 冒烟 | 下单、查单、看板 5xx；冒烟通过 → `stop` |
| 冒烟失败 | **先回滚，再 `stop`**。静默留到回滚结束，否则回滚中的真异常会被吞掉 |
| 忘了 stop | 到期自动失效，最多多静 4 小时 |

## 4. 实现要点

`scripts/silence.sh` 三个子命令都直接打 Alertmanager v2 API：

| 子命令 | 请求 |
| --- | --- |
| `start` | `POST /api/v2/silences`，body 含 `matchers` / `startsAt` / `endsAt` / `createdBy` / `comment` |
| `list` | `GET /api/v2/silences`，只显示 `status.state == "active"` 的 |
| `stop` | `GET` 后按「active + comment 前缀 + matcher 匹配」筛出 id，再 `DELETE /api/v2/silence/<id>` |

几个容易写错的地方：

- **`endsAt` 必须是 UTC 的 RFC3339**（`2026-12-13T12:07:20Z`）。Alertmanager 不接受本地时间也不接受毫秒，
  脚本用 `datetime.now(timezone.utc)` 生成，打印给人看时才 +8 小时。
- **变量后紧跟中文要用 `${var}`**：`"当前 $duration（默认…"` 里 `$duration（` 会被 bash 当成变量名的一部分，
  `set -u` 下直接 `unbound variable` 退出。这类坑在中文文案里特别容易踩。
- **`stop` 不能只按 application 删**：`GET` 回来的静默可能是别人手建的，必须先看 comment 前缀。
- **默认地址 9093 会撞车**：本机若同时跑着别的 compose，`silence.sh` 会把静默建到别人的 Alertmanager 里。
  usage 里写明了先 `curl $ALERTMANAGER_URL/api/v2/status` 确认；演练里则永远显式传 `ALERTMANAGER_URL`。

## 5. 校验与演练

`[silence]`（`verify.sh`，纯本地、不联网）：

- `bash -n` 语法；
- 不带参数打印用法并退出 0、缺 application 退出 2；
- `--for 8h` 退出 2 且写明「最多静默 4 小时」、`--for 30x` 退出 2——**护栏必须在发请求之前**拦住，
  否则 CI 一跑就往真 Alertmanager 里写东西；
- 脚本确实走 `/api/v2/silences`、确实有 `MARK="[silence.sh]"`。

`drill.sh silence-window`（真容器、真 API、真 webhook 接收端，9 条断言）：

1. `--for 8h` 被拒（退出码 2 + 拒绝原因）；
2. `start order-service --for 3m` 输出「静默已生效」，`list` 能看到这条；
3. 清空接收端 → 注入 `AthenaOutboxDeadLetters @order-service` → 等 20s → **收到 0 字节**；
4. 注入同一条告警但 `application=point-service` → 30s 内收到 → 证明静默没一刀切；
5. `stop order-service` → 「已解除 1 条」→ `list` 为空；
6. 清空接收端 → 注入 `AthenaOutboxBacklog @order-service` → 30s 内收到 → 证明解除是真的。

第 6 步换 `alertname` 是有原因的：Alertmanager 的分组键是 `alertname + application`，
同一组的后续通知要等 `group_interval`（仓库配置 5 分钟）才会再发；换一个告警名就是新组，
`group_wait` 5 秒就能验证，不用把演练拖到 5 分钟。

## 6. 明确不做的

- 不做「按告警名静默」的参数：真要按名字静默，用 Alertmanager UI 手工建（并接受 `stop` 不会清它）。
- 不做定时静默（cron 里每天 2:00 自动静默）：那是「计划内维护窗口」，应由发布流水线在建发布单时触发，
  放在脚本里会变成「谁也不知道为什么每天这个点收不到告警」。
- 不做静默审批：4 小时上限 + comment 里写发布单号，比审批流更轻，也够追溯（`GET /api/v2/silences` 有 `createdBy`）。