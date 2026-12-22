# 批次落库：知道「这一批发全了没有」

> 状态：**已开发并测过**——服务端（SQL / 上报口 / 只读口，单测 5 条 + IT 3 条）与脚本侧
> （`--batch-no`、收尾那句，自检第 50 种 15 条）都在。
> 一句话：给 `release_record` 加一列 `batch_no`，让「这一批三个服务发全了吗」变成一条查询，
> 而不是翻三张发布单。

## 1. 问题

第一百二十九件让发布单上多了一行「同批版本」——那是**单子上的快照**，只有拿到那张单子的人看得见。
真要回答「这一批发全了没有」，现在只有两条路：

- 翻三张单子，一行一行比（而且三张单子可能在三台机器、三个目录）；
- 等第二天 `--status --services a,b,c`（只读体检，那时漏发已经过了一夜）。

监控里每条 `release_record` 都记着 `application`，但没有任何一列能把「这三条是同一次上线」串起来。

## 2. 批次号是谁定的

**人给，脚本不生成。** 名字就叫变更单号（`CHG-20261222-01`、`REL-1222-3`，随运维习惯）。

为什么不自动生成：

| 自动方案 | 会怎样 |
| --- | --- |
| 清单哈希 | 同一组服务永远同一个号 → 分不清「今天这批」和「上周那批」 |
| 时间窗（清单 + 当前小时） | 一批发两小时、或冒烟失败隔天重来，就被切成两个号；反过来同一小时内发两次又撞号 |
| 每次命令生成 UUID | 三条命令三个号，等于没做 |

这跟单据里的 `externalNo` 一个路子：号是外部世界（变更系统、上线单）的事物，我们只负责带上、
留好位置，不自己造一套编码规则。所以这一列在单子上叫**批次**，在库里叫 `batch_no`，允许空。

## 3. 数据模型

```sql
ALTER TABLE release_record
  ADD COLUMN batch_no VARCHAR(64) NULL COMMENT '同一次上线的变更单号（release.sh --batch-no），可空' AFTER trigger_note,
  ADD KEY idx_release_batch (batch_no, application),
  ALGORITHM = INPLACE, LOCK = NONE;
```

- **不加表。** 批次只需要「同一批里面的记录」，一条 `WHERE batch_no = ?` 就够；单独立表要维护生命周期、
  跟 `release_record` 的留存清理对账、还要处理「记录删了批次还在」。批次是**标签**，不是聚合根。
- **不加状态机。** 批次没有「开始 / 结束 / 已回滚」这些状态——它只是把几条记录圈在一起。
  「发全了没有」靠清单（`applications`）和记录比对算出来，不落库。
- **索引 `(batch_no, application)`。** 查询是「这批里每个服务最近一条」，两列打头能把批内行圈到几十行；
  不带 `application` 的索引在「按服务取最大 id」时还得回表筛，没必要。
- **老记录全是 `NULL`。** 按批查永远读不到它们，这是对的：加这列之前的发布没有批次概念，
  编一个号反而会让人以为「这批当时也发全了」。
- **结构体检不扩。** `/release/schema` 现在只认 `idx_release_image`（那条是真踩过坑的）。
  新索引刚加、还没有「谁没跑 ALTER」的症状，等真出现过再进体检——体检项越多，OK 越容易变成噪音。

## 4. 接口

接口数 12 → 13。`/release/batch` **收 `environment`**、不进 `EXPLAINED` 名单：同一批号在 staging 与 prod
可能各发一次，不筛就是两边的记录混在一起数。`ReleaseReportControllerEnvironmentTest` 的钉子同步改成 13。

### 4.1 上报口加一个可选参数

`POST /release/report` 增 `batchNo`（可选）：

- 长度 ≤ 64，拒控制字符，其余字符不限（`CHG-20261222-01`、`REL 1222/3` 都要能进）；
- 空串按「没给」处理（与 `operator` / `environment` 一致）；
- `POST /release/rollback` **不收** `batchNo`：撤一个服务跟「这批齐不齐」没关系，
  回滚记录带了批次号反而会让人以为「这次回滚是这批的一部分」。

