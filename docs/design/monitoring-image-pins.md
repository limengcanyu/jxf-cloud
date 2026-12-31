# 升级 compose 里的镜像版本，校验还在用旧的

## 一份 tag 写了六处

`deploy/monitoring/docker-compose.yml` 是本仓监控栈唯一的部署描述，三个镜像各写一次：

```yaml
  prometheus:
    image: prom/prometheus:<tag>
  alertmanager:
    image: prom/alertmanager:<tag>
  grafana:
    image: grafana/grafana:<tag>
```

但同一个 tag 在别处又被抄了好几遍：

| 写在哪 | 干什么用的 |
| --- | --- |
| `scripts/verify.sh` 的 `check_alertmanager` | 拿它跑 `amtool check-config`，还渲染一遍模板 |
| `scripts/verify.sh` 的 `check_prometheus` 跳过提示 | 教人手工跑 `promtool check config` |
| `scripts/drill.sh` | 起演练用的 Alertmanager，验告警链路端到端 |
| `TESTING.md` | 教人手工复核 `amtool check-config` |
| `docs/design/rejection-cross-check.md` | 记录手工跑 `promtool test rules` 的命令 |

升级 compose 里那个 tag，忘掉这五处，会发生什么：

- **`amtool check-config` 拿旧版本校验新配置**：配置里用了新版本才有的字段 → 旧 amtool 不认识，
  「假红」，于是有人把刚加的正确配置删掉；配置里用了新版本已废弃的字段 → 旧 amtool 还认，
  「假绿」，线上起来才发现。
- **`drill.sh` 演练的不是线上那套**：演练说告警链路通，线上跑的是另一个版本。
- **照着 `TESTING.md` 复核的人**，得到的结论与 CI 无关。

这三件都不会报错——脚本跑完了、退出码 0、输出「OK」。

## 顺带逮到一个更硬的：规则语法在 CI 上从没被检查过

`check_prometheus` 原来的逻辑是：

```bash
if ! command -v promtool >/dev/null 2>&1; then
  echo "[prometheus] PATH 上没有 promtool，跳过规则与用例校验（…）"
  return 0
fi
```

本机没装 `promtool`，GitHub runner 上也没有。也就是说 `promtool check config` 与
`promtool test rules`（9 份用例、34 段）**在 CI 上一直是跳过的**——`[prometheus]` 那行绿字，
是「什么都没检查」。

顺带还有个读数错：原来的规则文件数是 `grep -c 'SUCCESS: '`，而 promtool 会打两类成功行：

```
  SUCCESS: 18 rule files found                              ← 总数
 SUCCESS: /p/prometheus.yml is valid prometheus config file  ← 配置文件本身
  SUCCESS: 5 rules found                                     ← 每个规则文件一行，共 18 行
```

加起来 20，于是读数一直是「规则文件 20 个」，与实际的 18 个不符。

## 修法：compose 是唯一事实源，脚本运行时去读

新增 `scripts/monitoring_image.sh <服务名>`，从 compose 里取 `services.<名字>.image` 原样打印：

```bash
./scripts/monitoring_image.sh prometheus     # → compose 里 prometheus 的 image（含 tag）
./scripts/monitoring_image.sh alertmanager   # → compose 里 alertmanager 的 image
./scripts/monitoring_image.sh grafana        # → compose 里 grafana 的 image
```

- `verify.sh` 的 `check_alertmanager`：`image="$(scripts/monitoring_image.sh alertmanager)"`，
  amtool 就从这个镜像跑；
- `drill.sh`：起 Alertmanager 用同一个来源，演练与校验保证是同一版本；
- `verify.sh` 的 `check_prometheus`：**PATH 上有 promtool 就用它，没有就用 compose 里那个镜像跑**
  （`docker run --rm -v <dir>:/p:ro --entrypoint promtool <image>`）。CI 上有 Docker，于是规则语法
  与 9 份用例在 CI 上真的跑起来了；
- 规则文件数改成取 `SUCCESS: N rule files found` 里的 N。

改完之后本机（没装 promtool）的读数是
`[prometheus] 规则文件 18 个，用例 34 段 OK`——以前这里是「跳过」。

## 门禁：tag 只能有一份

`scripts/check_monitoring_images.py`：

1. **硬**：compose 里每个服务的 `image` 必须带显式 tag，且不能是 `latest`。tag 飘着，
   「同版本」这个前提本身就不成立，回滚也无法复现。
2. **硬**：仓库里其它文件（`*.sh` / `*.md` / `*.yml` / `*.yaml`，排除 `target/`、`.git`）
   引用同一个镜像名时，tag 必须与 compose 一致，报出行号。

读数是
`[monitoring-images] compose 里 3 个镜像（alertmanager、grafana、prometheus）、别处引用 3 处；报出 0 条`。

自测 6 种：全都一致 / 文档里还是旧 tag / compose 某服务用 `latest` / compose 某服务没写 tag /
引用的是 compose 之外的镜像（`mysql:8.4`）/ 脚本从 compose 读（没有字面 tag）。

反向验证：把 compose 里 alertmanager 的 tag 改成一个更高版本（模拟升级但忘改文档），
门禁精确报 1 条并点名 `TESTING.md:106`；改回来 0 条。

## 明确不做

- **不要求脚本里不能出现镜像名**：`image="$(scripts/monitoring_image.sh alertmanager)"` 这种
  从 compose 读的写法是本件推荐的，门禁只拦字面写死的 tag。
- **不管 compose 之外的镜像**（`mysql:8.4`、kafka 那些）：它们属于测试与演练的基础设施，
  不在监控栈里，归各自的测试代码管。
- **不联网查 tag 是否存在**：要打 registry，且 `latest` 这类判据本地就够。
- **不自动改文档**：报出行号，让人自己决定是改文档还是改 compose。
