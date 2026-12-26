# 发布成功了，跑的还是上一版

`deploy/kubernetes/` 里 9 个服务全部写成：

```yaml
image: athena/athena-gateway:1.0.0-SNAPSHOT
imagePullPolicy: IfNotPresent
```

这两个字符串单独看都没问题，配在一起就是一个**静默失效**：重新构建、重新推送同一个
`1.0.0-SNAPSHOT`，集群重启 Pod 时不会重新拉镜像，于是「发布成功、Pod 全 Running」而
实际跑的仍是上一版代码。

## 1. `IfNotPresent` 看的是名字，不是内容

kubelet 判断要不要拉镜像，只看**节点本地有没有这个 tag 字符串**，不看它的 digest 变了没有：

- tag 是 `1.0.0-SNAPSHOT`，节点上已经有了 → `IfNotPresent` 直接跳过拉取，用本地那份；
- 我们每发一版都重新 `docker build -t athena/x:1.0.0-SNAPSHOT` 再 push，tag 名字没变、
  内容变了——节点无从得知。

`kubectl rollout restart` 也一样：它改的是 Pod 模板的注解，Pod 会被重建，但拉取策略还是
`IfNotPresent`，节点还是用本地旧镜像。多节点时更难看：有镜像的节点跑新代码、没镜像的节点
去拉，同一个 Deployment 里新旧版本混着。

**tag 的可变性与拉取策略必须配对**：可变 tag（`latest`、`*-SNAPSHOT`）配 `Always`；
不可变 tag（固定版本号、digest）配 `IfNotPresent` 才有意义。

## 2. CI 为什么完全看不见

- `scripts/build-images.sh` 默认打的是 `--tag ci`，即 `athena/x:ci`，和清单里的
  `1.0.0-SNAPSHOT` 根本不是同一个 tag，CI 从来没有验证过「清单里写的这个 tag 存在」；
- `kubectl apply --dry-run=server` 只校验清单语法与 schema，不解析 tag 可变性；
- 第 53–56 件的四条门禁分别管端口、接线、引用、占位值，都不看镜像字段。

所以这条判据是纯静态的、不需要集群、也不需要 registry 凭据。

## 3. 三条判据

`scripts/check_k8s_images.py`（`--root` / `--selftest`）：

| # | 判据 | 抓的是什么 |
| --- | --- | --- |
| 1 | 每个容器 `image` 必须有显式 tag | 裸名字等价 `:latest`，不可复现 |
| 2 | `athena/` 镜像的 tag 必须等于根 `pom.xml` 的 `<version>` | 清单里 9 处硬编码版本号，升版本漏改就部署了不存在的镜像（`ImagePullBackOff`） |
| 3 | 可变 tag 显式写了 `IfNotPresent` / `Never` 就报错 | 本节开头那个组合，发布静默不生效 |

判据 3 只在**显式写了**的时候报：不写 `imagePullPolicy` 时 k8s 自身按 tag 可变性取默认值
（可变→`Always`、固定→`IfNotPresent`），本来就是对的，不该因为少写一行就刷红。

判据 2 只管 `athena/` 前缀。`mysql:8.4` 这类第三方镜像的版本有自己的升级节奏，不跟本仓库
的 pom 走，只要求有显式 tag。

## 4. 修法与为什么不改成 sha

9 处 `imagePullPolicy: IfNotPresent` 改成 `Always`，并在每个 Deployment 的镜像行上方留一句
注释说明原因——否则下一个人看着 `Always` 觉得多余，又改回去。

没有改成「用 git sha 当 tag + 保留 `IfNotPresent`」，因为清单是静态文件：写死 sha 每次提交
都要改 9 个文件，而且 `deploy/kubernetes/` 的用途是「一份能 apply 的参考清单」，不是发布
产物。等换成 helm / kustomize 在渲染期注入 sha 时，这条判据会自动变成「固定 tag 配
`IfNotPresent` 合规」，不需要改脚本——判据 3 本来就只针对可变 tag。

## 5. 明确不做

- 不校验镜像是否真的存在于 registry：需要凭据，且 CI 里镜像刚要构建，天然存在；
- 不强制每个容器都写 `imagePullPolicy`：缺失时 k8s 的默认语义就是对的；
- 不改 `build-images.sh` 的默认 tag（`ci`）：它服务的是 CI 冒烟，不是部署；
- 不校验 `athena-bom` 之类非镜像模块的版本，也不校验清单以外的 Dockerfile。

## 6. 实测

正向：`python3 scripts/check_k8s_images.py --root .` → 9 个 athena 镜像 tag 全为
`1.0.0-SNAPSHOT`、与 pom 一致，`mysql:8.4` 跳过版本比对，`OK`。

反向验证四条，各改一处跑完还原：

1. `30-gateway.yaml` 的 `Always` 改回 `IfNotPresent` → `rc=1`，报「可变 tag 配
   `IfNotPresent`，发布不会真正生效」；
2. 同一处的 tag 改成 `1.0.0`（与 pom 不符）→ `rc=1`，报「清单写 1.0.0、pom 是
   `1.0.0-SNAPSHOT`」；
3. 去掉 tag 写成 `athena/athena-gateway` → `rc=1`，报「没有显式 tag」；
4. `45-point-backfill.yaml` 的 `mysql:8.4` 写成 `mysql` → `rc=1`，证明判据 1 对第三方
   镜像同样生效（判据 2 才跳过）。

`--selftest` 覆盖六种情形：全对、裸 tag、可变 tag 配 `IfNotPresent`、版本与 pom 不符、
缺 `imagePullPolicy`（应放行）、第三方镜像不比对版本。