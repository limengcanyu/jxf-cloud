# 配置键写错一个字母，什么都不报：`athena.*` 的每个键都得有读点

## 一句话

`application*.yml` 里的自定义配置键和代码里读它的地方是同一份事实写两遍。Spring Boot 的
`@ConfigurationProperties` 默认 `ignoreUnknownFields = true`，yml 里多出一个没人认的键——键名敲错、
重构时改了字段名、或者复制粘贴时少改一层——**不报错、不警告**，绑定器直接跳过，字段留着类里的默认值。

## 后果是实的

用 order 的真实 classpath（`dependency:build-classpath` 导出的依赖 + `target/classes`），`Binder` 直接加载
它的 `application.yml`，把 `athena.order.reconcile` 绑到 `OrderReconcileProperties`：

```
键名对、值 999：          batchSize=999 limit=500 maxMismatch=20 interval=PT24H
键名写成 batchsizee、值 999： batchSize=200 limit=500 maxMismatch=20 interval=PT24H
```

第二行是全部输出：没有异常、没有 WARN，只有 `batchSize` 悄悄退回类里的 200。生产上表现为「改了配置
没生效」、「调了批次大小吞吐没变」，而启动日志、健康检查、监控指标全是绿的——这条链路上没有任何一处
把「你写了个不存在的键」当回事。

同一件事还有第二个面：`@ConfigurationProperties(prefix = "gateway.auth")`。本仓 21 个自定义配置前缀
里 20 个在 `athena.*` 下，只有它不在。这不影响绑定，但 `grep athena.` 找不到它，环境变量名也从
`ATHENA_GATEWAY_AUTH_*` 变成 `GATEWAY_AUTH_*`——一处不一致，换个人接手就得记住这个例外。

## 判据

`scripts/check_config_keys.py`，两条：

1. **`athena.*` 的每个叶子键必须有读点**，四种方式任一即可：
   - `@ConfigurationProperties(prefix = "P")` 的类里存在同名字段链：按字段类型往嵌套内部类走，
     kebab-case 与 camelCase 互认（`batch-size` → `batchSize`）；
   - `@ConditionalOnProperty(prefix = "P", name = "N")` 组合出的 `P.N`——本仓的高危写接口默认不装配，
     全靠它，只认 `@ConfigurationProperties` 会把这类开关全判成死配置；
   - `@Value("${…}")` 里的键（含 `"${key:" + CONST + "}"` 这种拼接写法，正则只取到第一个 `:` 前）；
   - `Environment.getProperty("…")` / `getRequiredProperty("…")`。
2. **`@ConfigurationProperties` 的前缀必须以 `athena.` 开头**。

读数（修之前）：读点 Properties 前缀 21 个、`@ConditionalOnProperty` 33 个、`@Value` 8 个、
`Environment` 7 个；yml 里 `athena.*` 叶子键 55 个——**55 个键全部有读点**（判据 1 报 0 条），判据 2 报 1 条
（`gateway.auth`）。所以这一件修的是那 1 条前缀，判据 1 是把「现在已经对」的状态钉住：55 个键里任何一个
将来被改名、被复制错，构建期就红。

反方向（代码里有字段、yml 没配）不查：字段都带默认值，不配是正常的，硬要求配就是逼人写一堆和默认值
一样的行。

## 修

- `AuthProperties` 的前缀 `gateway.auth` → `athena.gateway.auth`；`GatewayDownstreamFailureIntegrationTest`、
  `GatewayRateLimitIntegrationTest`、`GatewayServiceRouteIntegrationTest`、`GatewayRouteTimeoutIntegrationTest`、
  `GatewayAuthWhitelistConfigTest` 五个测试类里的 `gateway.auth.whitelist[…]` 属性一起改（不改的话白名单
  失效，鉴权的用例会从「放行」变成「401」，看着像改名改坏了，实际是测试没跟上）；
  `README.md`、`TESTING.md`、`docs/design/gateway-auth-whitelist-metrics.md`、`docs/design/reliable-message.md`
  里提到这个键的地方同步。网关模块 81 条测试改完全过。

## 反向验证

1. 在 `application.yml` 里加一个没人读的键（`batchsizee: 900`）→ 1 条，报出键名与它在哪个 yml。
2. 给 `OrderReconcileProperties` 的字段改名（`batchSize` → `batchSizeX`）→ 1 条，报「`OrderReconcileProperties`
   里没有字段 `batchSize`」。
3. 把 `@Value("${athena.order.event.topic:…}")` 改成读别的键 → 原来那个键报「没有任何读点」。
4. 把 `AuthProperties` 的前缀改回 `gateway.auth` → 判据 2 报 1 条。
5. 把 `@ConditionalOnProperty` 的 `name` 从 `enabled` 改成 `enable` → `athena.point.adjust.enabled` / 
   `athena.point.deduct.enabled` / `athena.order.event.enabled` 各报 1 条。

自测 10 种：键能对上字段、yml 多一个没人读的键、嵌套内部类字段算读点、路径多一层就报、
`@ConditionalOnProperty` 算读点、`@Value` 算读点、`Environment.getProperty` 算读点、前缀不是 `athena.` 要报、
`examples/` 不参与、yaml 写坏了要报。

## 明确不做

- **不查「代码里有字段但 yml 没配」**：字段都带默认值，不配是正常用法。
- **不查键的命名风格（kebab-case）**：Spring 的松散绑定 `batchSize` 与 `batch-size` 等价，管风格没有收益。
- **不解析 `@ConfigurationProperties` 的 `@Validated` 约束**：那是运行期校验，启动就会失败，不是静默问题。
- **不把 `Map<String, …>` 类型的键当叶子**：本仓目前没有这类配置，真出现时它会先在门禁里红一次，按需再扩。

## 本件结论

`athena.*` 下 55 个键、每一条读点都核了一遍，全部对得上；顺手把唯一一个不在 `athena.` 下的前缀
（`gateway.auth`）收拢进来。门禁把「改了名字但没人读」这件事从「上线后发现配置没生效」提前到
「提交前构建红一次」。
