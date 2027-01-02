# 网关白名单命中计数（`athena.gateway.auth.whitelisted`）

## 1. 问题

网关的 `athena.gateway.auth.whitelist` 是一串 Ant 风格路径，默认七条（`/user/login`、`/actuator/**`、`/v3/api-docs/**`、`/*/v3/api-docs/**`、`/doc.html`、`/webjars/**`、`/favicon.ico`）。这份名单只会变长：

- 为了排障临时放开某条路径，事后没人记得撤（例如 `/order/**`）；
- 文档站、监控探针的路径随框架升级变化（Springdoc 换前缀），旧条目变成死配置；
- 谁在用哪条，全靠猜。

名单放开的代价是**真正的安全问题**：命中白名单 = 不校验 token，而且下游服务信任网关传下来的身份头。所以「哪条规则真被用到」必须可观测，否则没法清理。

## 2. 口径

| 决定 | 值 |
| --- | --- |
| 指标 | `athena.gateway.auth.whitelisted`（Counter，Prometheus 里 `..._total`） |
| 标签 | `pattern`，值是**配置项本身**（如 `/actuator/**`），不是请求路径 |
| 计数点 | 请求命中白名单、放行之前 |
| OPTIONS 预检 | **不计数**（见下） |
| 401/500 拒绝 | 不计数（本来就没命中白名单） |
| 是否告警 | 不告警，纯清理依据 |

**为什么标签用配置项而不是请求路径**：请求路径是无界基数，`/order/1001`、`/order/1002`… 每条一个新 series，几天就把 Prometheus 打爆。配置项只有七条，series 数量等于名单长度，天然有界。这条是这个指标唯一容易被写错的地方，写进注释。

**为什么 OPTIONS 不计数**：CORS 预检不走白名单判断（过滤器里第一条就是 `HttpMethod.OPTIONS` 直接放行），如果把预检也算到某个 `pattern` 上，`/actuator/**` 这类条目会因为探针的预检而永远"有增量"，清理依据就失效了。预检频繁是正常现象，不需要观测。

**为什么不做成「未命中」计数**：未命中的量等于全部业务流量，没有信息量；要的是"名单里每条被用了几次"。

## 3. 改动

- 新增 `support/AuthWhitelistMetrics`：`ConcurrentHashMap<pattern, Counter>` 缓存，和 `DownstreamFailureMetrics` 同一套写法（Micrometer 注册幂等，缓存只是省掉重复 builder 分配）。
- `AuthGlobalFilter`：`isWhitelisted(path)` 改成 `whitelistPattern(path)`（返回命中的**配置项**，没命中返回 `null`），命中时先计数再放行。这样"命中哪条"由路由匹配的同一次计算得出，不会出现「判断用一套规则、计数用另一套」的偏差。
- 生产配置不用动：名单来自 `AuthProperties` 默认值，仓库里没有任何 yml 覆盖。

## 4. 测试

- `AuthGlobalFilterTest`（`MockServerWebExchange`，不启容器）：
  - 命中 `/actuator/**` 时放行且 `pattern=/actuator/**` 计数 +1，标签是配置项而不是路径；
  - 命中 `/user/login` 时记的是 `/user/login`，不会因为 `/user` 前缀而记成别的；
  - OPTIONS 请求放行但**不产生** `athena.gateway.auth.whitelisted` 任何 series；
  - 未命中且无 token → 401，也不产生计数。
- `AuthGlobalFilterTest`：同一条命中两次是同一个 Counter 累加到 2；两条不同 pattern 是两个 series。
- `GatewayAuthWhitelistConfigTest`：守住「名单只增不减」的静态面——默认名单里不能有 `/**`，不能出现 `/order/**`、`/stock/**`、`/point/**`、`/user/**` 这类业务前缀（`/user/login` 是例外），并且仓库里的 `application.yml` 与 k8s 清单都**没有**覆盖 `athena.gateway.auth.whitelist`（有覆盖就等于这份名单在代码里看不出全貌）。

## 5. 取舍

- 不做「白名单命中率」面板：命中率要除以总请求数，总请求数在网关没有统一指标（`http_server_requests` 不含转发后的下游状态），分子单独看已经够。
- 不记录命中的具体路径（哪怕只记最近一条）：日志里已经有 path（鉴权失败时打），把路径放进指标违背基数约束。
- 清理动作不自动化：删配置项是有风险的动作（删错就把业务挡在门外），只提供依据，由人确认后改 `AuthProperties`。
