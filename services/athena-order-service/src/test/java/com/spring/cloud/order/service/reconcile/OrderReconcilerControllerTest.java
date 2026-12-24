package com.spring.cloud.order.service.reconcile;

import com.spring.cloud.common.dto.Result;
import com.spring.cloud.common.exception.ApiException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.ZonedDateTime;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 端点：什么时候读缓存、什么时候现查。
 *
 * <p>用 Mockito 而不是真库：这里要钉的是「有没有去问库存」这件事本身，真库只会让它变慢、变不稳。</p>
 */
class OrderReconcilerControllerTest {

    private OrderReconciler reconciler;

    private OrderReconcileRounds rounds;

    private OrderReconcileSweep sweep;

    private OrderReconcilerController controller;

    @BeforeEach
    void setUp() {
        reconciler = mock(OrderReconciler.class);
        rounds = new OrderReconcileRounds();
        sweep = new OrderReconcileSweep();
        controller = new OrderReconcilerController(reconciler, rounds, sweep);
    }

    @Test
    @DisplayName("不带参数：读缓存里的那一轮，一次都不问库存")
    void readsCachedRoundByDefault() {
        rounds.record(report(3), 42);

        Result result = controller.reconciler(null, null, null);

        OrderReconcileView view = (OrderReconcileView) result.getData();
        assertEquals(OrderReconcileView.SOURCE_CACHED, view.source());
        assertEquals(1, view.round());
        assertTrue(view.success());
        assertEquals(3, view.report().total());
        assertEquals(42, view.durationMillis());
        verify(reconciler, never()).reconcileOnce(any(), any());
    }

    @Test
    @DisplayName("读缓存时带上扫表游标：下一轮从哪个 id 往下扫；现查永远是 null")
    void cachedViewCarriesSweepCursor() {
        rounds.record(report(0), 1);
        sweep.advance(new OrderReconcileReport(ZonedDateTime.now(), 1000, 1500, 500, 20, 0, 0, List.of(),
                List.of(), List.of()), 500);

        OrderReconcileView cached = (OrderReconcileView) controller.reconciler(null, null, null).getData();
        assertEquals(999, cached.sweepFromId(), "扫满一页后游标推到这一页最老那笔的上一号");
        assertEquals(500, cached.sweptOrders(), "这一圈已经扫了 500 笔");
        assertEquals(1, cached.roundsSinceWrap(), "这一圈跑了 1 轮");
        assertEquals(0, cached.wraps(), "还没跑完一圈");
        assertNull(cached.lastLapAt(), "一圈都没跑完，没有「上一圈」的时刻");

        when(reconciler.reconcileOnce(null, null)).thenReturn(report(0));
        OrderReconcileView live = (OrderReconcileView) controller.reconciler(null, null, true).getData();
        assertNull(live.sweepFromId(), "现查不是一圈，不带调度状态");
        assertNull(live.sweptOrders());
        assertNull(live.roundsSinceWrap());
        assertNull(live.wraps());
        assertNull(live.lastLapAt());
    }

    @Test
    @DisplayName("缓存空着（定时器没装配）：退回现查，标 LIVE")
    void fallsBackToLiveWhenNoRound() {
        when(reconciler.reconcileOnce(null, null)).thenReturn(report(0));

        Result result = controller.reconciler(null, null, null);

        OrderReconcileView view = (OrderReconcileView) result.getData();
        assertEquals(OrderReconcileView.SOURCE_LIVE, view.source());
        assertNull(view.round());
        assertEquals(0, view.ageMinutes());
        assertEquals(0, view.report().total());
        verify(reconciler).reconcileOnce(null, null);
    }

    @Test
    @DisplayName("live=true：有缓存也现查")
    void liveIgnoresCache() {
        rounds.record(report(9), 1);
        when(reconciler.reconcileOnce(100, null)).thenReturn(report(0));

        Result result = controller.reconciler(100, null, true);

        OrderReconcileView view = (OrderReconcileView) result.getData();
        assertEquals(OrderReconcileView.SOURCE_LIVE, view.source());
        assertEquals(0, view.report().total());
        verify(reconciler).reconcileOnce(100, null);
    }

    @Test
    @DisplayName("live=false 却带窗口参数：400，不去猜他想干什么")
    void rejectsWindowWithoutLive() {
        ApiException error = assertThrows(ApiException.class, () -> controller.reconciler(100, null, null));

        assertEquals("400", error.getCode());
        assertTrue(error.getMessage().contains("live=true"), error.getMessage());
        verify(reconciler, never()).reconcileOnce(any(), any());

        assertEquals("400", assertThrows(ApiException.class,
                () -> controller.reconciler(null, 50, false)).getCode());
        verify(reconciler, never()).reconcileOnce(any(), any());
    }

    @Test
    @DisplayName("缓存里是失败轮：200 + success=false，不是 503")
    void returnsFailedRoundAsIs() {
        rounds.recordFailure("库存服务查不动（code=503），本轮对账没有结论", 8);

        Result result = controller.reconciler(null, null, null);

        assertEquals(Result.SUCCESS_CODE, result.getCode());
        OrderReconcileView view = (OrderReconcileView) result.getData();
        assertFalse(view.success());
        assertNull(view.report());
        assertTrue(view.failureMessage().contains("没有结论"));
        verify(reconciler, never()).reconcileOnce(any(), any());
    }

    @Test
    @DisplayName("多久以前：按轮次时间算，未来时间（时钟回拨）算 0")
    void computesAgeMinutes() {
        OrderReconcileRound halfAnHourAgo = new OrderReconcileRound(7, ZonedDateTime.now().minusMinutes(30),
                10, true, null, report(0));
        OrderReconcileRound future = new OrderReconcileRound(8, ZonedDateTime.now().plusMinutes(5),
                10, true, null, report(0));

        assertEquals(30, OrderReconcileView.cached(halfAnHourAgo, ZonedDateTime.now()).ageMinutes());
        assertEquals(0, OrderReconcileView.cached(future, ZonedDateTime.now()).ageMinutes());
    }

    private static OrderReconcileReport report(int total) {
        return new OrderReconcileReport(ZonedDateTime.now(), 1, 10, 3, 20, 0, total,
                List.of(), List.of(), List.of());
    }
}
