# 告警里的手册链接：分支名写在 62 个 URL 里，仓库里没有一处权威

## 一句话

每条告警的 `annotations.runbook_url` 是一枚**完整 URL**，写死了仓库、分支、锚点三件事。这三件事都只在仓库外面成立，仓库自己从不核对；改开发分支或改仓库名时，45 条告警里的链接一起失效，而所有门禁与 promtool 都是绿的。

## 后果是实的

链接长这样（45 处）：

```
https://github.com/limengcanyu/jxf-cloud/blob/2025.1.x/docs/runbook.md#alert-athenagatewayroutetimeouts
```

同一枚 URL 还要在 promtool 用例里**再抄一遍**（15 处）——用例的 `exp_annotations` 要精确匹配规则里的 annotations，少一个字都红。

实测（2026-01-02）：把 `blob/2025.1.x/` 62 处与 README badge 一起改成 `2025.2.x`（`git ls-remote --heads origin` 里只有 `main`、`2025.1.x`、`2025.0.x-aka-Northfields`，没有这条），然后跑：

| 检查 | 结果 |
| --- | --- |
| `promtool test rules`（10 个用例文件） | 全部 `SUCCESS` |
| `[metrics]` / `[alert-for]` / `[rule-test-times]` | `OK` |
| `[monitoring-images]` / `[monitoring-mount]` / `[monitoring-wiring]` | `报出 0 条` |
| `[doc-links]`（716 条相对链接、1079 处路径引用） | `OK`（外链不在它的判据里） |

也就是说：**在这条不存在的分支上，一切全绿，而值班点开告警正文里的链接是 404。**

反过来，「只改规则、不改用例」promtool 会红，但它守的是**两处一致**，不守分支是否存在：

```
exp: runbook_url=".../blob/2025.2.x/...#alert-athenagatewayroutetimeouts"
got: runbook_url=".../blob/2025.1.x/...#alert-athenagatewayroutetimeouts"
```

四种漂移，后果各不同：

1. **换开发分支**：新分支不在 `maven.yml` 的 `on.push.branches` 里 → CI 不跑，推送后没人验证；手册链接仍指旧分支（旧分支可能被删）。
2. **改仓库名 / 迁移组织**：62 个链接指旧仓库，而 `README` 的 badge 也指旧仓库 —— badge 显示 no status，不会报错。
3. **复制隔壁那条告警的 `runbook_url` 忘改**：值班点进去看到的是**另一条告警的处置步骤**，比 404 更糟；promtool 抓不到（那条规则可能根本没有用例，45 条里只有 12 条有）。
4. **告警改名后手册留旧节**：锚点还在，链接能打开，但没人指向它；下次有人照着它处置。

## 判据

`scripts/check_runbook_links.py` 七条：

1. **硬**：每条规则的 `runbook_url` 锚点必须等于 `alert-` + 小写 alertname。
2. **硬**：该锚点必须在 `docs/runbook.md` 里有 `<a id>`；反向——手册里每个 `alert-*` 锚点都必须有规则指向它。
3. **硬**：全仓（`deploy/**`、`docs/**`、`README.md`）的 `github.com/<owner>/<repo>/blob/<branch>/` 必须是同一组 owner/repo/branch；有 `origin` 远端时 owner/repo 还必须等于远端（沙箱里没有 `.git` 时只核对一致性）。
4. **硬**：那条 branch 必须出现在 `maven.yml` 的两个触发分支列表里。
5. **硬**：`on.push.branches` 与 `on.pull_request.branches` 必须是同一个列表。
6. **硬**：README badge 的 `?branch=` 必须等于 blob URL 用的那条。
7. **硬**：promtool 用例里的 `runbook_url` 必须与该 alertname 的规则逐字一致，锚点也对应。

工程细节：GitHub Actions 的 key 是 `on`，PyYAML 按 YAML 1.1 会把它解析成布尔 `True` —— 读触发分支时要 `document.get("on") or document.get(True)`，否则永远读到空列表，判据 4/5 变成静默放行。promtool 用例的告警名在 `alert_rule_test` 这一层（`exp_labels` 里只有额外标签），`exp_annotations` 才是 annotations 的那份。

真实仓库读数：`告警 45 条、手册锚点 45 个、blob 链接 63 处（1 组 owner/repo/分支，比 62 多的一处是本文自己那枚 URL）、用例副本 15 处、触发分支 push ['main', '2025.1.x'] / pull_request ['main', '2025.1.x']、badge 2025.1.x，报出 0 条`。

## 修

- 新增 `scripts/check_runbook_links.py`（七条判据 + 9 种自测）。
- 接进 `scripts/verify.sh`（`check_container_labels` 之后）与 `.github/workflows/maven.yml`，`[gate-wiring]` 49 → 50。
- 文档：`README.md` 门禁段、`TESTING.md` 基线读数与逐件说明、`docs/design/README.md` 索引。

## 反向验证

| 动作 | 期望 | 实测 |
| --- | --- | --- |
| 一条规则的锚点改成隔壁告警的 | 1 条「锚点不是 alert-<小写 alertname>」+ 1 条「用例与规则不一致」 | 2 条 |
| README badge 换成 `main` | 1 条「徽章绿的那条与手册链的那条不是同一条」 | 1 条 |
| `pull_request.branches` 只留 `main` | 1 条「push 与 pull_request 不是同一个列表」 | 1 条 |
| 手册删掉一个 `<a id>` | 1 条「锚点在 docs/runbook.md 里没有」 | 1 条 |
| 两处 blob 分支改成不同值 | 1 条「必须指向同一条分支」 | 1 条 |
| 恢复后 | 0 条 | 0 条 |

自测 9 种（fixture 目录，无 `.git`）：四处一致 / 锚点与告警名不符 / 规则锚点在手册里没有 / 手册留孤儿锚点 / 两处 blob 分支不同 / 链接分支不在 CI 触发列表 / push 与 pull_request 列表不同 / badge 分支不同 / 用例抄错 URL，全过。

## 明确不做

- **不把 URL 抽成变量或模板**：Prometheus 不在 annotations 里展开任何变量，URL 只能写全。既然消不掉重复，就只能核对。
- **不联网验证链接可达**：门禁要能在断网的 CI 与本地跑；`git ls-remote` 只在有人手工核查时用，不进门禁（CI 里读远端要凭据）。
- **不把 `main` 从触发列表里去掉**：`main` 是远端默认分支，从它开的 PR 也要跑 CI；判据只要求「链接用的分支必须在列表里」，不要求列表只有一条。
- **不检查 `docs/runbook.md` 里其他外链**（比如 `docs/design/*.md` 之间的 github 链接）：本件只守告警链路这一条 —— 它是唯一会在凌晨被值班点开的链接。
- **不要求 45 条告警都有 promtool 用例**：那是另一件事（33 条没有用例），本件只核对「已经有用例的那 15 处副本与规则一致」。

## 本件结论

第 106 件把「服务名」搬进了 `scripts/service-names.txt`（唯一一份），第 107 件让容器带上本仓 label（归属可查）。这一件面对的是消不掉的重复：`runbook_url` 必须写全，所以它一定会在 62 个地方各存一份。能做的只有一件事 —— 把「同一份事实」的判据写死，让任何一处漂移在推送前就红，而不是等凌晨三点有人点开 404。
