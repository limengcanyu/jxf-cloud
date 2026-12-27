# CI 上跑的是 node24，我们的 action 还写着 node20

`.github/workflows/maven.yml` 的 `uses:` 只有两处：`actions/checkout@v4`、`actions/setup-java@v4`。这两个 `@v4` 从引入 workflow 那天起就没动过。

## 1. 两处引用，各停在三代之前

| action | 我们写的 | 上游最新（2026-12-27 查） | 中间隔了 |
| --- | --- | --- | --- |
| `actions/checkout` | `v4` | `v7.0.1`（2026-07-20） | v5、v6、v7 三个主版本 |
| `actions/setup-java` | `v4` | `v6.3.0`（2026-11-14） | v5、v6 两个主版本 |

各主版本改了什么（取自 release notes）：

- **checkout v5**（2025-08-11）：运行时换成 node 24，要求 runner ≥ 2.327.1；
- **checkout v6**（2025-11-20）：凭据落到单独文件，不再覆盖进 `.git/config`；
- **checkout v7**（2026-06-18）：`pull_request_target` / `workflow_run` 下不再允许签出 fork 的 PR；整体迁到 ESM；
- **setup-java v5**（2025-08-21）：运行时换成 node 24，同样要求 runner ≥ 2.327.1；
- **setup-java v6**（2026-08-24）：迁到 ESM（官方明确说不是用户可见的破坏性变更）、`jdkFile` 改名 `jdk-file`（保留弃用别名）、Maven cache key 纳入 `.mvn/extensions.xml`。

## 2. 真正的问题不是「旧」，是「声明的运行时已经不存在了」

GitHub 2025-09-19 公告 Node 20 在 Actions runner 上弃用，时间线改过三次，最终落在：**2026-06-16 起 runner 默认用 node 24；2026-09-23 从 runner 上移除 node 20**，此前后悔用的 `ACTIONS_ALLOW_USE_UNSECURE_NODE_VERSION` 也一并失效（<https://github.blog/changelog/2025-09-19-deprecation-of-node-20-on-github-actions-runners/>）。

所以 `actions/checkout@v4` 现在的处境是：**它自己声明的 `runs.using` 是 `node20`，实际被 runner 强行用 `node24` 执行，并在 job 上挂一条 warning 指名它**（<https://codecentral.io/github-actions-node-20-removal/>）。2026-10-01 的实测里，`actions/checkout@v4`、`actions/cache@v4`、`actions/setup-node@v4`、`actions/upload-artifact@v5` 都还声明着 node20（<https://devops-daily.com/posts/github-actions-node20-removed>）。

也就是说，同一件事有两个说法、而且已经不一致了：yml 说「这个 action 跑 node20」，runner 说「我从 9 月起只跑 node24」。CI 依然是绿的——因为 GitHub 替你兜了这一层——但这个兜底没有退路：真出兼容问题时，既不能回 node20，也看不出该怪哪一层。这正是本项目一路在收敛的那种缝。

## 3. 处置：升到 v7 / v6，并把「审过的版本」落成一份清单

`uses:` 里的版本号只写在 workflow 一处，仓库里没有任何东西看着它：写回 v4 不会红，随手写个 `@main` 也不会红，而 CI 是唯一替人验证「能跑」的地方。所以除了升级，还多了一份事实 `scripts/ci-actions.txt`：

```
# 格式：<action> <主版本> <核对日期> [备注]
actions/checkout    v7  2026-12-27  node24 运行时（v5 起，需 runner >= 2.327.1）；...
actions/setup-java  v6  2026-12-27  与 checkout v7 同期；...
```

`scripts/check_ci_actions.py` 扫 `.github/workflows/*.yml|*.yaml` 里的每一处 `uses:`，五条判据：

| # | 判据 | 为什么 |
| --- | --- | --- |
| 1 | 出现的 action 必须登记在 `scripts/ci-actions.txt` | 没审过 release notes 的 action 不许进流水线 |
| 2 | yml 的主版本必须等于清单的主版本 | 清单 v7、yml 写 v4 就是漂移；升级要两处一起改 |
| 3 | ref 必须是 `vN` 或 `vN.M.P`；分支名、`latest`、`HEAD`、无 ref、`${{ }}` 一律不许 | 它们今天指向什么、明天指向什么是上游说了算，CI 的结果会跟着上游漂 |
| 4 | 清单里每条都必须真被用到 | 删掉一段 CI 后留下的条目是另一半腐坏：清单说我们在用 v7，yml 里根本没有它 |
| 5 | 清单每条的核对日期可解析、且 ≤ 365 天 | 不联网的静态门禁看不到上游发了新版，只能要求「一年内有人去上游看过一眼」 |

`./xxx`（仓库内本地 action）跳过——它跟着本仓库的提交走；`docker://` 报错——不在这个模型里，真要扩展时先改清单格式。

接进两处：`verify.sh` 的 `check_scripts`（本地 `./scripts/verify.sh --k8s-only` 就能看见），和 `maven.yml` 里的 `Check CI actions` 一步——放在 `Set up JDK 25` 之后、`Check reactor coverage` 之前，几毫秒的检查不该排在十分钟的构建后面。

## 4. 实测

- `[ci-actions] 2 处 uses：actions/checkout@v7、actions/setup-java@v6` + `OK`；
- `--selftest` 十三种情形：一致 / yml 落后 / 版本差大版本 / 没登记 / ref 是 main / 没有 ref / 完整版本号（`@v7.0.1` 允许）/ 本地 action / docker 引用 / 清单残留 / 清单日期过期 / 清单缺失 / 没有 workflow。

反向验证五条，各改一处跑完还原：

| # | 改什么 | 结果 |
| --- | --- | --- |
| 1 | 删掉 `scripts/ci-actions.txt` | `rc=1`：清单不存在 + 两处 uses 都没登记 |
| 2 | 清单写 v7/v6，yml 还是 v4 | `rc=1`：`actions/checkout@v4 与清单里审过的 v7 不一致`（两条） |
| 3 | yml 写 `actions/checkout@main` | `rc=1`：`ref main 不是 vN / vN.M.P——分支名与 latest 不可复现` |
| 4 | 整段删掉 `Set up JDK 25`（模拟删了 CI 的一段） | `rc=1`：`登记了 actions/setup-java 但没有任何 workflow 用它` |
| 5 | 清单核对日期改成 2024-01-01 | `rc=1`：`actions/checkout 上次核对是 2024-01-01（1091 天前）` |

第 2 条最初会连带报「清单里有残留」——一次漂移报出四个 FAILED，真正的原因埋在后半段。改成「名字在 yml 里出现过就算被用到」，版本是另一条判据，一次只报一个原因。

## 5. 明确不做

- **不 pin SHA**：SHA pin 能防 tag 被移动，代价是 diff 读不出升了什么、且没人会手动去更新它。这里的权衡是「主版本浮动 tag + 清单记核对日期 + 365 天强制复核」——把「该看一眼了」变成会红的判据，而不是靠自觉。
- **不联网查上游最新版**：CI 里不能依赖 GitHub API 的可用性与限流；「有没有新主版本」由 365 天那条判据逼人去看。
- **不跟 composite action 的内部引用**：别人的 composite action 里用哪个版本的子 action，是它自己的清单，SHA pin 在别人的仓库里；本仓库只管自己写的 `uses:`。
- **不校验 action 的 `with:` 参数是否还有效**（比如 setup-java 的 `jdkFile` 改名）：那要拉上游 `action.yml`，属于运行时才知道的事，判据只落在「用哪个版本」这一层。
