# 读口也按环境筛

## 1. 问题

服务端的统计已经认 `environment`（[按环境看统计](release-stats-environment.md)），
脚本却一直按「全环境」读：同一服务在 staging 与 prod 各一套时，发布单上写的
「近 7 天发了 5 次，1 次没过」是两台机器加起来的数。

这份数最要紧的用途是**当场判断要不要回滚**：冒烟没过时，人看这句话决定「直接退」还是「先看日志」。
混着算会让结论往错的方向偏：

- staging 一天发十次、红三次，prod 的单子上就成了「发了 10 次，3 次没过」——线上其实干净。
- 反过来，prod 红过的那次被 staging 的大量成功稀释成 10%，看起来像偶发。

面板上人按 `?environment=athena-prod` 看的是 1 次，单子上写着 5 次，两个数打架，
最后谁也不信——这比不写更糟。

## 2. 改法

新增 `env_param()`：

```bash
env_param() {
  prepare_labels
  if [ -n "$KUBE_CONTEXT" ] && [ "$KUBE_CONTEXT" != "未知" ]; then
    printf '&environment=%s' "$(url_encode "$KUBE_CONTEXT")"
  fi
}
```

- 环境值复用 `prepare_labels` 读到的 `kubectl config current-context`（与写单子、上报同一处，幂等），
  不再单独读一遍。
- 读不到 context（`未知`）或为空时**什么都不输出**，URL 保持原样。
  这里故意不加「有环境就筛、没有就全量」的两档语义——`未知` 若是可筛值，查出来永远是 0 条，
  单子会写「近 7 天一次没发」，比混着算更误导。老记录两列是 `NULL`，也筛不出来。
- 值与上报用同一套 `url_encode`：context 里带 `:`（`kind-athena:prod`）或 `/` 时不编码会被截断。

拼进三个读口：

| 读口 | 请求 | 用途 |
|---|---|---|
| `read_recent_stats` | `/release/stats?application=…&days=7&environment=…` | 「近期表现」那一行 |
| `hint_fast_rollback` | 同上 | 发布后体检（快回滚提醒），必须与单子同一个口径 |
| `last_release_gap_text` | `/release/history?application=…&kind=release&limit=1&environment=…` | 近 7 天没发过时补「最近一次在哪天」 |

`hint_fast_rollback` 的 stats 与 `read_recent_stats` 是**两次**请求（同一 URL），
自检里按次数钉住，任意一处漏拼都会掉到 1。

## 3. 为什么不动 `--dry-run`

`read_recent_stats` 在 `DRY_RUN=1` 时直接返回；`hint_fast_rollback` 的 dry-run 分支只打印 URL。
`env_param` 内部走 `prepare_labels`，而 `prepare_labels` 在 dry-run 下不读 context，
所以即使被调用也只返回空串——预演仍然「一个外部命令都不执行」。

## 4. 边界

- 回滚单的「近期表现」同样带上环境（`read_recent_stats no-rollback`）：它读的是同一个端点。
- 「核对习惯」（`/release/rollback-targets`）与「记录攒多了提一句」（`/release/retention`）
  **不改**：前者是回滚记录按服务算的核对率、后者是行数，都没有按环境分的必要，
  服务端这两个端点也不认 `environment`。
- 服务端不做「不传环境就按库里最新环境猜」：猜错一次就会把一个集群的数写成另一个集群的。

## 5. 自检

自检第 39 种剧本（6 条断言）：

- A：默认 `FAKE_CONTEXT=athena-prod` + `FAKE_STATS_RELEASES=3` →
  假 curl 日志里 `release/stats?application=order-service&days=7&environment=athena-prod` 出现 **2 次**。
- B：`FAKE_STATS_RELEASES=0 FAKE_RELEASE_FINISHED=23d` →
  `release/history?application=order-service&kind=release&limit=1&environment=athena-prod` 出现 1 次。
- C：`FAKE_CONTEXT=""` → 整份日志里 `&environment=` 出现 **0 次**，退出码仍 0。

有效性实测：`read_recent_stats` 去掉 `$(env_param)` → A 组「期望 2，实际 1」红（358 通过 1 失败）；`last_release_gap_text` 去掉 → B 组「期望 1，实际 0」红；`env_param` 去掉守卫、无条件拼（等价于把 `未知` 也当可筛值）→ C 组「期望 0，实际 2」红（357 通过 2 失败）。三处还原后 359 条全绿。
