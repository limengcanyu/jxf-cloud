package com.spring.cloud.stock.service.reconcile;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.jdbc.core.JdbcTemplate;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

/**
 * 装配与配置校验。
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
    @DisplayName("默认只装配对账器，不装配定时器")
    void reconcilerOnlyByDefault() {
        runner.run(context -> {
            assertTrue(context.getBeanNamesForType(StockReconciler.class).length == 1);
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
        StockReconciler reconciler = new StockReconciler(mock(StockReconcileRepository.class),
                new SimpleMeterRegistry(), 20);
        assertThrows(IllegalArgumentException.class,
                () -> new StockReconcileScheduler(reconciler, java.time.Duration.ZERO));
        assertThrows(IllegalArgumentException.class,
                () -> new StockReconcileScheduler(reconciler, java.time.Duration.ofSeconds(-1)));
    }

    @Test
    @DisplayName("单轮异常不让线程死掉：表不存在时只记日志")
    void survivesFailure() {
        StockReconcileRepository broken = mock(StockReconcileRepository.class);
        org.mockito.Mockito.when(broken.findBalanceMismatches(org.mockito.ArgumentMatchers.anyInt()))
                .thenThrow(new IllegalStateException("Table 'stock_ledger' doesn't exist"));
        StockReconcileScheduler scheduler = new StockReconcileScheduler(
                new StockReconciler(broken, new SimpleMeterRegistry(), 20), java.time.Duration.ofHours(1));

        scheduler.reconcileSafely();
        scheduler.reconcileSafely();
    }
}
