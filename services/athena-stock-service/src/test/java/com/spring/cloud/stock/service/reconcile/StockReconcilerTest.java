package com.spring.cloud.stock.service.reconcile;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.jdbc.core.JdbcTemplate;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 装配与配置校验，以及「跑一轮」之后缓存里留下了什么。
 *
 * <p>与积分对账的差别就在这里：那边整体跟着 {@code enabled} 走，这边对账器始终装配、
 * 只把定时器关掉——{@code GET /stock/reconciler} 是排查时的常用入口，不能因为定时器关着就不可用。</p>
 */
class StockReconcilerTest {

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withBean(JdbcTemplate.class, () -> mock(JdbcTemplate.class))
            .withBean(StockReconcileRepository.class, () -> mock(StockReconcileRepository.class))
            .withBean(MeterRegistry.class, SimpleMeterRegistry::new)
            .withUserConfiguration(StockReconcileConfiguration.class);

    @Test
    @DisplayName("默认只装配对账器与执行器，不装配定时器")
    void reconcilerOnlyByDefault() {
        runner.run(context -> {
            assertTrue(context.getBeanNamesForType(StockReconciler.class).length == 1);
            assertTrue(context.getBeanNamesForType(StockReconcileRunner.class).length == 1);
            assertTrue(context.getBeanNamesForType(StockReconcileRounds.class).length == 1);
            assertTrue(context.getBeanNamesForType(StockReconcileScheduler.class).length == 0);
            assertFalse(context.getBean(StockReconcileProperties.class).isEnabled());
        });
    }

    @Test
    @DisplayName("enabled=true 时装配并启动定时器，配置能绑定")
    void startsSchedulerWhenEnabled() {
        runner.withPropertyValues("athena.stock.reconcile.enabled=true",
                        "athena.stock.reconcile.interval=2h",
                        "athena.stock.reconcile.max-mismatch=5")
                .run(context -> {
                    StockReconcileProperties properties = context.getBean(StockReconcileProperties.class);
                    assertEquals(2, properties.getInterval().toHours());
                    assertEquals(5, properties.getMaxMismatch());
                    assertTrue(context.getBean(StockReconcileScheduler.class).isRunning());
                });
    }

    @Test
    @DisplayName("max-mismatch 为 0 或负数时构造即失败，不留一个每轮都不过滤的对账器")
    void rejectsNonPositiveMaxMismatch() {
        assertThrows(IllegalArgumentException.class,
                () -> new StockReconciler(mock(StockReconcileRepository.class), new SimpleMeterRegistry(), 0));
        assertThrows(IllegalArgumentException.class,
                () -> new StockReconciler(mock(StockReconcileRepository.class), new SimpleMeterRegistry(), -1));
    }

    @Test
    @DisplayName("interval 为 0 或负数时构造即失败")
    void rejectsNonPositiveInterval() {
        StockReconcileRunner runner = new StockReconcileRunner(
                new StockReconciler(mock(StockReconcileRepository.class), new SimpleMeterRegistry(), 20),
                new StockReconcileRounds());
        assertThrows(IllegalArgumentException.class,
                () -> new StockReconcileScheduler(runner, Duration.ZERO));
        assertThrows(IllegalArgumentException.class,
                () -> new StockReconcileScheduler(runner, Duration.ofSeconds(-1)));
    }

    @Test
    @DisplayName("单轮异常不让线程死掉：表不存在时只记日志，缓存留一条失败轮")
    void survivesFailure() {
        StockReconcileRepository broken = mock(StockReconcileRepository.class);
        when(broken.findBalanceMismatches(anyInt()))
                .thenThrow(new IllegalStateException("Table 'stock_ledger' doesn't exist"));
        StockReconcileRounds rounds = new StockReconcileRounds();
        SimpleMeterRegistry schedulerRegistry = new SimpleMeterRegistry();
        StockReconcileScheduler scheduler = new StockReconcileScheduler(
                new StockReconcileRunner(new StockReconciler(broken, schedulerRegistry, 20), rounds),
                Duration.ofHours(1));

        scheduler.reconcileSafely();
        scheduler.reconcileSafely();

        assertEquals(2, rounds.size(), "两次失败都留了痕");
        StockReconcileRound latest = rounds.latest().orElseThrow();
        assertFalse(latest.success());
        assertTrue(latest.failureMessage().contains("doesn't exist"));
        assertEquals(2.0, failed(schedulerRegistry), 1e-9, "两次失败各记一次 failed，告警看它");
    }

