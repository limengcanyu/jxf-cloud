package com.spring.cloud.stock.service.reconcile;

import java.time.ZonedDateTime;

/**
 * 一轮库存对账的记录（成功或失败都留一条）。
 *
 * <p>缓存存的不是 {@link StockReconcileReport} 而是它加一层：失败轮没有报告，但「上一轮没跑成」
 * 本身就是要留给值班看的信息——库存侧连 failed 计数都没有，这是唯一的痕迹
 * （见 stock-reconciler-last-round.md 第 4 节）。</p>
 *
 * @param round          进程内轮次号，从 1 开始，重启归 1
 * @param startedAt      这一轮开始的时间
 * @param durationMillis 这一轮的墙钟耗时（毫秒）
 * @param success        是否跑出了结论
 * @param failureMessage 没跑成的原因（截断 200 字符）；成功时为 {@code null}
 * @param report         本轮报告；失败时为 {@code null}
 */
public record StockReconcileRound(int round, ZonedDateTime startedAt, long durationMillis,
                                  boolean success, String failureMessage, StockReconcileReport report) {
}
