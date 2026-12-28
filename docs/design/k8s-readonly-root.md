# 根文件系统只读：容器能写到哪儿，得逐处指明

## 1. 为什么做

上一件（[容器不以 root 跑](k8s-security.md)）给 10 个容器补齐了 `securityContext`，
但当时在「不做」里明写了两条：不要求 `readOnlyRootFilesystem`、不要求 `fsGroup`。
理由是「JVM 要写 `/tmp`、日志写 `/app/logs`，得先挂 `emptyDir` 并改路径」。

这一件把那两处**挂上**，于是只读根文件系统就能开了。

先说开不开它差多少。在没有 `readOnlyRootFilesystem` 时，容器可以往镜像的任何路径落文件：

```
$ docker run --rm --user 10001:10001 --entrypoint sh athena/athena-api-docs:ci \
    -c 'echo probe > /app/probe && ls -ln /app/probe'
-rw-r--r-- 1 10001 10001 6 Dec 28 16:17 /app/probe        # 写进了镜像层
```

一个被注入的进程可以往 `/app` 里塞 jar、改配置、覆盖 class（虽然要重启才生效），
更常见的是塞一个 `.jar` 到 `CLASSPATH` 上、或者往 `/app` 写个同名的启动脚本。这些都不报错。
镜像的完整性在运行期没有任何保证——而镜像正是「同一件事只该有一份定义」的那个定义。

开了之后同一条命令：

```
$ docker run --rm --read-only --user 10001:10001 --tmpfs /tmp:rw \
    --tmpfs /app/logs:rw,uid=10001,gid=10001 --entrypoint sh athena/athena-api-docs:ci \
    -c 'echo probe > /app/probe'
sh: 1: cannot create /app/probe: Read-only file system
```

所以这一件不是「加个开关」，而是一串配套：**根只读之后，每一处需要写的路径都得显式挂出来**，
挂漏一处就是启动即失败（比运行期悄悄写要好得多，但也不该推到集群上才发现）。

## 2. 在哪跑

沿用 `scripts/check_k8s_security.py`（不新开脚本——这三条判据与已有的六条问的是同一批容器），
在原有六条之后追加三条，`verify.sh` 与 `maven.yml` 的接线不用动：

```bash
python3 scripts/check_k8s_security.py --root .            # 对账
python3 scripts/check_k8s_security.py --root . --selftest # 自测：21 种
```

输出：

```
[k8s-security] 10 个容器、10 个 workload（10 个只读根），Dockerfile UID 10001，豁免 1 条
[k8s-security] OK
```

## 3. 落地了什么

**十个容器全部 `readOnlyRootFilesystem: true`**（9 个 Deployment + 1 个 Job）。

**每个容器都挂 `emptyDir` 到 `/tmp`**——根只读之后 `java.io.tmpdir` 没有地方落文件，
JVM 会打印 `Can't create hsperfdata` 并且在部分路径上失败：

```
$ docker run --rm --read-only --user 10001:10001 --entrypoint sh athena/athena-api-docs:ci \
    -c 'echo probe > /tmp/probe'
sh: 1: cannot create /tmp/probe: Read-only file system
```

**写日志文件的 5 个服务再挂一个 `emptyDir` 到 `/app/logs`，并给 pod 加 `fsGroup: 10001`**。
这 5 个是 `athena-user` / `athena-order` / `athena-stock` / `athena-point` / `athena-api-docs`，
判据是它们的 `application.yml` 里有 `logging.file.name: "${LOG_PATH:./logs}/xxx.log"`；
`athena-eureka` / `athena-gateway` / `athena-admin` / `athena-alert` 只打 stdout，不挂 logs。

`fsGroup` 是这一件最容易漏的一处：`emptyDir` 的属组**由 kubelet 按 `fsGroup` 定**，
不写 `fsGroup` 它就是 `root:root`，而容器以 `10001` 跑——目录在、但写不进去，
报错是 `Permission denied`，看起来像权限配错了，实际是漏了一个字段。

结构（实测抽查）：

| workload | 只读根 | `fsGroup` | 挂载 |
| --- | --- | --- | --- |
| `athena-eureka` / `athena-gateway` / `athena-admin` / `athena-alert` | 是 | 无 | `/tmp` |
| `athena-user` / `athena-order` / `athena-stock` / `athena-point` / `athena-api-docs` | 是 | 10001 | `/tmp`、`/app/logs` |
| `athena-point-backfill`（Job） | 是 | 无 | `/sql`（configMap，只读）、`/tmp` |

`45-point-backfill` 不加 `fsGroup`：它以默认用户跑 `mysql` 客户端，不写业务日志，
挂 `/tmp` 只是为了满足只读根。

## 4. 九条判据

