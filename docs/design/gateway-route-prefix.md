# 网关把 `/user/login` 原样转给下游，下游只映射 `/login`：路由前缀与控制器映射是同一份事实写两遍

## 一句话

网关路由的 `Path=/user/**` 和下游控制器上的 `@RequestMapping("/user")` 说的是同一件事：这个前缀
归谁处理。两边各自都自洽——yml 里是路由表，Java 里是注解——但中间没有任何一步把它们放在一起看。
路由不剥前缀（`GatewayRouteTableTest` 明确断言每条路由都不许带 `StripPrefix`，因为 order / stock /
point 的控制器自己就映射在 `/order`、`/stock`、`/point` 上），于是 `/user/**` 转给 user-service 的
请求，路径原样保留。而 `AuthController` 上没有类级 `@RequestMapping`，只有 `@PostMapping("/login")`。

## 后果是实的

四件事凑在一起，登录这一步经网关必然 404：

1. 网关路由 `id: user-service` / `Path=/user/**`，`uri: lb://spring-cloud-user-service`，**没有 filters**
   （全仓 `grep StripPrefix` 只在测试里出现，且那条测试是断言「不许有」）；
2. `user-service` 没有 `server.servlet.context-path`（`application.yml` 里只有 `server.port: 8041`）；
3. `AuthController` 只有 `@PostMapping("/login")`，方法注释里写着「网关侧对应的访问路径为 `/user/login`」；
4. 于是 `POST http://localhost:8091/user/login` → 转发 `POST /user/login` 到 8041 → `404 Not Found`。

证据链是框架语义的一半、静态事实的一半，两边都不需要跑起来就能确认：Spring MVC 的路径匹配是
「类级 + 方法级」拼接，没有类级前缀就只剩 `/login`；Spring Cloud Gateway 的默认转发不改路径。所以
`deploy/kubernetes/README.md` 里那句「`curl -X POST http://localhost:8091/user/login`」现在打不通，
而这条命令是别人接手这个仓库、把服务跑起来之后做的**第一件事**。

为什么一直没人发现：网关的集成测试里下游是**桩服务**，`/stub/**` 与 `/user/login` 都由桩返回 200，
桩不校验路径，所以「白名单路径不带 token 也能转发到下游」这条用例是绿的；user-service 自己的
`LoginIntegrationTest` 直连 8041 打 `/login`，也是绿的。两边各自都绿，拼起来 404。

## 判据

`scripts/check_gateway_route_prefix.py`：

1. **硬**：网关每条路由的 `Path=/X/**` 前缀 `X`，必须能在目标服务的控制器映射里找到至少一个以 `/X`
   开头的「类级 + 方法级」拼接路径。目标服务从 `uri: lb://spring-cloud-<name>-service` 反推目录
   `services/athena-<name>-service`（monitor / platform 同理），服务名必须与目标模块的
   `spring.application.name` 一致。
2. **硬**：路由不许带 `StripPrefix` / `RewritePath`。带了就等于下游看到的路径和这里算的不是同一个，
   而本仓四个服务的控制器都自己带前缀，剥了必 404（`GatewayRouteTableTest` 守的是运行期装配，
   这里守的是 yml 文本本身）。
3. **硬**：路由的 `uri` 必须能落到仓库里真实存在的模块目录。改名、复制路由时留下的孤儿路由，
   注册中心里永远找不到实例，只在运行期的 503 里体现。

不判反向（下游有、网关没路由）：actuator、内部管理端点在设计上就不该经网关暴露，强行要求
「每个映射都有一条路由」会逼人给管理端点开口子。

## 修

- `AuthController` 加类级 `@RequestMapping("/user")`，方法上的 `@PostMapping("/login")` 不动。下游
  直连地址随之变成 `POST http://localhost:8041/user/login`，经网关仍是 `/user/login`——两边终于说的是
  同一个路径。这也让 user 与其他三个服务一致：控制器自己带前缀，网关不剥。
- `LoginIntegrationTest`（直连 8041）与 `AuthControllerTest`（MockMvc）里的 `/login` 改成 `/user/login`，
  不改就是测试红了而业务是对的，容易被当成「改名改坏了」。
- `deploy/kubernetes/README.md` 里那句 curl 不用改：它打的本来就是 `/user/login`，此前是错的，
  改完才第一次真的能通。

## 反向验证

1. 路由 `Path=/user/**` 改成 `/users/**` → 1 条（下游没有以 `/users` 开头的映射）。
2. 删掉 `AuthController` 的类级 `@RequestMapping("/user")` → 1 条（user 路由没有对应前缀）。
3. 给 `user-service` 路由加 `filters: [StripPrefix=1]` → 1 条。
4. 路由 `uri` 改成 `lb://spring-cloud-user-servcie`（拼错）→ 1 条（没有对应模块）。
5. 新增一条 `Path=/report/**`、`uri: lb://spring-cloud-report-service` 的路由 → 1 条（模块不存在）。

## 明确不做

- **不判下游路径变量**（`/order/{orderNo}` 这类）：路由只管前缀，后面怎么映射是控制器的事。
- **不判网关白名单与路由的交叉**：白名单是「免鉴权」名单，和「有没有路由」是两个维度，第 100 件
  已经单独守过白名单只增不减、不许出现业务前缀。
- **不判运行期可达性**（Eureka 里有没有实例）：集群不可达时跑不了，属于验收脚本和 k8s 探针的范围。
- **不改网关的「不剥前缀」口径**：四个服务里三个已经自己带前缀，为了一个 user 去给所有路由加
  `StripPrefix` 会把另外三个打坏。

## 本件结论

四条路由逐条核过：order / stock / point 的控制器前缀都对得上，只有 user 不对——登录经网关必 404，
而现在补上门禁，路由前缀与控制器映射从此是构建期就能对上的一对事实。
