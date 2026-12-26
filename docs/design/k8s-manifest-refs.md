# 引用悬空与 Job 的时长上限

前两件守的是 Deployment 两头：端口对不上（Pod 起不来）、Service 接线不对（流量进不去）。
这一件守另外两类，共同点是 **apply 阶段什么都不报**。

## 1. 引用悬空

清单里 22 处引用指向 `athena-env` / `athena-secret` / `athena-point-backfill-sql` 这三个
对象。任何一个名字写错、或者 key 被改名：

- `configMapKeyRef` / `secretKeyRef` 找不到 → Pod `CreateContainerConfigError`，
  一直 `ContainerCreating` 不起来；
- `envFrom` 指向不存在的 ConfigMap → 同上；
- volume 的 `configMap.name` 不存在 → `FailedMount`，Pod 卡在 Pending。

k8s **在 apply 阶段不校验这些**：ConfigMap 允许先建后改，也允许由别的仓库/别的团队建。
`kubectl apply` 返回 `created`，一切看起来正常，直到 Pod 调度的那个瞬间。

## 2. Job 没有时长上限

`45-point-backfill.yaml` 里原来只有 `backoffLimit: 0` 和 `ttlSecondsAfterFinished: 3600`。
这两条都不是时长上限：

- `backoffLimit` 限制的是**重试次数**。它是 0，所以失败一次就停——但「失败」的定义是
  进程退出。进程**没退出**（连上了 MySQL 却卡在锁上、DNS 一直解析不出来、mysqld 半死
  不回包）时，它既不算失败也不算成功，Pod 就那么挂着；
- `ttlSecondsAfterFinished` 只在 **finished 之后**才计时，救不了正在跑的。

所以这个 Job 存在一个「跑不完也不报错」的形态：Pod 永久 `Running`，占着 100m/128Mi
的 request，而且没有任何告警会响——它是 Job，不接探针。

这是本次**真的缺**的一样东西，不是防未来。修法就是加 `activeDeadlineSeconds`。

## 3. 探查结论

| 检查对象 | 现状 |
| --- | --- |
| 22 条 ConfigMap/Secret 引用 | 名字与 key **全部存在**（`athena-env` 7 个 key、`athena-secret` 4 个、`athena-point-backfill-sql` 1 个） |
| Job `athena-point-backfill` | `backoffLimit: 0`、`restartPolicy: Never`、`ttlSecondsAfterFinished: 3600` 都对；**缺 `activeDeadlineSeconds`** |

引用侧是防漂移，Job 侧是补一个真实缺口。

## 4. 判据

新增 `scripts/check_k8s_refs.py`（标准库 + PyYAML，带 `--root` / `--selftest`）：

| # | 判据 | 报法 |
| --- | --- | --- |
| 1 | `configMapKeyRef` / `secretKeyRef` 的 `name` 必须在同命名空间存在，`key` 必须在其 `data`/`stringData` 里 | `… 的 key=DB_PASSWD 不在 Secret athena-secret 的 data 里（现有 [...]）` |
| 2 | `envFrom` 的 `configMapRef` / `secretRef` 的 `name` 必须存在 | `… 引用的 ConfigMap athena-env-x 不在同命名空间（athena）的清单里` |
| 3 | volume 的 `configMap.name` / `secret.secretName` 必须存在 | 同上 |
| 4 | Job 必须有 `activeDeadlineSeconds`；`backoffLimit` 在 0–6；`restartPolicy` 是 `Never`/`OnFailure` | `没有 activeDeadlineSeconds——backoffLimit 只限制重试次数…` |

第 1 条报错时把该 Secret/ConfigMap 现有的 key 全列出来，省得人再 `kubectl get secret -o yaml`
翻一遍。第 4 条的 `backoffLimit` 上限定在 6 是因为那正好是 k8s 的默认值——写比它更大的
数就是把「反复打库」当策略。

## 5. 改了什么

`deploy/kubernetes/45-point-backfill.yaml` 加了：

```yaml
  activeDeadlineSeconds: 600
```

