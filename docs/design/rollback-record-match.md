# 回滚单核对「滚回记录」

## 1. 要解决的问题

`--rolled-back-to` 是回滚时手填的「退到了哪一版」，它会被带进
`POST /release/rollback` 的 `rolledBackTo`，`/release/rollback-targets` 的核对率
（`known / checked`）就靠它算。填错了有两个后果：这个服务的核对率被算歪；
以后按版本查回滚（`/release/history` 里那条记录的 `rolledBackTo`）会指向没发过的版本。

上一件已经让单子知道**权威值**了：[undo 落点](rollback-undo-target.md) 写的是集群里上一个
ReplicaSet 的镜像与 revision。有了它就能在单子上把「人填的」和「实际退到的」对一对。

## 2. 做什么

回滚单在「undo 落点」下面多一行：

```
- 滚回记录：40（与落点 revision 40 一致）
- 滚回记录：order:1.3.1（与落点 order:1.3.1 一致）
- 滚回记录：39 与落点 revision 40 不一致（上报已经发出，改不了；下次按落点填）
- 滚回记录：没填 --rolled-back-to（这条回滚在 /release/rollback-targets 里算未核对）
```

判断顺序：

1. 没填 → 写「算未核对」。这行不是骂人，是说明这条记录会让核对率的分母变大、分子不变；
2. 填的**全是数字** → 当 revision 比 `PREV_REVISION`；
3. 否则当镜像 tag 比：取最后一段（`order:1.3.1`）与落点镜像的 tag 比，允许写全名。

## 3. 只提示，不改上报

`upload_rollback` 在撤静默那一步之前就发出去了，写单子在之后；改上报就得重发一条，
那会在台账里多出一条回滚记录，比目标版本填错更糟。所以这行只说事实和原因，
并给一句「下次按落点填」。结论与退出码都不变——回滚本身是成功的。

## 4. 不写的情形

发布流程（`ROLLBACK=0`）不写；落点读不到（`PREV_IMAGE` 空：没权限、没有历史、dry-run）也不写，
没权威值就无从核对。

## 5. 验证

`scripts/release.sh --self-check` 新增第 25 种剧本、7 条断言（203 → 210）：

- `--rolled-back-to 40` → `- 滚回记录：40（与落点 revision 40 一致）`；
- `--rolled-back-to order:1.3.1` → `（与落点 order:1.3.1 一致）`；
- `--rolled-back-to 39` → `39 与落点 revision 40 不一致（上报已经发出，改不了；下次按落点填）`，
  退出码仍是 0；
- 不填 → `没填 --rolled-back-to（…算未核对）`；
- 发布单里不出现「滚回记录」。

有效性实测两轮：revision 比对 `=` 改成 `!=` → 2 条红；去掉镜像 tag 分支（全按 revision 比）
→ 1 条红。还原后 210 条全绿。