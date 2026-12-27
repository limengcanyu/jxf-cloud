# 容器不以 root 跑：镜像的承诺，清单里得有人强制

## 1. 为什么做

根 `Dockerfile` 做得是对的：建 `app` 用户（`groupadd --gid 10001` + `useradd --uid 10001`）、
把 `/app` 与 `/app/logs` chown 给它、`USER app`。所以容器起来时确实不是 root。

但**清单对此一无所知**。9 个 Deployment 的 9 个容器、1 个 Job 的 1 个容器，定义里一个
`securityContext` 都没有：

| 项 | 不写时的默认值 | 后果 |
| --- | --- | --- |
| `runAsNonRoot` | 不核对 | 镜像哪天变回 `USER root`（或某服务换成别的基础镜像），Pod 照样起、照样全绿，只是它忽然开始以 root 跑——运行期没有任何报错 |
| `allowPrivilegeEscalation` | `true` | 进程可以 setuid 提权，JVM 用不到 |
| `capabilities` | 保留一组 | 容器只需要监听端口和读文件 |
| `seccompProfile` | `Unconfined` | 系统调用不做过滤 |

这一件比前面几件更隐蔽：`Dockerfile` 里那句「非 root 运行」的注释读起来像是一条已经在守的规矩。
实际守它的只有 `USER app` 这一行，而清单这边完全没有第二道关——这正是「同一件事两处各写一遍」
的典型，只不过一处写的是承诺、另一处什么都没写。

## 2. 在哪跑

`scripts/check_k8s_security.py`，被 `scripts/verify.sh` 的 `check_k8s` 段调用（紧跟
`check_k8s_vars`），`maven.yml` 里是 `Check k8s security context` 一步（在 `Check k8s env vars` 之后）：

```bash
python3 scripts/check_k8s_security.py --root .            # 对账
python3 scripts/check_k8s_security.py --root . --selftest # 自测：少一项必须红
```

输出形如：

```
[k8s-security] 10 个容器、10 个 workload，Dockerfile UID 10001，豁免 1 条
[k8s-security] OK
```

## 3. 落地了什么

9 个 Deployment 容器统一加（`20-eureka` 一处带完整注释，其余引用它）：

```yaml
securityContext:
  runAsNonRoot: true
  runAsUser: 10001
  allowPrivilegeEscalation: false
  capabilities:
    drop:
      - ALL
  seccompProfile:
    type: RuntimeDefault
```

`45-point-backfill` 的 Job 跑的是外部镜像 `mysql:8.4`（官方镜像默认以 root 跑），只收三项：

```yaml
securityContext:
  allowPrivilegeEscalation: false
  capabilities:
    drop:
      - ALL
  seccompProfile:
    type: RuntimeDefault
```

`runAsNonRoot` 的豁免写在 `deploy/kubernetes/security-waivers.txt`，理由是这个 Job 只用
`mysql` 客户端做只读校验与回填、是一次性运维任务；要收口得先确认镜像里 `mysql` 用户的 UID
并在集群上验一遍，属于发布窗口内的事。

## 4. 六条判据

1. 每个 Deployment / Job 的每个容器必须有 `securityContext`（一条都没表态 = 全走默认值）；
2. `allowPrivilegeEscalation` 必须显式为 `false`；
3. `capabilities.drop` 必须包含 `ALL`——白名单从空集开始，不逐条列举；
4. `seccompProfile.type` 必须是 `RuntimeDefault`；
5. `athena/` 开头的镜像（本仓库 `Dockerfile` 构建的）必须 `runAsNonRoot: true`，且
   `runAsUser` 必须等于 `Dockerfile` 里 `useradd --uid` 的号码；
6. `Dockerfile` 自己必须 `USER` 一个非 root 用户（缺 `USER`、`USER root`、`USER 0` 都算错）；
   外部镜像允许不带 `runAsNonRoot`，但必须在 `security-waivers.txt` 里写明理由，清单双向校验。

