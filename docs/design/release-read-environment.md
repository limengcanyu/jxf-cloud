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

## 6. 读口总账（谁按环境、谁故意不按）

环境这一维度是逐件补上的：统计、台账、核对率、存活时长、报告链接、中间的发布，每一件都是
「这里也该按环境」被发现之后才改。剩下的读口里还有**有意不筛**的，光读代码分不出来，所以
`scripts/check_release_reads.py` 把它们写成名单：每个真正发请求的地址，要么带 `$(env_param)`，
要么在名单里给理由，两样都没有就是红。

当前 12 个请求地址，8 个按环境、4 个不筛：

| 读口 | 环境 | 理由 |
| --- | --- | --- |
| `/release/history?kind=release&limit=20`（中间的发布） | 是 | `revision` 只在一个集群里有先后 |
| `/release/versions?days=30`（台账：退回去的版本 / 还能再退 / 候选 / 若回滚） | 是 | 台账本身按环境记 |
| `/release/history?kind=release&limit=1`（存活时长、上次发布） | 是 | 问的是「**这台机器上**这版活了多久」 |
| `/release/rollback-targets?days=7`（核对习惯） | 是 | 核对率按环境算 |
| `/release/rollback-targets?days=1`（当场报跨度） | 是 | 同上 |
| `/release/stats?days=7`（近期表现、发布后体检） | 是 | 单子上的数和面板必须是同一个数 |
| `/release/last`（报告原文退路） | 是 | prod 的单子点开不能是 staging 的报告 |
| `/release/history?kind=rollback&image=`（横跳史） | **否** | 被打回次数是「这个镜像」的属性，跨集群同样是证据 |
| `/release/retention`（容量视图） | **否** | 问的是「这张表攒了多少、能删多少」，与集群无关 |
| `POST /release/report` | **否** | 写口，环境随请求体走 |
| `POST /release/rollback` | **否** | 写口，撤哪一版由入参决定 |

同一 URL 被多处调用时按**行**计数（`history?kind=release&limit=1` 两处、`stats` 两处），
所以上表 11 行、地址是 12 个；检查器也是逐行看的，同一地址两处各漏一次会被报两次。

`record?id=`、「最近几次」这类**打印给人点的链接**不在范围内：它们不发请求，筛不筛环境由
拼进单子的那条读口决定。

名单里的理由必须真的命中一个地址——留着过期的理由比没有理由更坏，读到的人会以为某处还是那样。
所以给横跳史顺手补上 `$(env_param)` 也会红：那不是「修好了」，而是把一个刻意决定改掉了，
要改先去把第 6 节这段理由删掉，等于逼人当场想清楚。

## 7. 服务端也表态

脚本侧保证了「该传的都传了」，可服务端要是某个接口没接这个参数，脚本传了也是白传，而且**不报错**：
查询悄悄退回全量，单子上的数和面板上的数对不上，没人看得出来。所以服务端也要一条同样的问候。

`ReleaseReportControllerEnvironmentTest` 用反射扫 `ReleaseReportController` 的每个 `/release/*` 方法：
要么带 `@RequestParam("environment")`，要么写进名单。当前 11 个接口，8 个收 `environment`，3 个不收：

| 接口 | 为什么不收 |
| --- | --- |
| `GET /release/record` | 按 id 查单条记录，id 已经唯一定位，跨集群也不会有歧义 |
| `GET /release/retention` | 容量视图：这张表攒了多少、能删多少，与集群无关 |
| `POST /release/retention/cleanup` | 清理作用在整张表上，没有「按环境删」这回事 |

三条用例：

1. 每个接口都收 `environment`，或者在名单里；
2. 名单里没有过期的理由（路径改了就红）；
3. 接口数量钉在 11——**增删接口都要回来表态一次**。这不是数字洁癖：新增接口时若没人强迫自己回看一眼，
   默认结果就是「又一个不分环境的读口」，数字对不上会逼人打开名单想一遍，这个动作本身就是目的。

用反射而不是读源码：注解在运行期就在类里，读文件要先解决 working directory，改一次缩进就可能红一片——
守护一旦脆，下一个人第一件事就是把它关掉。

## 8. 这一维度的收口

到这里环境（kubectl context）这条线两头都钉住了：

- 写：`/release/report`、`/release/rollback` 收 `environment`，脚本从 `kubectl config current-context` 带过去；
- 读：脚本 12 个请求地址 8 个带 `env_param`（第 6 节），服务端 11 个接口 8 个收 `environment`（第 7 节）；
- 剩下「故意不按」的两侧各有一份名单，都要求写理由，过期的理由两边都会红。

以后再加读口，无论是脚本这头还是服务那头，漏了都会在 `./scripts/verify.sh` 或 maven 测试里被拦下，
不必再靠人肉回看。

