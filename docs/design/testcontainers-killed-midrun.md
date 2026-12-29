# 容器跑到一半被人删了，测试只会说「连不上库」

## 为什么做

第 72、73 件连着两轮全量回归，都在同一个地方挂：`StockAdjustArchiveTest` 12 条全 `Communications link failure`。当时的判断是「同机抖动，容器太多占内存」，处理方式是在开工前清一遍容器——**方向对了一半，原因没说对**。

这一件先把原因钉死。

### 签名

两轮的失败形状一模一样，只是第一条失败与否差一条：

| 轮次 | 结果 | 第一条耗时 | 之后各条 |
| --- | --- | --- | --- |
| 第 73 件 | 12 errors | 9.835 s | 0.009 / 0.084 / 0.020 s |
| 本件复现 | 11 errors | 6.894 s | 0.019 / 0.010 / 0.007 s |

一条慢、其余全部秒级失败，说明**不是**「库慢」也不是「连不上」：`MYSQL.start()` 已经成功（否则是整个类初始化失败，报 `ExceptionInInitializerError`，而不是每条用例各报一次 `CommunicationsException`），是**容器在测试执行期间消失了**——正在跑的那条撑了几秒才断，后面每条连不上、立即失败。

### 谁删的

`Testcontainers` 会给**每一个**容器打 `org.testcontainers=true`，这个标签去不掉。而同机其他仓库的构建收尾，用的正是按这个标签的机器级删除：

```bash
docker rm -f $(docker ps -a --filter "label=org.testcontainers=true" --format "{{.ID}}")
```

本机常态就有 2～4 个别的仓库构建在跑（`--preflight-only` 每轮都能看到）。它们一旦收尾，我们的容器一起被删。第 74 件让我们不再误删别人，但**别人删我们这件事，从我们这一侧拦不住**——标签是 Testcontainers 打的，不是我们写的。

### 复现

删早了没用：等 `Container is started` 之前删，`start()` 会重建容器，测试仍然 12/12 绿，只是慢到 170.7 s（`start()` 内部本来就带连接重试，能等到 `startupTimeoutSeconds`）。

要在 `static { MYSQL.start(); initSchema(); }` 跑完、测试已经进入执行之后再删：

```
[INFO] tc.mysql:8.4 -- Container is started (JDBC URL: jdbc:mysql://localhost:59431/seata_stock)
   ... 等 10 秒，让 initSchema 与首条用例进入 ...
$ docker rm -f 3fb3826e1aa7
→ Tests run: 12, Failures: 0, Errors: 11, Time elapsed: 26.40 s
   （第一条 6.894 s，其余 0.019 / 0.010 / 0.007 s）
```

签名与第 73 件逐字一致。结论确定：**这 12 条 ERROR 是外部删容器造成的，不是代码问题，也不是内存不足**。

## 在哪跑

`scripts/verify.sh`，构建失败之后、退出之前。

## 落地了什么

新增一个判定函数与一段重跑：

```bash
should_auto_rerun <日志路径>    # 三个条件同时成立才返回 0；自己不打印——triage 那段 print_failures 已经打过
```

三个条件：

1. **开工时同机有别的构建**（`PREFLIGHT_CONCURRENT > 0`）。这是抖动的前提——CI 上没有别的构建，不该重跑；重跑一次要多花 4～15 分钟。
2. **失败日志命中容器层症状**（复用已有的 `failure_triage`，判据是 `Communications link failure` / `Could not start container` / `header parser received no bytes`）。
3. **还没重跑过**（`ATHENA_AUTO_RERUN` 未设置）。

命中后：

```
===== 自动重跑一次 =====
  第 1 次失败是容器层的症状，且开工时有 1 个同机构建在跑。
  这不是代码结论：先清本仓容器，再只复跑失败的模块；重跑还红就按普通失败处理。
--rerun-failed: 从 /tmp/an75_auto2.log 认出 1 个模块：athena-stock-service
```

`[containers] 重跑前：…` 只在真清到东西时打印——正常情况上一段的「构建后」已经清干净了，所以这里通常什么都不说。

