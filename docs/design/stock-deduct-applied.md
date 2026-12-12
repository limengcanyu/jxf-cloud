# 库存扣减结果计数（applied）

## 1. 为什么做

`POST /stock/deduct` 的 200 响应覆盖两种完全不同的结果：

- `applied=true`：真的把库存扣掉了
- `applied=false`：撞了 `uk_deduct_no`，这次之前已经扣过，库存一动不动

之前只有拒绝原因计数器，没有「真的扣了」的计数，所以看板上的「扣减结果构成」只能用
`http_server_requests_seconds_count{uri="/stock/deduct",status="200"}` 近似，把幂等重放也算进成功里。
重复提交多的场景（客户端超时重试、批量导入重跑）会把拒绝率压低，看着一切正常。

这一件补上真值，面板不再近似。

## 2. 指标

```
athena_stock_deduct_applied_total{applied="true|false"}
```

Counter，只增不减。`applied` 是布尔标签而不是两个独立指标名：

- 两条曲线天然同轴，比值直接读；
- 与响应体的 `applied` 字段同名，排查时不用心算映射。

## 3. 打点位置

| 分支 | 打点 | 说明 |
| --- | --- | --- |
| 撞 `uk_deduct_no`，返回 `applied=false` | `applied=false` | 幂等命中，库存未改动 |
| 条件更新影响 1 行，返回 `applied=true` | `applied=true` | 真正扣减 |
| 参数校验 400 / 404 / 409 | 不记 | 拒绝侧有 `athena.stock.deduct.rejected{reason=…}`，两边不重叠 |
| `product-2` 抛 `RuntimeException`（Seata 演示） | 不记 | 故障注入，不是业务结果 |

三条口径合起来满足：`applied=true + applied=false + 拒绝 = 全部请求`（幂等命中算在 `false` 里），
所以看板可以直接画全量构成，不重不漏。

## 4. 与事务的关系

打点放在 `return` 之前、方法体内。`deduct` 是 `@Transactional`，抛异常会回滚数据库，
但**计数器已经加过了**——这种不一致是故意的：计数器回答的是「这个接口处理了多少次这样的请求」，
不是「数据库里最终成功了几笔」。拒绝分支不打点的另一个原因也在这：它们都会抛异常回滚，
打点会和「请求被拒绝」混在一起。

真正记账以 `stock_deduct` 表为准，指标只用于观察。

## 5. 面板调整

`athena-rejections` 看板的「扣减结果构成」从两条线改成三条（真扣了 / 幂等命中 / 被拒绝），
「库存扣减拒绝率」的分母换成 `applied=true + 拒绝`，幂等重放不再进分母——
它回答的是「有效请求里有多少被挡回去」。看板文档同步改。

## 6. 验收

- 两个 reason 各一条 series，且拒绝分支不产生 `applied` 序列。
- 幂等命中记 `applied=false`，成功记 `applied=true`，同一请求不会两边都记。
- 有效性实测：把幂等命中那处的 `applied` 打成 `true`，对应用例变红。