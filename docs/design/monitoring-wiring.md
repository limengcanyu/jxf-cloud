# 告警发不出去，界面上看不出来

## 一个端口，四处写

监控栈三个容器互相调，靠的是 compose 服务名 + **容器内**端口：

| 谁调谁 | 写在哪个文件 | 现在写的 |
| --- | --- | --- |
| Prometheus 把告警发给 Alertmanager | `prometheus.yml` 的 `alerting.alertmanagers.targets` | `alertmanager:9093` |
| Grafana 查 Prometheus | `grafana/provisioning/datasources/prometheus.yml` 的 `url` | `http://prometheus:9090` |
| 宿主机访问 | compose 的 `ports:`（左边宿主机、右边容器） | `9090:9090`、`9093:9093`、`3000:3000` |

而「容器内端口」有两个来源：镜像默认（Prometheus 9090、Alertmanager 9093、Grafana 3000），或者 `command:` 里的 `--web.listen-address=:…` 覆盖。**这三处地址没有一个是从它生成的。**

## 改一处，另外几处都不报错

- 谁给 Alertmanager 加了 `--web.listen-address=:9095`，`prometheus.yml` 里仍是 `alertmanager:9093`：Prometheus 发的告警全部落空。这时 `[prometheus]`（规则语法 18 个文件、34 段用例）、`[monitoring-mount]`（4 处路径都被挂载覆盖）、`[alertmanager]`（amtool 校验配置、模板渲染）**全是绿的**。
- Grafana 的数据源指着旧端口或改过名的服务：看板每一格都是空的，只有 Grafana 容器日志里一行 error。
- `ports:` 右侧写成别的端口（`9090:9091`）：宿主机映射到一个容器根本没在听的端口，`curl localhost:9090` 直接拒连。
- compose 少了 `extra_hosts: ["host.docker.internal:host-gateway"]`：`prometheus.yml` 的 7 个 target 全指这个主机名，macOS / Windows 的 Docker Desktop 天然能解析，**本地跑一切正常**；Linux 上解析不到，7 个 target 一起 down，所有看板空着。

## 实测：界面看着没事，容器里连不上

把 Alertmanager 起在 `--web.listen-address=:9095`（模拟被改过端口），同网络里按 `prometheus.yml` 的地址去连：

```
--- prometheus.yml 里写的是 9093
wget: can't connect to remote host (192.168.208.2): Connection refused
  端口 9093 退出码=1
--- 改成 9095
OK  端口 9095 退出码=0
```

但同一时刻 Prometheus 自己的 `/api/v1/alertmanagers` 是：

```
active=1 dropped=0 ['http://alertmanager:9093/api/v2/alerts']
```

`activeAlertmanagers` 只是「配置里的静态目标」——Prometheus 对静态配置的 Alertmanager 不做可达性探测，连不上也照样列在 active 里。**值班去看这个接口会以为告警链路是通的。**

顺带一个坑：把 `--web.listen-address` 改成 `:9094` 会让容器直接起不来——9094 是 Alertmanager 自己的 cluster gossip 端口，日志里是 `Listen error ... listen tcp :9094: bind: address already in use`，容器状态 `exited`。

## 门禁判据

1. **硬**：compose 每个服务的 `ports:` 右侧（容器端口）必须等于它容器内实际监听的端口（`--web.listen-address=:N` 优先，否则镜像默认）。
2. **硬**：栈内部地址（host 是 compose 里的服务名）的端口必须等于那个服务的容器内端口。
3. **硬**：栈内部地址的 host 必须是 compose 里存在的服务。
4. **硬**：`prometheus.yml` 用了 `host.docker.internal` 时，`prometheus` 服务必须有 `extra_hosts` 映射它。

读数：

```
[monitoring-wiring] compose 3 个服务、容器内端口 3 处、栈内地址 2 处、
host.docker.internal 引用 7 处；报出 0 条
```

## 反向验证

| 改成什么 | 门禁报什么 |
| --- | --- |
| Alertmanager 加 `--web.listen-address=:9095` | 2 条：`ports` 右侧的 9093 指向没人听的端口；`alertmanager:9093` 与容器内 9095 不符 |
| Grafana 数据源 `http://prometheus:9091` | 1 条：地址用 9091，而 prometheus 容器内监听 9090 |
| `ports` 写成 `9090:9091` | 1 条：宿主机映射到容器 9091，而它监听 9090 |
| 删掉 `extra_hosts` | 1 条：配置里 7 处地址用它，Linux 上会一起 down |
| 数据源指向不存在的服务 `http://prom:9090` | 1 条：compose 里没有这个服务 |

自测 8 种，含「一起改就放行」：Alertmanager 换端口时把 `--web.listen-address`、`ports`、`prometheus.yml` 三处一起改 → 0 条。

## 明确不做

- **不管 `host.docker.internal:<端口>` 的端口**：那是宿主机上各服务的 `server.port`，由 `[service-names]` 按 job 逐个对账。
- **不查宿主机映射端口是否撞车**：那是 `docker compose up` 自己的报错。
- **不查 Grafana 的 uid 与面板 JSON 引用**：第 55 件就把 uid 固定成 `prometheus` 了。
- **认不出默认端口的镜像跳过**：不猜第三方镜像听哪个端口。
