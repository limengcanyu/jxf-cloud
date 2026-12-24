package com.spring.cloud.order.service.reconcile;

import java.time.ZonedDateTime;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import lombok.extern.slf4j.Slf4j;

/**
 * 定时对账的扫表游标：让一圈能把表里的订单都看过一遍，而不是每轮都重新看最新那几百笔。
 *
 * <p>取数语句是 {@code WHERE id <= ? ORDER BY id DESC LIMIT ?}，所以游标就是下一轮的 {@code maxId}：
 * 扫完一页把它推到这一页最老那笔的上一号。{@code null} 表示「从最新开始」——开局、以及一圈扫完回卷时。</p>
 *
 * <p>回卷条件是「这一页没扫满」或「一行都没扫到」：两者都说明 {@code id <= upper} 已经没有更多行。
 * 不回卷会永远停在某个老区间，新单反而没人看。</p>
 *
 * <p>只在内存里，与轮次缓存一样重启即空——为这点状态落表要连带考虑清理与并发写，而它丢了的代价只是
 * 「这一圈重头再扫一遍」。</p>
 *
 * <p>失败轮与跳过轮都不推进游标：前者没有结论（库存查不动时整轮 503），后者是并发撞车没跑。这两种情况
 * 下前进等于把一整页订单跳过一整圈，恰恰是最不该发生的事。</p>
 *
 * <p>除了游标，还记这一圈的进度（扫了多少笔、跑了几轮）与「上一圈几点跑完」：{@code wraps} 是个只增不减的
 * 计数，配上 {@code lastLapAt} 才能回答「现在这份结论，最后一次把全表看一遍是什么时候」。</p>
 */
@Slf4j
public class OrderReconcileSweep {

    private final AtomicReference<Integer> cursor = new AtomicReference<>();

    private final AtomicLong sweptSinceWrap = new AtomicLong();

    private final AtomicInteger roundsSinceWrap = new AtomicInteger();

    private final AtomicLong wraps = new AtomicLong();

    private final AtomicReference<ZonedDateTime> lastLapAt = new AtomicReference<>();

    /**
     * 下一轮从哪个 id 往下扫；{@code null} 表示从最新开始。
     */
    public Integer fromId() {
        return cursor.get();
    }

    /**
     * 这一圈已经扫过多少笔。
     */
    public long sweptSinceWrap() {
        return sweptSinceWrap.get();
    }

    /**
     * 这一圈已经跑了几轮。
     */
    public int roundsSinceWrap() {
        return roundsSinceWrap.get();
    }

    /**
     * 累计完整跑完过几圈（空表回卷不算）。
     */
    public long wraps() {
        return wraps.get();
    }

    /**
     * 最近一次完整跑完一圈的时刻；还没跑完过一圈为 {@code null}（与 {@code wraps=0} 对应）。
     */
    public ZonedDateTime lastLapAt() {
        return lastLapAt.get();
    }

    /**
     * 按本轮报告推进游标。只在成功轮调用。
     *
     * @param report   本轮报告
     * @param pageSize 本轮实际可用页大小（已按上限夹过）
     */
    void advance(OrderReconcileReport report, int pageSize) {
        if (report.scanned() == 0 || report.fromId() == null) {
            wrap(false, report.checkedAt());
            return;
        }
        roundsSinceWrap.incrementAndGet();
        sweptSinceWrap.addAndGet(report.scanned());
        if (report.scanned() < pageSize) {
            wrap(true, report.checkedAt());
            return;
        }
        int next = report.fromId() - 1;
        if (next <= 0) {
            wrap(true, report.checkedAt());
            return;
        }
        cursor.set(next);
        log.info("订单履约对账：本轮扫 id {}~{} 共 {} 笔，下一轮从 {} 往下扫", report.fromId(), report.toId(),
                report.scanned(), next);
    }

    /**
     * 回卷到最新。
     *
     * @param complete   是否算「完整跑完一圈」：不满一页、扫到最小 id 算一圈；一行都没扫到不算——否则空表的
     *                   集群每小时刷一个「跑完一圈」，{@code wraps} 直接失去含义
     * @param finishedAt 这一圈的收尾时刻：用最后一轮报告的 {@code checkedAt}，不另取钟
     */
    private void wrap(boolean complete, ZonedDateTime finishedAt) {
        long rounds = roundsSinceWrap.get();
        long swept = sweptSinceWrap.get();
        roundsSinceWrap.set(0);
        sweptSinceWrap.set(0);
        cursor.set(null);
        if (complete) {
            long finished = wraps.incrementAndGet();
            lastLapAt.set(finishedAt);
            log.info("订单履约对账：一圈扫完，共 {} 轮、{} 笔，回到最新（累计 {} 圈）", rounds, swept, finished);
        } else {
            log.info("订单履约对账：表里没有更多订单，下一轮回到最新");
        }
    }
}
