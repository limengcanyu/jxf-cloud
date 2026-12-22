# 结构体检接到能看见的地方：`GET /release/schema`

相关代码：`ReleaseSchemaCheck`（新增 `check()`）、`ReleaseReportController.schema()`、
`ReleaseSchemaCheckTest`、`ReleaseReportControllerEnvironmentTest`、`ReleaseReportIntegrationTest`。

## 1. 上一件的不足，以及我上一件给错的建议

第一百二十四件让 `ReleaseSchemaCheck` 在启动时查一次、缺索引就打一行 WARN。有两个洞：

- **修好之后看不到更新**：状态是启动那一刻的快照。有人照着 WARN 跑完 `ALTER`，服务不重启就永远还报缺——
  下次照样有人怀疑「到底加没加」。
- **看不到那行日志**：值班的人不会去翻启动日志，而 `kubectl describe pod` 里只有探针的 UP/DOWN，
  **k8s 不保存探针响应体**。

我上一件建议「接到 `/actuator/health` 的 detail 里」，这个建议是错的：本模块
`management.endpoint.health.show-details: never`（网关也是 `never`），detail 根本不会输出。
接进去的净效果是「多一个永远 UP 的组件」——正是我上一件明确反对的东西。

## 2. 设计：一个只读端点，每次调用现查

新增 `GET /release/schema`：

```json
{"code":0,"message":"ok","data":{"state":"OK","index":"idx_release_image","columns":["image_tag","kind"]}}
```

缺索引时多一个可以直接粘的字段：

```json
"data":{"state":"MISSING","index":"idx_release_image","columns":[],
        "alter":"ALTER TABLE release_record ADD KEY idx_release_image (image_tag, kind);"}
```

查不动时 `state=UNKNOWN`，多一个 `note`（异常消息），**不出 alter**——连表都没建就叫人去 ALTER 是误导。

**为什么每次现查而不是返回启动快照**：`information_schema` 是内存里的字典表，一次查询没有表扫描；
而「刚跑完 ALTER 的人立刻能看到 OK」是这个端点存在的全部理由。启动快照仍然保留（`state()`/`columns()`），
它负责的是「启动时打一行日志」，两者用途不同，不合并。

**为什么用 `/release/schema` 而不是新开 `/schema`**：它属于发布记录这套东西的运维面，
和 `/release/retention` 一样是「动手之前先看一眼」的只读口；放在 `/release/*` 下，脚本侧的读口总账
（`scripts/check_release_reads.py`）也能顺着同一族地址把它数进去。

## 3. 接口数从 11 变 12：这是要表态的一次

> 后来又加了一个：`/release/batch`（[批次落库](release-batch-record.md)），12 → 13。规则不变——
> 它收 `environment`，所以不进 `EXPLAINED`；钉子跟着改成 13。


`ReleaseReportControllerEnvironmentTest` 把 `/release/*` 的接口数钉在 11，多一个就红，逼人回来写理由。
`/release/schema` 进 `EXPLAINED` 名单，理由：

> 索引结构是库级事实（一个库一份表结构），与 kubectl context 无关；按环境筛会筛出「同一张表在两个集群里
> 结构不同」这种假差异，而真正的差异应该由「结构不一致」本身来说。

三个本来就在名单里的接口（`/release/record` 按 id、`/release/retention`、`/release/retention/cleanup`）
理由不变。

## 4. 验证

- 单测（`ReleaseSchemaCheckTest` 4 → 6 条）：新增「构造时缺、之后补上，`check()` 必须变回 `OK`」
  与「查不动时给 `note`、不给 alter」。`check()` 与 `state()` 分开断言——快照留在字段里，
  不拿来回答「现在呢」，这条直接钉住「现查」这个设计。
- 控制器测试：接口数 12；`/release/schema` 在 `EXPLAINED` 里且有非空理由。
- IT（真库，`ReleaseReportIntegrationTest` 50 → 51）：`GET /release/schema` → `state=OK`；
  `DROP INDEX` 后同一地址 → `state=MISSING` 且 `alter` 字段是那句可粘的 ALTER；`ALTER` 补回 → 又 `OK`。
  这一条同时证明「不重启也能看到变化」。
- 有效性实测：
  ① 把 `/release/schema` 从 `EXPLAINED` 里拿掉 → 控制器测试红
  （「这些接口既不收 environment、也不在名单里：[/release/schema（schema）]」）；
  ② 把 `check()` 改成返回构造快照（`new Result(state, columns, null)`）→ 单测 4 条红，
  其中两条是 `expected: <MISSING> but was: <null>`：**构造函数也走 `check()`**，快照还没赋值就被读走了。
  这条比预期红得更多，但结论一样——构造函数与端点是同一条查询路径，换成缓存会连启动日志一起坏。

## 5. 没做什么

- **不接 `/actuator/health`**：理由见第 1 节，`show-details: never` 下接进去等于没接；
  要让它可见就得改全局 `show-details`，那影响的是 `db` 等所有组件的输出，代价比收益大。
- **不加缓存**：现查的成本是字典表的一次读，缓存只会让「刚跑完 ALTER 还是 MISSING」重新出现。
- **不在这个端点上建索引**：只读口就是只读口，DDL 仍由人决定（同 [脚本改了没人跑 ALTER](release-schema-check.md)）。
