package com.spring.cloud.order.service.reconcile;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.ZonedDateTime;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 扫表游标：一圈把表看完，而不是每轮重新看最新那几百笔。
 *
 * <p>钉的是三件容易写错的事：不满一页就回卷、失败轮与跳过轮不动游标、端点能读出「下一轮从哪开始」。</p>
 */
class OrderReconcileSweepTest {

    @Test
    @DisplayName("开局从最新开始，扫满一页后游标推到这一页最老那笔的上一号")
    void advancesToOlderPage() {
        OrderReconcileSweep sweep = new OrderReconcileSweep();

        assertNull(sweep.fromId(), "开局没有游标，等于从最新开始");

        sweep.advance(report(1000, 1500, 500), 500);

        assertEquals(999, sweep.fromId());
    }

    @Test
    @DisplayName("这一页没扫满：到表头了，游标清空、下一轮回到最新")
    void shortPageWraps() {
        OrderReconcileSweep sweep = new OrderReconcileSweep();
        sweep.advance(report(1000, 1500, 500), 500);

        sweep.advance(report(1, 120, 120), 500);

        assertNull(sweep.fromId());
    }

    @Test
    @DisplayName("一行都没扫到（空表 / 已到表头）：游标清空")
    void emptyPageWraps() {
        OrderReconcileSweep sweep = new OrderReconcileSweep();
        sweep.advance(report(1000, 1500, 500), 500);

        sweep.advance(new OrderReconcileReport(ZonedDateTime.now(), null, null, 0, 20, 0, 0, List.of(),
                List.of(), List.of()), 500);

        assertNull(sweep.fromId());
    }

    @Test
    @DisplayName("扫到最小的 id：不让游标掉到 0 以下，直接回卷")
    void smallestIdWraps() {
        OrderReconcileSweep sweep = new OrderReconcileSweep();

        sweep.advance(report(1, 500, 500), 500);

        assertNull(sweep.fromId());
    }

    @Test
    @DisplayName("累加：两轮各 500 笔，这一圈就是 1000 笔、2 轮、还没跑完")
    void accumulatesProgress() {
        OrderReconcileSweep sweep = new OrderReconcileSweep();

        sweep.advance(report(1000, 1500, 500), 500);
        assertEquals(500, sweep.sweptSinceWrap());
        assertEquals(1, sweep.roundsSinceWrap());
        assertEquals(0, sweep.wraps());

        sweep.advance(report(500, 999, 500), 500);
        assertEquals(1000, sweep.sweptSinceWrap());
        assertEquals(2, sweep.roundsSinceWrap());
        assertEquals(0, sweep.wraps());
    }

    @Test
    @DisplayName("回卷归零：跑完一圈，前两个读数清零、wraps 加一")
    void wrapResetsProgress() {
        OrderReconcileSweep sweep = new OrderReconcileSweep();
        sweep.advance(report(1000, 1500, 500), 500);
        sweep.advance(report(500, 999, 500), 500);

        sweep.advance(report(1, 120, 120), 500);

        assertEquals(0, sweep.sweptSinceWrap());
        assertEquals(0, sweep.roundsSinceWrap());
        assertEquals(1, sweep.wraps());
    }

    @Test
    @DisplayName("空表回卷不算一圈：否则空集群每小时刷一个「跑完一圈」")
    void emptyPageIsNotALap() {
        OrderReconcileSweep sweep = new OrderReconcileSweep();

        sweep.advance(new OrderReconcileReport(ZonedDateTime.now(), null, null, 0, 20, 0, 0, List.of(),
                List.of(), List.of()), 500);

        assertEquals(0, sweep.sweptSinceWrap());
        assertEquals(0, sweep.roundsSinceWrap());
        assertEquals(0, sweep.wraps());
    }

