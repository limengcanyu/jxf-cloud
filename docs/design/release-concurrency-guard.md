# 并发发布互斥：同一服务同时在滚就别再发

`scripts/release.sh` 假设「这个服务只有我在发」。两个人（或两条流水线）同时发同一个服务时，这个假设碎掉的方式很难看：

1. A 先建静默、开始滚；B 也建静默——静默是幂等的，B 复用 A 那条，看不出异常。
2. A 滚完、冒烟通过、撤掉静默；B 的 Pod 还在滚。这段时间 B 的新 Pod 起来失败的告警会照常响，而 B 的操作者以为自己「静默过了」。
3. 更坏的一种：B 的 `rollout status` 看到的是 A 那次滚动的完成状态，于是立刻返回成功，B 的冒烟跑在「A 的新版本 + B 还没替换完的旧 Pod」这种混合状态下，结论没有意义——B 报「发布成功」，但它那一版可能根本没上。

第 3 条是真正的坑：「发布成功」的结论错了，比发布失败更难查。

## 决策

### 发布前看一眼：这个 deployment 是不是空着

在**建静默之前**读一次 deployment 的状态：

```bash
kubectl -n <ns> get deployment/<deploy> -o jsonpath=\
'{.metadata.generation} {.status.observedGeneration} {.status.updatedReplicas} {.status.replicas} {.status.availableReplicas}'
```

判定「有滚动在跑」的三个信号，任一成立即算：

- `status.observedGeneration < metadata.generation`：控制器还没处理最新一次变更（刚 `rollout restart` 完就是这种）。
- `status.updatedReplicas < status.replicas`：新版本副本数还没顶满总副本数。
- `status.replicas > status.availableReplicas`：有 Pod 不可用。

这三个字段是 Deployment 的稳定契约，比读 `conditions[?(@.type=="Progressing")]` 可靠：`Progressing=True` 在稳态下也是 True（`NewReplicaSetAvailable`），误判率更高。

### 在滚就拒绝，`--force` 才放行

拒绝发生在**任何有副作用的动作之前**（连静默都不建），退出 1，并把「谁在滚、怎么看、怎么覆盖」写清楚：

```
这个 deployment 已经有一次滚动在跑（别人在发，或上一次没滚完）：athena/athena-order
现在再发一次会互相踩：先看进度 kubectl -n athena rollout status deployment/athena-order
确认要同时发（很少见）再加 --force。
```

带 `--ticket` 时写一份发布单，结论「拒绝发布：已有滚动在跑」——这样「今天这个服务到底发没发」在记录里是明确的，而不是一片空白。

`--force` 只是跳过这道检查，不改其它任何行为；它的用途是「我知道它在滚，我就是要覆盖」（例如上一次流水线已经死了、Pod 卡在 CrashLoop，需要强制重来）。

### 看不出来就当没有，但要说出来

`kubectl get` 失败（没有 RBAC、deployment 名写错、集群不可达）时不阻断发布，只在输出里打一行 `[warn]` 然后继续。理由：这道检查是「防手滑」的附加保护，把它变成硬前置会让本来能发的场景（比如还没建 deployment 的首次发布、`--skip-rollout` 只做静默与冒烟）统统卡死。

`--skip-rollout` 时整段跳过：那次发布不动工作负载，滚不滚跟它无关。

`--dry-run` 时只打印将要执行的 `kubectl get`，不连集群。

### 回滚同样加这道检查

`--rollback` 在有别的滚动进行中时同样危险：`rollout undo` 会把当前 ReplicaSet 换回上一个，而正在滚的那次发布的目标版本可能正是要被撤掉的。所以回滚在 `rollout undo` 之前也过这道检查，`--force` 同样可覆盖。

## 边界

- 不做分布式锁（ConfigMap / Lease 租约）：锁要有人续租、要处理持有者崩溃，成本远高于它解决的问题。这里读的是集群本来就有的状态，天然自愈——滚动结束，检查自然放行。
- 不做「排队等它滚完再发」：等待会把「两个人同时发」变成「一个人等 10 分钟后发」，表面上更友好，实际上掩盖了协调问题，而且 `--timeout` 一到又变成一次失败。
- 不检查别的服务：互斥的单位是 deployment，不是整个命名空间。
- 不看 Pod 级细节（`CrashLoopBackOff` 之类）：那是冒烟和回滚后自查的事，混进来会让「在滚」的判定变得不可解释。

## 验证

`release.sh --self-check` 新增两个剧本，全用假 kubectl：

- 发布时状态是「在滚」（`FAKE_ROLLOUT_STATE="2 1 1 2 2"`）：退出 1、`silence start` 一次都没发生、输出含「已经有一次滚动在跑」、发布单结论是「拒绝发布」。
- 同样的状态加 `--force`：退出 0、`silence start` 发生了；同一个状态跑 `--rollback`：退出 1、`rollout undo` 一次都没发生。

假 kubectl 遇到 `-o jsonpath=` 就把 `FAKE_ROLLOUT_STATE` 原样吐出来（默认 `1 1 2 2 2`，即「空着」），所以原有七个剧本的行为不变。
