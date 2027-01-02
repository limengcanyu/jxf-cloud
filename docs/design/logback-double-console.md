# 控制台每行日志写两遍：两个服务自带一份 skywalking 示例 logback.xml

## 一句话

`services/athena-order-service` 与 `services/athena-user-service` 的 classpath 各带一份 53 / 54 行的
skywalking 示例 `logback.xml`。它先 `include` Boot 的 `base.xml`（那份里已经有一个挂了 `CONSOLE` +
`FILE` 的 `<root>`），随后又声明了自己的 `<root>`（挂 `grpc-log` + `stdout`）——logback 的 `<root>`
多次出现是**追加**而不是替换，于是控制台每行日志写两遍。

## 后果是实的

用 order 模块的真实 classpath（`dependency:build-classpath` 导出的完整依赖 + `target/classes`）和
Boot 4.0.10 的 `LogbackLoggingSystem` 直接做初始化，`logging.file.name=/tmp/probe109/out/app.log`：

| classpath 上有 `logback.xml` | root 上的 appender | 一条 `info` 在 stdout 的行数 | 文件 |
| --- | --- | --- | --- |
| 有 | `CONSOLE`(ConsoleAppender)、`FILE`(RollingFileAppender)、`grpc-log`(GRPCLogClientAppender)、`stdout`(ConsoleAppender) | 2 | 107 字节 |
| 无 | `CONSOLE`(ConsoleAppender)、`FILE`(RollingFileAppender) | 1 | 107 字节 |

两行各是哪个 appender 写的，从实测输出能直接看出来：一行是 Boot 默认 pattern
（`2027-01-02T16:54:19.712+08:00  INFO 81654 --- [ main] Probe : probe line`），另一行是这份
`logback.xml` 里 `stdout` 的 skywalking pattern（`2027-01-02 16:54:19.712 [TID: N/A] [main] INFO Probe -probe line`）。

所以要更正一个容易想当然的判断：**`logging.file.name` 没有失效**。Boot 3 以后只要 `logging.file.name`
非空，即便 classpath 自带 `logback.xml`，`LogFile` 也非 null，`applyLogFile` 仍会把 `FILE` appender 挂上，
两个场景下文件都是 107 字节、都落在 `logging.file.name` 指的路径。翻倍的是 **stdout**——而这恰好是
容器和 k8s 唯一采集的那一路：`kubectl logs`、`docker logs`、以及任何按 stdout 收日志的采集器都按两份记，
日志量凭空翻一倍，排障时还会以为是「请求重复了」。

另外三处：

- `grpc-log` 是 `GRPCLogClientAppender`，skywalking 把日志推到 OAP 的通道。仓库里没有 OAP，也没有
  skywalking agent（`athena-bom` 只管 `apm-toolkit-logback-1.x` 的版本），这个 appender 从头到尾连不上。
- `fileAppender` 的 `<file>` 硬编码 `/tmp/skywalking-logs/logback/e2e-service-provider.log`：与 `LOG_PATH`
  无关，文件名 `e2e-service-provider` 与本仓任何服务都对不上。它只挂在 `<logger name="fileLogger">` 上，
  而 `fileLogger` 在全仓代码里 **0 处取用**（`grep -rn fileLogger --include=*.java` 为空）——一个永远不会被
  写到的文件。哪天真有人 `getLogger("fileLogger")` 写一笔，在 `readOnlyRootFilesystem: true` 下这行会落到
  `/tmp` 那个 `emptyDir` 里，Pod 一重启就没了，而不是落在按 `LOG_PATH` 挂的卷上。
- `<configuration scan="true" scanPeriod=" 5 seconds">`：logback 每 5 秒重扫一次配置文件。
- 两份文件 diff 只差一行注释（`<!-- include spring boot default -->`），说明是从同一个示例抄来的两遍。

## 判据

`scripts/check_logback_config.py`，五条：

1. **声明了 `logging.file.name` 的模块，`src/main/resources` 下不得同时有 `logback.xml` /
   `logback-spring.xml`。** 这就是「两处维护同一份日志策略」：`logging.*` 说文件名、自带的 XML 说 appender
   组成，一半配置在 yml、一半在 XML，谁改都要记得另一边。