    @Test
    @DisplayName("失败轮不动读数：没扫过就是没扫过")
    void failureRoundKeepsProgress() {
        OrderReconciler reconciler = mock(OrderReconciler.class);
        OrderReconcileSweep sweep = new OrderReconcileSweep();
        OrderReconcileScheduler scheduler = new OrderReconcileScheduler(reconciler, new OrderReconcileRounds(),
                sweep, Duration.ofHours(24), 500);
        when(reconciler.reconcileOnce(500, null)).thenReturn(report(1000, 1500, 500));
        when(reconciler.reconcileOnce(500, 999)).thenThrow(new IllegalStateException("库存服务 503"));

        scheduler.runOnce();
        scheduler.runOnce();

        assertEquals(500, sweep.sweptSinceWrap());
        assertEquals(1, sweep.roundsSinceWrap());
        assertEquals(0, sweep.wraps());
    }

    @Test
    @DisplayName("调度器把游标当 maxId 传下去，成功一轮后自动推进")
    void schedulerPassesCursorToReconciler() {
        OrderReconciler reconciler = mock(OrderReconciler.class);
        OrderReconcileSweep sweep = new OrderReconcileSweep();
        OrderReconcileScheduler scheduler = new OrderReconcileScheduler(reconciler, new OrderReconcileRounds(),
                sweep, Duration.ofHours(24), 500);
        when(reconciler.reconcileOnce(500, null)).thenReturn(report(1000, 1500, 500));
        when(reconciler.reconcileOnce(500, 999)).thenReturn(report(600, 999, 400));

        scheduler.runOnce();
        assertEquals(999, sweep.fromId());

        scheduler.runOnce();
        assertNull(sweep.fromId(), "第二页只有 400 笔，到表头了");

        verify(reconciler).reconcileOnce(500, null);
        verify(reconciler).reconcileOnce(500, 999);
    }

    @Test
    @DisplayName("失败轮不推进游标：没结论的一轮不能把一整页订单跳过一整圈")
    void failureRoundKeepsCursor() {
        OrderReconciler reconciler = mock(OrderReconciler.class);
        OrderReconcileSweep sweep = new OrderReconcileSweep();
        OrderReconcileScheduler scheduler = new OrderReconcileScheduler(reconciler, new OrderReconcileRounds(),
                sweep, Duration.ofHours(24), 500);
        when(reconciler.reconcileOnce(500, null)).thenReturn(report(1000, 1500, 500));
        when(reconciler.reconcileOnce(500, 999)).thenThrow(new IllegalStateException("库存服务 503"));

        scheduler.runOnce();
        assertEquals(999, sweep.fromId());

        scheduler.runOnce();
        assertEquals(999, sweep.fromId(), "失败轮没有结论，游标原地不动");
    }

    @Test
    @DisplayName("被锁跳过的一轮也不推进游标")
    void skippedRoundKeepsCursor() throws Exception {
        OrderReconciler reconciler = mock(OrderReconciler.class);
        OrderReconcileSweep sweep = new OrderReconcileSweep();
        OrderReconcileScheduler scheduler = new OrderReconcileScheduler(reconciler, new OrderReconcileRounds(),
                sweep, Duration.ofHours(24), 500);
        when(reconciler.reconcileOnce(any(), any())).thenAnswer(invocation -> report(1000, 1500, 500));

        scheduler.runOnce();
        assertEquals(999, sweep.fromId());

        CountDownLatch held = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        Thread holder = new Thread(() -> {
            scheduler.roundLock.lock();
            held.countDown();
            try {
                release.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } finally {
                scheduler.roundLock.unlock();
            }
        });
        holder.start();
        try {
            held.await(5, TimeUnit.SECONDS);
            OrderReconcileScheduler.RunResult result = scheduler.runOnce();
            assertEquals(true, result.skipped());
        } finally {
            release.countDown();
            holder.join(5000);
        }

        assertEquals(999, sweep.fromId(), "跳过不是一轮，游标不动");
    }

    private static OrderReconcileReport report(int fromId, int toId, int scanned) {
        return new OrderReconcileReport(ZonedDateTime.now(), fromId, toId, scanned, 20, 0, 0, List.of(),
                List.of(), List.of());
    }
}
