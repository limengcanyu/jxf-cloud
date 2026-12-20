# 回滚单写「undo 落点」

## 1. 要解决的问题

回滚单已经有四行讲「退到哪」：

- `退回去的版本`：回滚**后**实读 deployment 的镜像，说明此刻跑的是谁；
- `还能再退`、`候选版本`：来自 `/release/versions` 台账，说明 30 天窗口里还有哪些更早的版本；
- `处置建议`：读上面几行翻出一句下一步。

但 `kubectl rollout undo` 退到的是**集群里上一个 ReplicaSet**，它跟台账不是一份数据：
台账记的是「发布记录」，ReplicaSet 受 `revisionHistoryLimit`（k8s 默认 10）限制，
中间还可能有手工 `kubectl set image`、别人在别的流水线发的一版。两边对不上时，
人照着「候选版本」判断 undo 会做什么，就会判错。

## 2. 做什么

回滚流程里，`read_deploy_version_before` 之后、`rollout undo` 之前，读一次 ReplicaSet 列表，
按 owner（deployment 名）与 revision 过滤出**比当前 revision 小的最大那一个**，记下它的镜像。
回滚单在「候选版本」下面多一行：

```
- undo 落点：order:1.3.1（revision 40，与最近候选是同一版、回滚后实读一致）
```

括号里三选一，按「越可能是问题越先说」的顺序取一个：

| 情形 | 写法 |
| --- | --- |
| 回滚后实读 ≠ 落点 | `revision 40；回滚后实读是 order:1.4.0，与落点不符` |
| 台账最近候选 ≠ 落点 | `revision 40；台账最近候选是 order:1.3.1，两边不一致，undo 退的是集群里这一版` |
| 三者一致 | `revision 40，与最近候选是同一版、回滚后实读一致` |
| 台账没有更早的版本 | `revision 40，台账里没有更早的版本可对照` |

第一条最要紧：走了 undo、单子却显示线上还是新版，说明这次回滚没生效
（或被同时进行的发布盖掉），不能当成「已经退回去了」。

## 3. 不写的情形

`FAKE_RS_NONE` 这类「读不到」的情形一律不写这行：RBAC 不够、deployment 没有历史、dry-run。
读不到 ≠ 没有上一版，写「无」会让人以为 undo 一定会失败。读不到只影响这一行，不改回滚结论与退出码。

## 4. 实现要点

- 一条命令拿全 namespace 的 rs，jsonpath 吐 `owner|revision|镜像` 三列，再用 awk 过滤：
  一次调用、不用按名字猜（rs 名带随机后缀，字典序与 revision 无关）；
- 过滤条件是 `revision < 当前 revision` 取最大，不是「取第一个」——namespace 里还有别的
  deployment 的 rs，同 deployment 的当前版也在列表里；
- 当前 revision 取 `DEPLOY_REVISION_BEFORE`（undo 前的值）；它没读到就退到 `DEPLOY_REVISION`，
  两个都没有就直接返回（没有坐标不猜）；
- 「回滚后实读」用 `DEPLOY_IMAGE`，它可能是 `未知` 或空（读不到版本），这两种不参与比较。

## 5. 验证

`scripts/release.sh --self-check` 新增第 24 种剧本、7 条断言（196 → 203）：

- A 三线一致 → 屏幕 `集群里上一版：registry/athena/order:1.3.1（revision 40）`，单子
  `- undo 落点：order:1.3.1（revision 40，与最近候选是同一版、回滚后实读一致）`，退出 0；
- B `FAKE_PREV_IMAGE=…:1.2.9` 且回滚后实读也是 1.2.9 → 写「两边不一致，undo 退的是集群里这一版」；
- C 回滚后实读仍是 1.4.0 → 写「回滚后实读是 order:1.4.0，与落点不符」；
- D `FAKE_RS_NONE=1` → 单子里**不出现**「undo 落点」，退出仍 0。

有效性实测三轮：把 revision 过滤从 `<` 改成 `>` → 3 条红；把「实读不符」分支改成 `if false`
→ 1 条红；去掉 `[ -n "$PREV_IMAGE" ]` 守卫 → D 红。还原后 203 条全绿。