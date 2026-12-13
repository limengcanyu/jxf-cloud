# 告警与手册的链接（runbook_url）

## 1. 要解决的问题

告警本身只说明「哪儿不对」。值夜班的人真正需要的是「现在该干什么」，而那部分内容写在
[值班手册](../runbook.md) 里。两者脱节时有三种典型翻车：

- 通知里只有告警名，凌晨三点先花五分钟找文档、再花两分钟在 30 条告警里搜自己那条；
- 手册改了标题，链接还是老的，点进去 404，人就开始凭记忆处置；
- 新增告警忘了写处置小节，通知照发，但「第一眼该看哪个端点」没人写下来。

这一件把三者钉成一条链：**规则里的 `runbook_url` → 手册里的小节锚点 → 通知正文里的可点链接**，
再用静态校验 + 真容器演练把每一环都按住。

## 2. 锚点方案

手册里每条告警小节在标题末尾挂一个显式锚点：

```markdown
### AthenaOutboxDeadLetters（本地消息表出现死信） <a id="alert-athenaoutboxdeadletters"></a>
```

为什么不用 Markdown 自动生成的标题锚点：GitHub 那种自动锚点是标题全文小写（含中文和全角括号），
URL 里会出现 `#athenaoutboxdeadletters（本地消息表出现死信）`，编码后长得没法贴进聊天窗口；
标题一改锚点就变，链接全废。显式 `<a id>` 有几个好处：

- 锚点只跟告警名有关，改中文描述不影响链接；
- 与 `alertname` 一一对应，机器可校验（小写即可，规则里也是同一套转换）；
- GitHub、飞书文档、VS Code 预览都认 HTML 锚点。

## 3. 规则里的写法

30 条规则统一在 `annotations` 末尾加一行：

```yaml
        annotations:
          summary: "本地消息表出现死信"
          description: "…"
          runbook_url: "https://github.com/limengcanyu/jxf-cloud/blob/2025.1.x/docs/runbook.md#alert-athenaoutboxdeadletters"
```

地址前缀是**硬编码**的（Prometheus 规则文件不支持变量插值，没有 `external_labels` 之类能拼进去的地方）。
代价是仓库换地址/换分支要改 31 处；收益是校验能逐字比对——`[alertmanager]` 要求
`runbook_url == 前缀 + "#alert-" + alertname.lower()`，前缀写错、锚点拼错都会当场失败。
真换了仓库，报错会一次性把 30 条列出来，照着改一遍即可，不会漏。

## 4. Alertmanager 侧

新增 `deploy/monitoring/alertmanager/`：

| 文件 | 作用 |
| --- | --- |
| `alertmanager.yml` | 路由（按 `alertname + application` 分组）、critical 单独路由、压制规则、模板挂载 |
| `templates/athena.tmpl` | `athena.subject`（标题）与 `athena.body`（正文），正文含「处置手册：<runbook_url>」 |

关键取舍：

- **`webhook_configs` 不渲染模板**。它只把原始告警 JSON 推给对端，`runbook_url` 只是 JSON 里的一个字段，
  对端不解析就不显示。想让链接直接出现在聊天窗口，得用会渲染 `title`/`text` 的通道
  （`msteams_configs`、`slack_configs`、`email_configs`），把两个模板挂上。
  这条在 `alertmanager.yml` 里写成注释，因为接通道是客户环境的事，仓库不带真实通道。
- **分组维度用 `alertname + application`**：一个服务挂掉会连带触发十来条规则，按这两维合并后是一条消息，
  不会刷屏；`group_wait` 30s 让同一批告警合并，`repeat_interval` 4h 既不一小时吵一次、也不至于被忘掉。
- **critical 单独路由**：已经影响用户的那几条 10s 后发、每小时重提，跟 warning 的节奏分开。
- **一条压制规则**：`AthenaHttpServerErrorRateHigh` 在响时，压掉同 `application` 的下游失败告警——
  后者是前者的常见成因，值班的人看一条就够，不需要在同一分钟里读两遍同一个根因。

## 5. 校验（`scripts/verify.sh`）

`[runbook]` 增加一条（原来的五条不动）：

- 每条告警小节都要带 `<a id="alert-<小写告警名>">`，缺了报「通知里的链接跳不过来」。

