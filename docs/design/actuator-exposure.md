# 管理端点：装了、放行了、手册也没骗人

## 一句话

`docs/runbook.md` 第 6 节让值班直接 `curl /actuator/outbox`、`/actuator/gateway-routes`、
四条 `*-archive`、`point-expiry`；而仓库的默认配置只放行 `health,info,metrics,prometheus`，
这八个端点**全部 404**。手册第 6.1 节开头还写着「下面的命令就是 `scripts/drill.sh` 实际执行的命令」——
`drill.sh` 是自己起服务时传了 `MANAGEMENT_ENDPOINTS_WEB_EXPOSURE_INCLUDE=...` 才跑通的，手册只抄了
`curl`，没抄那个前提。

## 后果是实的

Spring Boot 的规则是：只要显式写了 `management.endpoints.web.exposure.include`，没列出的端点就
**不注册路由**。请求回来 `404`，body 是标准的错误 JSON：

```text
$ curl -s -o /dev/null -w '%{http_code}\n' http://127.0.0.1:18091/actuator/gateway-routes
404
$ curl -s http://127.0.0.1:18091/actuator/gateway-routes
{"timestamp":"2027-01-01T07:14:04.717Z","path":"/actuator/gateway-routes","status":404,
 "error":"Not Found","requestId":"0d828c99-5"}
```

同一个 jar、同一台机器，只把 id 加进 include 再重起：

```text
$ java -jar ... --server.port=18092 --eureka.client.enabled=false \
    --management.endpoints.web.exposure.include=health,info,metrics,prometheus,gateway-routes
$ curl -s -o /dev/null -w '%{http_code}\n' http://127.0.0.1:18092/actuator/gateway-routes
200
```

**`404` 与「端点根本不存在」一个字都不差。** 值班手上只有一个 404，最省事的结论是「这个版本没有这个端点」，
于是跳过它去改数据——而这条端点存在的意义正是「先看一眼再动手」。更麻烦的是这八个端点里有六个是
**写操作的手动入口**（`POST` 跑一轮归档/过期），打不开就没有「手动补一轮」这个手段。

这次修的是文档，不是配置：`gateway-routes` 的注释写得很清楚（「它列出内网服务名与实例数，属于拓扑信息，
要开由运维显式打开」），默认不暴露是**有意的**；其余几个同理，管理入口长期挂在入口上没有好处。
所以正确做法不是把八个 id 全塞进 `athena-common.yml`，而是**手册把前提写出来**——读者按手册加参数，
而不是按手册收到 404。

## 判据

1. **硬**：手册里每个 `/actuator/<id>`（id 取自代码里的 `@Endpoint(id = "...")`），要么该 id 已经在
   某份配置的 `exposure.include` 里，要么手册里必须有一行**同时**写着该 id 和 `exposure`
   （也就是告诉读者「先把它加进去」）。两样都没有 → 照抄一定 404。
2. **硬**：手册表格里标 `GET/POST` 的端点，第 6.1 节必须有对应的 `POST` 示例；反过来第 6.1 节出现的
   `POST` 端点，表格里必须标了 `GET/POST`。少了示例，值班只会读、不会手动触发；多了示例，说明表格漏写权限。
3. **硬**：手册里 `curl ... -X POST` 必须带 `Content-Type`。缺了 Spring Boot 4 直接 `415`，
   手册自己上一句刚这么写，但这句话管不住下面的代码块。

配置侧取**并集**而不是并到某个 profile：只要有一份配置放行过某 id，就认为手册照着那份配也能通——
本判据问的是「这个 id 在仓库里是否可达」，不是「某个环境是否可达」。将来真把某个端点打开，
判据 1 自动不再要求手册写指引，不需要回来改门禁。

## 修

- `docs/runbook.md`：表格「装配开关」一列改成「两把锁（装配开关 + exposure 里要加的 id）」，七行各写清
  要加哪个 id；表格前补一句「只开装配开关、不加 exposure 的话请求是 404，和端点不存在长得一样」。
- `docs/runbook.md`：第 6.1 节开头补一段「先打开 exposure」，给出与 `drill.sh` 同形的
  `MANAGEMENT_ENDPOINTS_WEB_EXPOSURE_INCLUDE=... java -jar ...` 命令，并写明「改完必须重起，路由是启动时
  按 include 注册的」。
- `docs/runbook.md`：补 `stock-ledger-archive`、`stock-adjust-archive` 两条写操作示例（表格早就标了
  `GET/POST`，第 6.1 节一直没有）。
