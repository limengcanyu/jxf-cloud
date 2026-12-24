# 跑批之前先看看机器上还有谁在跑

## 1. 目标

`./scripts/verify.sh` 一次要跑十五分钟。2026-12-24 这次全仓回归连挂两次，两次都不是代码问题：
第一次 `IdempotentIntegrationTest` 四条红在 `expected: 200 but was: 503`——Redis 容器日志写着 started，
连映射端口是 `Connection refused`；第二次 `PointAdjustHttpTest` 整类 `ExceptionInInitializerError`，
根因是 `<clinit>` 里建表连不上库。`ps` 一看就明白：同一个 Mac 上还有 `yichen-mall`
（maven 容器里跑 `FlashSaleServiceTest`）和 `yichen-erp`（`SubcontractTest`）在跑，Docker VM（16.8G）
被挤住了。等它们跑完，第三次一遍过，925 条全绿。

这条经验现在只写在 `TESTING.md` 里靠人记。这件把它变成脚本开跑前的一行提示：**机器能看出来的事，不要等人想起来。**

## 2. 现场

```console
$ ps -eo pid=,ppid=,etime=,args= | grep -E "mvn|surefirebooter" | grep -v grep
27068  1  00:31  docker run --rm --network host ... maven:3.9-eclipse-temurin-17 mvn -B ... test
27159  1  00:19  /usr/bin/java ... org.codehaus.plexus.classworlds.launcher.Launcher -o test -pl ...
27227  1  00:11  /Users/rock/.../java -jar .../surefire/surefirebooter-20261224104031518_3.jar ...
```

三个进程其实就是两次构建（一个在容器里、一个在宿主上，各自还有 surefire 子进程）。判据只有一条：**这些进程不是本脚本拉起来的。**

## 3. 口径

`verify.sh` 在启动 `mvn` **之前**做一次快照：

| 项 | 规则 |
| --- | --- |
| 数据来源 | `ps -eo pid=,ppid=,etime=,args=` |
| 算「另一个构建」 | `args` 里出现 `surefirebooter`、`classworlds.launcher`（Maven 的 launcher 主类）、或 `mvn` / `mvnw`（含 `docker ... mvn ...` 这种容器里跑的） |
| 排除 | 自己的 PID 与整条祖先链（`$PPID`、父的父……）——否则被 IDE 或外层 `mvn` 调起来时会把自己报进去 |
| 输出 | `[preflight] WARN 同机还有 N 个构建在跑…`，逐个给 `pid / 已跑多久 / 命令行前 90 字`；再补一句「只提示不阻塞」 |
| 退出码 | 默认 **0**，不影响跑批 |
| `--strict-quiet` | 有这个开关时，发现别的构建就回 1 并退出（CI 或「我今天只想跑干净的」时用） |
| 没有别的构建 | 打一行 `[preflight] 同机没有别的构建在跑` 就过 |

新增两个开关：

- `--strict-quiet`：见上；
- `--preflight-only`：只做这次体检并退出（不进构建）。它存在的理由是可测——不然要验这块只能真跑十五分钟。

检测逻辑做成**纯函数**：`parallel_builds` 从 stdin 吃 `ps` 文本、按 `$@` 里给的 pid 排除，输出命中的行。
真实调用是 `ps … | parallel_builds $self_chain`，自测则直接喂人造文本。这样自测不依赖机器上真有没有别的构建。

## 4. 为什么不按目录 / 仓库过滤

看起来更「准」的做法是只报「cwd 不在本仓库」的进程。不做：

- 同一个仓库的 `mvn` 与 `verify.sh` 抢起来一样会红（端口、内存不分仓库）；
- 反向的坑更糟——容器里跑的构建（`docker run … mvn …`）在宿主机上 `cwd` 是容器的 `/ws`，按目录过滤会漏掉，而这次挂的第一次正是这种；
- 误报的代价只是多一行提示，漏报的代价是十五分钟白跑。

## 5. 边界

- **不等待、不加锁、不排队**：`verify.sh` 不是调度器；知道了还要跑，是人的决定。
- **不检测内存与 CPU**：`vm_stat` 的数看着唬人但阈值没法定，进程是更直接的证据。
- **跨用户**：`ps -e` 能看到别的用户的进程，也一并报（同一台机器的 Docker 是共享的）。
- **IDE 的 Maven 导入**：IDEA 后台同步偶尔会起 `maven` 进程，可能报一次；代价是一行提示，可接受。
- **shell 包装层不算**：`bash -c "… mvn …"` 那层命令行里含 `mvn`，但它只是壳，真正的 `mvn` / `java`
  子进程会被报出来；把壳也算进去只会让每条命令都「有构建在跑」。
