package com.spring.cloud.stock.service.metrics;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * 计数本身：true / false 各一条 series，互不干扰。
 */
class StockDeductAppliedMetricsTest {

    private SimpleMeterRegistry registry;

    private StockDeductAppliedMetrics metrics;

    @BeforeEach
    void setUp() {
        registry = new SimpleMeterRegistry();
        metrics = new StockDeductAppliedMetrics(registry);
    }

    @Test
    @DisplayName("true 与 false 各自累加，一条都不串")
    void separatesAppliedFlag() {
        metrics.record(StockDeductAppliedMetrics.APPLIED);
        metrics.record(StockDeductAppliedMetrics.APPLIED);
        metrics.record(StockDeductAppliedMetrics.SKIPPED);

        Counter applied = registry.find(StockDeductAppliedMetrics.NAME)
                .tag("applied", "true").counter();
        Counter skipped = registry.find(StockDeductAppliedMetrics.NAME)
                .tag("applied", "false").counter();

        assertEquals(2.0, applied.count());
        assertEquals(1.0, skipped.count());
        assertEquals(2, registry.find(StockDeductAppliedMetrics.NAME).counters().size());
    }

    @Test
    @DisplayName("没记过的标签查不到 series（拒绝分支不该产生 applied 序列）")
    void noSeriesBeforeFirstRecord() {
        assertNull(registry.find(StockDeductAppliedMetrics.NAME).tag("applied", "true").counter());

        metrics.record(StockDeductAppliedMetrics.SKIPPED);

        assertNull(registry.find(StockDeductAppliedMetrics.NAME).tag("applied", "true").counter());
    }
}