- `scripts/check_actuator_endpoints.py`：三条判据 + `--selftest` 五种。
- `scripts/verify.sh`、`.github/workflows/maven.yml`：接线，与其它 `check_*.py` 同序（在 script flags 之后、
  gate wiring 之前）。

读数格式：

```text
[actuator-endpoints] 自定义端点 8 个、手册引用 8 个、配置里可达 0 个、手册给了打开指引 8 个、
未指明前提 0 个、表格与示例不一致 0 个、POST 缺 Content-Type 0 处
```

改之前：

```text
[actuator-endpoints] 自定义端点 8 个、手册引用 8 个、配置里可达 0 个、手册给了打开指引 2 个、
未指明前提 6 个、表格与示例不一致 2 个、POST 缺 Content-Type 0 处
FAILED: docs/runbook.md：让敲 /actuator/order-request-archive（声明在 …/OrderRequestArchiveEndpoint.java），
  但配置的 exposure.include 里没有它，手册也没说先打开 → 照抄 404，且与「端点不存在」无法区分
...（共 6 条同类）
FAILED: docs/runbook.md：表格说 /actuator/stock-adjust-archive 支持 POST，第 6.1 节没有可复制的写操作示例
FAILED: docs/runbook.md：表格说 /actuator/stock-ledger-archive 支持 POST，第 6.1 节没有可复制的写操作示例
```

`配置里可达 0 个` 是这次读数里最值得记住的那一个数：八个自定义端点，**没有一个**在默认配置下能敲到。
`Post 缺 Content-Type 0 处` 说明这条判据当前是真绿——它防的是下次补示例时漏掉 header。

## 反向验证

| 改法 | 期望 | 实测 |
| --- | --- | --- |
| 表格里 `point-expiry` 那行删掉「+ exposure 加 `point-expiry`」 | 1 条，点名 `point-expiry` | 1 条，`未指明前提 1 个` |
| 第 6.1 节删掉 `stock-adjust-archive` 那条 `POST` 示例 | 1 条，表格与示例不一致 | 1 条，点名 `stock-adjust-archive` |

第一次做反向时挑的是 `outbox`，**没报**——因为第 6.1 节新加的那行
`MANAGEMENT_ENDPOINTS_WEB_EXPOSURE_INCLUDE=...,order-request-archive,outbox` 本身就同时在教怎么打开 `outbox`。
这是判据 1 的正确行为（手册确实说清了），不是漏判；换 `point-expiry` 就精确命中。

两次都还原后再跑一遍，回到全零。

自测 5 种（fixture 临时目录，含一个 `@Endpoint` 类、一份 `athena-common.yml`、一份手册）：

1. 手册给了打开指引 → 0 条。
2. 表格没写 exposure 要求 → 1 条。
3. 缺 `POST` 示例 → 1 条。
4. `POST` 缺 `Content-Type` → 1 条。
5. 配置里已经放行该 id、手册不再提 → 0 条（豁免生效）。

## 明确不做

- **不要求把端点默认打开**：`gateway-routes` 列的是内网服务名与实例数，`*-archive` 是写操作入口，
  默认不暴露是有意的安全默认；本判据只要求「手册说清前提」。
- **不判 `include` 写的是 `*`**：那是仓库自己选择全开，`wildcard` 分支直接放行，不在这里评价好坏。
- **不判「配置里可达、手册却教怎么打开」**：多写一句「你也可以加」不会害人，误报不值当。
- **不判 profile 级差异**（`application-k8s.yml` 与 `application-dev.yml` 的 include 不同）：取并集即可，
  逐 profile 对账要连部署组合一起判，收益不抵成本。
- **不判 `EndpointId` 的字符合法性**：`gateway-routes` 这类带连字符的 id 在启动时会打一行
  `Endpoint ID '...' contains invalid characters` 的 WARN，但实测加上 include 后**同一路径仍然 200**，
  当前不影响可达性。改 id 要同时动手册四十余处引用、`drill.sh` 与门禁，属于独立一件事。
- **不扫 `docs/design/` 下的 `/actuator/...`**：设计文档在讲原理、演示错误写法，不是教人敲，
  扫进来会把「引用」当成「指令」（第 100 件踩过同样的坑）。

## 本件结论

第 101 件，是一条真问题。端点、配置、手册三处各自都「看起来对」：代码有 `@Endpoint`，
`[runbook]` 会确认它存在，手册也确实写着这条端点——但把三处放在一起，结论是**手册教的八个动作，按仓库默认配置没有一个能做成**。
这次把前提写进手册，并把「手册抄的 curl 与配置的 include 之间有没有话」变成一条 CI 门禁：
8 个自定义端点、手册 8 处引用、配置默认可达 0 个，从今往后手册再教一个没放行的端点，CI 就红。
