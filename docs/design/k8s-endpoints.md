# 清单里写的那些名字，一半不在清单里

> 这篇记的是第 60 件当时的现场：ConfigMap 里那两项是 `DB_HOST` 和 `NACOS_ADDR`。之后第 61
> 件把 seata 改成 `file` 注册直连，`NACOS_ADDR` 已换成 `SEATA_SERVER_ADDR: athena-seata:8091`；
> 第 62 件又把 dev 侧的 nacos 分支一并收掉。例子保留原样是为了看当时的判断过程，现在要核对的
> 名字请以 `deploy/kubernetes/10-config.yaml` 为准（见 [seata-config.md](seata-config.md)）。

`deploy/kubernetes/10-config.yaml` 里有这么两项：

```yaml
DB_HOST:    athena-mysql
NACOS_ADDR: athena-nacos:8848
```

而清单里的 Service 只有 9 个：`athena-eureka`、`athena-gateway`、`athena-user`、
`athena-order`、`athena-stock`、`athena-point`、`athena-api-docs`、`athena-admin`、
`athena-alert`。**`athena-mysql` 和 `athena-nacos` 不在其中。**

`kubectl apply` 不检查跨对象引用。这份清单 apply 下去会一路成功，9 个 Pod 也会 Running，
只是每个 Pod 从第一秒就连不上数据库。第 59 件之后 readiness 会看 `db`（这本是好事），
于是 9 个 Pod 一起 NotReady——**整份清单不可用，而所有静态检查都绿**。

## 1. 三段引用图，前两段已经有人管

清单内部的引用有三个层次，前两件各补了一段：

| 引用 | 谁管 | 漏了会怎样 |
| --- | --- | --- |
| Service `selector` → Deployment 的 Pod 标签；`targetPort` → 容器端口 | `check_k8s_wiring.py`（第 54 件） | Pod Ready 却 503 |
| `configMapKeyRef` / `secretKeyRef` / `envFrom` / volume → 名字与 key | `check_k8s_refs.py`（第 55 件） | `CreateContainerConfigError`，Pod 起不来 |
| **配置值里的主机名 → Service 名** | `check_k8s_endpoints.py`（本件） | apply 全绿、Pod Running，永远连不上 |

第三段之前没人管，因为它藏在**值**里而不是**引用**里：`envFrom` 引的是整个 ConfigMap，
引用校验只能证明「ConfigMap 存在」，证明不了「里面的 `athena-mysql` 存在」。

## 2. 判据

| # | 判据 | 说明 |
| --- | --- | --- |
| 1 | 从 ConfigMap `data` / Secret `stringData` 里挑出「地址类」的项 | key 含 `HOST`/`ADDR`/`URL`/`URI`/`SERVER`，或值含 `://`，或形如 `host:port` |
| 2 | 提取主机名（`http://h:8761/eureka/` → `h`、`h:8848` → `h`、`h` → `h`） | 带点的是集群外域名，跳过 |
| 3 | 主机名必须在清单里有同名 Service，或登记在 `external-services.txt` | 现在：`athena-eureka` 命中 Service，`athena-mysql`/`athena-nacos` 命中登记表 |
| 4 | 反向：登记了的名字如果清单里已经有同名 Service → 报「登记悬空」 | 防止清单后来补了 Service、登记表留着变成噪音 |

「地址类」的识别刻意保守。第一版把 `ENDPOINT` 和 `ZONE` 也放进关键词表，一跑就红在
`MANAGEMENT_ENDPOINT_HEALTH_PROBES_ENABLED = 'true'`——它跟主机名毫无关系。现在同时排掉
布尔字面量（`true`/`false`/`on`/`off`…）和含 `/` 或空格的值（`/app/logs`、`Asia/Shanghai`），
并把这条真实项写进了 `--selftest`。

## 3. 两条登记，理由不一样

`deploy/kubernetes/external-services.txt`：

- `athena-mysql`——数据库。本机是 Docker 里的 `mysql:8.4`，生产是云数据库。有状态服务本来
  就不该进这份「参考清单」，登记是正确位置；
- `athena-nacos`——**这个不是「兼容地址」，是 seata 的真实依赖**。`order` / `point` /
  `stock` 三个服务的 `application.yml` 里写着：

  ```yaml
  seata:
    registry:
      type: nacos
      nacos:
        server-addr: ${NACOS_ADDR:127.0.0.1:8848}
  ```

  也就是说，这三个 Pod 在 k8s 里启动时会去 `athena-nacos:8848` 找 seata-server。清单里没有
  Nacos，等价于清单里没有 seata-server 的地址簿。

把 `athena-nacos` 登记成「环境提供」是本件的保守处理，**它不是一个彻底的解法**：真要在集群
里跑通下单链路，得在三种方案里选一种——① 清单里补 Nacos（只为 seata 的注册中心）；② 把
seata 的 registry 改成 `file` 并直连 seata-server 地址（k8s 里更常见）；③ 由环境提供 Nacos。
这是架构选择，不在本件擅自决定，先让「清单缺了它」这件事显式可见。

## 4. 明确不做

- 不判断「哪些服务本该被 gateway 暴露」：alert / admin / api-docs 有意不走入口，自动判断
  必然要引入一份不该由脚本维护的白名单；
- 不解析 Deployment 的 `env` 里直接写的地址：目前没人这么写，加了只是多一条待维护的分支；
- 不做 DNS 解析、不连 registry：门禁要能离线跑，也不该因为网络抖动变红；
- 不校验带点的主机名（`mysql.prod.example.com`）：集群外域名，k8s 无从判断。

## 5. 实测

体检：`python3 scripts/check_k8s_endpoints.py --root .` → `rc=1`，两条，`athena-mysql` 与
`athena-nacos`，都是「清单里没有这个 Service，也没登记」。

登记后 `rc=0`：3 个地址类项（`EUREKA_CLIENT_SERVICEURL_DEFAULTZONE`、`DB_HOST`、
`NACOS_ADDR`），9 个 Service。

反向验证四条，各改一处跑完还原：

1. 登记表里把 `athena-mysql` 注释掉 → `rc=1`，报 `DB_HOST` 指向不存在的 Service；
2. 注册中心地址改成 `http://athena-eurek:8761/eureka/`（少一个字母）→ `rc=1`，报
   `athena-eurek`——**这是最容易发生的一种：改名时只改了一边**；
3. 登记表里加 `athena-eureka`（清单里已经有这个 Service）→ `rc=1`，「登记悬空」；
4. 登记表写成 `athena/mysql` → `rc=1`，格式错误一条 + 未登记一条。

`--selftest` 覆盖五种情形：登记齐全、未登记、服务名拼错、登记悬空、域名与 profile 名不误报。