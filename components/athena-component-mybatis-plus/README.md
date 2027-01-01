# athena-component-mybatis-plus

MyBatis-Plus 装配组件：给业务服务一层「连上库就能用」的默认配置，外加三个拦截器。

## 提供什么

| 类 | 作用 |
| --- | --- |
| `MybatisPlusAutoConfiguration` | 自动装配入口，登记在 `META-INF/spring/...AutoConfiguration.imports`，业务服务依赖本组件即生效 |
| `MybatisPlusConfig` | 三个拦截器：分页（`PaginationInnerInterceptor`，`DbType.MYSQL`）、乐观锁、防全表更新与删除 |

数据源由业务服务自己配（`spring.datasource.*`），本组件不提供默认连接串——各服务连的是各自的库（`seata_order` / `seata_stock` / `seata_point` / `seata_user` / `seata_alert`）。

## 明确不提供什么

**没有实体、没有 mapper、没有 controller。** 这里曾经留着一整套第三方示例（`User` 实体、`UserMapper` 与其 XML、`UserController`、`UserControllercopy`、`IUserService` / `UserServiceImpl`、两个分页辅助类，以及 `schema-h2.sql` / `data-h2.sql`）。那套代码里 7 条 SQL 全是 `select ... from user`，而建表脚本里只有 `sys_user`，列名也对不上（示例要 `age` / `name`）。

它不是「用不上、留着无害」：MyBatis-Plus 的 `mapper-locations` 默认是 `classpath*:/mapper/**/*.xml`，所以**每个依赖本组件的服务**都会把那份 XML 加载并解析那 7 条语句；谁真调到 `UserMapper` 的方法，第一次查询就是 `Table '....user' doesn't exist`。`UserController` 的 `@RequestMapping("/aInsert")` 虽然因为不在服务启动类的扫描路径下没有生效，但把一份「写库」示例摆在组件里，迟早有人照着抄。

表名一律以 `docs/sql/` 下的建表脚本为准，`scripts/check_sql_tables.py` 会核对代码里写死的表名有没有建过。

## 测试

`MybatisPlusAutoConfigurationTest` 用 `ApplicationContextRunner` 只验「拦截器被注册」，不起数据库、不连库——这个组件的正确性不依赖某个具体数据库。需要真库的用例在各自服务的集成测试里（Testcontainers 起真实 MySQL）。

## 表名从哪抄

建表脚本在 `docs/sql/`：`order.sql`、`stock.sql`、`point.sql`、`user.sql`、`alert.sql`、`reliable-message.sql`、`account.sql`。写 SQL 时表名从这里抄，不要凭记忆拼。
