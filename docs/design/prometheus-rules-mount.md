# 规则文件都在，可 Prometheus 一条都没加载

## 三次实测

`deploy/monitoring/prometheus/prometheus.yml` 里：

```yaml
rule_files:
  - rules/*.yml
```

`deploy/monitoring/docker-compose.yml` 里（改之前）：

```yaml
    volumes:
      - ./prometheus/prometheus.yml:/etc/prometheus/prometheus.yml:ro
      - prometheus-data:/prometheus
```

按这份 compose 的挂载起容器，实测：

| 视角 | 结果 |
| --- | --- |
| `promtool check config`（挂整个 `prometheus/` 目录） | 18 个规则文件全部 `SUCCESS` |
| 容器 `GET /api/v1/rules`（按 compose 原样挂载） | `{"groups":[]}`——**0 组、0 条** |
| 同一个容器补挂 `rules/` 目录后 | 18 组、47 条（45 条告警 + 2 条 recording rule） |

`rule_files: rules/*.yml` 是相对 `--config.file` 所在目录（`/etc/prometheus`）展开的，指向
`/etc/prometheus/rules/*.yml`。而 compose 只挂了 `prometheus.yml` 这一个**文件**，容器里根本没有
`rules` 这个目录。

## 为什么没有任何东西报错

- **Prometheus 自己**：`rule_files` 的 glob 一个文件都没匹配到时，它不视为错误——进程正常启动、
  `/-/ready` 200、日志里连一条 warning 都没有（`grep -i "rule\|no files\|error"` 只有
  「Starting rule manager」和「Completed loading of configuration file」）。`/api/v1/rules` 老实
  返回空数组，但没人会去看它。
- **`promtool check config`**：它读的是**宿主机**上的目录，`prometheus/rules/*.yml` 全都在、语法
  全对，所以是 SUCCESS。这个检查是对的，只是它验的不是「容器里能不能读到」。
- **`verify.sh` 的 `[prometheus]`**：同样只看规则语法与 promtool 单测。
- **`[alertmanager]`**：`amtool check-config` + 模板渲染，读的是宿主机上的 `alertmanager.yml`。
- **k8s 那一串门禁**：管的是 Deployment / Service / ConfigMap，监控栈不在集群里。

于是「规则文件内容对不对」有一整套门禁守着，「规则到底有没有被加载」一处都没有。45 条告警
规则一条不生效，值班表上没有任何人会收到消息，而 CI 全绿。

## 修法

compose 补一行整目录挂载：

```yaml
      - ./prometheus/rules:/etc/prometheus/rules:ro
```

同一份「挂载清单」里还有两处是对的，顺带核对过：`alertmanager.yml` 的
`templates: [/etc/alertmanager/templates/*.tmpl]` 被 `./alertmanager/templates` 覆盖；
Grafana 的 `provider.yml` 里 `options.path: /etc/grafana/provisioning/dashboards` 被
`./grafana/provisioning` 这个父目录覆盖。只有 prometheus 的规则目录漏了——因为它挂的是**文件**，
而另外两个挂的是**目录**。

## 门禁：配置说要读的路径，compose 得真的挂进去

`scripts/check_monitoring_mounts.py`：

1. 收集「容器启动时要读到」的路径：
   - `prometheus` 服务的 `--config.file`（从 compose 的 `command` 里读，不写死）；
   - `prometheus.yml` 的 `rule_files` 每一条，相对 config 文件目录展开成容器内绝对路径；
   - `alertmanager.yml` 的 `templates` 每一条；
   - Grafana `provider.yml` 的 `options.path`。
2. 从 compose 的 `volumes` 收集挂载点（命名卷如 `prometheus-data:/prometheus` 不算——
   那不是宿主机目录）。
3. 判据：每个路径都要被某个挂载点覆盖——挂载点等于它，或是它的祖先目录。带 `*` 的 glob 按
   「`*` 之前的目录」算。
4. 另加一条：配置里指向的规则文件在宿主机上也得存在，否则是另一个方向的问题（配了但没有）。

读数是 `[monitoring-mount] 配置里要在容器内读到 4 处、compose 挂了 8 个位置；报出 0 条`。

自测 6 种：三条挂载都在 / 只挂 prometheus.yml（本件那次）/ `rule_files` 写成单文件且被挂 /
Alertmanager 模板目录没挂 / Grafana 用父目录覆盖 / 配置指向的规则文件宿主机上不存在。

## 反向验证

把 `- ./prometheus/rules:/etc/prometheus/rules:ro` 那一行删掉，门禁报 1 条：

> `deploy/monitoring/prometheus/prometheus.yml` 的 `rule_files` 要求容器里读得到
> `/etc/prometheus/rules/*.yml`，可 compose 没把这个位置挂进去（现有挂载点：…）——
> 容器里它不存在，而 Prometheus/Alertmanager 对「glob 一个都没匹配到」既不报错也不告警

补回去，0 条。

## 明确不做

- **不启动容器做校验**：那需要 Docker、需要拉镜像、需要端口，还得处理「本机已经有别的监控栈在跑」
  的情况；静态对账已经能抓住这一类（配置文件 ↔ 挂载清单）。容器级验证写在本文档与 runbook 的手动
  步骤里，作为一次性实证。
- **不校验「挂了但配置没引用」的目录**：`grafana-data`、`/var/lib/grafana`、`/prometheus` 这些
  数据目录天然没人引用，判成「多挂了」只会天天红。
- **不校验 `:ro` 该不该加**：不少挂载故意可写（数据目录），把这层塞进同一个门禁会互相打架。
- **不把 `rule_files` 改成绝对路径就完事**：`/etc/prometheus/rules/*.yml` 在宿主机上不存在，
  `promtool check config` 会直接变红——本地那个「宿主机视角绿」的便利就没了。挂载修好比改路径便宜。
