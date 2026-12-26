# 停机那 40 秒里到底发生了什么

滚动发布时 Pod 被删，k8s 发 SIGTERM，然后**只等 `terminationGracePeriodSeconds` 就 SIGKILL**。
这段时间里能不能把在途请求处理完，取决于三件事：

- `server.shutdown: graceful`——Spring 是否「停止接新请求、等在途请求结束再退出」。默认是
  `immediate`，直接断连；
- `spring.lifecycle.timeout-per-shutdown-phase`——Spring 自己等待的上限；
- 清单的 `terminationGracePeriodSeconds`——k8s 愿意等多久。

三处任一没配好，发布时就是一批被打断的请求；而三个值分散在清单与 9 个模块的配置文件里，
**没有任何一处能单独看出它们是否配套**。

## 1. 现状（体检前）

9 个 Deployment 都是 `terminationGracePeriodSeconds: 40`，注释写「20s 停机窗 + 20s 余量」。

`spring.lifecycle.timeout-per-shutdown-phase: 20s` 出现在 5 处：`athena-common.yml`（被
user / order / stock / point 四个服务 import）、alert、admin、api-docs、eureka-server。

**gateway 没有**。它只写了 `server.shutdown: graceful`，于是吃 Spring 默认的 **30s**——
40s 的 grace 只剩 10s 余量，而它自己的注释还在说「20s 停机窗 + 20s 余量」。注释承诺的事和
配置实际做的事不一致，这种不一致不会以任何形式暴露：Pod 照常 Terminating，日志里照常有
graceful shutdown，只是慢一点的请求恰好被 SIGKILL 切掉。

## 2. 为什么必须校验 `server.shutdown`

`timeout-per-shutdown-phase` 只在 `shutdown: graceful` 时参与停机流程。`immediate`（默认）
收到 SIGTERM 立刻关闭监听并断开连接——此时写 `timeout-per-shutdown-phase: 20s` 一点作用都
没有，配置看着很完整。

这和第 51 件「有测试的模块不在 reactor 里」、第 57 件「SNAPSHOT tag 配 IfNotPresent」是同一
族：**配置写了，但没生效**。

## 3. 三条判据

`scripts/check_k8s_shutdown.py`（`--root` / `--selftest`）：

| # | 判据 | 抓的是什么 |
| --- | --- | --- |
| 1 | `server.shutdown` 必须是 `graceful` | `immediate` 下 timeout 是摆设 |
| 2 | `timeout-per-shutdown-phase` 必须显式声明 | 吃 Spring 默认 30s，框架升级会静默改变停机行为 |
| 3 | `terminationGracePeriodSeconds` 必须显式，且 `>= timeout + 10s` | 两边都靠默认值（Spring 30 / k8s 30）时余量为 0；gap 太小则 SIGKILL 切在在途请求上 |

判据 2、3 之所以要求「显式」而不是「等于默认值就行」：默认值是框架的实现细节，不是契约。
Spring 改一次默认值、k8s 改一次默认值，停机窗口就变了，而清单和配置一个字都没动。

`MARGIN = 10s` 留给 endpoint 摘除传播：Pod 进入 Terminating 与它从 Service endpoints 里被
摘掉是并发的，kube-proxy / ingress 收敛之前仍有新请求打进来，那部分也得在窗口内消化。

读取口径是**模块 `application.yml` + 它 `spring.config.import` 的 `athena-common.yml`
合并**（后者优先级更低，与服务自身覆盖的语义一致）。不读 `application-*.yml`：这些 profile
文件目前没有这两个键，而支持 profile 全集意味着门禁要跟着 Spring 的 profile 语义走一遍，
收益为零、误报风险不小。

## 4. 修法

给 `platform/athena-gateway/src/main/resources/application.yml` 补
`spring.lifecycle.timeout-per-shutdown-phase: 20s`，与其余服务口径一致，并在旁边写清「必须
<= 清单的 40s 再留 10s 余量」。

没有动清单的 `terminationGracePeriodSeconds: 40`：20s 停机窗 + 20s 余量本身是合理的，
出问题的是 gateway 那一侧没跟上。

## 5. 明确不做

- 不加 `preStop: sleep 5`：那会把每次发布的停机时间无条件拉长 5s，而本仓库的流量入口只有
  gateway 一个 NodePort，endpoint 摘除的暴露面很小；真要加应该按服务权衡，不适合一刀切；
- 不校验 readiness 探针的 `failureThreshold × periodSeconds` 与 grace 的关系：探针决定的是
  「什么时候开始接流量」，与「什么时候停止」是两件事，混在一起判会互相干扰；
- 不校验 `replicas`、不通读 `application-k8s.yml`（理由见第 3 节）；
- 不把这条并进 `check_k8s_refs.py`：那个脚本管引用是否存在，这条管数值是否配套，判据来源
  不同，合并后报错定位会变模糊。

## 6. 实测

体检：`python3 scripts/check_k8s_shutdown.py --root .` → `rc=1`，一条，正是 gateway：
「没有显式声明 `spring.lifecycle.timeout-per-shutdown-phase`，会吃 Spring 默认 30s」。
其余 8 个服务全绿（`athena-common.yml` 里那 20s 被正确识别为 user / order / stock / point
的取值来源）。

修完 `rc=0`，9 个服务全部对上。

反向验证四条，各改一处跑完还原：

1. 删掉 gateway 的 `timeout-per-shutdown-phase` → `rc=1`，一条，指回判据 2；
2. alert 的 `20s` 改成 `35s`（grace 仍是 40）→ `rc=1`，「余量只剩 5s（要求至少 10s）」；
3. `athena-common.yml` 的 `shutdown: graceful` 改成 `immediate` → `rc=1`，**一次报四条**——
   user / order / stock / point 四个服务都 import 了它。只报一条反而是漏；
4. 清单 gateway 的 grace 改成 25（timeout 20）→ `rc=1`，同判据 3。

`--selftest` 覆盖六种情形：全对、缺 timeout、非 graceful、余量不足、缺 grace、timeout 从
`athena-common.yml` 继承（证明能追到 import 链）。