### 4.2 新只读口：一批现在到哪了

```
GET /release/batch?batchNo=CHG-20261222-01&applications=order-service,stock-service,point-service&environment=athena-prod
```

| 参数 | 说明 |
| --- | --- |
| `batchNo` | 必填；不给 400（全库按批查没有意义） |
| `applications` | 可选，逗号分隔，上限 20、去重、按 `application` 同一套规则校验；**给了才知道「本该有谁」** |
| `environment` | 可选，与 `/release/history` 同一个语义（拼了就筛，不拼就全环境） |

返回：

```json
{
  "batchNo": "CHG-20261222-01",
  "expected": 3,
  "reported": 2,
  "failed": 0,
  "missing": ["point-service"],
  "applications": [
    {"application": "order-service", "state": "ok", "attempts": 2, "image": "registry/athena/order:1.4.0",
     "revision": "42", "finishedAt": "2026-12-22T10:12:03Z", "operator": "zhang.san"},
    {"application": "stock-service", "state": "ok", "attempts": 1, "image": "registry/athena/stock:1.4.0",
     "revision": "7", "finishedAt": "2026-12-22T10:20:41Z", "operator": "zhang.san"},
    {"application": "point-service", "state": "missing", "attempts": 0}
  ]
}
```

- `state`：`ok`（这批里它最近一条成功）/ `failed`（最近一条失败）/ `missing`（这批里没有它的记录）。
- **同一个服务在同一批里发了两次**（冒烟失败重来）→ 取 `id` 最大那条，`state` 按它算，
  「发了几次」看 `attempts`（见 7.3，第一版没这个字段）。
- `expected` = 给了 `applications` 时的个数；不给时 `expected` 与 `missing` 都是 `null`
  （不假装「这批只有 2 个服务」）。
- 只读：不写记录、不动指标、不建静默。

## 5. 脚本侧（下一步开发）

```
./scripts/release.sh --application point-service --for 30m \
    --batch order-service,stock-service,point-service \
    --batch-no CHG-20261222-01 \
    --alert-url "$ALERT_SERVICE_URL" --ticket logs/release-point-service.md
```

- `--batch-no` 只影响三件事：上报地址拼 `&batchNo=`；发布单在「同批版本」上面多一行
  `- 批次：CHG-20261222-01`；发布成功后再读一次 `GET /release/batch`，打一句「这一批到哪了」。
  批次号长度 ≤ 64、不许控制字符（`--status` / `--rollback` 下一律退出 2）。
- 成功收尾时若同时给了 `--batch`：读一次 `GET /release/batch`（拼 `environment`），打一行
  `== 这批（CHG-20261222-01）：3 个服务 2 个已发、1 个还没发（point-service）`。三种写法：

  | 情况 | 这一句 |
  | --- | --- |
  | 缺一个 | `3 个服务 2 个已发、1 个还没发（point-service）` |
  | 都发了但有一个没过 | `3 个服务都发完了，其中 1 个没过`（发完不等于没事，得点名） |
  | 全齐 | `3 个服务都发完了` |

  清单用 `url_encode` 编码后拼 `applications=`（逗号会成 `%2C`，Spring 解码后仍按逗号拆）。
  注意这一句是**第二次**请求：`--batch` 的「同批版本」已经逐服务读过一次，
  这里读的是「整批齐不齐」——两次都拿监控记录，不碰集群。
- 只给 `--batch-no` 不给 `--batch` → 只上报、不打这句（不知道本该有谁，说「都发完了」就是编）。
- 没配 `--alert-url` / `--dry-run` / 没给 `--ticket` 三种情况：一次请求都不发（与「同批版本」同一组守卫）。
- 读不到只 `[warn]`，**不改发布结论**。
- `check_release_reads.py`：新读口要拼 `env_param`（同一批号在 staging 与 prod 可能各发一次），
  不进免筛名单。

## 5.1 实现时定下的三件小事

- **`/release/record` 不显示批次。** 记录实体（`ReleaseRecord`/`ReleaseRecordDetail`）没加这一列，
  按批查走 `ReleaseBatchRow` 这个只读模型。理由：批次只用来归并，单条详情里再放一份「我是哪一批」
  会让人以为「一条记录的批次」有意义；要按批看就走 `/release/batch`。
