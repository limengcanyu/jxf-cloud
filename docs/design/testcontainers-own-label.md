# 58 个测试容器，只有一个能认出来是谁起的

## 为什么做

第 73 件收尾时我跑了一条命令收干净测试容器：

```bash
docker rm -f $(docker ps -a --filter "label=org.testcontainers=true" --format "{{.ID}}")
```

它删了 12 个，其中两个是**别的仓库刚起的构建**（`admiring_shaw` 和 `testcontainers-ryuk-34fe10db`，状态都是 Up about a minute）。`label=org.testcontainers=true` 是 Testcontainers 给**所有**容器打的标记，不分仓库、不分进程，按它删就是按机器删。

这件事之前已经发生过一次，结论写进了经验里：「以后只动自己的镜像与容器」。但本仓当时**没有任何办法认出自己的容器**——58 处构造清一色是 `new MySQLContainer(DockerImageName.parse("mysql:8.4"))`，没有一个 label，跑起来就是一个随机形容词的名字（`romantic_hamilton`、`hungry_jones`），和别人的完全一样。

而抖动恰恰需要清理：`StockAdjustArchiveTest` 在第 72、73 件连续两轮挂 12 条 `Communications link failure`，现场都是 12 个遗留的 `mysql:8.4` 占着内存；单跑该类 12/12 绿。也就是说「清理」是恢复路径，但恢复路径本身是危险的。

## 在哪跑

两处：

- **Java 侧**：每个测试类构造容器时打 label，随容器一起创建。
- **`verify.sh`**：构建**开工前**清一次（上一轮被 kill 留下的孤儿）、**构建后**清一次（无论成功失败）、**被 Ctrl-C 打断时**也清一次。开关是 `--keep-containers`，默认清。

## 落地了什么

### 一、58 处构造统一打 label

`io.jxf.project=jxf-cloud`，写在 `DockerImageName.parse(...)` 之后、其他链式调用之前：

```java
private static final MySQLContainer MYSQL = new MySQLContainer(DockerImageName.parse("mysql:8.4"))
        .withLabel("io.jxf.project", "jxf-cloud")
        .withDatabaseName("seata_stock")
```

分布：MySQL 48 个文件 / Redis 5 / Kafka 4，其中 3 个文件各构造两个容器，合计 **55 个文件、58 处**。`generic` 型容器是 `new GenericContainer<>(...)`，正则要认 `<>` 而不是 `<?>`——第一版漏了这 5 处，靠「有 `new *Container` 但没被改写」的反查才捞出来。

label 用字符串字面量而不是常量类：`athena` 没有跨模块共享的测试工具模块，为一个 label 新建 test-jar 会把 reactor 结构和 26 个模块的依赖都动一遍，代价远大于收益。

### 二、`verify.sh` 只按本仓 label 清

```bash
OWN_TC_LABEL="io.jxf.project=jxf-cloud"

own_testcontainers() {
  command -v docker >/dev/null 2>&1 || return 0
  docker ps -aq --filter "label=${OWN_TC_LABEL}" 2>/dev/null || true
}
```

三个时机都走同一个函数，输出只有一行，且只在真清了东西时才打印：

```
[containers] 开工前：清掉本仓测试容器 2 个（label=io.jxf.project=jxf-cloud）
```

中断路径上这条清理是必要的：`trap 'kill "$BUILD_PID"; clean_own_containers "被中断"' INT TERM`。JVM 被 kill 时 ryuk 来不及收，容器就留在那占内存，下一轮起不来——这正是「中途 kill 构建会留下孤儿容器」的成因。

**ryuk 容器不清**。它不带用户 label，也不该清：ryuk 自己有空闲 10 秒退出的逻辑，而别人的构建正在用它，删了会打断别人。

## 判据

新增 4 条自测（`--selftest` 从 24 条变 28 条），全部用假 `docker` 验行为，不看源码文本：

| 判据 | 靠什么证明 |
| --- | --- |
| 只删本仓容器 | 假 docker 收到本仓过滤时回 `own1 own2`、收到别的过滤时回 `other1 other2`；`rm` 的实参必须只有 `own1 own2` |
| 报出个数 | 输出必须含「清掉本仓测试容器 2 个」 |
| 本仓没有容器时不说话、不调 `rm` | 假 docker 返回空，输出为空且 `rm` 日志文件不存在 |
| `--keep-containers` 一律不动 | `CLEAN_CONTAINERS=0` 时输出为空且没有 `rm` 日志 |

假 docker 有个坑：`docker rm -f a b` 的第一个参数是 `-f`，直接 `printf '%s\n' "$@"` 会把 `-f` 也记进去，断言写成 `own1 own2` 就永远红。要跳过 `-f`。

## 验收

### 真实容器带上了 label

跑 `StockAdjustArchiveTest`（12/12 绿，60.74s），测试进行中抓：

```
$ docker ps --filter "label=io.jxf.project=jxf-cloud" \
    --format '{{.Names}} {{.Image}} label={{.Label "io.jxf.project"}} {{.Status}}'
romantic_hamilton  mysql:8.4  label=jxf-cloud  Up 26 seconds
```

同一时刻按机器级过滤看，能看到 4 个：

```
keen_edison                     postgres:16-alpine      Up 17 seconds   本仓label=
testcontainers-ryuk-18c54642…   testcontainers/ryuk:0.12.0  Up 17 seconds  本仓label=
romantic_hamilton               mysql:8.4               Up 31 seconds   本仓label=jxf-cloud
testcontainers-ryuk-e56a32da…   testcontainers/ryuk:0.14.0  Up 32 seconds  本仓label=
```

`keen_edison` 是 `postgres:16-alpine`，不是本仓用的镜像，起得比本仓的容器还晚——**这就是第 73 件会被误删的那一类**。按本仓 label 过滤只看得到 `romantic_hamilton` 一个。

### 反向验证：只动自己的

起两个对照容器，一个打本仓 label、一个打机器级 label，然后调用真实的 `clean_own_containers`：

```
$ docker run -d --name an74-own   --label io.jxf.project=jxf-cloud alpine sleep 300
$ docker run -d --name an74-other --label org.testcontainers=true   alpine sleep 300

$ clean_own_containers "反向验证"
[containers] 反向验证：清掉本仓测试容器 1 个（label=io.jxf.project=jxf-cloud）

$ docker ps --format '{{.Names}}' | grep an74
an74-other
```

本仓那个被删，`org.testcontainers=true` 那个活着。第 73 件那条命令在这里会两个都删。

### 测试后不留容器

测试正常结束后 `docker ps -a --filter "label=io.jxf.project=jxf-cloud"` 为空——ryuk 自己收干净了，`verify.sh` 的清理是兜底，不是主力。

## 不做

- **不改 48 个测试类的起库逻辑**（超时、重试、就绪探针）。这一件只解决「认得出是谁的、只删自己的」；`Communications link failure` 的根因是同一时刻容器太多、内存不够，改测试代码治不了。
- **不清 ryuk 容器**。见上。
- **不动 `~/.testcontainers.properties`**。那是全局配置，会同时影响本机所有仓库。
- **不给 `athena` 建共享 test 工具模块**。为一个 label 动 reactor 不划算。
- **不把 `docker` 调用做成可注入的抽象层**。`verify.sh` 里两处调用，加一层间接不值得。
