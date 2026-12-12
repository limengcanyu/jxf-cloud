package com.spring.cloud.stock.service.metrics;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * 计数本身：同一 reason 累加到同一条 series，不同 reason 各自一条。
 */
class StockDeductRejectionMetricsTest {

    private SimpleMeterRegistry registry;

    private StockDeductRejectionMetrics metrics;

    @BeforeEach
    void setUp() {
        registry = new SimpleMeterRegistry();
        metrics = new StockDeductRejectionMetrics(registry);
    }

    @Test
    @DisplayName("同一 reason 两次累加到 2，且只有一条 series")
    void accumulatesPerReason() {
        metrics.record(StockDeductRejectionMetrics.INSUFFICIENT);
        metrics.record(StockDeductRejectionMetrics.INSUFFICIENT);

        Counter counter = registry.find(StockDeductRejectionMetrics.NAME)
                .tag("reason", StockDeductRejectionMetrics.INSUFFICIENT)
                .counter();

        assertEquals(2.0, counter.count());
        assertEquals(1, registry.find(StockDeductRejectionMetrics.NAME).counters().size());
    }

    @Test
    @DisplayName("不同 reason 互不干扰，未记录的 reason 查不到 series")
    void separatesReasons() {
        metrics.record(StockDeductRejectionMetrics.NOT_FOUND);
        metrics.record(StockDeductRejectionMetrics.INVALID_COUNT);

        assertEquals(1.0, registry.get(StockDeductRejectionMetrics.NAME)
                .tag("reason", StockDeductRejectionMetrics.NOT_FOUND).counter().count());
        assertEquals(1.0, registry.get(StockDeductRejectionMetrics.NAME)
                .tag("reason", StockDeductRejectionMetrics.INVALID_COUNT).counter().count());
        assertNull(registry.find(StockDeductRejectionMetrics.NAME)
                .tag("reason", StockDeductRejectionMetrics.INSUFFICIENT).counter());
    }
}