- **同一批发两次不覆盖。** 两条记录都在库里，按批查取 `id` 最大的那条；「这批发了几次」将来要答，
  得靠历史，不能靠覆盖。
- **回滚记录 `batch_no` 恒为 `NULL`**，由服务层写死（不是由「调用方没传」顺带得来）。
  这样即使有人给回滚口加了参数，也不会悄悄把回滚单算进某一批。

## 6. 兼容

- 老脚本不带 `batchNo` → 列留 `NULL`，其它一切照旧（`/release/history`、`/release/stats`、留存清理都不看这列）。
- 老库没跑 ALTER → 上报会 500（列不存在）。所以 `docs/sql/alert.sql` 改完要在发布前手工跑一次，
  和 `idx_release_image` 那次的流程一样（见 [按镜像查记录要给哪一列建索引](release-image-index.md) 第 4 节）。

## 7. 明确不做

- 批次表、批次状态机、「一批只能发一次」的约束；
- 按批次回滚（撤整批是三个命令，不是一条）；
- 自动生成批次号。

## 7.1 按批翻历史（后续加的）

「这批里谁重发过、几点发的、第几次才过」——`/release/batch` 只答「现在到哪了」，
要翻过程就得让 `/release/history` 也能按批筛：

```
GET /release/history?batchNo=CHG-20261222-01&kind=release&limit=20&environment=athena-prod
```

- `batchNo` 精确匹配 `batch_no`；空白当没给；≤64 字符、拒控制字符（与上报口同一口径，
  入口不同、判据一份）。
- 与 `application` / `kind` / `image` / `operator` / `environment` / `trigger` / `sinceHours` / `limit`
  自由叠加：想只看「这批里 order 那两条」就再加 `&application=order-service`。
- **行里也带 `batchNo`**（不属于任何一批的老记录是 `null`）。理由：筛的时候满屏同值看不出差别，
  但平时翻「最近十次」时能一眼看出「这两条是同一次上线」，比再点开每张单子便宜。
- 索引就用 `idx_release_batch (batch_no, application)` 的左前缀；排序仍是 `finished_at DESC, id DESC`，
  批内几十行 filesort 可忽略——不为它再加 `(batch_no, finished_at)`。
- 已开发并测过：单测 `historyFiltersByBatch` / `historyRejectsBadBatchNo`，IT `historyFiltersByBatch`（真库真 HTTP）；
  变异两条各自被抓（service 丢掉批次条件、仓储不拼 `batch_no = ?`）。