然后用 `exec` 递归调用自己，复用已有的 `--rerun-failed`：

```bash
ATHENA_AUTO_RERUN=1 exec "$0" --rerun-failed "$LOG" -l "${LOG%.log}-rerun.log" $PASS_ARGS
```

不重写「认失败模块 / `-pl :x -am`」这套逻辑——`--rerun-failed` 第 71 件就做好了，它认的是 `FAILURE` 行、去重、别的仓库模块不误认。

## 判据

5 条自测（`--selftest` 从 28 条到 33 条），全部只喂日志文本与并发数，不依赖真实 docker：

| 判据 | 输入 | 期望 |
| --- | --- | --- |
| 该重跑 | 并发 2 + 抖动日志 + 未重跑 | 返回 0 |
| 并发为 0 不重跑 | 并发 0 + 抖动日志 | 返回 1 |
| 干净日志不重跑 | 并发 2 + `BUILD SUCCESS` 日志 | 返回 1 |
| 只重跑一次 | 并发 2 + 抖动日志 + 已重跑 | 返回 1 |
| 可以关掉 | 并发 2 + 抖动日志 + `--no-auto-rerun` | 返回 1 |

## 验收

自测只能证明「判据对」，证明不了「真实链路会重跑」。所以造一次真的抖动：先起一个假并发构建（`bash -c 'exec -a mvn sleep 1800'`，`ps` 里显示 `mvn 1800`，`--preflight-only` 认成「同机还有 1 个构建在跑」），再跑 `./scripts/verify.sh -m athena-stock-service --no-k8s -l /tmp/an75_auto2.log`，等日志出现 `Running com.spring.cloud.stock.service.archive.StockAdjustArchiveTest` 之后 12 秒，`docker rm -f` 掉那个 MySQL 容器——复刻上面「谁删的」那一幕。

```
[preflight] WARN 同机还有 1 个构建在跑 …
[containers] 构建后：清掉本仓测试容器 11 个（label=io.jxf.project=jxf-cloud）
===== BUILD FAILURE (222s) =====
[ERROR] Tests run: 12, Failures: 0, Errors: 12, … StockAdjustArchiveTest
[ERROR] Tests run: 163, Failures: 0, Errors: 12      ← 24 处 Communications link failure
-- 这像是同机抖动，不一定是代码 --
===== 自动重跑一次 =====
  第 1 次失败是容器层的症状，且开工时有 1 个同机构建在跑。
--rerun-failed: 从 /tmp/an75_auto2.log 认出 1 个模块：athena-stock-service
[containers] 构建后：清掉本仓测试容器 12 个（label=io.jxf.project=jxf-cloud）
===== BUILD SUCCESS (271s) =====
[INFO] Tests run: 163, Failures: 0, Errors: 0
EXIT=0
```

一次抖动、一次重跑、163 条全绿、退出 0。两件事只有真实链路才看得见：重跑走的是 `exec` 出来的**新进程**（它重新 preflight 了一遍，报「同机还有 2 个构建在跑」）；`--rerun-failed` 只认失败的那一个模块，没把 37 个模块重跑一遍。

对照面：不造并发时（`PREFLIGHT_CONCURRENT=0`）同一份失败日志**不会**重跑，这条由自测第 2 条覆盖，也正是 CI 上的行为。

## 不做

- **不去阻止别的仓库删我们的容器**。标签是 Testcontainers 打的，改不了；唯一的办法是让对方也按 label 隔离，那是别人的仓库。
- **不给 48 个测试类加「容器死了就重启」的自愈**。`static` 块 + `@BeforeEach` 新建连接这种写法，自愈要改每个类的结构；脚本层重跑一次覆盖全部，代价小一个数量级。
- **CI 上不重跑**。不是靠 workflow 关，是靠「并发为 0」这个判据自然不成立——CI runner 上只有它自己。
- **不在重跑绿了之后当成「通过」而不说**。结论里明写第几次是抖的，读数照常打印。
- **不重跑第二次**。抖一次可能是别人的收尾脚本，抖两次说明环境本身撑不住，该修环境。
