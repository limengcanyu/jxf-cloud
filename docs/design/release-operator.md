# 发布单记「谁发的」

## 问题

发布单和回滚单现在只记「发生了什么」：时间、结论、版本、版本变化、存活时长、静默、报告。**没有一个是人的名字。**

出事之后翻单子，第一个问题通常是「这版谁发的 / 谁滚的」。现在只能靠：翻终端历史、翻群聊、翻 CI 的构建记录，或者问一遍所有人。单子在 `/tmp/athena-release-*.md` 这种地方躺着的时候尤其明显——它是唯一的现场记录，却答不上最关键的一句。

## 做法

`release.sh` 加一个 `--operator <名字>`，并把最终落定的名字与**来源**一起写进单子：

```
- 操作人：zhang.san（--operator）
```

名字按这个顺序定，第一个拿到非空值就用它：

| 顺序 | 来源 | 单子上写 |
| --- | --- | --- |
| 1 | `--operator zhang.san` | `zhang.san（--operator）` |
| 2 | 环境变量 `ATHENA_RELEASE_OPERATOR` | `zhang.san（环境变量 ATHENA_RELEASE_OPERATOR）` |
| 3 | `git -C <仓库> config user.name`（全局与仓库级都认） | `zhang.san（git config user.name（没显式给，可能是这台机器的默认身份））` |
| 4 | `whoami` | `zhang（whoami（没显式给，只是登录名））` |
| 5 | 都读不到 | `未知（读不到用户名）` |

### 为什么要把「来源」也写进去

因为这个名字的**可信度不一样**，而看单子的人需要知道：

- `--operator` 是有人主动声明的，最可信；
- 环境变量是 CI 或 shell profile 里配的，一般也可靠，但可能是上一个人留下的；
- `git config user.name` 和 `whoami` 是**猜的**——一台共用的跳板机、一个共用的 CI runner，`whoami` 永远是 `root` 或 `runner`，`git config` 可能是装环境那个人。它不是「谁发的」，只是「这台机器上是谁」。

只写一个光秃秃的名字，等于让后来的人把猜测当事实。所以来源必须一起写，哪怕是 `（--operator）` 这么短的标注。

### 为什么不在后端加一列

更彻底的做法是给 `release_record` 加 `operator` 字段，让 `POST /release/report` / `/release/rollback` 带上，之后 `GET /release/history` 和看板都能按人筛。那是另一件事：

- 要动表（迁移脚本）、实体、DTO、两个上报接口、`ReleaseReportService`、IT 与 `TESTING.md`；
- 脚本这边的上报本来就已经有 `requestNo`、`imageTag` 这些东西，加字段不难，但**这一件只做脚本侧留痕**，不把两件事塞进一次改动。

先在单子上把人和来源记下来，够了；后端那一列等真需要按人统计时再做（那时还得定「人」的口径：工号、邮箱还是名字）。

> 后记：下一件 [记录里带人](release-operator-record.md) 已经把这一列补上了（`release_record.operator`，两个上报接口带 `operator=`）。口径按这里说的定：只存名字，不存来源。

### 回滚单同样适用

`--rollback` 时标题是「回滚单」，那行照写「操作人」。没有拆成「发版人 / 执行人」两个词：发布和回滚是同一条链路、同一批人，工单系统里也只会有一个「操作人」字段，多造一个词只会让人对不上号。

## 不做

- 不校验名字是否真实存在（没有人员目录可查，查了也会误伤外包和临时账号）。
- 不把操作人塞进 `POST /release/report` 的报文（见上，后端字段另做）。
- 不因为读不到用户名就让发布失败：这行是记录，不是准入门槛。

## 测试

`--self-check` 加一组剧本「单子上记清谁发的」，两条子场景：

1. 同一次调用里既给了 `--operator zhang.san`、环境变量又是 `ci.bot` → 单子必须写 `zhang.san（--operator）`，**且不能出现 `ci.bot`**（显式声明不能被环境变量盖掉，否则「我以为我签了名」）；
2. 不给 `--operator`、只给 `ATHENA_RELEASE_OPERATOR=ci.bot` → 单子写 `ci.bot（环境变量 ATHENA_RELEASE_OPERATOR）`。

`git config` / `whoami` 两级回退**不放进自检**：它们读的是真实机器的状态，跑在谁的机器上结果都不一样，断言写死了就会在别人机器上红。这一级只靠上面那张表约束，代码里是一条直线，没有分支逻辑可测。

有效性验证：把 `--operator` 那一支去掉（强制走环境变量），第 1 条子场景必须红。

另一条守护来自实际运行：变量名后面紧跟全角括号时，bash 3.2 会把 `（` 的字节吃进变量名，直接 `unbound variable`。
所以单子里那行必须写 `${OPERATOR_NAME}（`，不能写 `$OPERATOR_NAME（`——这一条在 `write_ticket` 与自检里都踩过一次。

`git config` / `whoami` 两级另做了手工实测（抽函数跑，不改仓库）：

| 场景 | 结果 |
| --- | --- |
| 本机、无环境变量 | `limengcanyu（git config user.name（…这台机器的默认身份））` |
| 目录不是 git 仓库 | 同上——`git config` 读的是 `~/.gitconfig`，跟当前目录无关，属于预期 |
| 强制 `GIT_CONFIG_GLOBAL=/dev/null GIT_CONFIG_SYSTEM=/dev/null` | `rock（whoami（…只是登录名））`，兜底生效 |
| 给 `--operator` 且同时有环境变量 | `my.name（--operator）`，环境变量不抢 |