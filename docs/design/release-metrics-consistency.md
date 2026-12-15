# 发布指标闭环：代码、看板、告警必须指向同一批名字

## 1. 为什么做

发布这条链路的可视化已经有 28 个面板、两条发布告警，但它们是**三份独立的文本**：

- 代码里 `ReleaseReportMetrics` 注册 `athena.release.smoke.ok` / `athena.release.finished.timestamp` /
  `athena.release.rollback.timestamp` 三条 Gauge；
- 看板 `athena-runtime.json` 用 `athena_release_smoke_ok` 等名字画图；
- 告警规则 `athena-release.yml` 用同样的名字判「冒烟红了」「回滚超时」。

任何一次改名（代码改了、面板没改）都会得到一个**不会报错、也没有数据**的面板：Grafana 上只是一片
`No data`，告警规则也一样——指标名写错它永远不触发，等于这条告警不存在。
`[monitoring]` 原本只查了一个方向（面板引用的指标要在代码里找得到），另外两个方向没人查。

这一件加一条闭环检查，三个方向都查：

1. 代码注册了、看板没引用 → 采了没人看，白占 series。
2. 看板/告警引用了、代码没注册 → 面板静默空白、规则永不触发（最危险的一种，界面不会报错）。
3. 指标只在告警里出现、看板上没有 → 值班想「看趋势」时无图可看。

## 2. 在哪跑

`scripts/check_metrics_consistency.py`，被 `scripts/verify.sh` 的 `[monitoring]` 段第 4 步调用；
也可单独跑：

```bash
python3 scripts/check_metrics_consistency.py --root .            # 检查
python3 scripts/check_metrics_consistency.py --root . --selftest # 自测：故意改坏必须报错
```

输出形如：

```
[metrics] 发布指标 3 条：看板/规则引用 3 条、查询语句 81 条
[metrics] OK
```

## 3. 实现要点

- **只管发布指标这一条线**（`athena.release.*`）。不是偷懒：其它 `athena.*` 字符串里混着
  `@ConfigurationProperties(prefix = "athena.point.deduct")` 这类**属性前缀**，全局扫会把 31 条配置项
  当成「没人引用的指标」报出来，红一片却全是假红。范围写死在一个常量里，将来要扩就先解决前缀识别。
- **指标来源只认注册点**：正则抓 `Gauge/Counter/Timer/DistributionSummary/…Builder.builder("…")`，
  跳过 `src/test`——测试里的假指标名不算。
- **引用来源两处**：看板每个 panel 的 `targets[].expr`，以及规则文件里每条 `- alert:` 下的 `expr`。
  规则按告警分块解析，报错时能说出是哪个文件哪个告警。
- **后缀对齐**：Prometheus 里 Counter 会多 `_total`、Timer 会多 `_seconds`/`_count`，比对前先剥掉，
  否则「代码写 `athena.x.y`、面板写 `athena_x_y_total`」会被误判成不匹配。
- **自测随每次回归跑**：`--selftest` 用临时目录造一份最小样本，先验正常样本零错误，
  再分别把面板写成不存在的名字、漏掉一条已注册指标，两次都必须报错。没有这一步，
  这条检查可能是「永远 OK 的摆设」（改正则改坏了也不会有人发现）。
- 检查本身零依赖：只用标准库，临时目录用 `tempfile`，不写仓库、不联网。

## 4. 不做

- 不做全量指标的闭环：属性前缀与指标名的字符串长得一样，分不清就会天天误报。要做先把配置前缀挪到常量。
- 不查指标的 `description`/`tags` 是否一致：那是文档问题，不是「会不会静默失效」的问题。
- 不在检查里启动 Prometheus 验证查询能否执行：`[prometheus]` 段已经用 promtool 验规则语法与用例，
  这里只对齐名字。
- 不检查面板阈值/单位：这是审美与习惯，钉住了只会让改图变成改代码。

## 5. 验收

- 正常仓库：`[metrics] 发布指标 3 条：看板/规则引用 3 条、查询语句 81 条` + `[metrics] OK`。
- 有效性实测（把 `athena-runtime.json` 里一处 `athena_release_rollback_timestamp` 改成 `…timestamps`）：
  脚本同时报两条——`指标 athena_release_rollback_timestamps 在代码里没有注册（改名了？面板会静默空白）`
  与 `指标 athena_release_rollback_timestamp …… 没有被任何看板面板或告警规则引用，采了没人看`，退出 1；
  还原后回到 OK。
- `--selftest`：拼错名、漏引用两种破坏都必须被拦下，输出 `[metrics] 自测 OK`。
- 接入后 `[monitoring]` 段的输出多两行（检查 + 自测），原有「面板 N 个、代码里的指标 M 个」不变。
