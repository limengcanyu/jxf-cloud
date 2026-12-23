package com.spring.cloud.stock.service.reconcile;

import java.time.Duration;
import java.time.ZonedDateTime;

/**
 * {@code GET /stock/reconciler} 的响应体：说清「这个答案是哪儿来的」。
 *
 * <p>字段与订单侧的 {@code OrderReconcileView} 同名同义，值班读两个端点不用记两套
 * （见 stock-reconciler-last-round.md 第 6 节）。</p>
 *
 * @param source         来源：{@link #SOURCE_CACHED}（调度那一轮）或 {@link #SOURCE_LIVE}（刚现查）
 * @param ageMinutes     这一轮距现在多少分钟；现查为 0
 * @param round          进程内轮次号；现查为 {@code null}（它不参与缓存，没有号）
 * @param success        这一轮跑出结论没有
 * @param failureMessage 没跑成的原因；成功为 {@code null}
 * @param checkedAt      这一轮的时间
 * @param durationMillis 这一轮的耗时；现查是这一次的耗时
 * @param report         报告；失败轮为 {@code null}
 */
public record StockReconcileView(String source, Integer ageMinutes, Integer round, boolean success,
                                 String failureMessage, ZonedDateTime checkedAt, long durationMillis,
                                 StockReconcileReport report) {

    /**
     * 读的是调度留下的那一轮。
     */
    public static final String SOURCE_CACHED = "CACHED";

    /**
     * 刚现查的。
     */
    public static final String SOURCE_LIVE = "LIVE";

    /**
     * 把一条缓存记录包成响应。
     *
     * @param round 缓存里的轮次
     * @param now   当前时间，用来算「多久以前」
     */
    public static StockReconcileView cached(StockReconcileRound round, ZonedDateTime now) {
        long minutes = Duration.between(round.startedAt(), now).toMinutes();
        return new StockReconcileView(SOURCE_CACHED, (int) Math.max(0, minutes), round.round(),
                round.success(), round.failureMessage(), round.startedAt(), round.durationMillis(),
                round.report());
    }

    /**
     * 把一次现查包成响应。
     *
     * @param report         现查的报告
     * @param durationMillis 这次现查的耗时
     */
    public static StockReconcileView live(StockReconcileReport report, long durationMillis) {
        return new StockReconcileView(SOURCE_LIVE, 0, null, true, null, report.checkedAt(), durationMillis,
                report);
    }
}
