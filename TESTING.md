# 测试规范

本项目使用 JUnit 5 + Mockito + AssertJ，测试随模块存放于 `src/test/java`，包路径与生产代码保持一致。

## 基本原则

- 单元测试不依赖真实中间件：MySQL、Redis、Kafka、RocketMQ、Nacos、Seata、MinIO 一律 Mock 或使用纯内存实现。
- 每个测试必须有断言；禁止只写 `contextLoads()` 的空壳测试，也禁止在测试类里写 `main` 方法跑示例。
- 只测本模块职责：公共 Starter 测自动装配与工具方法，业务服务测业务规则（金额计算、远程调用参数等）。
- 测试之间互不依赖，不共享可变状态，不写文件到仓库目录。

## 常用写法

- 普通逻辑：`@ExtendWith(MockitoExtension.class)` + `@Mock` + `@InjectMocks`。
- 自动装配：`ApplicationContextRunner`（普通应用）或 `WebApplicationContextRunner`（Servlet 应用），配合 `AutoConfigurations.of(...)`，断言 Bean 是否存在。
- 断言优先用 AssertJ（`assertThat`），集合、异常、Bean 断言更直观；简单值可用 JUnit `Assertions`。
- 涉及耗时的用例：桩的延迟要和断言上限拉开距离（至少留 500ms 余量），被测路径先打一发热身再计时，别把断言贴死在超时值上——超时任务排在事件循环里，冷启动和机器负载会让它晚触发几百毫秒，贴死就变成「复跑即绿」的假红。

## 覆盖要求

- 新增或修改的业务逻辑必须同时覆盖正常路径和至少一个失败/边界路径。
- 公共模块的自动装配类、工具类必须可被单独测试，不依赖启动整个 Spring Boot 应用。

## 运行方式

```bash
# 全量
mvn test

# 单模块
mvn -pl :athena-common-web test   # 按 artifactId 选模块，路径分组不影响
mvn -pl :athena-order-service test
```

Surefire 已开启，`mvn package` 会执行测试；仅跳过测试打包时使用 `-Dmaven.test.skip=true`。

### 回归验证脚本

`scripts/verify.sh` 把「全量构建 + 全部用例 + 面板校验 + 规则校验 + 清单校验」合成一条命令，失败时只打印失败的模块与用例，不刷整份日志。

```bash
./scripts/verify.sh                            # 全量 clean install，成功后打印各模块用例数
./scripts/verify.sh -m athena-point-service    # 单模块，自动带 -am 一并构建依赖链
./scripts/verify.sh --k8s-only                 # 只校验面板与 deploy/kubernetes，不跑构建
./scripts/verify.sh --no-k8s                   # 只跑构建与测试
```

几个约定：

- **改了共享模块必须跑全量或带 `-am`**。`mvn -pl :athena-point-service test` 解析的是本地仓库里已安装的 `athena-common-web` jar，改源码后单跑该模块读不到新配置。
- 脚本按 `-pl :xxx -am` 构建，因此 `-m` 模式也会先安装被依赖的公共模块。
- 面板校验（`[monitoring]`）解析 `deploy/monitoring/grafana/provisioning/dashboards/*.json`：JSON 合法性、uid 是否重复、每个查询里的 `athena_*` 指标能否在 Java 源码的指标常量里找到（`_total`/`_seconds`/`_count` 后缀会对齐）、面板引用的数据源 uid 是否在 provisioning 里声明。指标改名而忘了改面板时，这里会直接报出来，不用等 Grafana 上看到空图。
- 指标闭环校验（`[monitoring]` 第 4 步，脚本 `scripts/check_metrics_consistency.py`）：与上一条方向相反——代码里注册的发布指标（`athena.release.*` 六条：冒烟结果、最近发布收尾、最近回滚收尾、最近快速回滚收尾、最近一次回滚到未知版本、最近一次一把退回好几版）必须被看板引用，看板和告警规则里出现的 `athena_release_*` 必须能映射回注册点，只在告警里出现、看板上没有的也算问题。带 `--selftest`：临时目录造一份最小样本，先验正常样本零错误，再分别把面板写成不存在的名字、漏掉一条已注册指标，两次都必须报错——不这么测的话，这条检查改坏正则也会一直 OK。当前 `发布指标 6 条：看板/规则引用 6 条`。有效性实测：把看板里一处 `athena_release_rollback_timestamp` 改成 `…timestamps`，脚本同时报「在代码里没有注册」与「没有被任何看板引用」两条并以 1 退出；还原后回到 OK。
- 文档数字对账（`[runbook]` 段末尾，脚本 `scripts/check_doc_numbers.py`）：`TESTING.md` 与 `README.md` 里按固定句式写死的计数——`告警 N 条`、`自定义端点 N 个`、`curl 示例 N 条`、`N 个规则文件`、`N 组规则`、`receiver N 个`、`模板 N 个`——必须等于仓库里的真实数，不一致报「文件:行号 + 写的是几 + 实际几 + 整行原文」。只认固定句式、句子改写就自动不查（不猜语义），同一个数字出现多次则逐处核对。带 `--selftest`：临时最小仓库先验数字全对零错误并认出 8 处，再把 curl 数与告警数分别写错、两次都必须报错。当前 `文档数字 8 处：告警 37 条、端点 5 个、curl 27 条、规则 15 文件/15 组、receiver 2 个、模板 1 个`。有效性实测：把 `curl 示例 27 条` 改回 `19 条` → `[docs] FAILED TESTING.md:55 手册 curl 示例数写成 19，实际 27`，退出 1；还原后回到 OK（见 [文档数字对账](docs/design/doc-numbers-check.md)）。
- 打包校验（`[packaging]`）：扫 `services/*` 与 `monitor/*` 里写了 `datasource:` 的 `application.yml`，要求它这次打出来的 `*-execute.jar` 里必须有 `BOOT-INF/lib/mysql-connector-j*.jar`。验的是**打出来的包**而不是类路径——`mvn test` 用的是 test 类路径，驱动缺失这类问题在测试里永远看不见（order-service 就曾因为 pom 里多写了一个 test scope 的直接声明，把组件传来的 runtime 依赖按「就近优先」盖掉：包能构建、测试全绿，一 `java -jar` 就 `Cannot load driver`）。有效性实测：把那条 test 声明加回去，`[packaging] FAILED athena-order-service-…-execute.jar` 并以 1 退出；删掉后恢复 `需要数据库驱动的服务 5 个`。
- 值班手册校验（`[runbook]`）：`docs/runbook.md` 的每个 `### 告警名` 小节必须对应 `rules/*.yml` 里的一条 alert（删了告警没删手册、或手册写了不存在的告警都会报），小节正文至少 100 字（只有标题不算处置说明）；手册里出现的 `/actuator/<id>` 必须在代码里有 `@Endpoint(id=...)`（`health/info/metrics/prometheus` 除外），防止手册指向已改名的端点。每个告警小节还要带显式锚点 `<a id="alert-<小写告警名>">`，告警通知里的 `runbook_url` 就指向它，缺了报「通知里的链接跳不过来」。当前 `告警 37 条、自定义端点 5 个、curl 示例 27 条`（分布：6.1 节五个查询端点 + 四个手动触发，第 9 节静默的 `api/v2/status`，第 10 节告警回执 3 条，第 11 节发布链路 10 条——`/release/last` 全局与按服务、`/release/history`、`/release/stats`、`/release/operator-stats`、`/release/rollback-targets`、`/release/retention`、`/release/retention/cleanup` 预演、手工回滚补记录，再加排障用的 `actuator/health`；不逐条编号，编号会随手册增删漂移，数字本身由 `[docs]` 段对账；POST 类 curl 必须带 `-H 'Content-Type: application/json'`，否则 Spring 直接 415）。有效性实测：把 `### AthenaOutboxBacklog` 改名加一个 `X` → `告警 AthenaOutboxBacklog 在 rules 里有、runbook 里没有 ### 小节`；把一处 `/actuator/outbox` 改成 `/actuator/outbox-fake` → `runbook 写了 /actuator/outbox-fake，代码里没有这个端点`，两条都会让脚本以 1 退出。
- 规则校验（`[prometheus]`）：`promtool` 在 PATH 上时跑 `check config`（15 个规则文件、15 组规则）与 `test rules`（`deploy/monitoring/prometheus/tests/*.test.yml`：4 段覆盖两端对账告警的「一致/订单多/库存无/反向多」，3 段覆盖巡检停摆，4 段覆盖 5xx 比例告警，6 段覆盖积分过期任务的停摆/整轮失败/变慢）；没装 promtool 时打印 docker 兜底命令后跳过，不静默放过——CI 里装一个 promtool 就能拦住规则写错。
- 告警通路校验（`[alertmanager]`，需要 `python3` 有 pyyaml；缺了会明确报 `请 python3 -m pip install pyyaml` 而不是甩 traceback）：新增 `deploy/monitoring/alertmanager/` 之后要保证「规则里的 `runbook_url` → 手册锚点 → 通知正文」这条链不断，静态三条 + 实跑两步：
  1. `route.receiver` 与所有子路由指向的 receiver 必须存在（指向不存在的 receiver 时告警会被静默丢弃，只在 Alertmanager 启动日志里报一句）；
  2. `templates` 指向的文件必须存在，且正文里**有一行恰好是** `处置手册：{{ .Annotations.runbook_url }}`——只查「文件里出现过这个字符串」会漏，因为 `{{ if .Annotations.runbook_url }}` 这类条件里也含它（实测踩过）；
  3. 34 条规则的 `runbook_url` 必须逐字等于 `<前缀>#alert-<小写告警名>`，且手册里真的有这个锚点（前缀写死在 `verify.sh` 里，因为 Prometheus 规则文件不支持变量插值）；
  4. `docker run --entrypoint amtool prom/alertmanager:v0.28.1 check-config /am/alertmanager.yml`：配置语法与语义；
  5. `amtool template render --template.glob='/tpl/*.tmpl' --template.text='{{ template "athena.body" . }}'`：模板语法错（比如 `.Alerts.Firing` 写错）平时只在真发通知时才暴露，这里提前跑一遍。
  规则表达式本身另有 `deploy/monitoring/prometheus/tests/*.test.yml`（`promtool test rules`，8 份，含 `AthenaReleaseRollbackOverdue` 的「超 30 分钟要报 / 才 10 分钟不报 / 发过新版不报」三组，`AthenaReleaseRolledBackFast`、`AthenaReleaseRollbackUnknownVersion` 与 `AthenaReleaseRollbackSpanWide` 各自的「一小时内出现过要报 / 过一小时自动停 / 从没发生过不报」三组）；本机 PATH 没有 promtool 时 `[prometheus]` 会跳过，用 `docker run --rm -v "$PWD/deploy/monitoring/prometheus:/p:ro" --entrypoint promtool prom/prometheus:v3.5.0 test rules /p/tests/<文件>` 手工跑。当前 `告警 37 条、receiver 2 个、模板 1 个`。有效性实测：删掉 `athena-outbox.yml` 里 `AthenaOutboxDeadLetters` 的 `runbook_url` → `[alertmanager] FAILED athena-outbox.yml 的 AthenaOutboxDeadLetters 没有 annotations.runbook_url`；删掉手册对应锚点 → `[runbook] 告警 AthenaOutboxDeadLetters 的小节缺锚点` + `[alertmanager] 指向手册锚点 #alert-athenaoutboxdeadletters，但手册里没有这个锚点`；把模板那行的 `runbook_url` 换成 `summary` → `athena.tmpl 的「处置手册：」那行没有渲染 .Annotations.runbook_url`。
