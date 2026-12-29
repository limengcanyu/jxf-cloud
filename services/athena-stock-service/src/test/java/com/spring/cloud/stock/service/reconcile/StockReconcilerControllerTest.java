package com.spring.cloud.stock.service.reconcile;

import com.spring.cloud.common.dto.Result;
import com.spring.cloud.common.exception.ApiException;
import java.time.ZonedDateTime;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 端点：什么时候读缓存、什么时候现查、现查被锁挡下时怎么办。
 *
 * <p>用 Mockito 而不是真库：这里要钉的是「有没有去扫表」这件事本身，真库只会让它变慢、变不稳。
 * 执行器用真的（只有锁与缓存），这样「有一轮正在跑」可以确定性地构造出来。</p>
 */
class StockReconcilerControllerTest {

    private StockReconciler reconciler;

    private StockReconcileRounds rounds;

    private StockReconcileRunner runner;

    private StockReconcilerController controller;

    private Thread lockHolder;

    private final CountDownLatch lockAcquired = new CountDownLatch(1);

    private final CountDownLatch lockRelease = new CountDownLatch(1);

    @BeforeEach
    void setUp() {
        reconciler = mock(StockReconciler.class);
        rounds = new StockReconcileRounds();
        runner = new StockReconcileRunner(reconciler, rounds);
        controller = new StockReconcilerController(runner, rounds);
    }

    @AfterEach
    void tearDown() throws InterruptedException {
        releaseLockHolder();
    }

    /**
     * 「有一轮正在跑」必须由<b>另一个线程</b>持锁来构造：ReentrantLock 是可重入的，
     * 在测试线程里 lock 之后再去 tryLock，同一个线程会直接拿到，模拟不出并发。
     */
    private void holdLockElsewhere() throws InterruptedException {
        lockHolder = new Thread(() -> {
            runner.roundLock.lock();
            lockAcquired.countDown();
            try {
                lockRelease.await(30, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } finally {
                runner.roundLock.unlock();
            }
        });
        lockHolder.setDaemon(true);
        lockHolder.start();
        assertTrue(lockAcquired.await(5, TimeUnit.SECONDS), "持锁线程没起来");
    }

    private void releaseLockHolder() throws InterruptedException {
        lockRelease.countDown();
        if (lockHolder != null) {
            lockHolder.join(TimeUnit.SECONDS.toMillis(5));
            lockHolder = null;
        }
    }

    @Test
    @DisplayName("不带参数：读缓存里的那一轮，一次都不扫表")
    void readsCachedRoundByDefault() {
        rounds.record(report(0), 836);

        Result result = controller.reconciler(null);

        StockReconcileView view = (StockReconcileView) result.getData();
        assertEquals(StockReconcileView.SOURCE_CACHED, view.source());
        assertEquals(1, view.round());
        assertTrue(view.success());
        assertNull(view.failureMessage());
        assertEquals(836, view.durationMillis());
        verify(reconciler, never()).reconcileOnce();
    }

    @Test
    @DisplayName("缓存空着（定时器没装配）：退回现查，标 LIVE")
    void fallsBackToLiveWhenNoRound() {
        when(reconciler.reconcileOnce()).thenReturn(report(0));

        Result result = controller.reconciler(null);

        StockReconcileView view = (StockReconcileView) result.getData();
        assertEquals(StockReconcileView.SOURCE_LIVE, view.source());
        assertNull(view.round());
        assertEquals(0, view.ageMinutes());
        assertTrue(view.success());
        verify(reconciler).reconcileOnce();
    }

    @Test
    @DisplayName("live=true：有缓存也现查，且不写缓存")
    void liveIgnoresCacheAndDoesNotWrite() {
        rounds.record(report(5), 1);
        when(reconciler.reconcileOnce()).thenReturn(report(0));

        Result result = controller.reconciler(true);

        StockReconcileView view = (StockReconcileView) result.getData();
        assertEquals(StockReconcileView.SOURCE_LIVE, view.source());
        assertEquals(0, view.report().total());
        assertEquals(1, rounds.size(), "现查不写缓存：告警的现场不能被手工点一次挤掉");
        assertEquals(1, rounds.latest().orElseThrow().round());
    }

    @Test
    @DisplayName("缓存里是失败轮：照常 200 返回，success=false 与原因都带上")
    void cachedFailureRoundIsReported() {
        rounds.recordFailure("Table 'seata_stock.stock_ledger' doesn't exist", 3);

        Result result = controller.reconciler(null);

        StockReconcileView view = (StockReconcileView) result.getData();
        assertEquals(StockReconcileView.SOURCE_CACHED, view.source());
        assertFalse(view.success());
        assertNull(view.report());
        assertEquals("Table 'seata_stock.stock_ledger' doesn't exist", view.failureMessage());
        verify(reconciler, never()).reconcileOnce();
    }

    @Test
    @DisplayName("现查撞上正在跑的一轮：回缓存那一轮并标 CACHED，不报错")
    void skipsLiveWhenRoundInFlight() throws InterruptedException {
        rounds.record(report(2), 11);
        when(reconciler.reconcileOnce()).thenReturn(report(0));
        holdLockElsewhere();

        Result result = controller.reconciler(true);

        StockReconcileView view = (StockReconcileView) result.getData();
        assertEquals(StockReconcileView.SOURCE_CACHED, view.source());
        assertEquals(2, view.report().total());
        verify(reconciler, never()).reconcileOnce();
    }

    @Test
    @DisplayName("现查撞上正在跑的一轮且缓存还空：503，别回一份空报告")
    void skipsLiveWithoutCacheIs503() throws InterruptedException {
        holdLockElsewhere();

        ApiException error = assertThrows(ApiException.class, () -> controller.reconciler(true));

        assertSame(HttpStatus.SERVICE_UNAVAILABLE, error.getStatus());
    }

    @Test
    @DisplayName("现查失败不记 failed：值班点一次不该点亮「连续失败」")
    void liveFailureIsNotCounted() {
        when(reconciler.reconcileOnce()).thenThrow(new IllegalStateException("Table doesn't exist"));

        assertThrows(IllegalStateException.class, () -> controller.reconciler(true));

        verify(reconciler, never()).recordFailure();
        assertTrue(rounds.latest().isEmpty(), "现查不写缓存，更不该记失败轮");
    }

    private static StockReconcileReport report(int total) {
        return new StockReconcileReport(ZonedDateTime.now(), 20, List.of(), List.of(), List.of(), List.of(),
                List.of(), List.of(), List.of(), List.of(), total);
    }
}
