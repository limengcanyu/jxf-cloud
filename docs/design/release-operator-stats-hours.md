# 按人统计支持「最近几小时」

## 问题

`/release/operator-stats?days=` 的窗口最小是 1 天（`days` 是整数，写 0 会被当成默认 7 天）。值班交接的场景却是**按小时**问的：

- 「今天下午上线这三小时，谁在发、红了几次」；
- 出故障时回溯「最近 6 小时是不是同一个人在反复发」。

用 `days=1` 回答上面两个问题，会把昨天半夜那几次也带进来——数字不难看，但**结论会错**（「这人今天发了 8 次红了 3 次」可能其中 5 次是凌晨的）。

`/release/history` 早就有 `sinceHours`（上限 720），按人统计缺的正是同一个参数。

## 做法

给 `/release/operator-stats` 加一个可选参数：

```
GET /release/operator-stats?sinceHours=6
GET /release/operator-stats?application=order-service&sinceHours=24
```

规则：

1. **只给 `sinceHours`**：按小时算窗口，上限 `720`（= 30 天，与 `days` 的上限正好对齐，不给两个参数留出不一致的上限）。
2. **只给 `days`**：行为完全不变（默认 7、上限 30）。
3. **都不给**：7 天，与原来一致。
4. **两个都给**：`400`。

第 4 条是这次唯一的「反直觉」决定，理由写清楚：`days` 和 `sinceHours` 表达的是同一件事的两种单位，同时出现只可能是复制粘贴残留或调用方没删旧参数。**静默取其一会让人以为自己设的窗口生效了**——他看的是 6 小时的数字，以为是 3 天，判断就偏了。直接报错，让人当场发现参数写重了。

这条和 `/release/record` 的 `id` / `requestNo` 二选一是同一个思路：两个坐标指向同一件事，同时给就是错，不猜。

5. **`sinceHours` 非正数**（0、负数）：当作**没给**，回落到 `days` 的逻辑（默认 7 天）。与 `clampDays` 已有的「非正数按默认」保持同一手感——不因为一个 0 就报错，但也不让 0 变成一个「空窗口」把结果全清掉。注意：这种情况下「两个都给」的 400 **不触发**（因为 `sinceHours` 已经等于没给），`days` 正常生效。

## 为什么不做成「取更窄的那个」

考虑过「两个都给就取更小的窗口」，实现更简单，也不用报错。否决原因：取小看着「安全」，实际是**猜意图**。

「`days=30&sinceHours=6`」的人到底想要 6 小时还是 30 天？如果他要 30 天，那就是上游某处硬编码了 `sinceHours=6` 忘了删，取小会让他的月报永远只有 6 小时数据，而且**看不出来**——数字是合理的，只是范围不对。报错一次，比错一个月强。

## 测试

1. `ReleaseReportServiceTest`：
   - `sinceHours=24` → 传给仓储的 `since` 约在 24 小时前（±60 秒）；
   - `sinceHours=0` / `-1` → 回落 7 天；
   - `sinceHours=9999` → 夹到 720 小时；
   - `days=7&sinceHours=6` → `400` 且一次都不查库（`verify(repository, never())`）。
2. `ReleaseReportIntegrationTest`：两条记录（2 小时前、30 小时前）→ `?sinceHours=6` 只算近的那条（`releases=1`），`?days=7` 是 2；`?days=7&sinceHours=6` 返回 `400`。

有效性验证：把「两个都给就 400」那段删掉（`sinceHours` 直接优先）→ 单测 `rejectsBothWindows` 与 IT 的 400 断言红；把 `Math.min(sinceHours, MAX_STATS_HOURS)` 的 `Math.min` 去掉 → 上限那条单测红。