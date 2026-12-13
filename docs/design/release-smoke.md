# 发布后冒烟：三分钟确认「这版没把主链路弄坏」

## 1. 为什么做

发布流程现在是：`silence.sh start` → 滚动重启 → 人工点几下 → `silence.sh stop`。
中间那「点几下」没有任何记录：点没点、点了哪几个、看到什么算过，全凭当时那个人。
发布出问题时，最常见的争论就是「我点了，是好的」和「我一上来就是 500」。

这一件做 `scripts/smoke.sh`：一条命令按固定顺序验主链路，每步给 `[ok]` / `[FAIL]`，
失败时直接给出下一步该看哪里（看板、端点、拒绝原因）。它不替代监控，
职责只有一条：**给这次发布留一份可复现的「过/不过」记录**。

## 2. 冒烟什么、为什么是这几步

| # | 步骤 | 断言 | 为什么必须有 |
| --- | --- | --- | --- |
| 1 | 订单服务健康 | `GET /actuator/health` 的 `status=UP` | 进程起来但 DB/Redis 没连上时 health 是 `DOWN`，比端口通更有信息量 |
| 2 | 库存服务健康（给了 `--stock` 才查） | 同上 | 下单依赖库存，库存没起来单看订单健康会误判 |
| 3 | 下单 | `code=0`、`data.orderId>=1`、`data.duplicated=false` | 主链路：订单 → 库存 → 落库 |
| 4 | 同一 `requestNo` 重发 | 同一个 `orderId`、`data.duplicated=true` | 幂等是发布期间最容易坏的东西（重试、网关重放）；只验「能下单」验不出来 |
| 5 | 库存侧对账（给了 `--stock` 才查） | `POST /stock/deduct` 用 `deductNo=order-<orderId>` 返回 `applied=false` | 证明订单那一单**真的**扣过库存，而且幂等键对得上；返回 `applied=true` 说明订单没扣、冒烟自己在扣，是更严重的错 |
| 6 | 5xx（给了 `--prometheus` 才查） | `sum(increase(http_server_requests_seconds_count{status=~"5.."}[10m])) == 0` | 前五步都绿但后台在报 500 的情况真实存在；这条把「看不到的坏」也拦下来 |

不做的事：不查积分入账（异步，等 Kafka 会让冒烟从 3 秒变 30 秒；积分有独立的对账与过期任务兜底）、
不查网关路由表（`/actuator/gateway-routes` 是诊断端点，发布时不该依赖它）、不写数据库（冒烟只读 + 下一单，
下出来的单是真实数据，靠 `requestNo` 前缀 `smoke-` 识别）。

## 3. 自检模式（`--self-check`）

冒烟脚本最难验的是它自己：没有一套完整环境时，「脚本逻辑对不对」没法证明。
所以内置 `--self-check`：起一个本地 python 桩（只实现冒烟用到的三个接口），
先用「好桩」跑一遍必须全绿，再用「坏桩」（`/order/placeOrder` 返回 503）跑一遍必须红且退出码 1。
桩的幂等行为按 `requestNo` 记在内存里，和真服务同构。

CI 里跑 `./scripts/smoke.sh --self-check` 就能守住脚本本身；真环境跑 `--order/--stock/--prometheus`。

## 4. 约定

- 只依赖 `curl`、`python3`，不引新库；
- 失败时的提示写「下一步看什么」，不写「请检查服务」这种废话；
- 退出码：全过 0，任一断言失败 1，参数错误 2；
- `requestNo` 用 `smoke-<UTC 时间戳>`，同一秒重复执行会撞幂等键（这是对的：撞上时第 3 步会返回 `duplicated=true` 并红，
  提示里写明换个时间或清掉那条订单）。

`--report <文件>` 落一份 JSON 记录（失败也写），格式与用途见 [冒烟报告](smoke-report.md)。

## 5. 验收

- `./scripts/smoke.sh --self-check`：好桩 11 条断言全绿、退出 0；坏桩至少 1 条红、退出 1；报告断言 4 条（好桩 `ok=true/failed=0`、坏桩 `ok=false`）；
- `bash -n` 通过；`--help` 退出 0 并打印用法；缺 `--order` 时退出 2 并提示用法。
