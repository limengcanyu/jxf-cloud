# Service 选不到 Pod

第 53 件校验的是「清单的 `containerPort` 与模块 `server.port` 对不上」——那头管的是
**Pod 起不起得来**：端口错了探针连不上，Pod 永远不 Ready，问题很吵。

这一件管另一头：Pod 起来了、探针也过了，但**流量送不进去**。症状是 503，而且现场
看起来一切正常。

## 1. 三种静默故障

### 一、Service 的 selector 选不到 Pod

改 Deployment 的 `template.metadata.labels` 时顺手改了个值，忘了 Service 的 `selector`；
或者反过来。Service 就永远没有 Endpoints——`kubectl get endpoints` 是空的，但
`kubectl get pod` 一片 Running + Ready。

`application-k8s.yml` 里注册中心写的是 `http://athena-eureka:8761/eureka/`，走的就是
Service 名。Service 选不到 Pod，所有服务就都注册不上、互相找不到，而每个 Pod 自己是绿的。

### 二、Service 的 targetPort 指到不存在的容器端口

改了 `containerPort`，忘了 `targetPort`。Endpoints 里有 IP，连接被拒。探针用的是
`containerPort`，所以还是绿。

### 三、Deployment 的 selector 与 template labels 不一致

`spec.selector.matchLabels` 必须是 `template.metadata.labels` 的子集，否则 API Server
直接拒绝 apply。这条 k8s 自己会拦，**但只有真的 apply 到集群才拦**。没装 kubectl 的
机器、或者只在本地改清单的人，永远发现不了。

## 2. 为什么现有校验看不见

- `check_k8s` 的结构校验只看 Deployment 与容器（探针齐全、端口名在 `containerPort`
  里、`timeoutSeconds >= 2`、停机窗口），**一个 Service 字段都不看**；
- `kubectl apply --dry-run=server` 能拦第三种，但它要求「装了 kubectl 且集群可达」；
  前两种它也不拦——selector 选不到 Pod 在 schema 上完全合法，targetPort 指向不存在的
  端口同样合法。k8s 不做这种跨对象的语义检查。

## 3. 探查结论

当前 9 个 Service 与 9 个 Deployment **全部自洽**：

| Service | selector | targetPort | 对应容器端口 |
| --- | --- | --- | --- |
| `athena-eureka` | `app=athena-eureka` | 8761 | 8761 |
| `athena-gateway` | `app=athena-gateway` | 8091 | 8091 |
| `athena-user` | `app=athena-user` | 8041 | 8041 |
| `athena-order` | `app=athena-order` | 8011 | 8011 |
| `athena-stock` | `app=athena-stock` | 8031 | 8031 |
| `athena-point` | `app=athena-point` | 8021 | 8021 |
| `athena-api-docs` | `app=athena-api-docs` | 8061 | 8061 |
| `athena-admin` | `app=athena-admin` | 8762 | 8762 |
| `athena-alert` | `app=athena-alert` | 8085 | 8085 |

所以和第 52、53 件一样：**不是修正在流血的伤口，是防未来**。验收只能靠反向验证。

## 4. 判据

新增 `scripts/check_k8s_wiring.py`（标准库 + PyYAML，带 `--root` / `--selftest`）：

| # | 判据 | 报法 |
| --- | --- | --- |
| 1 | Deployment 的 `spec.selector.matchLabels` ⊆ `template.metadata.labels` | `spec.selector.matchLabels {...} 不在 template.metadata.labels 里（apply 会被 API Server 拒绝）` |
| 2 | Service 的 `selector` 必须选中**同命名空间**的至少一个 Deployment | `selector {...} 选不到同命名空间（athena）的任何 Pod——没有 Endpoints，打进来就是 503` |
| 3 | 数字 `targetPort` 必须落在被选中 Pod 的 `containerPort` 集合里；字符串 `targetPort` 必须是其 `ports[].name` | `targetPort=9999 不在 athena-order 的容器端口 [8011] 里（Pod 在监听别的端口，连接会被拒）` |
| 4 | 两个 Service 不能用同一个 `nodePort` | `nodePort 30091 与 Service x 重复（apply 会被拒绝）` |

