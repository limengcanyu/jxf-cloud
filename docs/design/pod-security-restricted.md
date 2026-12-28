# restricted 档位：让 apiserver 在 apply 时就拦，而不是等运行期

## 1. 为什么做

前两件把 10 个容器的 `securityContext` 一条条补齐了，但补完之后仍然只是一句**自我约束**：
没有任何一份清单说「这个 namespace 按哪一档管」。写漏一项、后来新加一个容器忘了写，
kubelet 不会因为「别的容器都写了」而拒绝它——它照常起来，安全上下文回到默认值。

`PodSecurityAdmission` 是**在 apiserver 这一侧**的强制：namespace 打上
`pod-security.kubernetes.io/enforce: restricted` 之后，任何 apply / create 的 Pod 只要不满足
restricted 档位，**请求直接被拒**，Pod 根本不会进调度。

前两件的「不做」里都提到了它，每次的理由都一样：`restricted` 还要求 `runAsGroup` 与
`readOnlyRootFilesystem`，而清单当时还缺。现在缺的两块已经补齐，剩下最后一处是**回填 Job**：

```yaml
# 改之前
securityContext:
  allowPrivilegeEscalation: false
  capabilities: { drop: [ALL] }
  seccompProfile: { type: RuntimeDefault }
  readOnlyRootFilesystem: true
# runAsNonRoot 豁免在 security-waivers.txt
```

`athena-point-backfill` 跑 `mysql:8.4`，官方镜像默认 `USER root`，所以前两件把它登记成豁免。
但 **PSA 不接受豁免**：它不认识那张登记表，只看 Pod spec。这一条不收口，namespace 就永远
打不上 `restricted`。

## 2. 在哪跑

沿用 `scripts/check_k8s_security.py`（第 70、71 件那个脚本），在原有九条后追加四条：

```bash
python3 scripts/check_k8s_security.py --root .            # 对账
python3 scripts/check_k8s_security.py --root . --selftest # 自测：29 种
```

输出：

```
[k8s-security] 10 个容器、10 个 workload（10 个只读根），Dockerfile UID 10001，namespace 档位 restricted，豁免 0 条
[k8s-security] OK
```

## 3. 落地了什么

**namespace 打三档标签**（`00-namespace.yaml`）：

```yaml
labels:
  pod-security.kubernetes.io/enforce: restricted
  pod-security.kubernetes.io/audit: restricted
  pod-security.kubernetes.io/warn: restricted
```

`enforce` 决定拒；`audit` 决定记审计日志；`warn` 决定 `kubectl` 输出里的提示。三档写同一个值，
是为了避免「只看 warn 没提示就以为过了」——warn 不拒，真正拦住请求的只有 enforce。

**9 个 Deployment 容器补 `runAsGroup: 10001`**（与 `runAsUser` 同值）。`runAsUser` 决定 uid，
`runAsGroup` 决定主 gid；只写前者时进程的主组会落到镜像里的默认组。镜像里 `app` 的组就是
10001，所以这里不是新开一个号，而是把「已经是这个组」写明白，让 PSA 能核对。

**回填 Job 收口**（`45-point-backfill.yaml`）：

```yaml
securityContext:
  runAsNonRoot: true
  runAsUser: 999
  runAsGroup: 999
  allowPrivilegeEscalation: false
  capabilities: { drop: [ALL] }
  seccompProfile: { type: RuntimeDefault }
  readOnlyRootFilesystem: true
```

`999` 不是猜的：`mysql:8.4` 镜像里有 `mysql:x:999:999`（`getent passwd mysql`）。以它跑
`mysql` 客户端连库、跑回填脚本，已在本机实测（见第 7 节），所以 `security-waivers.txt` 清空。

## 4. 十三条判据