600 秒的依据：这个 Job 干的是「一条 `INSERT ... SELECT` + 一条 `COUNT(*)` 自检」，数据量
是 `point_tbl` 里没有批次的账户数（首批上线时几百到几万行量级）。10 分钟跑不完，说明有
东西在卡着（锁、连接、磁盘），该让人来看，而不是让它继续挂着。

## 6. 明确不做

- 不校验镜像是否存在：`mysql:8.4` 是外部镜像，`athena/*` 那 9 个由 CI 的
  `Build runtime images` 负责（第 52 件）。两处各管一段，不重复。
- 不校验 ConfigMap 的 `data` 里有没有没人用的 key：`athena-env` 里 `NACOS_ADDR` 这类是否
  被消费，要读 Java 与 yml，静态判断脆弱（第 54 件探查时验证过，`JwtConst` 用
  `resolve("JWT_PRIVATE_KEY", "jwt.private-key")` 这种写法，按 `${}` 找会误报）。
- 不校验 Deployment 的 `env` 与 `envFrom` 是否冲突（同名变量谁赢）。k8s 里 `env` 优先，
  写法合法，强行禁止只会逼人绕开。
- 不把三个 k8s 脚本合并：端口对账（清单 ↔ 模块配置）、接线（清单内部对象之间）、
  引用与 Job 约束（清单与其他对象/API 约束），三者失败的含义完全不同。

## 7. 实测记录

### 正向前：门禁先抓到了真问题

脚本写完后第一次跑真实仓库，直接红在 Job 上——这就是本件的价值，不是事后编的：

```
$ python3 scripts/check_k8s_refs.py --root .
[k8s-refs] 22 条引用指向的 ConfigMap/Secret 与 key 都在
[k8s-refs] FAILED Job athena-point-backfill: 没有 activeDeadlineSeconds——backoffLimit 只限制重试次数，卡在锁或 DNS 上会一直占着，ttlSecondsAfterFinished 救不了正在跑的
      rc=1
```

补上 `activeDeadlineSeconds: 600` 之后：

```
[k8s-refs] 22 条引用指向的 ConfigMap/Secret 与 key 都在
[k8s-refs] OK      rc=0
```

### 反向验证三条（各改一处、跑完还原）

① Job 的 `secretKeyRef` 里 `key: DB_PASSWORD` → `DB_PASSWD`：

```
[k8s-refs] FAILED Job athena-point-backfill: …/secretKeyRef 的 key=DB_PASSWD 不在 Secret athena-secret 的 data 里（现有 ['DB_PASSWORD', 'DB_USERNAME', 'JWT_PRIVATE_KEY', 'JWT_PUBLIC_KEY']）
      rc=1
```

② `40-business-services.yaml` 里 4 个 Deployment 的 `envFrom.configMapRef` 一起改成
`athena-env-x`：

```
[k8s-refs] FAILED Deployment athena-user: … 引用的 ConfigMap athena-env-x 不在同命名空间（athena）的清单里
[k8s-refs] FAILED Deployment athena-order: …
[k8s-refs] FAILED Deployment athena-stock: …
[k8s-refs] FAILED Deployment athena-point: …
      rc=1
```

③ Job 的 volume 从 `athena-point-backfill-sql` 改成 `athena-point-backfill-sql2`：

```
[k8s-refs] FAILED Job athena-point-backfill: …/volumes[]/configMap 引用的 ConfigMap athena-point-backfill-sql2 不在同命名空间（athena）的清单里
      rc=1
```

三次都精确指到对象与路径，还原后回到 `22 条 / OK`。

### 全门禁

```
$ ./scripts/verify.sh --k8s-only        rc=0
[k8s-ports] OK   [k8s-wiring] 9 个 Service 9 条   [k8s-refs] 22 条引用 / OK
[k8s] 解析 23 个对象，其中 Deployment 9 个   [k8s] OK
[k8s] 集群不可达，跳过 server 端 dry-run（静态校验已通过）
```

`--selftest` 覆盖六种情形，其中「缺 deadline」与「restartPolicy 非法」是新加的。