- ~~不做 `attempts` 字段~~（当时理由是「次数在 history 里数得出来」）：后来还是加了——
  见 [7.3](#73-每个服务发了几次后续加的)，加的时候发现不用改 SQL，收益也就不一样了。

## 7.2 值班时按批看一组（后续加的）

发布当场那句「这批到哪了」只写在发布人的终端里。第二天值班的人想知道同一件事，
手里只有一组服务名：

```
./scripts/release.sh --status --services order-service,stock-service,point-service \
    --batch-no CHG-20261222-01 --alert-url "$ALERT_SERVICE_URL"
```

- 复用同一份读法（`/release/batch` + 清单），把那句话挪到汇总下面一行：
  `   - 这批（CHG-…）：3 个服务 2 个已发、1 个还没发（point-service）`。
- **必须配 `--services`**：一个服务谈不上「这批齐了没有」（清单就是判断「本该有谁」的唯一来源）。
  只给 `--status` 不给 `--services` 时仍退出 2，提示指路 `--services`——与原来那句一致，
  老用法（写成互斥）不用改脚本就能读懂。
- 仍然只读：不发布、不建静默、不上报、不写单子；读不到写 `算不出（读不到 /release/batch）`、
  退出 0（和其它读数一个口径）。
- `--rollback` 仍不许带 `--batch-no`（撤一个服务跟这批齐不齐无关）。
- 已开发并测过：自检第 51 种剧本 10 条（A 点名没发的 + 地址拼的是 `--services` 那份清单 +
  体检不上报 + 这行排在汇总之后；B 都发完一句；C 读不到写「算不出」；D 不给就不查）。
  变异两条各自被抓：删掉 `status_batch` 调用 → 5 条红；清单写死成一个服务 → 地址那条红。

## 7.3 每个服务发了几次（后续加的）

`/release/batch` 每个服务只给「最后那条」的状态。而一批评审里最常问的另一句是
「这个服务是不是重发过」——第一次冒烟没过、改完重发，第二次才 ok，按原来的回执
看起来跟一次就成一样干净。

所以每项多一个 `attempts`：**这批里这个服务的记录条数**（与 `environment` 同一筛选口径）。

- `missing` 的服务是 `0`，`ok`/`failed` 至少是 `1`。
- 不新增 SQL、不 `GROUP BY`：`findBatch` 已经把这一批的行全取回来了，在服务层数一遍就够
  （一批最多 20 个服务、重发几次，量级不是问题）。
- 不做：按 `attempts` 排序/筛选、第一次/最后一次的时间（那是
  `/release/history?batchNo=` 的活，翻一下就有，不必塞进这个视图）。
- 已开发并测过：单测 `batchCountsAttempts`（同批三条 → 3、一条 → 1、`reported` 数的是服务不是记录）
  与 `batchCountsMissing` 补的三条断言（2 / 1 / 0）；IT `batchReportsMissingApplication` 补的三条
  （`attempts` 2 / 1 / 0，与 `application`、`state` 一起匹配，避免撞上别的服务）。
  变异两条各自被抓：`attempts.getOrDefault(app, 1)` 写死成 `1`、`merge` 换成 `put(app, 1)`，
  两条都是 `batchCountsMissing` + `batchCountsAttempts` 一起红。

## 7.4 把「发过几次」摆到那句上（后续加的）

`attempts` 只躺在 JSON 里，而发布收尾（`== 这批…`）与值班（`   - 这批…`）看到的是同一句人话——
那句话才是有人真会在终端里读的界面。所以次数也说到那句话上：

- 只有 `attempts > 1` 的服务才提，挂在句子尾巴：`；发过不止一次：order-service 2 次`。
- 不提 `attempts = 1`：一批二十个服务全写「1 次」等于什么都没说，这句是要在滚动输出里一眼扫到的。
- 按回执里的顺序（也就是清单顺序）列，不做排序、不去重（服务名本来就不重复）。
- 回执里没有 `attempts`（老服务端）→ 就不说，句子与以前逐字相同：这不是错误，是那个数还没搬过来，
  不 warn、不改退出码。
- 只改 `batch_state_text` 一处：发布收尾与值班都走它，两边自动一致。
- 已开发并测过：自检第 52 种剧本 5 条（A 句尾点名 `order-service 2 次` + 一次就成的 `stock-service` 不提；
  B 回执没有 `attempts` 时一个字都不多说；C 值班那句与发布那句同形；D 既缺人又重发 → 先说缺谁、
  重发挂在尾巴上）。变异两条各自被抓：删掉那句追加 → 3 条红（发布、值班、缺人+重发）；
  `attempts > 1` 放宽成 `>= 1` → 「一次就成的不提」红。


## 8. 验证计划

1. **单测**（`ReleaseReportServiceTest`）：`batchNo` 长度/控制字符/空串；`/release/batch` 的
   缺 `batchNo` 400、`applications` 超 20 400、`missing` 与 `expected` 的三种组合
   （给了清单缺一个 / 给了清单全齐 / 不给清单）。
2. **IT**（Testcontainers MySQL）：真实库里 `batch_no` 写入与按批查询；同服务同批两条记录取最新；
   老记录 `batch_no IS NULL` 不出现在任何批次里。
3. **自检第 50 种剧本**：上报地址带 `&batchNo=`、单子写批次行、收尾那句三种写法（齐 / 缺一个 / 只给批次号）、
   读不到只 warn；变异：不拼 `batchNo`、把 `missing` 当成「都发完了」、
   只给 `--batch-no` 也去打「都发完了」。
