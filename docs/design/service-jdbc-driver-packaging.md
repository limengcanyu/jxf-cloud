# 服务包里的 JDBC 驱动

## 1. 问题

`athena-order-service` 打出来的可执行包里没有 MySQL 驱动。`java -jar` 一启动就死在：

```
Failed to instantiate [com.zaxxer.hikari.HikariDataSource]:
  Factory method 'dataSource' threw exception with message: Cannot load driver class: com.mysql.cj.jdbc.Driver
```

同样的包在测试里能跑（Testcontainers 用的是 test 类路径），所以 CI 一路绿，问题只在真正部署时暴露。

## 2. 根因（Maven 的「就近优先」）

| 位置 | 声明 | 结果 |
| --- | --- | --- |
| `athena-component-mybatis-plus` | `mysql-connector-j`，compile | 传给使用方，但会把驱动漏进编译类路径 |
| `athena-order-service` | `mysql-connector-j`，**test** | 直接依赖比传递依赖「更近」，把组件的 compile 覆盖成 test → 打包时被排除 |

`athena-user-service` 也重复声明了一份（runtime，结果正确但是冗余）；
`athena-stock-service` / `athena-point-service` / `alert-service` 没有重复声明，包里都有驱动，
所以问题只在 order-service，很容易被当成「偶发」。

## 3. 改法

- 组件里驱动改成 **runtime**：只在运行期需要，不该出现在使用方的编译类路径；runtime 依赖照样会被
  `spring-boot-maven-plugin` 打进 `BOOT-INF/lib`，也照样在测试类路径上（Testcontainers 不受影响）。
- 删掉 order-service 的 test 声明、user-service 的 runtime 重复声明：驱动只有一个来源（组件），
  少一处声明就少一次「就近覆盖」的机会。
- `athena-bom` 里 `mysql-connector-j` 不再自己钉版本：Boot 4.0.10 的 BOM 已经管到 `26.10.0`
  （一开始以为是错版本，翻了 `spring-boot-dependencies-4.0.10.pom` 的 `mysql.version` 才确认是官方值），
  两处各钉一个号只会在升级时打架。
- `alert-service` 保留自己的 runtime 声明：它用的是 `spring-boot-starter-jdbc`，不经过 mybatis-plus 组件。

## 4. 加一道构建期护栏

`scripts/verify.sh` 新增 `check_packaging`（在 BUILD SUCCESS 之后、`[monitoring]` 之前）：

1. 扫 `services/*` 与 `monitor/*` 的 `application.yml`，凡是写了 `datasource:` 的服务都算「需要驱动」；
2. 找到它本次打出来的 `target/*-execute.jar`（本次没构建就跳过，兼容 `-m` 单模块模式）；
3. 包里必须有 `BOOT-INF/lib/mysql-connector-j*.jar`，没有就 `[packaging] FAILED` 并以非 0 退出。

输出形如 `[packaging] 需要数据库驱动的服务 5 个`。这条检查的价值在于：它验的是**打出来的包**，
而不是类路径——`mvn test` 永远不会发现这类问题。

## 5. 不做什么

- 不把驱动做成 `provided` 再在部署时挂载：k8s 清单里没有挂载驱动的约定，加了反而多一条隐性依赖。
- 不在每个服务 pom 里都写一份 runtime 声明：声明越多，越容易再出现「某处写了 test」的覆盖。
- 不引 H2 / 内嵌库替换：生产就是 MySQL，换库不是这件事的范围。

## 6. 验收

- `verify.sh -m athena-order-service` 后，`[packaging]` 打印 5 个服务、无 FAILED；
  用 `unzip -l ...-execute.jar | grep mysql-connector` 能看到 `BOOT-INF/lib/mysql-connector-j-26.10.0.jar`。
- 真启动：本地 MySQL 容器 + `java -jar` 起 order-service（关掉 eureka/seata），`/actuator/health` 返回
  `UP`，日志里不再出现 `Cannot load driver`，`/actuator/prometheus` 里有 `hikaricp_connections_active`。
- 有效性实测：把 order-service 的 test 声明加回去，`[packaging]` 必须 FAILED（证明护栏真的拦得住）；
  再删掉恢复绿色。
- `mvn -pl :athena-order-service dependency:tree -Dincludes=com.mysql` 里 scope 是 `runtime`。