前六条见 [上一件](k8s-security.md#4-六条判据)，本件追加：

7. `readOnlyRootFilesystem` 必须是 `true`；
8. 每个容器必须有挂到 `/tmp` 的 `emptyDir`（挂的是 `configMap` / `secret` 也算错——
   那不是能写的地方）；
9. 配置里写日志文件的服务，必须有挂到 `LOG_PATH` 那个目录的 `emptyDir`，且 pod 级
   `securityContext.fsGroup` 必须等于 `Dockerfile` 里 `useradd --uid` 的号码。

**判据 9 是本件最「两处一份事实」的一条**，而且是三处：`10001` 写在 `Dockerfile` 的
`useradd --uid` 与清单的 `fsGroup` 两处，`/app/logs` 写在 ConfigMap 的 `LOG_PATH` 与清单的
`mountPath` 两处。三处任一处改动而其余不改，症状都是「日志没了」或者「服务起不来」，
且都只在集群上才看得见。`LOG_PATH` 的值是脚本从清单 ConfigMap 里读的，不是写死的字符串。

判据 9 的触发条件是「配置里真的写日志文件」，不是「所有服务」——`athena-eureka` 这类只打
stdout 的服务硬挂一个 `/app/logs` 是空转，判据不该逼人多挂一个卷。

## 5. 实现要点

- **`pod_facts()` 单独取 pod 级事实**：`securityContext` 在容器级，`volumes` 与 `fsGroup` 在
  pod 级，取它们要回到 `spec.template.spec`。列表按 `(workload 名, 容器名)` 建索引，与
  容器级读数合并使用。
- **`LOG_PATH` 从 ConfigMap 读**：`config_data()` 把所有 ConfigMap 的 `data` 合起来，
  取 `LOG_PATH`，缺省 `/app/logs`。这样改 ConfigMap 里的路径而清单不改，判据 9 会红。
- **`writes_log_file()` 用正则判 `file:` 下带 `${LOG_PATH}` 的 `name:`**：不按「模块名在白名单里」
  硬编码——服务新增日志文件配置时不用改脚本。
- **`--selftest` 从十五种扩到二十一种**，新增：缺 `/tmp` 挂载 / `/tmp` 挂的不是 `emptyDir` /
  写日志的服务没挂日志目录 / 日志目录挂了但缺 `fsGroup` / 不写日志文件的服务不要求 logs 挂载
  （这条是**防过头**的：判据 9 不该变成「所有服务都得挂 logs」）。
- **`workload_yaml()` 会生成嵌套的卷定义**：`configMap` 那类卷要展开成
  `configMap:` + `name: x` 两行，写成一行会得到 `configMap: name: x`，PyYAML 直接
  `mapping values are not allowed here`——自测自己先炸过一遍。

## 6. 不做

- **不加 namespace 的 `PodSecurityAdmission` 标签**：`restricted` 档位还要求
  `runAsGroup`（本件只做了 `fsGroup`），要等那一项一起验。标签写上去而清单没全达标，
  整个 namespace 的 Pod 都起不来，风险比收益大。
- **不要求 `runAsGroup`**：镜像里 `/app` 已是 `app:app`（10001:10001），`fsGroup` 已经解决
  卷属组；`runAsGroup` 影响的是进程的附加组，本件没有需要它的场景。
- **不检查 `readOnlyRootFilesystem` 之外的可写路径**：`hostPath`、`subPath` 都不涉及。
- **不改 `Dockerfile`**：镜像里 `/app/logs` 的属主是对的，`LOG_PATH` 也已经指向它。
- **不给 Job 加 `fsGroup`**：理由见上表。
- **不在 CI 里跑容器验证只读根**：CI 只跑静态对账；容器实测在本地做（见验收），
  因为 CI 上拉 445MB 镜像只为验证一条 `--read-only` 不值当。

## 7. 验收

**本地真机实测四组**（同一个镜像 `athena/athena-api-docs:ci`，四种挂法）：

1. **只读根 + `/tmp` + 日志目录都挂 `emptyDir`**：Spring Boot 真起来了——
   `Started AthenaApiDocsApplication in 4.968 seconds`、`Tomcat started on port 8061`，
   日志文件 819745 字节、属主 `10001 10001`。这是「开了只读根服务还能跑」的直接证据：

   ```
   $ docker run --rm --read-only --user 10001:10001 --tmpfs /tmp:rw \
       --tmpfs /app/logs:rw,uid=10001,gid=10001 athena/athena-api-docs:ci
   --2026-12-28 16:13:52.960 - INFO ... Tomcat started on port 8061 (http) with context path '/'
   --2026-12-28 16:13:52.983 - INFO ... Started AthenaApiDocsApplication in 4.968 seconds
   ```

2. **不加 `--read-only`**：`/app/probe` 写得进去——说明只读根这一项确实改变了行为；
3. **只读根、日志目录没挂**：`cannot create /app/logs/probe: Read-only file system`
   ——判据 9 要拦的正是这个；
4. **只读根、`/tmp` 没挂**：`cannot create /tmp/probe: Read-only file system`
   ——判据 8 要拦的正是这个。

**静态验收**：

- `[k8s-security] 10 个容器、10 个 workload（10 个只读根），Dockerfile UID 10001，豁免 1 条` + `OK`；
- 反向实测（改坏再复原）：删掉 `athena-order` 的 `readOnlyRootFilesystem` → 红；删掉
  `athena-stock` 的 `/tmp` 挂载 → 红；删掉 `athena-user` pod 的 `fsGroup` → 红；
- `--selftest` 二十一种全过；
- YAML 严格模式（重复键即报错）扫 7 个清单文件：0 个重复键；
- `verify.sh --k8s-only` 全静态段 `rc=0`；
- 干净副本（`git clone --depth 1` + 工作区改动）里门禁 `rc=0`；
- 全量 `mvn install`：1000 条测试全绿。
