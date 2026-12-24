package com.spring.cloud.order.service.reconcile;

import java.time.Duration;
import java.time.ZonedDateTime;

/**
 * {@code GET /order/reconciler} 的响应体：说清「这个答案是哪儿来的」。
 *
 * <p>只回报告是不够的——值班要知道他看到的是「刚现查的」还是「几小时前那一轮」，
 * 后者才是解释告警的依据（见 reconcile-last-round.md 第 6 节）。</p>
 *
 * @param source         来源：{@link #SOURCE_CACHED}（调度那一轮）或 {@link #SOURCE_LIVE}（刚现查）
 * @param ageMinutes     这一轮距现在多少分钟；现查为 0
 * @param round          进程内轮次号；现查为 {@code null}（它不参与缓存，没有号）
 * @param success        这一轮跑出结论没有
 * @param failureMessage 没跑成的原因；成功为 {@code null}
 * @param checkedAt      这一轮的时间
 * @param durationMillis 这一轮的耗时；现查是这一次的耗时
 * @param report         报告；失败轮为 {@code null}
 * @param sweepFromId    下一轮从哪个 id 往下扫（扫表游标）；{@code null} 表示从最新开始，现查永远是 {@code null}
 * @param sweptOrders    这一圈已经扫过多少笔；现查为 {@code null}
 * @param roundsSinceWrap 这一圈已经跑了几轮；现查为 {@code null}
 * @param wraps          累计完整跑完过几圈；现查为 {@code null}
 * @param lastLapAt      最近一次完整跑完一圈的时刻；还没跑完过、或现查，都是 {@code null}
 */
public record OrderReconcileView(String source, Integer ageMinutes, Integer round, boolean success,
                                 String failureMessage, ZonedDateTime checkedAt, long durationMillis,
                                 OrderReconcileReport report, Integer sweepFromId, Long sweptOrders,
                                 Integer roundsSinceWrap, Long wraps, ZonedDateTime lastLapAt) {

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
    public static OrderReconcileView cached(OrderReconcileRound round, ZonedDateTime now) {
        return cached(round, now, null, null, null, null, null);
    }

    /**
     * 把一条缓存记录包成响应，并带上扫表游标。
     *
     * @param round       缓存里的轮次
     * @param now         当前时间，用来算「多久以前」
     * @param sweepFromId 下一轮从哪个 id 往下扫
     * @param lastLapAt   最近一次完整跑完一圈的时刻
     */
    public static OrderReconcileView cached(OrderReconcileRound round, ZonedDateTime now, Integer sweepFromId,
                                            Long sweptOrders, Integer roundsSinceWrap, Long wraps,
                                            ZonedDateTime lastLapAt) {
        long minutes = Duration.between(round.startedAt(), now).toMinutes();
        return new OrderReconcileView(SOURCE_CACHED, (int) Math.max(0, minutes), round.round(),
                round.success(), round.failureMessage(), round.startedAt(), round.durationMillis(),
                round.report(), sweepFromId, sweptOrders, roundsSinceWrap, wraps, lastLapAt);
    }

    /**
     * 把一次现查包成响应。
     *
     * @param report         现查的报告
     * @param durationMillis 这次现查的耗时
     */
    public static OrderReconcileView live(OrderReconcileReport report, long durationMillis) {
        return new OrderReconcileView(SOURCE_LIVE, 0, null, true, null, report.checkedAt(), durationMillis,
                report, null, null, null, null, null);
    }
}
