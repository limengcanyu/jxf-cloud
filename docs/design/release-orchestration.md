# 发布编排：静默 → 滚动重启 → 冒烟 → 解除，一条命令走完

## 1. 为什么做

现在发布是四步手工会话：`silence.sh start` → `kubectl rollout restart` → 等 `rollout status` →
`smoke.sh` → `silence.sh stop`。四步里最容易漏的是最后一步（漏了就是最多 4 小时静默），
最容易慌的是冒烟失败（静默该留还是该撤，手册写了但当时没人翻）。

`scripts/release.sh` 把这四步固定成一条命令，并写死失败时的口径：
**冒烟或滚动重启失败，静默不撤**，打印回滚命令与「回滚完再 `stop`」。

## 2. 步骤与失败处理

| # | 步骤 | 失败时 |
| --- | --- | --- |
| 0 | 读 `deployment` 的 generation / 副本数，确认没有别的发布在滚（[并发发布互斥](release-concurrency-guard.md)） | 退出 1，**连静默都不建**：先 `rollout status` 看是谁在滚，确要覆盖加 `--force`；读不到状态只 `[warn]` 不阻断 |
| 1 | `silence.sh start <application> --for <时长>` | 直接退出 1，**不动集群**：静默建不上说明 Alertmanager 地址不对，先修地址再发（或用 `--skip-silence` 明确表示这次不要静默） |
| 2 | `kubectl -n <ns> rollout restart deployment/<deploy>` | 撤静默（还没动负载，不需要留）、退出 1 |
| 3 | `kubectl -n <ns> rollout status deployment/<deploy> --timeout=<t>` | 同上：撤静默、退出 1，打印 `rollout undo` |
| 4 | `smoke.sh`（地址透传） | **保留静默**、退出 1：先回滚，回滚完再 `silence.sh stop` |
| 5 | 全部通过 → `silence.sh stop <application>` | `stop` 失败只告警不改变结论（退出码仍 1，因为静默没撤掉需要人处理） |

依赖注入：`KUBECTL` / `SILENCE_CMD` / `SMOKE_CMD` 三个环境变量可替换实现，默认指向 `kubectl`
与仓库里的两个脚本。这不是为了「方便测试」而加的口子——`--self-check` 正是靠它把三步编排
在本地完整跑一遍，不需要集群和 Alertmanager。

## 3. 自检（`--self-check`）

三个假实现（kubectl 记录参数、silence 记录 start/stop/status、smoke 按环境变量决定成败），
现在共二十一种剧本（全绿 / 冒烟失败 / `--dry-run` / 回滚 / 自查失败 / 回滚失败 / 手工静默残留 /
在滚拒绝 / `--force` 放行 / 读不到版本 / 换镜像 / 同镜像重启 / 回执没带主键 /
快速回滚提醒 / 活得够久不提醒 / 体检读不到 / 存活 5 分钟 / 存活 3 天 / 镜像对不上 / 单子写不进去 /
谁发的），
逐条断言见 `TESTING.md` 的 `[release]` 段。

滚动前读一次镜像与 revision、滚动后再读一次：既存进发布单（读不到只 `[warn]`、不阻断，
见 [发布版本留痕](release-image-trace.md)），也用来写清「这次到底换没换版本」
（`rollout restart` 不改镜像，全绿不等于上了新版本，见 [版本对比](release-version-diff.md)）。

最早那三种是骨架：

1. **全绿**：退出 0，且调用顺序是 start → restart → status → smoke → stop；
2. **冒烟失败**：退出 1，**stop 没被调用**，输出里有「先回滚」和 `rollout undo`；
3. **`--dry-run`**：退出 0，一个外部命令都没执行，但把将要执行的命令打出来了。

第三种尤其重要：`release.sh` 会真的重启生产负载，`--dry-run` 是唯一能先看一遍要干什么的方式
（并发检查在 dry-run 下也只打印 `kubectl get`，不连集群）。

## 4. 约定

- 只做编排，不重复实现静默与冒烟的逻辑（那两个脚本单独可跑、单独有校验）；
- `--application` 必填，退出 2 以下都是用法错误：application 空、`--for` 非法、未知参数；
- 默认 `--namespace athena`、`--for 30m`、`--timeout 300s`；`--deploy` 不填时按
  `application` 推导：`order-service` → `athena-order`（去掉 `-service` 再加 `athena-` 前缀）；
- 输出只保留「第几步 / 做了什么 / 结果」，不刷 kubectl 与冒烟的全量输出到主流程（冒烟输出原样保留，它是结论）。

## 5. 验收

- `./scripts/release.sh --self-check`：16 条断言全绿、退出 0；
- `--help` 退出 0；缺 `--application` 退出 2；
- `--dry-run` 在真实仓库里只打印命令、不碰集群；
- 冒烟调用固定带 `--report logs/release-<application>-<时间>.json`，成功与失败都打印路径（见 [冒烟报告](smoke-report.md)）；
- `./scripts/verify.sh --no-k8s` 的 `[release]` 段覆盖语法、用法与自检。
