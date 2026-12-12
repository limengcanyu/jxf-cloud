package com.spring.cloud.order.service.metrics;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * 拒绝原因计数：同一原因累加、不同原因各自成一条 series。
 */
@DisplayName("下单拒绝原因计数")
class OrderRejectionMetricsTest {

    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();

    private final OrderRejectionMetrics metrics = new OrderRejectionMetrics(registry);

    @Test
    @DisplayName("同一原因累加到同一个 Counter")
    void accumulatesSameReason() {
        metrics.record(OrderRejectionMetrics.INVALID_COUNT);
        metrics.record(OrderRejectionMetrics.INVALID_COUNT);

        assertEquals(2.0, count(OrderRejectionMetrics.INVALID_COUNT));
        assertEquals(1, registry.find(OrderRejectionMetrics.NAME).counters().size());
    }

    @Test
    @DisplayName("不同原因各一条 series，互不串味")
    void keepsReasonsSeparate() {
        metrics.record(OrderRejectionMetrics.STOCK_INSUFFICIENT);
        metrics.record(OrderRejectionMetrics.DOWNSTREAM_UNAVAILABLE);
        metrics.record(OrderRejectionMetrics.DOWNSTREAM_UNAVAILABLE);

        assertEquals(1.0, count(OrderRejectionMetrics.STOCK_INSUFFICIENT));
        assertEquals(2.0, count(OrderRejectionMetrics.DOWNSTREAM_UNAVAILABLE));
        assertEquals(2, registry.find(OrderRejectionMetrics.NAME).counters().size());
    }

    private double count(String reason) {
        var counter = registry.find(OrderRejectionMetrics.NAME).tag("reason", reason).counter();
        return counter == null ? 0.0 : counter.count();
    }
}
