package com.spring.cloud.point.service.conflict;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 写入侧指标的计数口径：按 {@code kind} 分开数、失败单独数、同一个 {@code kind} 只注册一次。
 */
class PointIdempotencyConflictMetricsTest {

    private SimpleMeterRegistry registry;

    private PointConflictMetrics metrics;

    @BeforeEach
    void setUp() {
        registry = new SimpleMeterRegistry();
        metrics = new PointConflictMetrics(registry);
    }

    @Test
    @DisplayName("同一个 kind 记两次就是 2")
    void countsPerKind() {
        metrics.recorded("DEDUCT");
        metrics.recorded("DEDUCT");

        assertEquals(2.0, metrics.recordedCount("DEDUCT"));
        Counter counter = registry.get("athena.point.conflict").tag("kind", "deduct").counter();
        assertEquals(2.0, counter.count(), "标签值用小写，与表里的大写 kind 互不改写");
    }

    @Test
    @DisplayName("不同 kind 各自计数，互不影响")
    void separatesKinds() {
        metrics.recorded("DEDUCT");
        metrics.recorded("ADJUST");
        metrics.recorded("CREDIT");
        metrics.recorded("CREDIT");

        assertEquals(1.0, metrics.recordedCount("DEDUCT"));
        assertEquals(1.0, metrics.recordedCount("ADJUST"));
        assertEquals(2.0, metrics.recordedCount("CREDIT"));
        assertEquals(0.0, metrics.recordedCount("STOCK"), "没出现过的 kind 是 0，不是 null");
    }

    @Test
    @DisplayName("同一个 kind 复用同一个 Counter 实例，不重复注册")
    void reusesCounterInstance() {
        metrics.recorded("DEDUCT");
        metrics.recorded("DEDUCT");

        assertSame(registry.get("athena.point.conflict").tag("kind", "deduct").counter(),
                registry.get("athena.point.conflict").tag("kind", "deduct").counter());
        assertEquals(1, registry.find("athena.point.conflict").tag("kind", "deduct").counters().size());
    }

    @Test
    @DisplayName("失败只数失败，不污染成功计数")
    void countsFailuresSeparately() {
        metrics.recorded("DEDUCT");
        metrics.failed();
        metrics.failed();

        assertEquals(1.0, metrics.recordedCount("DEDUCT"));
        assertEquals(2.0, metrics.failedCount());
        assertTrue(registry.get("athena.point.conflict.failed").counter().count() == 2.0);
    }
}