- 静默脚本校验（`[silence]`）：纯本地、不联网。`bash -n` 语法；不带参数打印用法退出 0、缺 application 退出 2；`--for 8h` 退出 2 且写明「最多静默 4 小时」、`--for 30x` 退出 2——**护栏必须在发请求之前**，否则 CI 一跑就往真 Alertmanager 写东西（这条是实测逼出来的：脚本默认打 `127.0.0.1:9093`，本机另一个 compose 的 alertmanager 正好占着，第一次试跑真把静默建到了别人的告警系统里，随即用 `stop` 删掉了）；另外确认脚本走 `/api/v2/silences`、有 `MARK="[silence.sh]"`（少了这个前缀，`stop` 会误删别人手工建的静默）。当前 `[silence] 用法/护栏 5 条 + v2 API/标记 OK`。
- 冒烟脚本校验（`[smoke]`）：纯本地、不联网。`bash -n` 语法；`--help` 打印用法退出 0、未知参数退出 2；核心是 `--self-check`——起一个本地 python 桩实现冒烟用到的三个接口（健康、下单、库存扣减，幂等键按 `requestNo` 记在内存里），先用好桩跑一遍必须 11 条断言全绿，再用坏桩（下单 503）跑一遍必须红，证明「断言真的会失败」而不是永远绿；报告断言：好桩 JSON 必须 `ok=true`/`failed=0`/带 `orderId`，坏桩必须 `ok=false` 且有失败。当前 `[smoke] 用法/参数 2 条 + 好桩全绿/坏桩必红 OK`。真环境用法见 `docs/runbook.md` 第 9 节的发布流程。
- 发布编排校验（`[release]`）：纯本地、不联网、不碰集群。`bash -n`；`--help` 退出 0；缺 `--application` 退出 2；`--rollback` 缺 `--application` 也退出 2；`--self-check` 用三个假实现（kubectl 记参数且可按 `FAKE_KUBECTL_FAIL_MATCH` 让指定子命令失败、silence 记 start/stop/status 且可按 `FAKE_SILENCE_LEFTOVER` 模拟手工静默残留、kubectl 还可按 `FAKE_ROLLOUT_STATE` 回答 deployment 的 generation/副本数、按 `FAKE_IMAGE`/`FAKE_REVISION`（含 `FAKE_*_BEFORE`：同一字段第一次问给「发布前」、第二次给「发布后」）回答镜像与 revision、smoke 按环境变量决定成败、curl 按 URL 分发——`/release/stats` 回 `FAKE_STATS_*` 造的统计，其余回报告回执）跑二十二种剧本：全绿时调用顺序必须是 start → restart → status → smoke → stop；冒烟失败时**不得撤静默**且输出含 `rollout undo`；`--dry-run` 一个外部命令都不许执行；冒烟调用必须带 `--report <repo>/logs/release-<application>-<时间>.json`；`--ticket` 在成功与失败剧本都要写出发布单（结论、版本、版本变化、冒烟报告路径、每步耗时）。发布后体检三组（[快速回滚提醒](docs/design/release-fast-rollback-hint.md)）：`samples=2,max=12.5` → 输出含 `[warn] 近 7 天有 2 次回滚，撤掉的那版活不到 30 分钟（最久 12.5 分钟）`、给了 history 链接、单子结论仍是「成功」、退出码 0；`max=180` 与 `max=null`（没样本）两种都必须**不出现**这句（正常发版不多一行噪音，空值不能当 0）；stats 请求失败 → 退出码仍 0、输出含「没查成」「不影响发布结论」。有效性实测：把阈值 `m < 30` 改成 `m < 300` → 活得够久那组红；把 `[ -n "$max" ] || return 0` 去掉 → 剧本 1 的「没样本不提醒」红；两处都还原后 113 条全绿。回滚单的存活时长三组（[这版活了多久](docs/design/release-survival-time.md)）：`/release/history` 桩给「5 分钟前、同镜像」→ 单子含 `- 存活时长：5 分钟（发布收尾 …）` 与「属于「快速回滚」」、输出含 `[warn] 这版从发布收尾到回滚只过了 5 分钟`；给「3 天前、同镜像」→ 单子含 `3 天 0 小时` 且**不出现**「属于「快速回滚」」；给「5 分钟前、别的镜像」→ 单子写 `算不出（最近一次发布是 registry/athena/other:9.9.9，不是这一版）` 且不算出数字，退出码仍 0。顺序另有 1 条：`/release/history` 必须排在 `smoke --rollback-check` 之前（人在等自查时就能看到存活多久）。有效性实测：把镜像比较那一支改成 `if false` → 剧本 19 两条红；去掉 `TZ=UTC` → 剧本 17/18 四条红（本机 UTC+8 差 8 小时）；两处还原后 125 条全绿。发布单落盘降级 1 组（[单子写不进去](docs/design/release-ticket-write-fallback.md)）：`--ticket /dev/null/order.md`（`dirname` 不是目录，`mkdir -p` 与写入都必然失败）→ 退出码仍 0、输出含 `[warn] 发布单写不进去：/dev/null/order.md`、正文的 `# 发布单：order-service` 与 `- 结论：成功` 都打到 stderr，且**不出现** `   发布单：/dev/null/order.md`（写失败不能报「存好了」）。有效性实测：把降级分支改回直写 → 四条断言全红；还原后 130 条全绿。操作人留痕 1 组（[谁发的](docs/design/release-operator.md)）：显式 `--operator zhang.san` 且同时给 `ATHENA_RELEASE_OPERATOR=ci.bot` → 单子必须是 `- 操作人：zhang.san（--operator）`、且**不能出现** `ci.bot`（显式声明不能被环境变量盖掉）；只给环境变量 → `- 操作人：ci.bot（环境变量 ATHENA_RELEASE_OPERATOR）`。`git config` / `whoami` 两级不放进自检（读真实机器状态，换台机器就红），只用手工实测覆盖；还原后 135 条全绿。「名字随上报带走」2 条：`--operator zhang.san` 时假 curl 收到的地址必须含 `&operator=zhang.san`（不是环境变量那个 `ci.bot`），只给环境变量时含 `&operator=ci.bot`——不然只有本地单子知道是谁发的，`/release/history` 永远查不到。有效性实测：把这两行 `url="$url&operator=…"` 换成空操作 → 两条红；还原后 137 条全绿。另有一条守护：写入前先 `[ -d ] && [ -w ]` 判目录，否则 bash 自己会先往 stderr 扔一句 `Not a directory`，看着像脚本崩了。回滚当场报跨度 1 组（[回滚当场报跨度](docs/design/rollback-span-hint.md)）：回滚单落库、静默撤完之后，脚本再读一次 `/release/rollback-targets?application=…&days=1` 的 `lastHops`（窗口内**最近一次**的跨度），当场把「这次退了几版」说给人听：`FAKE_TARGET_LAST_HOPS=3 FAKE_TARGET_MAX_HOPS=5` → stderr 出现「这次一把退了 3 个版本」「代码退回去了，中间版本的数据库迁移与配置还留在环境里」与告警名 `AthenaReleaseRollbackSpanWide`、请求地址带 `days=1`、退出码 0（桩故意把 `maxHops` 设成 5，读错字段就会报成 5 版）；`FAKE_TARGET_LAST_HOPS=1` → 只说「这次退了 1 个版本」、不出现告警名；`FAKE_TARGET_CURL_EXIT=1` → 只说「这次退了几版没查成」、回滚结论仍是「回滚完成」、退出码 0。有效性实测：把 sed 里的 `"lastHops"` 换成 `"maxHops"` → 剧本 22 红一条（144 通过 1 失败）；还原后 145 条全绿。，带 `--ticket` 时上传地址必须带 `ticketPath=`，`--dry-run` 不许写。回滚剧本（`--rollback`）断言调用顺序 undo → status → stop、全程不出现 `silence start`、回滚单结论 `回滚完成`，并 POST `/release/rollback`（带 `rolledBackTo`、`ticketPath`，不碰 `/release/report`）；undo 失败时退出 1、不调 stop、回滚单结论 `回滚失败`。回滚后自查失败的剧本（`--skip-check` 之外的默认路径）要断言「仍撤静默、退出 1、单子写自查未通过」。撤完自己的静默后必须再查一次 `status`：还挂着手工静默时只在 stderr 提示、不替人撤、退出码仍为 0（`FAKE_SILENCE_LEFTOVER=1` 剧本）。版本留痕剧本：滚动成功后要读 `containers[0].image` 与 `deployment.kubernetes.io/revision`，上传地址带 `&image=`、`&revision=42`，发布单里有 `版本：registry/athena/order:1.4.0（revision 42）`；`--dry-run` 只打印这两条 `kubectl get`（外部命令一条都不许执行）；`FAKE_IMAGE="" FAKE_REVISION=""`（明确给空，不是不设）时发布**照样成功**、stderr 有 `[warn] 读不到`、发布单写 `版本：未知（没读到 deployment 的镜像与 revision）`，且空值不拼 `&image=`/`&revision=`。版本对比剧本：`FAKE_IMAGE_BEFORE=…:1.2.0`、`FAKE_REVISION_BEFORE=39` 时发布单写 `版本变化：镜像已切换：…:1.2.0 → …:1.4.0（revision 39 → 42）`，且镜像被问两次；`FAKE_IMAGE_BEFORE` 与 after 相同、`FAKE_REVISION_BEFORE=41` 时写 `同一镜像重启（image 未变，revision 41 → 42）` 并在 stderr 提示「只是重启了 Pod」（这两条都不许改退出码）。并发保护剧本：`FAKE_ROLLOUT_STATE="2 1 1 2 2"`（generation 2 已 observed 1）时发布必须退出 1、一条 `silence start` 都不许发生、发布单结论 `拒绝发布`；加 `--force` 才放行；同一状态下 `--rollback` 也必须拒绝且不做 `rollout undo`。报告地址剧本：假 `curl` 回执带 `data.id`（`FAKE_REPORT_ID`，默认 42）时，全绿与冒烟失败剧本都要打印 `[ok] 报告已进监控（id=42）：<alert>/release/record?id=42`、失败分支 stderr 有 `报告原文：<alert>/release/record?id=42`、发布单正文与步骤表都带这个地址；`FAKE_REPORT_ID=""`（驱动不给主键）时退回 `<alert>/release/last?application=order-service`、`UPLOAD_STATE` 写 `已进监控（回执没带 id，退回最近一条）`、stdout 与发布单里都不许出现 `record?id=`（不写假链接）。自检 145 条，当前 `[release] 用法/参数 3 条 + 全绿/冒烟失败/dry-run/回滚/自查失败/回滚失败/手工静默残留/在滚拒绝/--force 放行/读不到版本/换镜像/同镜像重启/回执没带主键/快速回滚提醒/存活时长/单子写不进去/谁发的/回滚当场报跨度二十二种剧本 OK`。
- 发布记录带操作人（[记录里带人](docs/design/release-operator-record.md)）：单测两条——`operator` 前后空白 trim、空白落 null、合法值原样进 `ReleaseRecordWrite`（`verify(repository, times(3))` 取第三条）、回滚单同样带；超 128 字符与含 `\n`/`\t` 各报 400 且一次都不落库。IT 两条（MySQL 8.4 容器，建表读 `docs/sql/alert.sql`）——带 `operator=zhang.san` 上报后 `release_record.operator` 是 trim 过的值、`/release/history` 与 `/release/record?id=` 都含 `"operator":"zhang.san"`；不传时 `/release/last` 是 `"operator":null` 且库列 `IS NULL`（老调用方行为不变）；超长与换行各 400、表里 0 行。有效性实测：把两处 `optionalOperator(operator)` 换成 `trim(operator)`（去掉长度与控制字符校验）→ 单测 `validatesOperator` 红（超长不再 400）；还原后单测 47 条、IT 32 条全绿。历史按人筛（[历史按人筛](docs/design/release-history-operator-filter.md)）：单测 `historyFiltersByOperator` 覆盖 trim（两次同值 `times(2)`）、全空白当没传、与 `image` 同时给时两个条件都透传、换行与超长各 400 且不查库；IT 三条记录（`zhang.san` / `ci.bot` / 不带人）→ `?operator=zhang.san` 只回一条、不含 `ci.bot`、不含 `operator:null`，空串不过滤回三条，人与镜像都不匹配时 0 条，换行 400。有效性实测：把 Repository 的 `if (operator != null)` 改成 `if (false && ...)` → IT 红（`expected: <1> but was: <3>`）；还原后单测 48 条、IT 33 条全绿。坑记一条：IT 里拼 URL 必须用 `UriComponentsBuilder` 构造 URI 对象，`RestClient` 对字符串会把 `%0A` 再编码成 `%250A`，服务端收到字面量，校验测不到（假绿）；`%20%20` 同理测不了全空白，交给单测。按人统计（[按人看统计](docs/design/release-operator-stats.md)）：单测两条——`operatorStatsCarriesSuccessRate` 钉住成功率由次数算出（2 发 1 红 → 0.5）、字段原样透传、没记下人的一档 `operator` 是 `null` 且没有发布时成功率 0 不是 1；`clampsOperatorStatsDays` 钉住与 `stats` 同一窗口口径（null/0/负数 7 天、90 夹到 30）、`application` 非法 400 且不查库。IT 一条（真库真 HTTP）——`zhang.san` 2 发其中 1 红、`ci.bot` 1 发、不带人的 1 发 1 滚、`point-service` 的 `alice` 1 发、9 天前 `zhang.san` 再 1 发 → `?days=1` 四档：`zhang.san` 在 `alice` 前（2 次先）、`alice` 在 `ci.bot` 前（同为 1 次按名字）、`operator:null` 一档在最后且 `failed=1`/`rollbacks=1`；`zhang.san` 的 `releases=2`（9 天前那次不算）与 `successRate=0.5`；`&application=point-service` 只剩 `alice`，非法服务名 400。有效性实测：① 把 `ORDER BY releases DESC` 去掉（只按名字排）→ IT 红（首行变成 `alice`，`发得多的在前` 断言失败）；② 把 `SUM(kind = ? AND smoke_ok = 0)` 改成 `SUM(kind = ? AND 1 = 0)` → IT 红（`failed` 恒 0、成功率全 1.0）；还原后单测 50 条、IT 34 条全绿。按小时看窗口（[按小时看窗口](docs/design/release-operator-stats-hours.md)）：单测两条——`operatorStatsTakesHoursWindow` 钉住 24 小时就用 24 小时、0 与负数当没给回落 7 天、9999 夹到 720；`rejectsBothWindows` 钉住 `days` 与 `sinceHours` 同时给 400 且一次都不查库（`verify(never())`）。IT 一条：2 小时前 + 30 小时前两条发布 → `?sinceHours=6` 只算近的那条（`releases=1`）、`?days=7` 是 2、`?days=7&sinceHours=6` 返回 400。有效性实测：① 删掉「两个都给就 400」那段 → 单测红（不再抛 400）；② 把 `Math.min(hours, MAX_STATS_HOURS)` 换成 `hours` → 上限那条单测红（窗口跑到 9999 小时前）。还原后单测 52 条、IT 35 条全绿。 回滚到台账里没发过的版本告警（[回滚到未知版本](docs/design/release-rollback-unknown-version.md)）：单测五条（`ReleaseReportMetricsTest`）——`marksUnknownRollbackTarget` 钉住查不到时 Gauge 值 = 回滚收尾的 epoch 秒；`skipsKnownOrAbsentRollbackTarget` 钉住查得到与没给 `rolledBackTo` 都不建 series 且 `hasReleaseWithVersion` 只查一次；`checkRollbackTargetSurvivesQueryFailure` 钉住查库失败只 warn 不亮灯；`backfillsUnknownRollbackTargetOnStartup` 与 `backfillKnownOrBrokenRollbackTargetIsQuiet` 钉住重启回填（未知点亮、已知为 NaN、查 `rolledBackTo` 本身失败也只 warn）；`ReleaseReportServiceTest.rollbackTargetIsChecked` 钉住 `recordRollback` 把 `rolledBackTo` 交给指标层、空白传 null。IT 一条（`ReleaseReportIntegrationTest.marksUnknownRollbackTarget`）：三个服务各发一版再回滚——回滚到没发过的 `41` 的那条 Gauge > 0；按 `revision` 7 与按镜像 tag 认得出来的两条都是 NaN（覆盖 `OR image_tag = ?` 分支）。有效性实测：① `checkRollbackTarget` 的判断取反 → 单测 4 条红；② 台账查询把 `OR image_tag = ?` 改成 `AND` → IT 的按 `revision` 认得断言红（「revision 7 发过，不该亮灯」）。还原后单测 63 条（指标 10、服务 53）、IT 36 条全绿。 回滚目标核对率（[回滚目标核对率](docs/design/release-rollback-target-check.md)）：单测五条（`ReleaseReportServiceTest`）——`rollbackTargetsCountsHitAndMiss` 钉住三张单子（命中/查不到/没填）与 `rollbacks=3`/`checked=2`/`known=1`/`unknown=1`/`hitRate=0.5`、`lastUnknownAt` 是最近那张查不到的（没填的那张时间更晚也不算）；`rollbackTargetsQueriesEachVersionOnce` 钉住同一目标版本只查一次库（`verify(times(1))`）；`rollbackTargetsWithoutTargetHasNoRate` 钉住一张都没核对时 `hitRate` 是 `null` 不是 0、且一次都不查库；`rollbackTargetsSortsByUnknown` 钉住按 `unknown` 倒序；`clampsRollbackTargetsDays` 钉住窗口口径（null/负数 7 天、90 夹到 30）与非法 `application` 先拦后查。IT 一条（`ReleaseReportIntegrationTest.rollbackTargetsCountHitMissAndUnchecked`）：一个服务发 `revision=7` 后滚三次（到 7、到 41、不填），另一个服务只滚到两个没发过的版本，第三个只滚一次不填目标——断言三行数字、`lastUnknownAt` 非空、`hitRate` 为 `null`，以及「查不到多的在前、核对过的在没核对的之前」。有效性实测：① 把 `unknown` 的累加挪到 `known` 分支 → 单测 2 条红（`unknown` 变 2、`b-worse` 不再排第一）；② 把 `computeIfAbsent` 换成 `getOrDefault`（每次查库）→ 去重那条单测红。还原后单测 58 条、IT 37 条全绿。 回滚跨度（[回滚跨度](docs/design/release-rollback-span.md)）：在上一条的读数上加了 `maxHops`，单测四条（`ReleaseReportServiceTest`）——`rollbackTargetsCarriesMaxHops` 钉住「64 撤到 62 是 2、撤到 63 是 1、取窗口内最大」（跨度大的单子排在前面，改成「取最后一条」必红）；`rollbackTargetsHopsNullWhenUnknown` 钉住滚回没发过的版本与没填目标都是 `null`；`rollbackTargetsHopsCountsVersionsNotPublishes` 钉住同一版发两次只占一个位次（按发布条数算会得 3）；`rollbackTargetsHopsFallsBackToImageTag` 钉住没有 `revision` 的老记录按镜像 tag 认位次。IT 一条（`ReleaseReportIntegrationTest.rollbackSpansAcrossVersions`）：连发四版（revision 61~64）后滚回 62 → `maxHops=2`；另一个服务滚到 99 → `maxHops` 是 `null`。有效性实测：① 位次改成「每条发布一个号」（不去重版本）→ 重复版本那条红（期望 2 实得 3）；② `maxHops` 不取最大、直接覆盖 → 混合跨度那条红（期望 2 实得 1）。还原后单测 62 条、IT 38 条全绿。顺带把 `ReleaseRollbackTarget` 从三参扩到五参（多带被撤那版的 `revision` 与 `image_tag`），既有的 9 处构造同步补了 `null, null`。 把「回滚跨度」串进快速回滚告警（[回滚跨度](docs/design/release-rollback-span.md) 的「和快速回滚一起看」一节）：`AthenaReleaseRolledBackFast` 的 `description` 加了 `GET /release/rollback-targets` 与 `maxHops>=2` 的判断口径，手册 [AthenaReleaseRolledBackFast](docs/runbook.md#alert-athenareleaserolledbackfast) 加了「先分叉」四条（maxHops 与撤前存活交叉）；因为 `promtool test rules` 的 `exp_annotations` 是逐字比对，`release-fast-rollback.test.yml` 里的 description 同步改了，docker 实跑 `test rules` SUCCESS。告警条数、curl 条数、规则文件数都不变。
 回滚跨度告警（[回滚跨度告警](docs/design/release-rollback-wide.md)）：把跨度从「事后读数」变成「事发即报」，新 Gauge `athena.release.rollback.wide.timestamp`（最近一次跨度 ≥3 的回滚收尾时间）。顺带把 `versionPositions`/`hops` 从 `ReleaseReportService` 的私有静态提到包级工具 `ReleaseVersionSpans`，指标层与统计端点调的是同一份纯函数（读数与告警不会各说各的）。单测五条（`ReleaseReportMetricsTest`）——`marksWideRollback` 钉住 64→61 跨度 3 时值 = 回滚收尾的 epoch 秒；`skipsNarrowOrUnknownRollback` 钉住跨度 2 与目标版本认不出都不建 series；`skipsWideRollbackWithoutBothEnds` 钉住缺任一端时一次序列都不查；`checkRollbackSpanSurvivesQueryFailure` 钉住查序列失败只 warn 不点亮；`backfillsWideRollbackOnStartup` 钉住重启回填。`ReleaseReportServiceTest.rollbackHandsSourceToSpanCheck` 钉住回滚落库时「被撤那版」只查一次、快速回滚与跨度共用同一份 source。IT 一条（`ReleaseReportIntegrationTest.wideRollbackLightsTimestamp`）：连发四版后滚回 61 → Gauge 约等于当前时间；只发两版滚回 81 的服务 → 有 series 但值是 NaN（六条 Gauge 一起建，别拿 `absent()` 判断）。有效性实测：① 把 `WIDE_ROLLBACK` 从 3 改成 4 → `marksWideRollback` 红（找不到 meter）；② 把按服务过滤的 `findReleaseSequence(application)` 改回无参全量 → `marksWideRollback` 红（mock 只 stub 了带参版本）。还原后单测 78 条（指标 15、服务 63）、IT 39 条全绿。
- 规则用例也要跟着注解走：`promtool test rules` 的 `exp_annotations` 是精确比对，30 条存量规则加 `runbook_url` 后四个用例文件全红，现已把该行补进 `exp_alerts`——顺带把「Prometheus 真触发时注解里带着链接」也钉住了。
- 清单校验优先用 `kubectl apply --dry-run=server`；集群不可达时退化为结构校验（Deployment 三段探针是否齐全、`timeoutSeconds` 是否过小、探针端口是否在 `containerPort` 中、`terminationGracePeriodSeconds` 是否大于停机窗口）。**结构校验不能替代 API Server 的 schema 校验**，有集群时仍应跑一次真 dry-run。

### 运维演练

`scripts/drill.sh` 用 Docker MySQL 8.4 + 已构建的 `*-execute.jar`，把 `docs/runbook.md` 里四段关键操作 + 告警链路（回执 / 通知 / 静默）端到端跑一遍，断言读数据库、端点、Kafka 消息与 webhook 收到的通知正文，**不看日志文本**：

- `order-archive-recovery`：启动前把 `order_request` 改名 → `POST /actuator/order-request-archive` 必须 `success=false` 且 `failedRounds>=1`、指标 `result="failed"` 有值；按手册把表名改回来后再次 `POST` 必须 `success=true`、`deleted=1`，库里只剩窗口内一行与 `order_id` 为空的占号行。
- `stock-archive-trigger`：`POST /actuator/stock-deduct-archive` 返回 `deleted=1`、`rows=1`，库里只剩 10 天前那行。
- `point-expire-trigger`：造一条已到期批次（余额 60），`POST /actuator/point-expiry` 返回 `expiredBatches=1`，批次 `remaining=0`、余额 `0`、多一条 `-60` 的过期流水。
- `outbox-replay`（额外起一个单节点 KRaft Kafka `apache/kafka:3.9.1`，双 listener：容器内 `localhost:29092`、宿主机 `127.0.0.1:19092`）：直接插一条 `FAILED` 死信（`retry_count=3`），`GET /actuator/outbox` 的 `failed=1`；`POST /actuator/outbox?replayAllDead=true` 返回 `requested=1`、`replayed=1`，等投递线程跑完 `sent=1`/`failed=0`、库里状态变 `SENT`；再次重投返回 `requested=0`/`replayed=0`；最后用 `kafka-console-consumer --from-beginning` 数 `order.created` 的消息，必须正好 1 条——重复重投不产生第二条。
- `alert-receipt`（起 MySQL + 打包好的 alert-service，端口 18085，`SPRING_KAFKA_LISTENER_AUTO_STARTUP=false` 不连 Kafka）：发一条与 Alertmanager 原样同构的 webhook（`fingerprint=drill-fp-1`），18 条断言钉住「记账 → 确认 → 恢复」：返回文本 `alert ok`、`alert_event` 1 行且 `FIRING`、`alert_name` 与 `runbook_url` 落库；重复投递仍 1 行；`/alert/pending` 里有它、`athena_alert_pending=1`；`POST /alert/ack` 返回 `code=0`、`alert_ack` 1 行 `ack_by=drill`、pending 清空且指标回 0、`athena_alert_ack_total=1`；补一条 `resolved`（同一个 `startsAt`）后仍 1 行、状态 `RESOLVED`、`ends_at` 已写、`athena_alert_event_total{status="firing"}>=1`。
- `alert-notify`（不启 Java 服务，只起 Alertmanager 容器 + 一个 python HTTP 接收端）：复制仓库的 `alertmanager.yml`，**只改「消息发到哪」**——`route.receiver` 指到演练 receiver、`group_wait` 压到 5s，分组/压制/模板全部用仓库原文；接收端用 `msteams_configs` 挂 `athena.subject`/`athena.body`（`webhook_configs` 只发原始 JSON、不渲染模板，第一版就是这么红的）。从 `rules/athena-outbox.yml` 里原样取出 `AthenaOutboxDeadLetters` 的 `runbook_url`，用 `/api/v2/alerts` 注入一条告警，7 条断言：HTTP 200、正文含告警名、正文含「处置手册：<规则里那条 URL>」（逐字相等）、锚点是 `alert-athenaoutboxdeadletters`、含级别、含服务、标题是 `[FIRING 1] …`。URL 是从规则文件读出来的而不是脚本常量，所以「规则 → 模板 → 正文」整条链真的串起来了。
- `silence-window`（同样只起 Alertmanager + 接收端）：先把 `--for 8h` 的护栏验掉（退出码 2 + 拒绝原因）；再 `silence.sh start order-service --for 3m`（输出「静默已生效」、`list` 可见）；清空接收端后注入 `AthenaOutboxDeadLetters @order-service`，等 20s **必须收到 0 字节**；同一告警改成 `application=point-service` 注入，30s 内必须收到（证明静默没一刀切）；`stop` 后「已解除 1 条」、`list` 为空；清空接收端后注入 `AthenaOutboxBacklog @order-service`，30s 内必须收到（证明解除是真的）。第 6 步换 `alertname` 是为了绕开 `group_interval=5m`——同组后续通知要等 5 分钟，新组 `group_wait` 5 秒就能验。

当前 8 段、95 条断言全过（第八段 `release-report` 31 条：把 `release.sh` 的冒烟换成桩，验「报告拼路径 → POST → 落库 → 指标 → latest/history 查询」；`--ticket` 的发布单在成功/失败两个剧本里都要写出正确结论与报告路径，且路径要经 `ticketPath` 落库、`/release/last` 与 `/release/history` 都能取回）。有效性实测：① 注释掉「恢复表名」那行 → 订单演练 6 条断言红（`恢复后触发 success 期望 True，实际 False`），退出码 1；② 把批次到期时间改成明天 → 积分演练 4 条断言红（`expiredBatches 期望 1，实际 0`、批次剩余仍是 60），退出码 1；③ 把死信行的状态插成 `SENT` → 重投演练 4 条断言红（`重投前死信条数 failed 期望 1，实际 0`，`requested/replayed` 都是 0），退出码 1；④ 删掉规则里 `AthenaOutboxDeadLetters` 的 `runbook_url` → `alert-notify` 1 条断言红（`rules 里找不到 AthenaOutboxDeadLetters 的 runbook_url`），退出码 1；⑤ 把 `silence.sh` 建静默时的匹配值改成 `app + "-x"` → `silence-window` 4 条断言红（`list` 看不到、静默期内照收 486 字节、`stop` 解除 0 条、`list` 不为空），退出码 1；⑥ 把指标匹配写成 `athena_alert_event_total{status="firing"` 整个当前缀 → `alert-receipt` 最后 1 条红（`期望 >= 1，实际 `，Micrometer 按字母序排标签，`application` 排在 `status` 前），已改成「名字前缀 + 标签片段」两个参数；⑦ 把 `release.sh` 上传地址的 `?application=` 改成 `?app=` → `release-report` 8 条断言红（没有「报告已进监控」、`release_record` 0 行、`GET /release/last` 404），退出码 1。脚本退出时清理容器、进程与 `logs`，`git status` 保持干净。写操作统一带 `Content-Type: application/json`：Spring Boot 4 的带参数写操作没有这个头会直接 415（`Content-Type 'null' is not supported`），这是本次演练暴露出来的第一坑。

**手册与演练共用同一份命令**：`docs/runbook.md` 第 6.1 节的四个 POST 各带一个 `# drill: <端点> POST` 标记，`drill.sh` 的 `runbook_cmd()` 按标记取出下一行原文执行（`${PORT}` 由演练注入）。所以手册里的命令写错（少 `Content-Type`、参数写成 JSON body），演练会真的失败；`[runbook]` 还会静态拦三件事：每个自定义端点在手册里必须有 `curl` 示例（端点名按词边界匹配，`point-expiry` 不会被 `point-expiry-x` 冒充）、每条 `-X POST` 的 curl 必须带 `Content-Type`、禁止把重投写成 `/actuator/outbox {…}` 这种 body 形式。有效性实测：删掉 outbox 那条命令的 `Content-Type` → `[runbook] FAILED runbook 第 N 行 POST 缺 Content-Type` 且 `outbox-replay` 演练 5 条断言红、退出 1；把 `point-expiry` 的 curl 改成 `point-expiry-x` → `端点 point-expiry 在手册里没有 curl 示例`。

### 集成测试

`LoginIntegrationTest`（user-service）用 Testcontainers 启动 MySQL 8.4 容器，跑通「查账号 → 校验口令 → 签发 token」，建表脚本直接读取 `docs/sql/user.sql`，不另维护一份 DDL。

- 需要本机或 CI 提供 Docker，未启动 Docker 时该测试会直接失败，可用 `-DskipTests` 跳过整个测试阶段。
- 首次运行需拉取 `mysql:8.4` 镜像，耗时约 1 分钟。
- **容器多到内存不够时，MySQL 会在启动阶段自己失败**：日志是 `Data Dictionary initialization failed ... /var/lib/mysql is unusable`，
  表现是某一个模块里**排在最后的**集成类整片 `ExceptionInInitializerError`，前面的类全绿。原因是默认 surefire 复用同一个 fork，
  一个模块里十几集成类各起一个 MySQL/Kafka，容器全活着直到 JVM 退出；机器上还跑着别的 compose 时就把内存挤爆了。
  处置：先单独跑那个类确认能过（能过就与代码无关）；要一次跑全量，
  `MAVEN_ARGS="-DreuseForks=false" ./scripts/verify.sh --no-k8s`——每个测试类单独 fork，前一个类的容器随 JVM 退出被 ryuk 收走。
  2026-12-13 实测：point-service 复用 fork 时 `Tests run: 116, Errors: 15`，按类 fork 后 116 全绿。

`IdempotentIntegrationTest`（athena-component-idempotent）用 Testcontainers 启动 `redis:7.4-alpine`，随机端口跑真实 HTTP：同参数两次提交断言 200/409、令牌只能用一次、TTL 过期后重新放行；`RedisIdempotentStoreTest` 用同一镜像验证 `SETNX` 并发唯一与 `DEL` 消费。

`RateLimitIntegrationTest`（athena-component-ratelimit）同样用 Testcontainers 起 `redis:7.4-alpine`，跑真实 HTTP：同维度 3 次 200、第 4 次 429，不同维度互不影响，等待一秒后令牌补充重新放行；`RedisRateLimitStoreTest` 验证 Lua 令牌桶在 20 线程并发下成功次数恰好等于桶容量。

`OutboxIntegrationTest`（athena-component-reliable-message）用 Testcontainers 起 `mysql:8.4`，建表脚本直接读 `docs/sql/reliable-message.sql`，跑完整自动装配：publish 后在库中可见 PENDING、dispatch 后 Sender 收到且状态转 SENT、第一次投递失败后第二次重投成功、业务事务回滚时 outbox 记录一起消失；`JdbcOutboxStoreTest` 另用两条连接并发 claim，断言 20 条消息不会分给同一个实例两次。

`CircuitBreakerIntegrationTest`（athena-component-circuitbreaker）同样不依赖 Docker：JDK `HttpServer` 起桩服务，`@FeignClient(url=...)` 指向桩地址并挂 `ResultFallbackFactory`，桩连续返回 500 触发熔断后，第三次调用返回降级后的 `503`，且桩服务的请求计数不再增长——断言的是「熔断真的打开了」，不是 mock 顶替。

`PlaceOrderDegradeIntegrationTest`（athena-order-service）把熔断接到真实业务链路上：Testcontainers 起 `mysql:8.4` 并加载 `docs/sql/order.sql`，JDK `HttpServer` 冒充库存服务，`@SpringBootTest(RANDOM_PORT)` 走完 HTTP → Controller → Service → Feign。库存正常时下单 200 且订单落库，并断言桩收到的是 **POST**、body 里 `deductNo` 就是 `order-<刚插入的订单 id>`（幂等键必须来自订单主键，桩记录 `lastMethod`/`lastBody`，抓的是真实字节）；库存连续 500 时前两次各打一次下游（`minimum-number-of-calls=2`）后熔断打开，第三次返回 503「下游服务已熔断」、下游命中次数不再增长、订单条数回到调用前。两个用例间通过 `CircuitBreakerRegistry` 重置熔断器，避免前一个用例的记录污染滑动窗口。

`OrderCreatedKafkaIntegrationTest`（athena-order-service）把「下单 → 事件」串到真实中间件上：Testcontainers 起 `mysql:8.4`（`order.sql` + `reliable-message.sql` 同库）与 `apache/kafka:3.9.1`，JDK `HttpServer` 冒充库存服务，`@SpringBootTest(RANDOM_PORT)` 下单 200 后轮询 outbox 状态到 `SENT`，再用原生 `KafkaConsumer` 拉记录，断言 key 与 `athena-message-id` 头都是 `order-created:{订单id}`，payload 里的 userId/commodityCode/count/money 与订单一致、且不夹带订单内部状态。`PlaceOrderDegradeIntegrationTest` 显式 `athena.reliable-message.enabled=false`，保持「只测熔断」的定位。`OrderServiceImplTest` 用 Mockito 把「键从订单主键来」钉在单元层：捕获 `StockDeductCommand` 断言 `order-1001`，`insert` 没回填主键时抛异常且一次都没调库存服务；另一个用例让 `orderRequestMapper.insert` 抛 `DuplicateKeyException`，断言重放分支返回原订单、不再插订单、不再调库存、不再发事件。两个用例都只停自己的库存桩，容器交给 Testcontainers 回收——提前 `stop` 容器会让已缓存上下文里的连接池持续报 `Communications link failure`，把真正的失败盖住。

`ReleaseReportIntegrationTest`（athena-alert-service）把「发布冒烟报告进监控」串到真库真 HTTP 上：Testcontainers 起 `mysql:8.4` 并执行 `docs/sql/alert.sql`（含新增的 `release_record`），`@SpringBootTest(RANDOM_PORT)` 用 `RestClient` 打本地端口——POST `/release/report?application=order-service` 后 GET `/release/last` 字段逐个对上，两个 application 各发一份后不传参取到全局最新，超 64 KB 的 body 返回 `code=400` 且不落库；`ReleaseReportServiceTest` 用 Mockito 钉住六类拒绝原因（application 空/超长/带空格、body 空/超长/非 JSON、缺 `ok`、`finishedAt` 非 ISO-8601）与 Gauge 值，报告原文必须整份留在 `report_json`。写入回执带主键另有 1 条单测 + 1 条 IT：`insert` 返回 42 → `record.id()==42`、回滚记录 43；IT 里 POST 回执的 `id` 在库里查得到且就是刚落库那行、拿它 `GET /release/record?id=` 能取到同一份报告、回滚回执同样带 `id`。按 `requestNo` 取另有 2 条单测 + 1 条 IT：两边空白去掉再查、只查 `findDetailByRequestNo` 不碰 `findDetailById`；`id` 与 `requestNo` 同时给 / 都不给 / 只给空白一律 400 且不碰仓储，`requestNo` 超 128 字符与带换行也是 400，查不到 404；IT 里只有请求号也能取到、同一 `requestNo` 补传一份后取最近入库那份（两份都在库里，不覆盖）、两个坐标同时给 400、都不给 400、不存在的请求号 404。单条详情另有 3 条单测 + 1 条 IT：命中时 `id` 与 `reportJson` 原样带回（不重新拼），缺 `id` / `0` / 负数一律 400 且**不碰仓储**（`verify(repository, never()).findDetailById(anyLong())`），查不到才 404；`history` 每行带 `id`；IT 里上报一份失败报告 → `GET /release/history` 用正则抽出 `id` → `GET /release/record?id=` 的 `reportJson` 与上传原文逐字相等（按 JSON 转义后比对，换行与缩进都得在），`id=999999` 404、`id=0`/`id=-3`/缺 `id` 都是 400。版本台账另有 2 条单测 + 1 条 IT：同一 tag 发两次（一成一败）合成一行、`releases=2`/`failed=1`/`lastOk` 取最近一次、首次与末次时间对得上、`lastRevision` 是最近那次的；两个服务用同名 tag 分成两行；`image_tag` 为空的行不进台账；`days` 的 null/0/负数按 7、超上限夹到 30、非法 `application` 400；IT 里三个 tag（order 两个 + point 一个）按末次时间倒序、`?application=` 只剩两行、非法服务名 400。统计的 `reboots` 另有 2 条单测 + 1 条 IT：`A A A` 记 2、`A B A` 记 0、跨服务不串、`image_tag` 为空的那条会把「相邻」打断（前后两个 A 不算相邻）、没有明细时是 0 不是 null；IT 里 order-service 连发两次同镜像再一次新镜像、point-service 发一次，`/release/stats?application=order-service&days=7` 的 `reboots` 是 1、全量查询里另一个服务是 0。按镜像翻记录另有 1 条 IT（真库真 HTTP）：三条不同镜像 + 一条不带镜像的发布，`?image=<第二个>` 只回那两条、别的 tag 与服务都不混进来，叠加 `kind`/`limit` 仍只有一条，不存在的镜像给空数组而不是 400，空白当没传，`image` 带换行 400；`ReleaseReportServiceTest` 另有一条钉住「精确透传（大小写与 `@sha256:` 不折叠）/空白当没传/控制符与超长 400」。版本留痕另有 3 条 IT：带 `image`/`revision` 推报告后库里两列有值且 `/release/last`、`/release/history` 都回显，不带则两列与响应都是 `null`；`image` 含换行、`revision` 65 字符都返回 `code=400` 且一行不落；回滚记录同样带这两列（记的是回滚后的 revision）。回滚记录另有 5 条用例（服务端 + IT）：`kind='rollback'`、断言计数为 0、`reportJson` 只有 `kind` 与 `rolledBackTo`、`/release/last` 与 `/release/history` 带 `kind` 且倒序、回滚 Gauge 有值而 `smoke_ok` 仍为 0、`application` 必填 / `rolledBackTo` 超长与含换行 400 不落库。报告体里那两个自由字段另有 2 条单测 + 1 条 IT：`requestNo` 129 字符、`orderId` 65 字符、两者中间夹换行一律 `400` 且 `insert` 一次都没调（`verify(repository, never()).insert(any())`），正好 128 与 64 能落库且存的是去空白后的原文；IT 里真库真 HTTP 下超长两份返回 `400` 而**不是 500**（这正是原来 `Data too long` 被兜成 500 的那条路径）且表里 0 行，128 字符的请求号能落库并可用 `?requestNo=` 原样查回——写入与查询同一档。回滚关联另有 4 条单测 + 2 条 IT：发布后面有回滚 → `rolledBackBy` 的 `id`/`finishedAt`/`rolledBackTo` 逐个对上且只查一次 `findRollbackAfter`；回滚记录自己不查（`verify(repository, never())`）且字段为 null；仓储给空就是 null 不抛；`rolledBackTo` 缺失时仍给 `id`、只是版本为 null；IT 里真库真 HTTP 下发一版再回滚，按发布那条的 `id` 取详情能对上回滚单的 `id` 与 `rolledBackTo`，回滚单自己的详情和 `/release/last` 都是 null；「发布 A → 发布 B → 回滚」时 A 是 null、B 指向那张回滚单（`NOT EXISTS` 那段 SQL 的语义就在这）。回滚单这一侧另有 2 条单测 + 1 条 IT：回滚详情带 `rolledBackFrom` 四个字段且只查 `findReleaseBefore`、不查 `findRollbackAfter`（发布详情反过来也一样，两侧互不白查），之前一版都没发过时是 `null` 不抛；IT 里真库真 HTTP 下带 `image`/`revision` 发一版再回滚，回滚单详情能读出被撤那版是 `1.4.0`/`revision=43`（不是回滚单自己的 `1.3.0`），发布详情的 `rolledBackFrom` 是 `null`。回滚存活统计有 3 条单测 + 1 条 IT：`countRollbackGaps` 取平均与最久、跨服务不串、配不上前一版与负间隔都跳过（不进样本也不算 0）、`EMPTY` 的 `avg`/`max` 是 `null`；`stats` 把这些字段按服务填进去，没样本的服务 `rollbackSamples=0`、`avg` 为空而 `rollbacks` 照旧计数；IT 里真库真 HTTP 下发一版（`finishedAt` 三天前）再回滚，`/release/stats` 的 `rollbackSamples=1` 且 `avg == max > 0`，另一个服务只回滚过、从没发过版，`rollbacks=1` 而 `rollbackSamples=0`、`avgRollbackAfterMinutes` 是 `null`；配对那段 SQL 跑的是跨窗口的真实场景（被撤的发布可能在窗口之前）。快速回滚告警的用例（`marksFastRollback`，`ReleaseReportIntegrationTest`）：同一服务先发一版、再迅速写一张回滚单，隔一会儿再补一张慢回滚单，断言 `athena.release.rollback.fast.timestamp` 的 Gauge 值落在第二张回滚单的时间上（慢回滚不刷新它）；再用 `SimpleMeterRegistry.find(...).tag("service", ...).gauge()` 断言没发生快速回滚的服务**这条 series 的值是 NaN**（不是 0）——发布记录进来时四条 Gauge 一起注册，所以 series 在、值不在；写成 0 就会让 `time() - 0 < 3600` 恒真、上线即误报。有效性实测：把 `FAST_ROLLBACK` 从 30 分钟改回 5 分钟 → 慢回滚那条用例红；把「慢回滚直接 return」改成照样 set 值、把 NaN 改成 0 → 第二条断言红；两条都还原后全绿。
有效性实测：把 application 正则里的 `-` 去掉 → 带连字符的用例红；把 `finishedAt` 解析改成 `Instant.now()` → `ReleaseReportServiceTest` 的时间断言红。

`OrderRequestArchiveTest`（athena-order-service）在真实 MySQL 上验归档的边界：40 天前删、10 天前留、正好等于 cutoff 的留；**`order_id` 为空的老行不删**（这是它和库存归档的关键差异，占了号却没下成单的行属于要人工看的数据）；`batch=2`/`maxBatches=3` 时 7 条过期只删 6 条、下一轮删完；窗口外没行时返回 0 且窗口内一行不动；Counter 累计与 Gauge 每轮采样；表名不存在时 `archiveSafely` 不抛出、`failed` 计数 +1；scheduler 跑一轮就按 `retention` 生效；`batch-size<=0`、`max-batches<=0`、`retention<1d`、`interval<=0`、表名注入一律拒绝装配。有效性实测：把删除条件里的 `order_id IS NOT NULL` 去掉，`keepsUnfilledRows` 变红（`expected: <1> but was: <2>`）；把 k8s 开关名改成 `_TYPO`，`OrderDeploymentSwitchTest` 变红（`归档没在集群里打开 ==> expected: <true> but was: <null>`）。

`OrderDeploymentSwitchTest`（athena-order-service，snakeyaml 读清单）：`athena-order` 容器打开了 `ATHENA_ORDER_REQUEST_ARCHIVE_ENABLED`、共享 `athena-env` 里没有这条、别的 Deployment 也没带——归档默认关闭，开关漏了就是「有代码没在跑」。

`OutboxAdminEndpointTest`（athena-component-reliable-message）在真实 MySQL 上验死信管理端点：概览给各状态计数与死信摘要且**不含 payload**（按 `DeadLetter` 的 record components 断言，防止以后加字段把 payload 带出来）；按 messageId 重投后字段归位、能被真实 `OutboxDispatcher` 送出去、重复重投返回 0；`replayAllDead` 只动死信；参数二义或缺参数抛 `InvalidEndpointRequestException`；存储实现不支持时降级 `supported=false` 而不抛异常。读数为空时 `patrol`/`archive` 是 `null`（「没开」不是「是 0」），两者装配时给出 `Snapshot`。配套断言：`OutboxPatrolTest`/`OutboxArchiveTest` 各校验 `snapshot()` 与指标同值，保证端点读的和监控看的是同一份数。有效性实测：把概览里的 `patrol.snapshot()` 改成写死 `null`，`overviewCarriesReadingsWhenAssembled` 与真实 Tomcat 的 `OutboxAdminHttpTest.readOperationExposed` 同时变红（响应体 `"patrol":null`），确认读到的是活数据而不是常量。

`OutboxPatrolTest` 里还有三处钉住「巡检心跳」：空表连跑三轮后 `runs()==3`、`athena_outbox_patrol_runs_total` 计数同为 3，且 `stalePending` 仍是 0——巡检干的是「确认没有」，空表也算活着；跑一轮后计数为 1；`schedulerToleratesMissingTable`（表不存在、整轮抛异常）同样断言 `runs()==1`，因为失败轮也证明调度器在跑，把它算成停摆会让两类故障混在一起（失败看日志，停摆看调度器）。有效性实测：删掉 `inspectSafely` 里的 `metrics.recordRun()`，三处一起变红（`expected: <3> but was: <0>`）。

`http-5xx.test.yml`（promtool）覆盖 `AthenaHttpServerErrorRateHigh` 四段：只有 200（1 req/s）不报；全 500（1 req/s）15 分钟时触发并逐字比对 annotations；每分钟 1 个 500（0.017 req/s，比例 100%）不报——钉住流量门槛；4% 的 5xx（4/100，流量够）不报——钉住 5% 阈值。有效性实测：① 去掉 `and ... > 0.2` 那段门槛，低流量那段立刻变红（`exp:[] got:[...]`）；② 把 `> 0.05` 改成 `> 0.01`，4% 那段变红。看板侧另用真实 Grafana 11.6 加载 provisioning，`/api/dashboards/uid/athena-runtime` 取到 24 个面板（17 个数据面板 + 7 个 row），新增的「归档任务」一行 5 块面板（订单/库存删除量、失败轮数、幂等表行数、单轮耗时）与「告警回执」一行 4 块面板（未确认当前值/趋势、事件状态增量、确认次数）的 `id` 与 `gridPos` 在加载后无冲突；面板里的指标名由 `[monitoring]` 检查（去掉 `_total`/`_seconds` 后缀后与 Java 里的点分常量比对），写错会直接 BUILD FAILURE。

`outbox-patrol-stalled.test.yml`（promtool）覆盖停摆告警三段：两个副本各每分钟一轮 → 不报；计数器冻在 500 不动 → 20 分钟时 `AthenaOutboxPatrolStalled` 触发（含完整 annotations 比对）；一个副本冻住、另一个正常 → 不报。第三段专门钉住表达式里的 `sum`：去掉后逐实例计算，冻住的那个实例 `increase=0` 会直接误报，实测打出两条多余告警。另用 `promtool check config` 确认整份规则集仍可加载。

`point-expiry-stalled.test.yml`（promtool）覆盖积分过期任务三条告警六段：轮数正常增长（每分钟一轮近似默认 1h 的单调增长）时 `AthenaPointExpireStalled` 不报；计数器冻住 90 分钟时触发并逐字比对 annotations；一个副本冻住、另一个在跑时不报（钉住 `sum`，去掉会按实例误报）；`round.failures` 从 0 涨到 1 时 `AthenaPointExpireRoundFailed` 触发；只有业务失败 `athena_point_expire_failed_total` 增长、轮数正常时不报（业务失败属于对账范围）；单轮 2400s 时 `AthenaPointExpireSlow` 触发。

`PointExpireSchedulerTest` 另有 4 例端点用例（直接调 `@Endpoint` 方法，不起 Spring）：一次没跑过时快照里 `runs=0`、`nextRunAt=null`、`inFlight=false`；有到期批次时触发 → `success=true`、`expiredBatches=1`、余额与负流水真实变化、快照 `nextRunAt` 落在现在之后；**另一个线程**占住 `roundLock` 后触发 → `skipped=true`、轮数不变（ReentrantLock 同线程可重入，本线程持锁再 `tryLock` 会成功，所以必须换线程才能测到跳过分支）；把 `point_lot` 改名后触发 → `success=false`、`roundFailures=1`、不抛异常且 `nextRunAt` 仍写。有效性实测：① 把 `tryLock` 改成 `lock()`（排队等待）→ `endpointSkipsWhileRoundInFlight` 变红；② 把 `nextRunAt` 的写入从 `finally` 挪进成功分支 → `endpointReportsFailureWithoutThrowing` 变红。

端点还做过真实 HTTP 验收：`java -jar` 起 point-service（MySQL 容器，`athena.point.expiry.enabled=true`、`athena.point.expiry.admin.enabled=true`、exposure 带 `point-expiry`），`GET /actuator/point-expiry` 得到快照、`POST` 返回 `{"skipped":false,"success":true,"expiredBatches":1}` 且 `athena_point_expire_runs_total` 从 0 变 1、库里批次剩 0 / 余额 0 / 负流水 -60；同配置但不开 `admin.enabled` 再起一个实例，`/actuator/point-expiry` 返回 404（钉住「默认不装配」，只开 exposure 不够）。

`StockDeductArchiveTest` 另有 4 例归档端点（不起 Spring）：未跑过时快照 `deletedTotal=0`、`rows=0`、`nextRunAt=null`；40 天前的触发后删 1 条、10 天前的一行不动，快照读数同步；另一线程占住 `roundLock` 时 `skipped=true` 且一行不删；用不存在的表触发 → `success=false`、`failedRounds=1`、`nextRunAt` 仍写。有效性实测：① `tryLock` 改成 `lock()` → 跳过用例红；② `nextRunAt` 挪出 `finally` → 失败轮用例红。

同款真实 HTTP 验收：起 stock-service（MySQL 容器，`athena.stock.deduct-archive.enabled=true`、`admin.enabled=true`、exposure 带 `stock-deduct-archive`），`POST` 返回 `{"deleted":1,"rows":1}`，库里只剩 10 天前那条，`athena_stock_deduct_archive_total{result="deleted"}=1`、`athena_stock_deduct_rows=1`、耗时 Gauge 有值；不开 `admin.enabled` 的实例路径 404。

`OrderRequestArchiveTest` 另有 4 例归档端点（同样不起 Spring）：未跑过时快照 `deletedTotal=0`、`rows=0`、`nextRunAt=null`；手动触发后 40 天前且 `order_id` 已回填的那行被删、10 天前的和 40 天前但 `order_id` 为空的两行都留着（端点不带绕过归档条件的参数），快照读数同步；另一线程占住 `roundLock` 时 `skipped=true` 且一行不删；用不存在的表触发 → `success=false`、`failedRounds=1`、`nextRunAt` 仍写。有效性实测：把 `runOnce` 的 `tryLock` 换成 `lock()` 后跳过用例红（等持锁线程释放后照删，`skipped` 断言失败）；把 `nextRunAt` 挪出 `finally` 则失败轮用例红（`expected: not <null>`）。

同款真实 HTTP 验收：起 order-service（MySQL 容器，`athena.order.request-archive.enabled=true`、`admin.enabled=true`、exposure 带 `order-request-archive`），`POST` 返回 `{"deleted":1,"rows":2}`，窗口外已回填的删掉、10 天前的与占号未回填的都在，`athena_order_request_archive_total{result="deleted"}=1`、`athena_order_request_rows=2`、耗时 Gauge 有值；不开 `admin.enabled` 的实例路径 404。

`OutboxPatrolTest` 另有两条耗时用例，用动态代理把 `OutboxStore` 包成「每次调用先睡 300ms」：跑一轮后 `lastRunMillis >= 250`（证明这个数是 `nanoTime` 真测出来的，不是写死的 0），且 `duration` Gauge 的秒值与毫秒读数一致；代理改成一睡完就抛异常，断言失败轮同样记耗时——否则「慢且一直失败」的巡检在监控上完全看不见。有效性实测：删掉 `inspectSafely` 里的 `recordRunMillis`，两条用例都变红（`实际 0`）。

`OutboxPatrolTest` / `OutboxArchiveTest` 各加了一条 `nextRunAt` 用例：新建 metrics 时快照里的 `nextRunAt` 是 `null`（一次都没跑过，不能编一个时间出来），调度器跑一轮后落在「现在 + interval」附近（巡检 1 分钟给 ±5s 容差、归档 1 小时给 ±5 分钟容差）。`schedulerToleratesMissingTable` 里补断言：**失败轮也必须写 `nextRunAt`**——如果只在成功分支写，任务一直失败时这个时间会停在过去，看起来像「任务死了」而不是「任务在报错」。`OutboxAdminHttpTest` 断言响应体里出现 `"nextRunAt":`。有效性实测：把归档调度器的写入从 `finally` 挪到成功分支，`schedulerToleratesMissingTable` 变红。

`OutboxArchiveTest`（athena-component-reliable-message）在真实 MySQL 上验归档只删「该删的那一行」：SENT 且比保留窗口早一分钟的删掉、晚一分钟的保留、10 天前的保留；`PENDING`/`SENDING`/`FAILED` 的老行一条都不删（死信删了就查不出失败原因）；`batch-limit=2`、`max-batches=3` 时 7 条过期一轮删 6 条、下一次删完、第三次 0；窗口外没有行时返回 0 且不误删；`deleted` 累计、`rows` 每轮采样、失败轮数单独计；表不存在时 `archiveSafely` 不抛出且 `failed` +1；scheduler 跑一轮按 `retention` 算 cutoff（31 天前没了、29 天前还在）；`batch-limit<=0`、`max-batches<=0`、`retention<1d`、`interval<=0`、表名带分号一律拒绝构造；`OutboxArchiveMetricsBinder` 绑定后两个 Counter 与行数 Gauge 取值正确。有效性实测：把删除条件从 `status = 'SENT'` 放宽成 `status <> 'PENDING'`，`keepsLiveAndDeadRows` 变红（`expected: <1> but was: <3>`），确认用例真的在守状态过滤。

`OutboxArchiveTest` 另有 3 例守分档口径：`deletesShortWindowTopicEarlier` 让 `order.created` 走 7 天窗口、`point.flow` 仍走默认 30 天，8 天前和 40 天前各删一条、5 天前和 10 天前都留；`keepsLongWindowTopic` 给 `audit.topic` 配 90 天，40 天前的审计行不能被默认档顺手删掉；`sharesBatchBudgetAcrossTopics` 把 `batch-limit=10`、`max-batches=1` 配成一轮只够一批，10 条积压的热 topic 行吃满预算后默认档本轮不动、下一轮再删那条冷数据。校验侧补三条：空 topic、1 小时窗口、默认窗口只在调用 `archiveOnce` 时才校验（构造期不知道调度器会给什么）。有效性实测：① 把默认档 SQL 的 `topic NOT IN (...)` 去掉，只有 `keepsLongWindowTopic` 变红（`expected: <1> but was: <2>`），另外两例不动，说明这条口径单独钉住了；② 给默认档单独重置一份满预算，`sharesBatchBudgetAcrossTopics` 变红（`expected: <10> but was: <11>`）。

`OutboxArchiveAutoConfigurationTest`（athena-component-reliable-message）验归档开关：默认不装配 `OutboxArchiver`/`OutboxArchiveScheduler`；`athena.reliable-message.outbox-archive.enabled=true` 后装配且 `retention`/`interval`/`batch-limit`/`max-batches` 绑定正确。

`OutboxPatrolTest`（athena-component-reliable-message）在真实 MySQL 上验巡检的两条超期线与只读性：`PENDING` 5 分钟前（正常退避上限内）不算、15/16 分钟前算；`SENDING` 1 分钟前（回收窗口内）不算、10 分钟前算僵死锁；死信滞留取**最老**那条（3 天前与 1 天前各一条 → 约 3 天，容差 120s），无死信时为 0 而不是缺值；跑完一轮后逐行 `status`/`updated_at` 快照完全一致，确认不重投、不改状态、不删数据；表名不存在时 `inspectSafely` 不抛出且 `failures` +1；`pending-stale <= max-backoff`、`sending-stale <= lock-timeout`、`interval=0` 一律拒绝构造；容器里没有 `MeterRegistry`（只引了 `micrometer-core` 没开 metrics 自动装配）时降级为只写日志，不抛异常也不丢失败轮数。有效性实测：把 `countStale` 的两个时间参数互换（等价于把两条超期线用反），`countsOnlyStalePending` 变红（`expected: <2> but was: <3>`）。

`OutboxAdminEndpointTest`（athena-component-reliable-message）在真实 MySQL 上验死信重投的字段语义：`FAILED` 重投后 `retry_count=0`、`owner` 与 `last_error` 清空、`next_retry_at` 不晚于当前，紧接着用真实 `OutboxDispatcher` 投一次，断言状态到 `SENT`、Sender 收到——只改状态没被投出去不算通过。`OutboxAdminHttpTest` / `OutboxAdminHttpDisabledTest` 起随机端口的真实 Tomcat，验 `/actuator/outbox` 的 200 与默认 404（`admin.enabled` 不开即使 exposure 里写了 `outbox` 也不可达）。`ReliableMessageAdminAutoConfigurationTest` 用 `FilteredClassLoader` 分别隐藏 actuator 与 micrometer 包，验「缺依赖时静默跳过」。

`GatewayRateLimitIntegrationTest`（gateway）用 Testcontainers 起 `redis:7.4-alpine`，把桶调成 `replenish-rate=1`、`burst-capacity=2`，经真实 Netty 连发 3 次：前两次 200、第三次 429 且响应体是 `Result{code:"429"}`、带 `Retry-After`；`GatewayRateLimitFilterTest` 覆盖维度选择与 fail-open，不需要容器。

`GatewayRoutingIntegrationTest`（gateway）不依赖 Docker（限流在它的配置里显式关闭）：用 JDK 自带 `HttpServer` 起一个下游桩服务，`@DynamicPropertySource` 注入两条测试路由，跑通「白名单直通 / 缺 token 返回 401 / token 无效返回 401 / token 有效时用 claims 覆盖客户端伪造的身份头」四类链路，断言的是网关真实经 Netty 转发后的下游请求头，因此能覆盖 `AuthGlobalFilter` 与路由配置本身。

`KafkaReliableMessageIntegrationTest`（athena-component-reliable-message-kafka）用 Testcontainers 起 `apache/kafka:3.9.1` 与 `mysql:8.4`，建表同样读 `docs/sql/reliable-message.sql`：`OutboxMessagePublisher.publish` 后 `dispatchOnce` 断言 `sent=1`、库中 `SENT`；不用 Spring 容器，直接拿原生 `KafkaConsumer` 拉记录，断言 key、`athena-message-id` 头与 payload；再拿这条记录喂 `ReliableKafkaListener`，第一次返回 true、第二次 false，去重表恰好一行。另一个用例把 producer 指向不可达地址（`max.block.ms`/`delivery.timeout.ms` 压到 1s），断言 `dispatchOnce` 记为 `retried=1`、库里仍是 `PENDING` 且 `retry_count=1`——发送失败绝不能被标成 `SENT`。装配侧由 `ReliableMessageKafkaAutoConfigurationTest` 覆盖，其中一条专门验「与 core 同时装配时 `MessageSender` 实际是 `KafkaMessageSender`」，钉住两个 `@ConditionalOnMissingBean` 的先后顺序。

`OrderRequestIdempotentIntegrationTest`（athena-order-service）验的是入口幂等本身：Testcontainers 起 `mysql:8.4`（`order.sql`），JDK `HttpServer` 冒充库存服务并记录命中次数与请求体，`@SpringBootTest(RANDOM_PORT)` 全程走真实 HTTP。六组用例：首次下单回复订单视图、`order_request` 的 `order_id` 已回填、桩上 `deductNo=order-<id>`；同号重发 `duplicated=true` 且 `orderId` 不变、订单数与桩命中数都不涨；两个线程 `CyclicBarrier` 同时提交同一个号，两个请求都 200 但只落一笔订单、只扣一次库存（撞唯一键那个走重放分支）；库存返回 409 时下单 503 且**订单表与占号表都为空**，恢复后同号能重新下成（占号行随事务回滚，号不会被烧掉）；参数矩阵 `requestNo` 缺失/空白/65 字符、`userId` 空白、`count=0` 一律 400 且不落任何行、不打下游；老 `GET /order/placeOrder` 返回 405。有效性实测：把 `claim` 的撞键分支改成 `return true`（关闭幂等），重发与并发两个用例变红（`第二次必须是幂等重放 ==> expected: <true> but was: <false>`、`expected: <1> but was: <2>`）。

`AuthGlobalFilterTest`（athena-gateway）用 `MockServerWebExchange` 不起容器，7 例覆盖鉴权过滤器的全部分支：缺 token/无效 token 各 401、claims 覆盖伪造身份头、白名单放行；新增三例钉住白名单计数——命中 `/actuator/**` 时标签是**配置项**而不是请求路径（并显式断言不存在以 `/actuator/health/readiness` 为标签的 series，防止请求路径这种无界基数进指标）、同一配置项命中三次累加到 3 且只有一条 series、OPTIONS 预检放行但不产生任何 series（预检频繁且与名单条目无关，算进去「死配置」判断就失效了）。有效性实测：删掉 `recordWhitelisted` 调用，两例变红（`expected: <1.0> but was: <0.0>`）。

`GatewayAuthWhitelistConfigTest`（athena-gateway）守住白名单的静态面：默认名单里不许有 `/**` 或 `/`（等于关掉整个网关鉴权）、不许出现 `/order/**`、`/stock/**`、`/point/**`、`/user/**` 这类业务前缀（要放开就该精确到 `/user/login`），并且 `application.yml` 与 `deploy/kubernetes/10-config.yaml` 都不许覆盖 `gateway.auth.whitelist`（有覆盖就等于代码里看不出生产实际名单）。有效性实测：往默认名单加一条 `/order/**`，`defaultWhitelistHasNoBusinessPrefix` 变红。

`OrderServiceImplTest`（athena-order-service）用 `@Mock OrderRejectionMetrics` 钉住拒绝原因的分支归属：四个参数校验各记自己的 reason（`invalid-request-no` 空白与超长各一次、`invalid-user`、`invalid-commodity`、`invalid-count`），不是合成一个「400」；库存返回 409 记 `stock-insufficient` 且业务码原样带回，测试里同时断言**不**记 `downstream-unavailable`；下游为 `null` 记 `downstream-unavailable`；幂等重放成功一次都不记（它回答的是「有多少请求被挡回去」）；撞唯一键但幂等记录还没回填订单号记 `in-flight-conflict` 且是 409。有效性实测：把 `insufficient` 恒置为 false，`countsStockInsufficient` 变红。

`OrderRejectionMetricsTest`（athena-order-service）验计数本身：同一 reason 两次累加到 2 且只有一条 series，不同 reason 各一条。`PlaceOrderDegradeIntegrationTest` 在熔断那条用例里加了一个增量断言：三次失败（两次下游 500、一次熔断降级）后 `reason=downstream-unavailable` 恰好 +3，证明 bean 装配与 Micrometer 接线都对——纯 Mockito 测不到这一层。

`GatewayRouteTimeoutIntegrationTest`（athena-gateway）用两条指向同一个「睡 800ms」桩的路由验 per-route 超时：带 `metadata.response-timeout=300` 的路由在 300ms 就 504，且断言耗时 < 800ms（若 per-route 没生效，它会等桩返回、变 200）；不带 metadata 的路由在全局 `response-timeout=5s` 下正常返回 200，证明收紧没污染别的路由；超时计数落在 `route=fast-api` 上。

`GatewayRouteTimeoutConfigTest`（athena-gateway）读 `application.yml` 守护配置：四条路由都必须有 `metadata.response-timeout`（漏配只会静默退回全局 10s）、值须与设计口径一致（stock/user 3000、order/point 10000）、不得小于 1000ms，且全局 `httpclient.response-timeout=10s` 兜底仍在。有效性实测：删掉 stock 路由的 metadata，`everyRouteDeclaresResponseTimeout` 变红（`stock-service 没配 metadata.response-timeout，会静默退回全局值`）。

`RouteConnectTimeoutTest`（athena-gateway）钉住连接超时的解析规则，与响应超时同口径：`metadata.connect-timeout=1200` 报 1200 且来源 `metadata`、字符串 `"1500"` 也认；没有 metadata 时回退全局 3000 并标 `global`，且 `overridesGlobal()` 为 false（这种路由不用自己换客户端）；两处都没配时 `millis=null` + `none`；负数与非法值 `"1s"` 都按「不设超时」处理成 0 并标 `metadata`——不回退全局；`0` 本身是合法值（明确禁用）。有效性实测：把负数分支改成回退全局，`negativeMeansDisabled` 变红。

`PerRouteConnectTimeoutRoutingFilterTest`（athena-gateway）验的是这个组件最要紧的性质——**换客户端没有副作用**：`clientFor(shared, 1000)` 返回复制体、`configuration().options()` 里 `CONNECT_TIMEOUT_MILLIS=1000`；共享实例的配置始终是全局 3000，不会被某条路由改掉（否则一条路由的设置污染全部）；同一个毫秒值复用同一个实例（不会每请求复制一份配置）；不同值给出不同实例；复制体与共享实例的 `configuration().connectionProvider()` 是同一个对象（不另起连接池）；0 表示明确禁用。有效性实测：把 `clientFor` 改成直接在 `delegate` 上 `option`（不返回复制体），`metadataOverridesConnectTimeout`、`differentMillisDifferentClient`、`zeroDisablesConnectTimeout` 三例一起变红。

`GatewayConnectTimeoutWiringTest`（athena-gateway）起真实网关上下文验装配：容器里 `NettyRoutingFilter` 只有 1 个、且是 `PerRouteConnectTimeoutRoutingFilter`，`routingFilter` 这个 bean 名已不存在。这条不能省——SCG 5.0.5 的 `routingFilter` **没有** `@ConditionalOnMissingBean`，只声明同类型 bean 会被自动配置定义覆盖（同名）或并存（不同名，请求被代理两次），单测发现不了。有效性实测：删掉 `ScgRoutingFilterDefinitionRemover` 那个 `@Bean`，本用例变红（拿到的是 SCG 原始实现）。

`GatewayRouteTimeoutConfigTest` 另外守住连接超时配置：四条路由都必须显式写 `metadata.connect-timeout`（order/point 2000、stock/user 1000）、且不得比全局值宽；全局 `httpclient.connect-timeout=3000` 必须存在（没有它，声明了 3 秒响应超时的路由在握手阶段还要等满 Reactor Netty 默认的 30 秒）。有效性实测：删掉 stock 路由的 `connect-timeout`，`everyRouteDeclaresConnectTimeout` 变红。

`GatewayRoutesEndpointTest`（athena-gateway）钉住诊断端点的解析规则，不起 Spring（纯单元 + `ApplicationContextRunner`）：`metadata.response-timeout=300` 报 300 且 `timeoutSource=metadata`；没有 metadata 时回退全局 10s 并标 `global`；metadata 为 `-1` 时 `timeoutMillis=null`、`timeoutSource=none`——**不回退全局**，这条与 `NettyRoutingFilter` 的语义必须一致，否则端点就成了「另一个真实」；数字字符串 `"3000"` 同样生效；`lb://` 路由去 `ReactiveDiscoveryClient` 查实例数并报 2；discovery 抛异常时 `instanceCount=null` + `instanceError` 带原因且不抛出；容器里没有 discovery client 时照样出超时信息、`instanceError` 说明原因；多条路由保持路由表顺序；`athena.gateway.routes-endpoint.enabled=false` 时不装配 bean。有效性实测：把负数分支改成回退全局，`negativeMetadataMeansNoTimeout` 变红。

`GatewayRoutesEndpointHttpTest`（athena-gateway）验对外形态：显式把 `gateway-routes` 加进 `management.endpoints.web.exposure.include` 后，`GET /actuator/gateway-routes` 返回 200，JSON 里有 `globalTimeoutMillis=10000`、`stock-service` 的 `timeoutMillis=3000` + `timeoutSource=metadata`，没有 metadata 的直连路由报 `timeoutSource=global`、`serviceId=null`；关掉 discovery 后 `instanceCount=null` 但端点仍 200——注册中心抖动不能把诊断端点变成 500。配套在 `GatewayRouteHealthIntegrationTest` 里加了一条：默认 `application.yml` 没把端点加进 exposure，`/actuator/gateway-routes` 必须是 404（端点 bean 存在但不可见），防止有人顺手把它开放到网关入口。

`GatewayDownstreamFailureIntegrationTest`（athena-gateway）验的是入口在「请求没送出去」时的响应契约：真实 Netty 网关 + 随机端口 + JDK `HttpServer` 桩。路由指向一个「先 `bind(0)` 拿号再关掉」的端口，断言 503 且 body 是 `{"code":"503","message":"下游服务不可用，请稍后重试"}`、不含 Spring 默认错误体的 `timestamp` 字段、`athena.gateway.downstream.failure{type=unavailable}` +1；路由指向故意慢 1 秒的桩、`response-timeout=300ms`，断言 504 与 `type=timeout` +1；路由指向自己返回 500 的桩，断言**原样透传** `{"error":"boom"}` 且两个计数都不动（业务 5xx 不能被改写成「下游挂了」）；未知路径仍是 404，确认没有替换掉默认 `ErrorWebExceptionHandler`。有效性实测：让 `classify` 永远返回 null（不接管），连接被拒那例变红——拿到的正是 `{"timestamp":"...","status":500,"error":"Internal Server Error"}`，即这个组件要消灭的响应；超时那例也变红（`expected: <504> but was: <null>`）。

`OrderCreatedConsumerTest` / `OrderCreatedConsumerIntegrationTest`（athena-alert-service）是消费侧的第一个真实使用方：单元用例钉住「坏消息必须抛出」——解析失败若被吞掉，监听器会把去重标记当成功保留，通知就永久补不回来；集成用例用 Testcontainers 起 `mysql:8.4`（脚本读 `docs/sql/reliable-message.sql`）与 `apache/kafka:3.9.1`，用原生 producer 发一条带 `athena-message-id` 头的 `order.created`，断言消费者只执行一次、去重表恰好一行 `spring-cloud-alert-service:order-created-notice`；再发同一条等 3 秒，处理计数与行数都不涨。另一个用例断言 `athena.reliable-message.dispatch-enabled=false` 时上下文里没有 `OutboxDispatchScheduler`——只消费的服务不该每 5 秒空扫一遍 outbox 表。

`AlertReceiptServiceTest` / `AlertReceiptIntegrationTest`（athena-alert-service）是告警回执的两层验证。
单测 10 例钉的是「坏数据不拖垮整批、状态映射、确认的两类错误」：缺 `fingerprint` 或 `alertname` 的告警被跳过且不写库、`resolved` 映射成 `RESOLVED` 并带 `endsAt`、写库异常先记 `failed` 再抛出（让 Alertmanager 重投）、缺 `by` 返回 400、确认没有 FIRING 事件的 fingerprint 返回 404、确认记的是「最近一轮」的 `startsAt`、`limit` 收口到 200/50、非法 `since` 返回 400 且不查库、空 payload 不碰数据库。
集成用例用 Testcontainers 起 `mysql:8.4`（同库加载 `docs/sql/reliable-message.sql` + `docs/sql/alert.sql`），`@SpringBootTest(RANDOM_PORT)` 跑真实 HTTP，POST 的是 Alertmanager 原样报文：
① firing 落 1 行、`pending` 里有它；② 同一报文再投一次仍是 1 行；③ ack 后 pending 清空、重复 ack 只留一行且不报错；④ 同一 fingerprint 又起新一轮（`startsAt` 变晚）→ 重新变成待确认（确认的是轮次，不是永久静音）；⑤ resolved 复用同一行、状态变 `RESOLVED`、pending 归零；⑥ ack 不存在的 fingerprint → `code=404`、缺 `by` → `400`；⑦ `GET /alert/events?limit=2` 只回最近的 2 条、`since` 之后的为空、非法 `since` 返回 400；⑧ 缺 `fingerprint` 的脏告警返回 `alert ok` 但库里 0 行。
有效性实测：把「未确认」判定里 `a.starts_at >= e.starts_at` 改成 `=`，④ 立刻变红（新一轮被旧确认盖住）；把 `/alertByAlertmanager` 的 `required=false` 去掉，空 body 用例变成 400 而不是 200。

`StockDeductIntegrationTest`（athena-stock-service）用真实 MySQL + 真实 Tomcat 把库存扣减钉住：扣减与扣光、库存不足 409 且**一行都不改**、商品不存在 404（不是 NPE 500）、参数矩阵（缺参、`null`、0、负数、空白、超长）全 400 且库存不动、绕过应用直接 `UPDATE ... SET count = -1` 被数据库 `CHECK` 拒绝。最关键的一条是并发：库存 10、两个线程各扣 6 同时发起，只有一个成功、另一个 409，最终库存 4——把实现换回「查出来减一遍再 updateById」，这条用例立刻报 `[ok, ok] expected: <1> but was: <2>`，正是超卖的样子。这条类里还加了指标接线的增量断言：库存不足一次后 `reason=insufficient` 恰好多 1 且 `not-found` 不动，商品不存在一次后 `reason=not-found` 恰好多 1——Spring 容器里的 `MeterRegistry` 与 `StockDeductRejectionMetrics` 是否真的连上，纯 Mockito 测不到。

幂等那几条（`POST /stock/deduct` + `deductNo`）钉的是「重发」这个更难发现的问题：同一个 `deductNo` 发两次，第一次 `applied=true`、第二次 `applied=false` 且库存仍是 97、`stock_deduct` 只有一行；两个线程同时提交同号各扣 30，恰好一个生效一个幂等命中、库存 70；库存 2 时扣 5 拿 409 后 `stock_deduct` 是零行，补到 10 后同一个号重试成功、库存 5——**409 不能把幂等号烧掉**，否则补货后调用方只能换号，账就对不上了。最后一条钉住「没有不带幂等键的入口」：老 `GET /stock/deduct` 已经删掉，`GET` 拿 405，库存与 `stock_deduct` 都不动——谁把它加回来，这条用例立刻变红。把 `claim` 的撞键分支临时改成 `return true`（等于关掉幂等），前两条立刻报 `expected: <false> but was: <true>` 与 `[applied, applied] expected: <1> but was: <2>`。

`StockServiceImplTest`（athena-stock-service）用 `@Mock StockDeductRejectionMetrics` 钉住六个 reason 的归属：请求体为空记 `invalid-body` 且一次都没插幂等记录；`deductNo` 空白与超长都记 `invalid-deduct-no`（不是 `invalid-commodity-code`）；`commodityCode` 空白单独一条；`count` 为 `null`/0/超 100 万三个分支共用一个 `invalid-count`；条件更新 0 行且查不到库存记 `not-found` 并反向断言**不**记 `insufficient`，商品存在但不够扣反过来。两条「不该计数」的也在这：幂等命中原样返回 `applied=false` 且 `stockMapper.deduct` 一次都没调、`record` 一次都没调；扣减成功同理。有效性实测：把 404 那处的 reason 换成 `insufficient`，`rejectsMissingCommodity` 立刻报 `expected not found but insufficient`。

`StockDeductAppliedMetricsTest`（athena-stock-service）验计数本身：`applied=true` 两次、`false` 一次各自累加，且没记过的标签查不到 series（拒绝分支不该产生 `applied` 序列）。`StockServiceImplTest` 在三条既有用例上补了口径断言：幂等命中记 `false` 一次且**不**记 `true`、成功记 `true` 一次且不记 `false`、参数校验两个都不记——「只有第一次算真扣」这条在真实容器里也断（`sameDeductNoOnlyAppliesOnce` 断言 `true` +1、`false` +1）。有效性实测：把幂等命中那处打成 `APPLIED`，单测 `replayDoesNotCount` 与集成测 `sameDeductNoOnlyAppliesOnce` 各红一例。

`StockDeductArchiveTest`（athena-stock-service）在真实 MySQL 上钉归档的边界：40 天前的幂等记录删掉、10 天前与正好等于 cutoff 的都留着；`batch=2 / maxBatches=3` 时 7 条过期行一轮只删 6 条、下一轮删完（分批真的在执行，不是一次 DELETE 到底）；窗口外没有行时返回 0 且不碰窗口内的行；表名写错时 scheduler 只记日志不抛出。参数校验也在这条里：`batch-size`/`max-batches` 非正、表名带分号、`retention` 短于 1 天、`interval` 为零都拒绝装配。指标用 `SimpleMeterRegistry` 直接断言：两轮共删 4 条后 `result=deleted` 累计 4、5 条里删 3 条后行数 Gauge 是 2、表不存在时 `result=failed` 是 1 而 `deleted` 仍是 0——「删不动」必须能在监控上看见，不然和「没东西可删」长得一样。实测把 `WHERE created_at < ?` 换掉，三条用例立刻变红（`expected: <1> but was: <3>`）。`StockDeploymentSwitchTest` 读清单断言 `athena-stock` 的 env 有 `ATHENA_STOCK_DEDUCT_ARCHIVE_ENABLED=true`、共享 ConfigMap 不含 `ATHENA_STOCK_`、别的 Deployment 不带这个开关；把开关名改成 `_TYPO` 立刻报「归档没在集群里打开」。

`PointCreditConsumerIntegrationTest`（athena-point-service）测的是账务类消费最关键的一件事：**去重键被归档之后，钱还会不会多算**。Testcontainers 起 `mysql:8.4`（`point.sql` + `reliable-message.sql` 同库）与 `apache/kafka:3.9.1`，发一条事件后断言余额与流水各就位；重发同一条被去重表挡下；然后**手工删掉 `athena_consumed_message` 里那一行再重发**，断言余额与流水仍只有一份——这条用例钉住 `point_flow.uk_message_id` 的必要性，否则归档窗口一过就会重复加分。另一个用例直接调 `creditOnce` 验证新用户首次入账自动建账户。`PointRewardRuleTest` 与 `OrderCreatedPointConsumerTest` 覆盖金额取整、缺字段抛出、金额不足 1 元不入账。

`PointFlowQueryIntegrationTest`（athena-point-service）用真实 MySQL + 真实 Tomcat 断言查询接口的 HTTP 响应：三笔入账后按时间倒序返回、余额与明细同响应、`limit=2` 只给最新两条、缺 `pointCode` 与 `limit=0` 都是 400 且响应体仍是 `Result`（controller 的两个参数都声明成可选，缺参也走 service 校验，避免同一个接口出现 ProblemDetail 与 Result 两套错误结构）；另有「账户没有流水返回空列表而不是 404」。`PointFlowQueryTest` 在不启容器的情况下覆盖空/超长 `pointCode`、`limit` 为 0/负数/101 的 400，以及默认 20 与边界 1/100。

`PointBackfillSqlTest`（athena-point-service）在真实 MySQL 上跑部署清单里那段回填 SQL——**SQL 不抄到测试里**，直接从 `deploy/kubernetes/45-point-backfill.yaml` 的 ConfigMap 取，改了清单测试跟着变。三条断言：完全没有批次的账户按余额补一个永不过期批次、余额为 0 的账户不补；连跑两次仍只有一批（脚本按「账户没有任何批次」自幂等）；**已有批次但余额更多的账户一动不动**——那种是账已经不平，回填顺手补一批会把不平的账盖成平的。

`PointDeploymentSwitchTest`（athena-point-service）不起 Spring，直接读 `deploy/kubernetes/` 清单，把「开关有没有真的打开」变成构建期约束：`athena-point` 的容器 env 必须含 `ATHENA_POINT_EXPIRY_ENABLED=true` 与 `ATHENA_POINT_RECONCILE_ENABLED=true`（漏了就是线上从不清理过期批次、对账从不跑）；共享 ConfigMap `athena-env` 里不得出现 `ATHENA_POINT_*`（共享 ConfigMap 会被网关、用户服务一起加载）；任何 Deployment 不得默认打开 `ATHENA_RELIABLE_MESSAGE_KAFKA_LAG_ENABLED`（集群没有 Kafka 时会持续触发采集失败告警）。实测把清单里的开关名改错，这条用例立刻报「过期任务没在集群里打开」。

`PointReconcilerTest`（athena-point-service）直接用 Testcontainers 的 `mysql:8.4` + `JdbcTemplate` 跑对账，**不起 Spring 上下文**——对账只依赖三张表和 `MeterRegistry`，把 seata/eureka 拉起来只会更慢更脆。用例覆盖三类结果：正常账户零误报、余额偏大（`diff=+5`）与偏小（`diff=-6`）都能定位到账户、孤儿流水归到第二类且 `diff` 是负的流水合计、余额有而批次没有（`lotTotal=0`、`diff=30`）单独归到第三类；另有「按先到期先扣消耗批次后三条数仍然一致、对账为 0」，以及 `max-mismatch=1` 时只返回一条、Counter 跨两轮累计为 4、Gauge 只反映最近一轮（余额对流水与余额对批次各命中一次，所以是 2）——这条钉住「告警看 Gauge」，避免有人把 Gauge 写成累加。`PointReconcileConfigurationTest` 用 `ApplicationContextRunner` 验 `athena.point.reconcile.enabled` 不开时两个 bean 都不存在，开了之后 `interval`/`max-mismatch` 能绑定且调度器 `isRunning()` 为真。

`PointAdjustServiceTest`（athena-point-service）先在真实 MySQL 上钉住一个容易被写错的事实：**同时改余额和流水的调账不改变两者的差额**，所以修账必须走 `REPAIR`（只改余额、以流水合计为准）。用例覆盖：加分建账户、扣分、扣成负数 409 且不留痕、同号重试与两线程并发同号只生效一次（余额只变一次、审计与流水各一条）、参数与 `mode` 校验、`COMPENSATE` 后差额不变、`REPAIR` 把差额清零且不新增流水、`REPAIR` 修孤儿流水（账户行不存在时按流水合计建行）、账已平时 `REPAIR` 返回 `applied=false` 且不写审计。`PointAdjustHttpTest` 起真实 Tomcat 验 200/400/409 与 `Result` 形状，并断言调账后 `/point/flow` 能看到 `point-adjust:<adjustNo>` 这一笔；`PointAdjustControllerToggleTest` 验开关不开时控制器压根不装配。

`PointAdjustQueryTest` / `PointAdjustQueryIntegrationTest`（athena-point-service）验调账记录查询：前者用 mock 仓储覆盖参数校验（空/超长 `pointCode`、`limit` 0 与 101、`beforeId` 0 与负数）以及「多查一条判 `hasMore`」「不足一页时为假」「游标原样下传」；后者用真实 MySQL + Tomcat 走完整翻页：三笔调账倒序返回且 `balanceBefore/balanceAfter` 与写入顺序一致，`limit=2` 时 `hasMore=true`，用第一页最后一条的 `id` 作 `beforeId` 取第二页，两页拼起来正好三条、不重不漏——这条钉住键集分页的语义，offset 分页在有新记录插入时会重复或漏记。

`PointLotTest`（athena-point-service）在真实 MySQL 上验批次模型本身，重点是 `ORDER BY expire_at IS NULL, expire_at, id` 在数据库里的真实行为：入账建批且到期时间约等于「现在 + ttl」、`ttl` 为 0 或负数时 `expire_at` 为 `NULL`、同一 `messageId` 重复建批撞 `uk_lot_message`、先到期先扣、永不过期批次排在最后（扣光其他批次才动它）、跨三批扣减、批次不够时返回实际消耗量而不抛异常。

`PointLotQueryTest` / `PointLotQueryIntegrationTest`（athena-point-service）验批次查询：前者用 mock 仓储覆盖空/超长 `pointCode`、`limit` 0 与 201 的 400、默认 50 与 `includeExpired` 默认 false 的下传、边界 1/200，以及「时间格式化到毫秒」「永久批次 `expireAt` 为 null」「过期批次 `expired=true`」；后者用真实 MySQL + Tomcat 往 `point_lot` 直接种三种批次（已过期未清 20、未来到期 30、永久 40，余额 90），断言默认只返回两条且顺序是先到期再永久（与 `consumeFifo` 同一句排序，第一条就是下一笔扣减会先消耗的批），`expiredRemaining=20`、`nextExpireAt` 等于那条未来批次的到期时间、`balance` 与 `lotTotal` 同为 90；`includeExpired=true` 才出现第三条且按到期时间排在最前；`limit=1` 只截明细、不动 `availableLots`/`availableTotal`；无批次账户返回零值而不是 404。

`PointDeductLotTest`（athena-point-service）验扣减与批次的联动：扣减先消耗最早到期批次、跨批继续消耗、永不过期最后扣、扣光后批次合计为 0；最关键的一条是**余额不足时 409 且批次消耗随事务回滚**——扣减的顺序是「写负流水 → 消耗批次 → 条件扣余额」，如果三步不在一个事务里，一次失败的扣减会白白吃掉用户的批次。

`PointExpireSchedulerTest`（athena-point-service）验过期任务：到期批次清零、写 `point-expire:<lotId>` 负流水、余额同步减少，且余额与批次合计仍然相等；重复跑不重复冲减（流水唯一键）；**余额不足以冲减时整批回滚**——批次剩余保持原值、不留「只有流水没有余额变动」的记录、`failed` 指标 +1；`expire_at` 为 `NULL` 的永久批次不被处理；`batch-size=2` 时三轮只处理两批；调度器启停与「间隔为 0 / batch-size 为 0 直接抛异常」。`PointCreditConsumerIntegrationTest` 另加一条：`creditOnce` 入账后批次到期时间约 365 天，重复消息不会重复建批。

`HealthProbeIntegrationTest`（athena-point-service）用真实 Tomcat + 真实 MySQL 验探针契约：`/actuator/health/readiness`、`/liveness`、整体 `/health` 都返回 200 且 `UP`；再直接读 `Environment` 断言 `server.shutdown=graceful`、`spring.lifecycle.timeout-per-shutdown-phase=20s`，以及 **readiness 分组含 `db`、liveness 分组只有 `livenessState`**。后一条是这套配置里最容易被后改坏的地方：`db` 一旦进了 liveness，数据库抖动就会变成全集群重启，所以用用例把它钉住。
`GatewayRouteHealthIndicatorTest`（athena-gateway）验路由表判定：路由非空 → `UP` 且 detail 带 `routeCount`/`routeIds`；空表 → `DOWN` 并给出排查方向；`RouteLocator` 抛异常或挂住（`Flux.never()` + 50ms 超时）→ `DOWN` 带异常信息，不会把探针拖死；15 条路由时 detail 只列 10 个、`routeCount` 仍是 15；`athena.gateway.health.routes.enabled=false` 时不注册 Bean。
`ConsumerLagCalculatorTest`（athena-component-reliable-message-kafka）钉住 lag 口径：正常差值、没提交过 offset 用 earliest 兜底、日志被清理时按 earliest 算、已提交 offset 超过 latest 时记 0 不报负数、按 topic/分区排序、topic 前缀过滤。

`ConsumerLagMonitorTest` 验调度闭环：采集成功把分区 lag 与成员数写进指标、`success=1`；采集抛异常时 `success=0`、错误计数 +1 且**旧数据不被覆盖**；没有消费组不启动调度；间隔为 0 直接拒绝；`stop()` 关掉 AdminClient。

`ConsumerLagAutoConfigurationTest` 验装配条件：默认关闭、打开后三个 Bean 齐全且随容器启动、`group-ids` 为空时回落到 `spring.kafka.consumer.group-id`、两个都没有时容器照常起但调度不启动、容器里没有 `MeterRegistry` 时不装配（`@ConditionalOnClass` 管不了这件事，必须 `@ConditionalOnBean` + `afterName` 才成立）。

`ConsumerLagCollectorIntegrationTest` 用真实 `apache/kafka:3.9.1`：造 3 条消息并把 offset 提交到 0 后关闭消费者（有已提交位点、没有成员，正是停摆现场）→ `lag=3` 且 `members=0`；追平到 latest → `lag=0`；topic 前缀不匹配不产出任何行；broker 不可达整体抛出交给调用方标 unknown。


`GatewayRouteHealthIntegrationTest` / `GatewayServiceRouteIntegrationTest`（athena-gateway）用真实网关 + JDK `HttpServer` 桩下游，通过 `spring.cloud.discovery.client.simple.instances` 把 `lb://spring-cloud-point-service`／`-stock-service` 指到桩端口，断言下游收到的是 `GET /point/lot?pointCode=U1&limit=5`、`POST /stock/deduct`——**路径与 query 原样到达**。这条用例拦的是 `StripPrefix`：原先四条路由都带 `StripPrefix=1`，而下游控制器自己映射在 `/point`、`/stock` 上，剥掉前缀后实际转发成 `/lot`、`/deduct`，线上必 404。另有「未配路由的 `/alert/notify` 返 404 且不打到下游」。`GatewayRouteTableTest`（athena-gateway）不起 Spring，读 `application.yml` 与 `deploy/kubernetes/40-business-services.yaml`：每个业务 Deployment（排除 alert、api-docs）必须有同名前缀路由、uri 为 `lb://spring-cloud-<name>-service`、predicates 恰为 `Path=/<name>/**` 且**没有 filters 段**；dev / k8s 两个 profile 不得再各自声明路由；路由 id 恰好四个。清单加服务而路由没加，这里直接红。

`GatewayRouteHealthEmptyRoutesIntegrationTest`（athena-gateway）真实启动网关验分组接线：dev 配置有路由时 `/actuator/health/readiness` 返回 200 `UP`、`/liveness` 也 200；切到没有路由的 profile 后 readiness 转 **503 `DOWN`**，而 liveness 仍 200 `UP`——空路由表是配置问题，重启解决不了，不能连带触发重启。


`PointDeductServiceTest`（athena-point-service）在真实 MySQL 上钉住扣减的两条硬约束：**不能扣成负数**、**同号只能扣一次**。用例覆盖正常扣减写负流水、余额恰好扣光、余额 10 扣 11 返回 409 且不留任何流水、同号重试与两线程并发同号都只扣一次、余额 10 时两笔不同号各扣 10 并发只有一个成功且余额为 0（不是 -10）、参数校验全部 400 且 `rejected` 计数为 7、扣减后对账仍为 0。`PointDeductHttpTest` 起真实 Tomcat 验 200/409/400，并断言 `/point/flow` 里能看到 `point-deduct:<deductNo>` 这条负值流水；`PointDeductControllerToggleTest` 验开关不开时控制器不装配。

`ReliableKafkaListenerMetricsTest` / `MicrometerConsumerMetricsRecorderTest`（athena-component-reliable-message-kafka）守的是告警的「标尺」：`athena.consumer.messages` 靠 `result` 标签区分 processed/duplicate/failed，告警表达式写死了这些标签值，所以测试直接把标签值断言死；另有用例断言耗时只在真正执行的那次记录、不存在 `MeterRegistry` 时退化成 `NOOP` 不抛 NPE，以及业务异常既记 `failed` 又原样抛出（否则 offset 会被误提交）。

`ConsumedMessageArchiverTest`（athena-component-reliable-message）在真实 MySQL 上验去重表归档：只删 `consumed_at` 早于保留窗口的行、窗口内一行不动；积压 5 条而单批 2 条时分多批删完；`max-batches=1` 时一轮只删一批（钉住「单轮总量有上限」）；同样重要的是语义用例——归档后同一个 `(consumer, message_id)` 再次 `markConsumed` 返回 true，说明去重表是滑动窗口而不是永久账本。`ConsumedMessageArchiveAutoConfigurationTest` 验默认不装配、`archive.enabled=true` 才装配，且 `retention`/`interval`/批大小绑定正确。

断言原则：集成测试跑真实 HTTP，单元测试用 `WebTestClient`/MockMvc 直连；两者都不能用「只要不抛异常」当通过标准。

### 本地联调冒烟（可选）

集成测试之外，改网关、鉴权、注册中心相关代码后建议跑一次真实链路：

```bash
docker run -d --name athena-mysql -p 13306:3306 -e MYSQL_ROOT_PASSWORD=root mysql:8.4
# 等 MySQL 初始化完成（日志出现 ready for connections）再导入
docker exec -i athena-mysql mysql -uroot -proot < docs/sql/user.sql

export DB_HOST=127.0.0.1 DB_PORT=13306 DB_USERNAME=root DB_PASSWORD=root
export JWT_PRIVATE_KEY=... JWT_PUBLIC_KEY=...   # 同上，Base64 单行
export LOG_PATH=/tmp/athena-logs

java -jar platform/athena-eureka-server/target/*-execute.jar &
java -jar services/athena-user-service/target/*-execute.jar &
java -jar platform/athena-gateway/target/*-execute.jar &

curl -X POST http://localhost:8091/user/login -H 'Content-Type: application/json' \
  -d '{"username":"admin","password":"123456","tenantId":"T000001"}'
```

注意两点：启动顺序是 eureka → 业务服务 → 网关；运行必须用 `-execute.jar`，普通 jar 只有类没有 `Main-Class`。


## 代码规范检查

Checkstyle 与 Spotless 都已绑定到 `validate` 阶段，`mvn test` / `mvn package` 会先检查主源码和测试源码，违规直接失败。

```bash
mvn checkstyle:check        # 单独执行
mvn checkstyle:check -Dcheckstyle.failOnViolation=false   # 只报告不失败

# 自动整理（去无用导入、去行尾空格、补末尾换行）；BOM 模块无 parent，需排除
mvn -B com.diffplug.spotless:spotless-maven-plugin:2.44.3:apply -pl '!athena-bom'
```

规则文件 `config/checkstyle/checkstyle.xml`，当前强制项：无制表符、文件末尾换行、行宽 ≤ 200、无未使用/重复/星号导入、`if/else/for` 必须带花括号、字符串比较用 `equals`、重写方法加 `@Override`；命名遵循阿里规约（类 UpperCamel、方法/变量 lowerCamel、常量 UPPER_SNAKE、包全小写）。

Spotless 只做整理类操作，不改缩进和换行风格，避免历史代码被整体重排；格式化范围是 `src/main/java` 与 `src/test/java`。

## 阿里巴巴规约落地方式

官方 `p3c-pmd` 最新版本仍是 2.1.1（2020 年），依赖 PMD 6.15.0、编译目标 Java 8，无法解析本项目使用的 Java 16+ 语法（如 `instanceof` 模式匹配），强行接入会导致大面积解析失败，因此没有引入，改为两条路径落实：

- 机械可判定的规则写进 Checkstyle：命名规约、星号/无用导入、花括号、字符串比较、`@Override`。
- 语义类规则人工整改：日志统一 SLF4J 占位符、禁止 `printStackTrace`、`InterruptedException` 必须恢复中断标志、线程池明确拒绝策略与优雅关闭、魔法值提常量、日志中不拼接字符串。

未强制项：注释掉的代码清理、Javadoc 完整性与 `@author` 信息、所有魔法值常量化。这些改动面大且容易与业务改动混在一起，需要时单独一轮处理。
