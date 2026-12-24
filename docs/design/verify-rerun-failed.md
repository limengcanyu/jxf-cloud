# 跑挂了，别再手抄模块名

## 1. 目标

抖动挂了以后，`TESTING.md` 上写的是「被挂的类单独复跑」。可真到那一步，终端里只剩一段失败摘要，
要复跑得自己从 `[INFO] athena-order-service ... FAILURE [04:06 min]` 里抄下模块名，再拼成
`./scripts/verify.sh -m athena-order-service`。抄错一个字母，Maven 报的是「找不到模块」，白等一次构建。

这件让脚本自己从上一份日志里认出挂掉的模块，一条命令复跑。

## 2. 现场

2026-12-24 13:31 那轮（同机 5 个构建，见 `verify-duration-concurrency.md`）：592 秒挂在
`athena-order-service`，三条 `Communications link failure`。复跑时手工敲了三次 `-m` 才对——
第一次少个 `-service`、第二次把 `athena-component-idempotent` 拼成了 `athena-idempotent`。

## 3. 口径

```
./scripts/verify.sh --rerun-failed                 # 认最近一份 athena-verify-*.log
./scripts/verify.sh --rerun-failed /tmp/x.log      # 认指定日志
```

认法：日志里 `^\[INFO\] (athena[^ ]*) .* (FAILURE|SKIPPED) \[` 这一行，取第一个字段当 artifactId，
去重后拼成 `-pl :a,:b -am`，剩下的流程与 `-m` 完全一样（起跑头会打印 `目标 : -pl :athena-order-service -am clean install`）。

- **一个都没认出来**：打印「这份日志里没有失败模块」，退出 2（不跑空构建）。
- **日志不存在**：打印路径，退出 2。
- **模块多于 8 个**：照跑，但先提一句「这次挂了 N 个模块，可能是环境问题，先看 `--preflight-only`」——
  8 个以上同时挂，基本不是代码。

## 4. 为什么按模块、不按用例类

`-Dtest=类名` 在 `clean install` 下要对每个模块生效，没这个类的模块会报「没有匹配的测试」，
得再加 `-Dsurefire.failIfNoSpecifiedTests=false`；而且类是会改名会拆分的（第 32 件已写过这个理由）。
按模块复跑牺牲一点时间（order 一个模块 4 分钟，不是 3 条用例的 20 秒），换来「一定跑得起来」。

## 5. 边界

- **不自动重跑**：只有显式给 `--rerun-failed` 才跑。抖动识别那段（第 32 件）仍然只提示。
- **只认本脚本的日志格式**：`athena-*` 开头的模块 + `FAILURE`/`SKIPPED` 状态行；别人的 Maven 日志不保证。
- **不认 `--k8s-only` 与 `--selftest`**：它们不产生模块状态行，给了这个参数就按「没有失败模块」退 2。
- **不改判定**：复跑还是全绿才算过，失败还是 1。

## 6. 谁读谁写

| 位置 | 变化 |
| --- | --- |
| `scripts/verify.sh` | 加 `failed_modules`（纯函数，stdin 吃日志、输出去重后的模块名，一行一个）、`latest_verify_log`；`--rerun-failed [日志]` 解析成 `MODULES`；usage 加一行 |
| `scripts/verify.sh --selftest` | 加 `rerun_selftest`（4 条），总数 19 → 23 |

日志行样例（真实形态，注意版本号与耗时在后面）：

```
[INFO] athena-order-service ............................... FAILURE [04:06 min]
[INFO] athena-point-service ............................... SKIPPED
[INFO] athena-stock-service ............................... SUCCESS [ 5.9 s]
```

## 7. 看得见吗

起跑头本来就会打印 `目标` 一行，`-pl :a,:b -am` 会原样出现，跑之前就能看出认对了没。

## 8. 测试与验收

`rerun_selftest`（人造日志片段）：

1. 三个模块一 FAILURE 一 SKIPPED 一 SUCCESS → 只认前两个，顺序稳定；
2. 同一个模块出现两次（重试过的日志）→ 去重成一条；
3. 全 SUCCESS → 什么都不输出；
4. 日志里有别的仓库模块（`yichen-mall`）与 `BUILD FAILURE` 行 → 不被误认（只认 `athena` 前缀 + 状态行）。

反向变异：把 `athena[^ ]*` 改成 `athena.*`，第 4 条必须红（贪婪匹配会把整行吃进去）。

验收：`bash -n` 通过；`--selftest` 退出 0 且报 23 条；用 13:31 那轮的失败日志
（`/var/folders/…/athena-verify-20261224-133101.log`）跑 `--rerun-failed <日志>` 的模块解析，
必须得出 `athena-order-service` 一个；`--rerun-failed` 指向一份全绿日志时退出 2 并说明原因；
真正复跑一次 order 模块并全绿（4 分钟内）。

## 9. 不做的事

- 不自动复跑、不猜「哪几条用例挂了」（那是摘要的事）；
- 不解析 surefire 报告 XML、不按类名拼 `-Dtest`；
- 不合并多份日志的失败模块、不记忆「上次复跑结果」；
- 不改退出码语义、不动 `-m` 的写法。
