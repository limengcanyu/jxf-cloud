# 发布单里的「同批版本」

> 对象：`scripts/release.sh`（`--batch`、`batch_version_snapshot`）。
> 一句话：一批服务一起发的时候，单子上留一行「这一批各自是什么版本」，漏发那个服务当场就能看出来。

## 1. 问题

一次上线常常是三个服务一起发：order、stock、point 同一批。人一条一条敲命令，
第三条忘了敲或者中途去开会，第二天复盘才发现「stock 还是昨天那版」。

单子上原本只有 `- 版本：order:1.4.0（revision 42）`——**只管自己这一个服务**。
要判断「这一批齐不齐」，得再去 `/release/history` 一个个查，或者 `--status --services`（只读体检，
但那时已经是第二天了）。

## 2. 做法

发布时多给一个「这一批有谁」：

```bash
./scripts/release.sh --application stock-service --for 30m \
    --batch order-service,stock-service,point-service \
    --alert-url "$ALERT_SERVICE_URL" --ticket logs/release-stock-service.md
```

脚本在写单前对 `--batch` 里每个服务读一次最近一条发布记录
（`GET /release/history?application=X&kind=release&limit=1` + `env_param`），
然后在「版本变化」下面写一行：

```
- 同批版本：order-service 1.4.0（revision 42）｜stock-service 1.3.1（revision 39）｜point-service 1.4.0（revision 42）
```

整批确实同一版就压成一句，不列明细：

```
- 同批版本：这批 3 个服务都是 1.4.0
```

三种特殊写法，都尽量说「为什么没有版本号」而不是空着：

| 情况 | 写法 |
| --- | --- |
| 那个服务还没发过版 | `point-service 还没发过` |
| 记录读不到（网络 / 没权限 / 5xx） | `point-service 读不到` |
| 那个服务跑的是 digest | `point-service（digest，版本不可比）` |

本次自己要发的镜像是 digest 时，连「这一批都是几」都说不出口 → **整行不写**。

## 3. 取舍

- **数字来自监控记录，不是集群实时。** 刚发完还没上报，读到的就是旧值；因此这一行是**快照**，
  用来发现「漏了一个」，不用来断言「现在跑的是哪版」——后者看 `--status`。
- **比版本号，不比 revision。** 每个 deployment 的 revision 各数各的（42 与 7 并排不代表谁落后），
  和「版本对不齐」（`--status --services` 汇总那行）同一个口径。
- **`--batch` 必须包含 `--application`。** 记成别人那一批比不记更糟——单子上会写成「order 发了 1.3.1」，
  而这张单子其实是 stock 的。
- **只在发布时用。** 与 `--status` 互斥（看一组状态用 `--services`，那是只读体检），
  与 `--rollback` 互斥（回滚单不记同批版本：撤一个服务跟「这批齐不齐」没关系）。
- **三种情况一次请求都不发**：没给 `--ticket`（没单子可写）、`--dry-run`（预演不动外部）、
  没配 `--alert-url`（没记录可读）。宁可少一行，也不编数。
- **服务端不动。** `--batch` 只进单子，不落库、不新建字段——真正的「一批」是个发布批次概念，
  要落库得先有批次号（见第 5 节），现在还没到那一步。

## 4. 输出样例

```
$ ./scripts/release.sh --application order-service --for 30m --batch order-service,stock-service …
== 发布 order-service（deploy=athena-order，ns=athena，静默 30m，超时 300s）
…
== 发布完成：order:1.4.0（revision 42），冒烟通过
   发布单：logs/release-order-service.md
```

单子里：

```
- 版本变化：镜像已切换：registry/athena/order:1.3.1 → registry/athena/order:1.4.0（revision 41 → 42）
- 同批版本：order-service 1.4.0（revision 42）｜stock-service 1.3.1（revision 39）
```

## 5. 以后要做的（还没做）

- 落库：`release_record` 加 `batch_no`（或 `batch_id`），`--batch` 从「服务名清单」变成「批次号 + 清单」，
  才能查「这一批发了几个、哪个漏了」。现在只在单子上留快照。
- `--status` 的组快照与这里的快照是两套读法（一个读集群 + 监控，一个只读监控），
  等真有人要从库里按批查的时候再统一。

## 6. 验证

自检第 49 种剧本，A–E 五组（共 15 条断言）：

- **A 有差异**：`FAKE_TAGS="stock-service=stock:1.3.1" FAKE_REVS="stock-service=39"` →
  单子逐字 `- 同批版本：order-service 1.4.0（revision 42）｜stock-service 1.3.1（revision 39）`；
  `kind=release&limit=1` 一共请求 3 次（每服务各一次 + 发布流程自己补「上次发布」那次）；
  stock 那条必须带 `&environment=athena-prod`。
- **B 整批同版**：`order-service,point-service` 都在 1.4.0 → `- 同批版本：这批 2 个服务都是 1.4.0`。
- **C 有人还没发过**：`FAKE_EMPTY_APP=point-service` → `point-service 还没发过`（不能写「读不到」）。
- **D 用法错误**：`--batch` 不含 `--application` 退出 2（「要包含 --application」）；
  `--batch` 配 `--status` 退出 2（指路 `--services`）；`--batch` 配 `--rollback` 退出 2。
- **E 没配监控**：不给 `--alert-url` → 发布照常成功，单子里 `同批版本` 出现 0 次。

有效性实测：① 把「全一致」那一支改成恒假 → B 组红；② 去掉 `read_app_version` 里的 `$(env_param)`
→ A 组「同批那条也按环境筛」红；③ 去掉「必须包含 `--application`」校验 → D 组第一条红。
