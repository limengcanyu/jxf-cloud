# 发布前后版本对比：这次到底换没换版本

发布单现在记「发布后跑的是哪个镜像」（[版本留痕](release-image-trace.md)），但没记「发布前是什么」。
而 `release.sh` 用的是 `rollout restart`——**它不改镜像**。于是出现一个很典型的假发布：

1. CI 忘了把 tag 推上去（或推的是同一个 tag），deployment 里的镜像还是旧的；
2. `release.sh` 照常重启、照常等就绪、照常跑冒烟，全绿；
3. 人看着「发布成功」，以为上了新版，实际只是把旧镜像的 Pod 又换了一遍。

回滚也一样：`rollout undo` 回到上一个 revision，但若这两次 revision 用的是同一个镜像，
「回滚成功」只是又把 Pod 换了一遍，问题版本根本没换下去（或换下去的是同一个镜像）。

这一件把「发布前」也读一次，两者一比，把这层话说清楚。

## 1. 只比两个值

| 发布前 | 发布后 | 文案 | 提示级别 |
| --- | --- | --- | --- |
| 读不到 | 任何 | `发布前读不到版本，无法比较（发布后：…）` | 无 |
| 任何 | 读不到 | `发布后读不到版本，无法比较（发布前：…）` | 无 |
| A | B（B ≠ A） | `镜像已切换：A → B（revision 41 → 42）` | 无（正常换版本） |
| A | A，revision 41 → 42 | `同一镜像重启（image 未变，revision 41 → 42）` | 无，但是关键信息 |
| A | A，revision 未变 | `镜像与 revision 都没变（A，revision 41）：deployment 没被改过` | `[warn]` |

最后一行才是真异常：`rollout restart` 一定会加 revision，两个都没变说明**这次根本没滚**
（`--skip-rollout` 之外的情况），或者读到的对象被换掉了。

「同一镜像重启」不报警：流水线把镜像改好、再单独触发一次重启是合法流程；
但发布单里必须留下这句话，否则事后没人分得清「发了新版本」和「重启了一次」。

回滚方向只是换词，判定完全一样：`镜像已切回：B → A`、`同一镜像回到上一版`。

## 2. 不算门禁

- 不改退出码、不改发布结论：版本对比是**存档信息**，不是准入条件。
  要拦的是「滚动没跑完」，那是 `rollout status` 与[并发互斥](release-concurrency-guard.md)的事。
- 读不到（没权限 / 对象不存在）只留空，和[版本留痕](release-image-trace.md)一个口径。
- `--dry-run` 不读发布前版本（没有真实滚动，前后无从比），也不写发布单。
- `--skip-rollout` 不比较：没滚就没前后。

## 3. 为什么不问服务自己

「更准」的做法是每个服务在 `/actuator/info` 里报自己的镜像名，再拿它和 deployment 比。没这么做：

- 要给每个服务的镜像注入环境变量、改共享配置，还要保证 CI 真的注入了——否则 info 里是空的，
  又退化成「读不到」；
- k8s 的 `deployment.spec.template.spec.containers[0].image` 是**唯一真相**：Pod 就是照它拉起来的。
  服务自报只是它的副本，两者不一致时反而要查「谁在说谎」。

## 4. 落在哪

- `release.sh`：`read_deploy_version_before()` 在 `rollout restart` 之前读一次（`--skip-rollout` / `--dry-run` 不读），
  滚动成功后 `read_deploy_version()` 再读一次，`compare_deploy_version <发布|回滚>` 出文案；
- stderr / stdout 打一行 `版本：…`；发布单多一行 `- 版本变化：…`；
- 上报仍然是**发布后**的 `image` / `revision`（存档记「现在跑的是什么」，前后对比只进单子）。

## 5. 验收

- `release.sh --self-check`：假 kubectl 支持 `FAKE_IMAGE_BEFORE` / `FAKE_REVISION_BEFORE`（第一次问给 before，
  第二次给 after），新增两个剧本——「镜像前后不同」断言单子里有 `镜像已切换：… → …`；
  「同一镜像重启」断言单子里有 `同一镜像重启`；跑完 84 → 92 条、十种剧本 → **十二种**。
- `verify.sh` 的 `[release]` 段文案、`TESTING.md`、`docs/runbook.md` 发布单字段说明跟着改。