第 2 条按 `metadata.namespace` 分组做匹配：跨命名空间的 Service/Deployment 本来就不
该互相选中，放在一个池子里比会误报。第 2 条选中多个 Deployment 时取它们的端口并集
（滚动发布期间的多个 ReplicaSet 场景在清单里不出现，但语义上没错）。

`selector` 为空的 Service（`ExternalName` 之类）直接跳过——那类 Service 本来就没有
Pod 可选。

## 5. 接在哪

- `scripts/verify.sh` 的 `check_k8s` 里，紧接在端口对账之后、结构校验之前，**无条件**
  执行（第 53 件已经把这一段从「集群不可达才跑」里提出来了）；
- CI 新增一步 `Check k8s service wiring`，紧跟在 `Check k8s port mapping` 之后，复用
  上一步装好的 PyYAML。

## 6. 明确不做

- 不校验 Ingress / NetworkPolicy：清单里没有。
- 不校验 Service 的 `port` 与 `targetPort` 是否相等：两者本来就是可以不同的（前置代理
  场景常见），相等只是当前现状。
- 不校验 `externalName`、`endpoints` 这类手写端点。
- 不把三个 k8s 校验脚本合成一个：端口对账（清单 ↔ 模块配置）与接线校验（清单内部）
  是两件事，分开跑、分开报，谁红了一目了然。

## 7. 实测记录

### 正向

```
$ python3 scripts/check_k8s_wiring.py --root .
[k8s-wiring] 9 个 Service，9 条 targetPort 接线对上
[k8s-wiring] OK      rc=0

$ python3 scripts/check_k8s_wiring.py --root . --selftest
[k8s-wiring] 自测 OK（全对 / targetPort 错 / 选不到 Pod / labels 漂移 / 用端口名 五种都判对）
```

### 反向验证三条（各改一处、跑完还原）

① Service 的 `targetPort` 8011 → 9999：

```
[k8s-wiring] FAILED athena-order: Service athena-order 的 targetPort=9999 不在 athena-order 的容器端口 [8011] 里（Pod 在监听别的端口，连接会被拒）
      rc=1
```

② Service 的 `selector` 改成 `app: athena-order-x`：

```
[k8s-wiring] FAILED athena-order: Service athena-order 的 selector {'app': 'athena-order-x'} 选不到同命名空间（athena）的任何 Pod——没有 Endpoints，打进来就是 503
      rc=1
```

③ Deployment 的 `template.metadata.labels` 改成 `app: athena-order-x`（selector 不动）：

```
[k8s-wiring] FAILED athena-order: spec.selector.matchLabels {'app': 'athena-order'} 不在 template.metadata.labels 里（apply 会被 API Server 拒绝）
[k8s-wiring] FAILED athena-order: Service athena-order 的 selector {'app': 'athena-order'} 选不到同命名空间（athena）的任何 Pod——没有 Endpoints，打进来就是 503
      rc=1
```

③ 一次报两条是对的：标签改歪既违反「selector ⊆ labels」，也让 Service 选不到 Pod，
两个后果都在，不该只报一个。还原后回到「9 个 Service、9 条对上、OK」。

### 全门禁

```
$ ./scripts/verify.sh --k8s-only        rc=0
[k8s-ports] OK   [k8s-ports] 自测 OK
[k8s-wiring] 9 个 Service，9 条 targetPort 接线对上   [k8s-wiring] OK   [k8s-wiring] 自测 OK
[k8s] 解析 23 个对象，其中 Deployment 9 个   [k8s] OK
[k8s] 集群不可达，跳过 server 端 dry-run（静态校验已通过）
```