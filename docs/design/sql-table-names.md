# 代码里写死的表名，建表脚本里有没有

## 一句话

`athena-component-mybatis-plus` 里躺着一整套第三方 demo：`UserMapper.xml` 的 7 条语句全是 `select ... from user`，而 `docs/sql/` 下只建了 `sys_user`，列名也对不上（示例要 `age`、`name`）。MyBatis-Plus 的 `mapper-locations` 默认是 `classpath*:/mapper/**/*.xml`，所以**每一个依赖该组件的服务**都会加载并解析这些语句；表名写错不会在启动时暴露，要等第一次真的查到它才 `Table 'athena.user' doesn't exist`。

## 后果是实的

三件事叠在一起，才让它从「无害的样例」变成「埋着的坑」：

1. **加载是全局的**。`MybatisPlusAutoConfiguration` 被 `AthenaMybatisPlusAutoConfiguration.imports` 导出，order / stock / point / user / alert 五个服务只要依赖这个组件，`mapper-locations` 就会扫到 `mapper/UserMapper.xml`。解析期不报错（XML 语法没问题），执行期才炸。
2. **表名不对，列名也不对**。`docs/sql/user.sql` 建的是 `sys_user`（`id` / `username` / `password` / `status` …），demo 要的是 `user` 表的 `age`、`name`。就算有人照着 demo 把表建出来，列也会接着报错——它教的是一套本仓库不存在的模型。
3. **它在组件里冒充「范例」**。这个组件的职责只有三件事（`MybatisPlusAutoConfiguration` 注册分页插件、`MybatisPlusConfig` 装三个拦截器），却被塞进了 controller / service / mapper / entity 一整套 CRUD 示例，还带 `schema-h2.sql`、`data-h2.sql` 和「H2 web console 打开方式」。组件 README 也是第三方原文（`MybatisPlusNewCodeGenerator`、`--mpw.key=4b89f4d9719e55b5`），读的人会以为这是本仓库的约定。

核查过的事实（改之前）：

- `UserController`、`UserControllercopy`、`UserServiceImpl`、`UserMapper`、`UserChildren`、`Children`、`MyPage`、`ParamSome`、`IUserService` **零外部引用**——没有任何模块 import 它们。
- 各服务启动类只有 `@SpringBootApplication` + `@MapperScan("<自己包的 mapper>")`，不扫 `com.spring.cloud.common.*`，所以 demo 的 controller 从未注册成接口（这也是它一直没被发现的另一半原因：没人踩到，也没人删）。
- `schema-h2.sql` / `data-h2.sql` 全仓无引用，只在组件 README 第 13 行被提到。

## 判据

`scripts/check_sql_tables.py` 三条，对着「同一份事实的两处表述」：

1. **Java 字符串字面里的表名**要建过。只认 `FROM / INTO / UPDATE / JOIN` 后面紧跟的裸标识符，且字面里得含 `select|insert|update|delete`——避免把日志文案（`"订单从 xxx 里取"`）当成 SQL。动态拼表名的（`"FROM " + table`）正则自然不匹配，本轮不追。
2. **`mapper/*.xml` 里的同一批关键字**同样要建过。XML 是另一条入口，`mapper-locations` 扫的就是它。
3. **实体注解 `@TableName("x")`** 也是表名来源：MyBatis-Plus 拿它生成 CRUD，写错同样是第一次查才炸。

配套：

- `NOT_A_TABLE` 白名单兜住被正则误当表名的词：SQL 关键字（`select` / `where` / `set` / `values`）、系统库（`information_schema` / `performance_schema` / `mysql` / `sys`）、以及 `for update skip locked` 里的 `skip`、`nowait`。
- `docs/sql/sql-table-waivers.txt` 用于登记「确实不由本仓建的表」（一行「表名 原因」）。**双向校验**：登记了却已经建了 → 报「豁免过期」。单向豁免会烂成一堆永远不删的行。
- 建表集合只从 `docs/sql/**/*.sql` 的 `CREATE TABLE` 取，与回填 Job、`scripts/drill.sh` 起库用的是同一批脚本。

读数：`[sql-tables] 建表 19 张、代码引用 18 个表名、未建表 0 个、豁免 0 条`。19 建表 / 18 引用差的那一个是 `upgrade/` 下的中间表，本轮不判「建了没人用」（见「明确不做」）。

## 修

1. **删** 13 个文件（`git rm`，备份在 `/tmp/bak102/`）：10 个 Java（controller 2、entity 2、mapper 1、model 3、service 2）、`mapper/UserMapper.xml`、`db/schema-h2.sql`、`db/data-h2.sql`。删的是 main 代码，测试不受影响——该组件原有的一条 `MybatisPlusAutoConfigurationTest` 正好测的是留下来的自动配置。
2. **重写组件 README**：写清它只提供自动配置与三个拦截器，明说「没有实体 / mapper / controller」，并解释 demo 残留为什么有害（`mapper-locations` 默认会加载、表名以 `docs/sql/` 为准）。
3. **新增门禁** `scripts/check_sql_tables.py`，接进 `scripts/verify.sh` 与 `.github/workflows/maven.yml`（`Check SQL tables`，紧跟 `Check actuator endpoints`）。

## 反向验证

真仓库上两个方向各改一次，改完还原：

| 动作 | 期望 | 实际 |
| --- | --- | --- |
| 把删掉的 `UserMapper.xml` 放回 `src/main/resources/mapper/` | 精确 1 条，点名 `user` 与这个 XML | `未建表 1 个`，`FAILED: 表 user 在代码里被引用（…/athena-component-mybatis-plus/src/main/resources/mapper/UserMapper.xml）` |
| 把 `docs/sql/point.sql` 的 `point_lot` 改名 | 精确 1 条，点名所有引用处 | `未建表 1 个`，`FAILED: 表 point_lot 在代码里被引用（…14 处，含 PointLotRepository 与 13 个测试）` |
| 两处还原 | 0 条 | `未建表 0 个` |

自测 7 种（`--selftest`）：两处未建表 / XML 也指向已建表 / 豁免登记 / 豁免过期 / `skip locked` 不算表名 / 日志文案不算 SQL / `@TableName` 指向未建表。每种都断言条数，不是「有没有输出」。

顺带说明为什么第二个方向值得记：它把 `point_lot` 的 14 个出处全列了出来，其中 13 个是测试类。测试走 Testcontainers + `docs/sql` 建表，所以测试里写表名同样是「两处表述」——门禁扫 test 目录是对的。

## 明确不做

- **不判列名**。`select id, name from sys_user` 里 `name` 存不存在，要解析 DDL 与 SQL 才能判，正则做出来假阳性会淹没人。真要判得上真实库跑 `EXPLAIN`。
- **不判 SQL 语法**。那是数据库的事，`drill.sh` 与 IT 已经在做。
- **不判动态拼表名**。字符串拼接出来的表名静态看不到，硬猜只会误报。
- **不判「建了但没人用」**。`upgrade/` 下的中间表、归档表在迁移窗口外本来就没引用，报出来是噪音。
- **不判 `data.sql` 里的 INSERT 目标表**是否建过——它跟 `CREATE TABLE` 在同一批脚本里，顺序由 Flyway 式的文件名保证，另有门禁管迁移顺序。

## 本件结论

表名是一份事实的两处表述：`docs/sql/` 里建的，和代码/XML/注解里写的。这两处之间没有编译器、没有测试——只有「第一次那条 SQL 真的跑到」。门禁把这件事从「运行期才发现」挪到了「提交前逐条点名」，顺手把组件里那套第三方 demo 清掉，让 `athena-component-mybatis-plus` 回到它本来的职责。