    @Test
    @DisplayName("跑成一轮：缓存里有一条成功轮，条数对得上")
    void recordsScheduledRound() {
        StockReconcileRepository empty = mock(StockReconcileRepository.class);
        StockReconcileRounds rounds = new StockReconcileRounds();
        StockReconcileRunner runner = new StockReconcileRunner(
                new StockReconciler(empty, new SimpleMeterRegistry(), 20), rounds);

        StockReconcileRunner.RunResult result = runner.runScheduled();

        assertFalse(result.skipped());
        assertTrue(result.success());
        assertEquals(0, result.total());
        assertEquals(1, rounds.size());
        StockReconcileRound round = rounds.latest().orElseThrow();
        assertTrue(round.success());
        assertEquals(0, round.report().total());
    }

    @Test
    @DisplayName("跑成一轮不记 failed：失败计数只表达「没查成」")
    void successDoesNotCountFailure() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        StockReconcileRunner runner = new StockReconcileRunner(
                new StockReconciler(mock(StockReconcileRepository.class), registry, 20),
                new StockReconcileRounds());

        runner.runScheduled();
        runner.runScheduled();

        assertEquals(0.0, failed(registry), 1e-9, "成功轮不该点亮 AthenaStockReconcileFailed");
    }

    @Test
    @DisplayName("被锁挡下的调度不算一轮：缓存什么都不留")
    void skippedRoundIsNotRecorded() throws InterruptedException {
        StockReconcileRounds rounds = new StockReconcileRounds();
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        StockReconcileRunner runner = new StockReconcileRunner(
                new StockReconciler(mock(StockReconcileRepository.class), registry, 20), rounds);
        // ReentrantLock 可重入：同一个线程先 lock 再 tryLock 会直接拿到，必须在另一个线程里占住
        CountDownLatch acquired = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        Thread holder = new Thread(() -> {
            runner.roundLock.lock();
            acquired.countDown();
            try {
                release.await(30, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } finally {
                runner.roundLock.unlock();
            }
        });
        holder.setDaemon(true);
        holder.start();
        assertTrue(acquired.await(5, TimeUnit.SECONDS), "持锁线程没起来");
        try {
            StockReconcileRunner.RunResult result = runner.runScheduled();

            assertTrue(result.skipped());
            assertEquals(0, rounds.size(), "跳过不是一轮，没有结论可留");
            assertEquals(0.0, failed(registry), 1e-9, "跳过不是失败：告警不该因为调度撞车响起来");
        } finally {
            release.countDown();
            holder.join(Duration.ofSeconds(5).toMillis());
        }
    }

    @Test
    @DisplayName("调整三块都算进 total：条数与指标都不只数前五类")
    void countsAdjustFindingsInTotal() {
        StockReconcileRepository repository = mock(StockReconcileRepository.class);
        LocalDateTime at = LocalDateTime.now();
        when(repository.findAdjustsWithoutLedger(anyInt())).thenReturn(List.of(
                new StockReconcileReport.AdjustWithoutLedger("A-1", "product-1", 20, at)));
        when(repository.findOrphanAdjustLedger(anyInt())).thenReturn(List.of(
                new StockReconcileReport.OrphanAdjustLedger("adjust-A-2", "product-1", 7L, at)));
        when(repository.findAdjustMismatches(anyInt())).thenReturn(List.of(
                new StockReconcileReport.AdjustMismatch("A-3", "product-1", "product-2", 20, 25, 120, 125)));
        SimpleMeterRegistry registry = new SimpleMeterRegistry();

        StockReconcileReport report = new StockReconciler(repository, registry, 20).reconcileOnce();

        assertEquals(3, report.total(), "少加一块，这张对账表就会报「平」");
        assertEquals(1, report.adjustsWithoutLedger().size());
        assertEquals(1, report.orphanAdjustLedger().size());
        assertEquals(1, report.adjustMismatches().size());
        assertEquals(3.0, counter(registry, StockReconciler.MISMATCH_METRIC), 1e-9);
        assertEquals(3.0, gauge(registry, StockReconciler.LAST_MISMATCH_METRIC), 1e-9);
    }

    private static double counter(SimpleMeterRegistry registry, String name) {
        var counter = registry.find(name).counter();
        return counter == null ? 0.0 : counter.count();
    }

    private static double gauge(SimpleMeterRegistry registry, String name) {
        var gauge = registry.find(name).gauge();
        return gauge == null ? -1.0 : gauge.value();
    }

    private static double failed(SimpleMeterRegistry registry) {
        var counter = registry.find(StockReconciler.FAILED_METRIC).counter();
        return counter == null ? 0.0 : counter.count();
    }
}