- **`--preflight-only` 不写日志文件**：它不跑构建，没有 `$LOG` 可写。

## 6. 谁读谁写

| 位置 | 变化 |
| --- | --- |
| `scripts/verify.sh` | 加 `parallel_builds`（纯函数）、`self_pids`（祖先链）、`preflight_parallel_builds`、`preflight_selftest`；参数解析加 `--strict-quiet`、`--preflight-only`、`--selftest`；构建前调用一次 |
| `TESTING.md` | 抖动小节补一句「`verify.sh` 开跑会提示」；运行方式里说明两个新开关 |
| `README.md` | `scripts/verify.sh` 的用法列表补 `--strict-quiet` / `--preflight-only`（若该处列了用法） |

## 7. 看得见吗

只有终端上的一行（发现时是 N 行），没有指标、没有告警、不进日志文件——它发生在构建开始之前，
那时日志还没创建。

## 8. 测试与验收

`./scripts/verify.sh --selftest` 跑 4 条断言（全在人造 `ps` 文本上，不依赖机器状态）：

1. 空快照 → 不报（`parallel_builds` 无输出）；
2. 别的仓库的 `mvn`（`/opt/maven/bin/mvn -B -f /tmp/ws/pom.xml test`）→ 报出 pid；
3. `docker run … mvn … test`（容器里的构建）→ 报出 pid；
4. 快照里全是「自己」（pid 在排除列表里）→ 不报。

再加一条反向自测：把 `parallel_builds` 的匹配串改坏（`surefirebooter` 写成 `surefireboter`），第 3 条必须红
——不然「永远不报」也会一直绿。

验收：

- `bash -n scripts/verify.sh` 通过；
- `--selftest` 退出 0；
- `--preflight-only` 在真机器上：没有别的构建时打「没有别的构建在跑」；起一个真 `mvn -o -pl :athena-common-core test`
  再跑，要能报出它的 pid；
- `./scripts/verify.sh --k8s-only` 仍然退出 0（其余检查不受影响）。

## 9. 不做的事

- 不等待、不加锁、不自动排队、不 kill 别人的构建；
- 不检测内存/CPU/磁盘，不做阈值判断；
- 不改 `-m` 单模块模式的行为，也不改构建命令本身（`clean install -Pexamples,extensions` 原样）；
- 不把这段搬到 `release.sh`：发布脚本抢的是集群，不是本机 Docker。

## 10. 开发记录

落地：`verify.sh` 加 `self_pids`（沿 `$PPID` 上溯，最多 16 层）、`parallel_builds`（纯函数，stdin 吃
`ps -eo pid=,ppid=,etime=,args=`、参数是要排除的 pid）、`preflight_parallel_builds`、`preflight_selftest`；
参数加三个开关。构建路径里在**写日志之前**调一次；`--preflight-only` 与 `--selftest` 都会提前 `exit`。

与设计的两处偏差，都是真机跑出来的：

1. **自测从 4 条变 7 条，多出来的三条都是误报**。第一次真机验证时 `--preflight-only` 报了
   `pid 83483 /bin/bash --noprofile --norc -c exec 9>log mvn -o -pl ...`——那是我自己那条命令的 shell
   包装层，命令行里含 `mvn` 就被算成了构建。加了「命令行首词是 shell / 文本工具就跳过」
   （`bash sh zsh dash fish env sudo` 与 `e?grep rg sed awk cat less more tail head vim nvim nano git ps`），
   shell 包装层不报是对的——它**真正的 `mvn` / `java` 子进程**会被报出来，占内存的是那个。
   自测相应补了「bash -c 包装层不报」与「只是 grep 到 mvn 不报」两条，加上空快照、别的仓库 `mvn`、
   容器里 `mvn`、`surefirebooter`、排除自己，共 7 条。
2. **匹配串里 `mvnw?` 是必要的**：`docker run … maven:3.9-… mvn -B ...` 这种，`mvn` 前面是空格、
   后面是空格，裸词匹配会把 `maven:3.9` 也扫进来，所以用 `(^|[ /])mvnw?([ \t]|$)` 把边界钉死。

变异实测：把 `surefirebooter` 拼成 `surefireboter` → `[preflight] selftest FAILED surefire 子进程应被报出`，
退出 1；还原后 7 条全绿。

真机验收（2026-12-24）：起一个 `mvn -o -pl :athena-common-core test` 再跑 `--preflight-only`，报出两个进程
（`docker run … yichen-mall` 的构建与刚起的那个 java），`--strict-quiet` 退出 1；机器安静时打
`[preflight] 同机没有别的构建在跑`。`./scripts/verify.sh -m athena-common-core` 端到端 31 秒
`BUILD SUCCESS`，`[k8s]` 结构校验 23 个对象、9 个 Deployment 全 OK。