**判据 5 是本件最「两处一份事实」的一条**：`10001` 这个号码写在 `Dockerfile` 的 `useradd --uid`
和清单的 `runAsUser` 两处。把 `Dockerfile` 改成 `--uid 10002` 而清单不改，容器会以
「一个不拥有 `/app` 的用户」起——`/app/logs` 不可写、jar 读不了，运行期才炸，而且炸得很像
「镜像坏了」。静态对账能在推送前抓住它。

## 5. 实现要点

- **只读 `deploy/kubernetes/*.yaml` 里的 Deployment 与 Job**：Service、ConfigMap、Secret
  没有容器定义；`45-point-backfill` 虽然是 Job 也照样按容器查（Job 的 Pod 一样能提权）。
- **按镜像前缀分流**：`athena/` 走判据 5（必须有 `runAsNonRoot` 且 UID 对得上），其余走豁免。
  不按「哪个文件里的」分流——`40-business-services.yaml` 里全是本地镜像，但这个判断依据是
  镜像名而不是文件位置，换文件不该改变结论。
- **豁免按 workload 名登记，不按容器名**：`mysql:8.4` 那个容器叫 `backfill`，但人对账时说的
  是「回填那个 Job」，用 workload 名更接近人的说法。
- **`--selftest` 十五种**：一致 / 缺 `securityContext` / 缺 `runAsNonRoot` / UID 与 Dockerfile
  不一致 / 允许提权 / capability 没 drop ALL / seccomp 不是 RuntimeDefault / Dockerfile 缺 USER /
  Dockerfile 是 root / Dockerfile 改 UID 而清单没改 / 外部镜像没 `runAsNonRoot` 又没登记 /
  外部镜像登记后放行 / 豁免过期 / 登记了不存在的 workload / 一个容器都没有（防判据空转）。
- **`--selftest` 的清单是拼字符串生成的**：自测要造 15 种清单，用 YAML 库生成会引入
  「生成器自己写错」这一层；这里按固定缩进拼文本，与真实清单同形。

## 6. 不做

- **不要求 `readOnlyRootFilesystem: true`**：JVM 要写 `/tmp`（`hsperfdata`、临时文件），
  日志写在 `/app/logs`，开只读根文件系统得先给这两处挂 `emptyDir` 并改日志路径，
  是发布窗口里要一起验的事，不在这一件里顺手做。
- **不要求 `runAsGroup` / `fsGroup`**：镜像已经把 `/app` chown 给 `app:app`（10001:10001），
  没有挂载卷要改属主，写了也是空转。
- **不改 `Dockerfile` 的 UID**：`10001` 避开 temurin 镜像已占用的 `1000`（`ubuntu` 用户），
  这个选择是对的，本件只把它变成被检查的事实。
- **不加 `PodSecurityAdmission` 标签到 namespace**：`restricted` 档位还要求
  `readOnlyRootFilesystem` 与 `runAsGroup`，与上面两条冲突；等那两件做完再谈。
- **不检查 `hostNetwork` / `hostPath`**：清单里没有，等出现了再说。
- **不在本地 `docker run` 验证非 root**：镜像构建在 CI 上做（`Build runtime images`），
  本件的判据全是静态的，跑一遍容器不增加结论。

## 7. 验收

- 正常仓库：`[k8s-security] 10 个容器、10 个 workload，Dockerfile UID 10001，豁免 1 条` + `OK`。
- 反向实测三条（都是改坏再复原）：
  1. 删掉 `athena-order` 容器的 `securityContext` → 红「没有 securityContext——runAsNonRoot /
     提权 / capability 一条都没表态」；
  2. 把 `athena-stock` 的 `runAsUser` 改成 `1000` → 红「runAsUser 是 1000，而 Dockerfile 里
     `useradd --uid` 是 10001——两处各写一遍的 UID 对不上」；
  3. 把 `Dockerfile` 的 `USER app` 删掉 → 红「没有 `USER` 指令——镜像会以 root 跑」。
- YAML 严格模式（重复键即报错）扫全部清单：0 个文件有重复键——插入 `securityContext` 时
  一度把 4 处叠进同一个容器，PyYAML 的 `safe_load` 会静默取最后一个，只有严格模式才看得见。
- `--selftest` 十五种全过。
- 干净副本（`git clone --depth 1`）里与新门禁一起跑 `rc=0`。