新增 `[alertmanager]`（在 `[prometheus]` 之后跑），静态三条 + 实跑两步：

| 检查 | 抓的是哪种错 |
| --- | --- |
| `route.receiver`/子路由指向的 receiver 存在 | 告警被静默丢弃（只在 Alertmanager 启动日志里报） |
| 模板存在且有一行恰好是「处置手册：{{ .Annotations.runbook_url }}」 | 模板被改坏，通知里没有链接 |
| 每条规则 `runbook_url` 与 `前缀#alert-<小写名>` 逐字相等，且锚点在手册里存在 | 漏写、拼错、改名后没同步 |
| `amtool check-config`（docker 实跑） | 配置语法/语义错误 |
| `amtool template render` 渲染 `athena.body` | 模板语法错（如 `.Alerts.Firing` 写错），这类错平时只在发通知时才暴露 |

模板检查为什么要求「恰好一行」而不是「文件里出现 `.Annotations.runbook_url`」：把渲染值改成
`.Annotations.summary` 时，`{{ if .Annotations.runbook_url }}` 这个条件还在，只查字符串会漏——
这条是实测踩出来的（见 §7）。

## 6. 演练（`scripts/drill.sh alert-notify`）

静态校验保证「字面上对」，但通知到底发不发得出来、正文里到底有没有链接，只有真跑才算数。
第五段演练：

1. 复制仓库的 `alertmanager.yml`，**只改「消息发到哪」**：`route.receiver` 指到演练 receiver，
   `group_wait` 压到 5s；分组/压制/模板全部用仓库原文。
2. 起一个 python HTTP 服务当接收端（`127.0.0.1:19093`），Alertmanager 容器（`19094`）用
   `msteams_configs` 指过去，`title`/`text` 挂 `athena.subject`/`athena.body`。
3. 从 `rules/athena-outbox.yml` 里**原样取出** `AthenaOutboxDeadLetters` 的 `runbook_url`，
   用 `/api/v2/alerts` 注入一条告警。
4. 断言（7 条）：投递 HTTP 200、正文含告警名、正文含「处置手册：<规则里那条 URL>」（逐字相等）、
   URL 锚点是 `alert-athenaoutboxdeadletters`、含级别、含服务、标题是 `[FIRING 1] …`。

第 3 步是关键：URL 不是脚本里写死的常量，而是从规则文件里读出来的，所以「规则 → 模板 → 正文」
这一整条链真的串起来了。演练只动「往哪发」，因此它验证的正是仓库里这套配置本身。

## 7. 踩到的坑

- **webhook 不渲染模板**：第一版演练用 `webhook_configs`，收到的是原始 JSON，`处置手册：…` 一个字都没有，
  三条断言直接红。换成 `msteams_configs` 并在配置里挂 `title`/`text` 才对——这也顺手把「接通道要选哪种」
  写进了 `alertmanager.yml` 的注释，避免下一个人再踩。
- **空 receiver 合法**：`receivers: - name: athena-default` 不带任何集成时 `amtool check-config` 通过，
  启动日志会打「skipping creation of receiver not referenced by any route」，属正常。
- **`amtool check-config` 用位置参数**：`check-config /path/alertmanager.yml`，
  写 `--config.file=` 会报 unknown long flag。
- **演练端口残留**：上一轮异常退出会留着 python 接收端占 19093，新一轮直接 `Address already in use`，
  然后白等 120s。现在开跑前先 `lsof -ti tcp:19093 | xargs kill -9`。
- **`promtool test rules` 会被新注解打断**：四个 `.test.yml` 里 `exp_annotations` 是精确比对，
  加 `runbook_url` 后全红；补上这行断言后反而更强——现在连「Prometheus 触发时注解里确实带链接」都钉住了。

## 8. 明确不做的

- 不做「链接短链服务」：多一个要运维的组件，换来的只是少 60 个字符。
- 不在 Prometheus 侧做告警→文档的跳转（Grafana 的 alert list 可以配），规则文件是唯一事实来源，跳转交给通知。
- 不引入 `kafka_exporter` 之类的额外采集器来完成这件事——与本文无关，见 [消费积压](consumer-lag.md) 的取舍。