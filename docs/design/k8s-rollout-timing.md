# 发布卡住的时候，k8s 还在滚，脚本已经认输了

## 为什么做

`release.sh` 发布后等结论靠一条 `kubectl rollout status deployment/<x> --timeout=300s`（`TIMEOUT="300s"` 是脚本默认值）。清单里 9 个 Deployment 一个都没写 `progressDeadlineSeconds`，于是走 k8s 的默认 **600 秒**。

两个超时说的是同一件事（这次发布多久算失败），却各写一遍、差一倍：

- 300 秒到，脚本判失败、打印一句 `error: timed out waiting for the condition`，接着按发布失败的流程往下走（冒烟、回执、可能回滚）；
- 同一时刻 k8s 认为这次 rollout 仍然「在进行」，还会继续拉起新 Pod、继续替换旧 Pod，一直到 600 秒才把 Deployment 标成 `ProgressDeadlineExceeded`。

也就是说，脚本认输之后的五分钟里，集群仍在滚动。脚本若已经去回滚，同一时刻就有两个动作在改同一组 Pod。脚本打印的那句失败里也没有任何原因——`rollout status` 自己超时，只知道「没等到」，不知道「卡在哪个条件」。

同一批清单里还有两件默认值在替我们做决定：

- **`minReadySeconds` 默认 0**：Pod 的 readiness 一过就算可用，旧的立刻被删。readiness 探针只证明「这一秒能应答」，不证明「连上了库、消费位点已经就绪、第一批请求不会撞到冷缓存」。发布瞬间的错误率就是这样来的。
- **`strategy` 没写**：默认 `RollingUpdate`、`maxUnavailable 25%`、`maxSurge 25%`。9 个 Deployment 都是 `replicas: 1`，`maxUnavailable` 向下取整是 0、`maxSurge` 向上取整是 1，恰好能「先起新、再删旧」——今天是对的，但它是**默认值碰巧对**，不是有人定的。哪天有人把 `replicas` 改到 4，`maxUnavailable` 就变成 1，发布期间会真的少一个实例。

## 在哪跑

新增 `scripts/check_k8s_rollout.py`，接在 `verify.sh` 的清单校验段（`check_k8s_shutdown` 之后）与 CI 对应步骤之后。它同时读 `deploy/kubernetes/*.yaml` 与 `scripts/release.sh`——超时是一件事，写在两处就必须对账。

## 判据与口径

1. **每个 Deployment 显式写 `progressDeadlineSeconds`**，且**小于** `release.sh` 的默认 `TIMEOUT`。让 k8s 先判：它到点会把状态标成 `ProgressDeadlineExceeded`，脚本那条 `rollout status` 立刻带着原因返回，而不是自己数到 300 秒说「超时了，不知道为什么」。取值 **240**（留 60 秒给脚本收尾：读状态、打日志、落回执）。
2. **每个 Deployment 显式写 `minReadySeconds`，且大于 0**。取值 **10**——readiness 过线之后再稳 10 秒才算可用，旧的这时才删。
3. **每个 Deployment 显式写 `strategy`**：`type: RollingUpdate`、`maxUnavailable: 0`、`maxSurge: 1`。`replicas: 1` 时必须「先起新、再删旧」，这个结论要写在清单里，不能靠默认值算出来恰好如此。
4. **Job 不在范围内**：`45-point-backfill.yaml` 是一次性回填任务，没有滚动发布这回事。

## 验收

- 改前：9 个 Deployment 全部报「没写 `progressDeadlineSeconds` / `minReadySeconds` / `strategy`」。
- 改后：`[k8s-rollout]` 9 个 Deployment、9 个超时、9 个 minReady、9 个策略，全部 `OK`。
- **selftest**：全对 / 缺 progressDeadlineSeconds / 超时大于等于脚本默认 / minReadySeconds 为 0 / 没写 strategy / maxUnavailable 非 0 / Job 不要求 / 没有 Deployment 时放行。
- **反向验证**：① 把某个 Deployment 的 `progressDeadlineSeconds` 改成 600 → 报「k8s 比脚本晚 300 秒才判失败」并指名；② 关掉「必须小于脚本超时」这条（改成只要有值就算）→ 自测里那条用例红。
- 接线两处 + `[gate-wiring]` 27 → 28，`verify.sh --k8s-only` 全绿。

## 不做

- **不改 `release.sh` 的默认 `--timeout`**。脚本等 300 秒是运维的耐心，k8s 判失败是集群的判定；让后者先发生才是对的顺序，把脚本调大只是把两个数字换个大小关系，问题（脚本自己超时、没有原因）还在。
- **不改 `replicas`**。9 个服务单副本是这个工程的规模决定的（`20-eureka.yaml` 头部注释写了理由），这一件只让「单副本怎么滚」这件事显式化。
- **不动 `revisionHistoryLimit`**。它管「留几个 ReplicaSet 能回滚」，和 `release.sh` 的回滚台账（`/release/history`、跨度提示）不是同一份事实——台账记的是发过什么，ReplicaSet 记的是集群里还剩什么，默认 10 比台账的窗口宽，留着够用。
- **不要求 `readinessProbe` 加 `initialDelaySeconds`**。探针的 `periodSeconds` / `failureThreshold` 已经给了启动余量，再叠一层延迟只会让发布更慢，且这一条没有可判的口径（多长算够？）。