前九条见 [容器不以 root 跑](k8s-security.md#4-六条判据) 与
[根文件系统只读](k8s-readonly-root.md#4-九条判据)，本件追加：

10. namespace 必须有 `pod-security.kubernetes.io/enforce: restricted`；`audit` / `warn`
    写了就必须同值（只看一档时会误判）；
11. 每个容器必须有 `runAsGroup`、非 0，且等于该容器的 `runAsUser`；
12. 卷类型必须在 restricted 白名单里（`configMap` / `secret` / `emptyDir` /
    `persistentVolumeClaim` / `projected` / `downwardAPI` / `ephemeral` / `csi`）；
13. 不许 `privileged`、不许 `hostNetwork` / `hostPID` / `hostIPC`、不许 `hostPath` 卷。

**判据 11 的形状值得说一下**：`runAsGroup` 单独查「非 0」是不够的——把它写成 `10001` 而
`runAsUser` 是 `1000`，进程的 uid 与 gid 指向两个不同用户，`/app` 的所有者是 10001:10001，
结果读得到写不进（属主对、组对、但进程不是那个用户）。要求两者相等，是把「这个进程就是
`app`」这句话写成两个数字，并且要求它们一致。

判据 12、13 是 PSA restricted 的原样规则，放在这里是因为**本地没有集群**：
`kubectl apply --dry-run=server` 要有 apiserver 才能做 PSA 校验，本机跑不起来。这四条
就是「集群会做的事」在仓库里的替身——真上集群时，同一批规则由 apiserver 再执行一遍。

## 5. 实现要点

- **`namespace_labels()` 单独读 Namespace**：`documents()` 只 yield Deployment / Job，
  Namespace 走另一条路。标签取不到时按「没打」报，不静默放过。
- **pod 级检查按 workload 去重**：`hostNetwork` / 卷类型是 pod 级事实，一个 pod 有几个容器
  就报几次是噪音。用 `seen_pods` 集合保证每个 workload 只报一次。
- **卷的类型判定是「除 name 之外恰好一个键」**：`{name: tmp, emptyDir: {}}` 合法；
  `{name: x}` 或 `{name: x, emptyDir: {}, hostPath: {...}}` 都说不清，直接报错而不是猜。
- **`--selftest` 从二十一种扩到二十九种**，新增八种：namespace 没打标签 / enforce 是
  baseline / 缺 `runAsGroup` / `runAsGroup` 与 `runAsUser` 不一致 / `runAsGroup` 是 0 /
  `hostPath` 卷 / pod 开 `hostNetwork` / 容器 `privileged`。
- **外部镜像的豁免机制保留**：判据 6 的双向校验没删，只是现在登记表是空的。将来真要再加
  一个第三方镜像 Job，仍然可以登记，但 namespace 的 enforce 会把它拦下来——那时豁免表只
  起到「仓库里留个说法」的作用，真正放行得改 namespace 标签，这是有意的摩擦。

## 6. 不做

- **不给 `athena-point-backfill` 加 `fsGroup`**：它以 999 跑 `mysql` 客户端，只读 `/sql`、
  写 `/tmp`（emptyDir 默认 0777，谁都能写），不需要改卷属组。
- **不要求 pod 级 `runAsNonRoot`**：PSA 允许容器级声明，10 个容器都写了；pod 级再写一遍是
  同一事实的第二个位置。
- **不给 namespace 加 `pod-security.kubernetes.io/enforce-version`**：钉版本意味着集群升级
  时行为不变，但也意味着永远不跟着升；现在用集群默认版本，规则以本文件十三条为准。
- **不在 CI 里起 kind / k3s 验证 PSA 真的拒**：起集群要 2～3 分钟和一份 kubeconfig，
  十三条判据已经把这批规则逐条对过，收益不抵成本。
- **不收敛 `runAsUser` 与 `runAsGroup` 到 pod 级**：容器级更贴近「这个容器以谁跑」，
  且 Job 与 Deployment 的 uid 不同（999 vs 10001），pod 级写不下两个值。

## 7. 验收

**真机实测：以 999 跑回填脚本**（临时 `mysql:8.4` 库 + 复刻 Job 的运行条件：只读根、
`tmpfs /tmp`、`/sql` 只读挂载、`MYSQL_PWD` 走环境变量）：

```
$ docker run --rm --user 999:999 --read-only --tmpfs /tmp:rw,uid=999,gid=999 \
    -v /tmp/an71_sql:/sql:ro -e DB_HOST=... -e MYSQL_PWD=... \
    --entrypoint sh mysql:8.4 -c '... 与 Job 的 args 逐字相同 ...'
运行身份：999:999
== 回填后仍无批次的账户数（应为 0） ==
pending
0
```

结果核对：`P-NO-LOT`（120 分、无批次）被补成 `point-backfill:P-NO-LOT`（120/120）；
`P-HAS-LOT`（50 分、已有批次）**没有被重复插入**，仍是 seed 那一行——幂等语义在 999 下同样成立。

**静态验收**：

- `[k8s-security] 10 个容器、10 个 workload（10 个只读根），Dockerfile UID 10001，namespace 档位 restricted，豁免 0 条` + `OK`；
- 反向实测（改坏再复原，`rc=1`）：去掉 namespace 的 `enforce` 标签 → 红「只是自我约束，
  集群不会在 apply 时拦下任何不合规的 Pod」；去掉 `athena-order` 的 `runAsGroup` → 红
  「组留空会落到镜像的默认组」；回填 Job 的 `runAsNonRoot` 改 `false` → 红「外部镜像默认以
  root 跑」；给 `athena-eureka` 加 `hostNetwork: true` → 红「restricted 档位直接拒」；
- `--selftest` 二十九种全过；
- 7 个清单文件严格模式（重复键即报错）0 个重复键；10 个容器的 `uid`/`gid`/`nonRoot`/`ro`/
  `fsGroup`/卷类型逐个核对：9 个是 `10001:10001`，Job 是 `999:999`，无 `hostNetwork` 等标志；
- `verify.sh --k8s-only` 全绿；
- 干净副本（`git clone --depth 1` + 工作区改动）里门禁 `rc=0`；
- 全量 `mvn install`：1000 条测试全绿。