2. **`logback*.xml` 里 `<file>` 的值必须含 `${`。** 硬编码路径绕开 `LOG_PATH`，在只读根下就落到临时卷上。
3. **`<root>` 的 `appender-ref` 必须在同一个文件（或 `include` 进来的 Boot `base.xml`）里有同名定义。**
   防的是「删了 appender 忘了删引用」——logback 对这种写法只打一行 WARN，服务照起。
4. **名字里不带点的 `<logger name="…">` 必须被代码里 `LoggerFactory.getLogger("…")` 取用。** 带点的
   `org.springframework` 这类是给 `logging.level` 调级别的，不算死配置；`fileLogger` 这种自定义名字无人取用
   就是死配置。
5. **`logging.file.name` 的文件名 stem 必须等于同模块的 `spring.application.name`。** 防抄错文件名——值班按
   服务名去卷里找日志，文件名对不上就是白挂一个 `emptyDir`。

当前读数：命中 2 个模块（`athena-order-service`、`athena-user-service`），判据 ① 报 2 条、② 报 2 条、④ 报 2 条；
③ ⑤ 是 0 条（`spring-cloud-{order,user,stock,point}-service` 与 `athena-api-docs` 五个写日志文件的模块，
文件名和服务名都对得上）。

## 修

删掉 `athena-order-service` 与 `athena-user-service` 两个模块 `src/main/resources` 下的 `logback.xml`。删完 root 只剩 Boot 默认的 `CONSOLE` +
`FILE`：stdout 一行、文件一行，格式回到 `athena-common.yml` 里那套统一 pattern。`logback.xml` 里的
`%X{tid}` 只有挂了 skywalking agent 才有值，仓库里没有 agent，删掉不丢信息。

`pom.xml` 不动：`apm-toolkit-logback-1.x` 在删掉 XML 之后就没人用了，但删依赖要连带动 `athena-bom` 与两个
模块的 pom，属于依赖治理，另件处理。

## 反向验证

1. 把 `logback.xml` 放回任何一个服务 → ① 报「声明了 logging.file.name 又自带 logback.xml」、② 报硬编码
   `<file>`、④ 报 `fileLogger` 无人取用。
2. 只把 `<file>` 改成别的绝对路径 → ② 报，且报错点精确到文件与行。
3. 加一个 `<logger name="auditLogger">` 但代码里不取用 → ④ 报；补一行 `getLogger("auditLogger")` 后转绿。
4. 把 `logging.file.name` 改成 `athena-order.log`（服务名是 `spring-cloud-order-service`）→ ⑤ 报。
5. `<root>` 里加一个 `<appender-ref ref="syslog"/>` 但文件里没有这个 appender → ③ 报。

实测复测（同一套 probe，order 的真实 classpath）：放回 `logback.xml` → root 4 个 appender、stdout 两行；
删掉 → root 2 个、stdout 一行。

## 明确不做

- **不删 `apm-toolkit-logback-1.x` 依赖**：删依赖要动 `athena-bom` 与两个模块的 pom，且它没有自动配置、
  留着不影响启动；留到依赖治理那件一起做。
- **不补一份 `logback-spring.xml` 统一格式**：现在 `athena-common.yml` 的 `logging.pattern.console` /
  `logging.pattern.file` 已经是统一口径，再加一层 XML 就是又开一处事实。
- **不给 eureka / gateway / admin / alert 加文件日志**：它们按设计只打 stdout，见
  [根文件系统只读](k8s-readonly-root.md) 里「不写日志文件的服务不要求 logs 挂载」那条。
- **不在门禁里判 `scan` / `scanPeriod`**：那是性能偏好，不是「两处事实」。

## 本件结论

两份 53 / 54 行的 skywalking 示例被当成「日志配置」抄进两个业务服务，把 Boot 默认的 `<root>` 和它自己的
`<root>` 叠在一起，结果是每条日志写两遍 stdout、外加一个连不上 OAP 的 appender 和一个永远不会被写到的
`/tmp` 文件。门禁 `check_logback_config.py` 五条判据把这类「yml 一半 + XML 一半」的日志策略钉住：
要么交给 `logging.*`，要么整份自己接管，不许两边各说一半。
