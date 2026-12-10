package com.spring.cloud.common.message.metrics;

import com.spring.cloud.common.message.model.OutboxStatus;
import com.spring.cloud.common.message.store.OutboxStore;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 指标读数与缓存：Prometheus 抓取频率高于业务变化频率，不能每次都查库。
 */
class OutboxMetricsTest {

    @Test
    @DisplayName("两个 Gauge 的读数来自 countByStatus，缓存窗口内只查一次库")
    void bindsGaugesAndCachesLookups() {
        OutboxStore store = mock(OutboxStore.class);
        when(store.countByStatus()).thenReturn(Map.of(OutboxStatus.PENDING, 3L, OutboxStatus.FAILED, 2L));
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        OutboxMetrics metrics = new OutboxMetrics(store, Duration.ofMinutes(1));

        metrics.bindTo(registry);

        assertEquals(3.0, registry.get(OutboxMetrics.PENDING_METRIC).gauge().value());
        assertEquals(2.0, registry.get(OutboxMetrics.DEAD_METRIC).gauge().value());
        assertEquals(3.0, registry.get(OutboxMetrics.PENDING_METRIC).gauge().value());
        verify(store, times(1)).countByStatus();
    }

    @Test
    @DisplayName("缓存过期后重新查库")
    void refreshesAfterCacheExpires() {
        OutboxStore store = mock(OutboxStore.class);
        when(store.countByStatus()).thenReturn(Map.of(OutboxStatus.FAILED, 1L, OutboxStatus.SENT, 7L));
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        OutboxMetrics metrics = new OutboxMetrics(store, Duration.ZERO);
        metrics.bindTo(registry);

        registry.get(OutboxMetrics.DEAD_METRIC).gauge().value();
        registry.get(OutboxMetrics.DEAD_METRIC).gauge().value();

        verify(store, times(2)).countByStatus();
    }

    @Test
    @DisplayName("存储实现不支持统计时指标恒为 0，不影响启动")
    void staysZeroWhenStoreDoesNotSupportCount() {
        OutboxStore store = mock(OutboxStore.class);
        when(store.countByStatus()).thenThrow(new UnsupportedOperationException("不支持"));
        SimpleMeterRegistry registry = new SimpleMeterRegistry();

        new OutboxMetrics(store, Duration.ofSeconds(5)).bindTo(registry);

        assertEquals(0.0, registry.get(OutboxMetrics.DEAD_METRIC).gauge().value());
    }
}
