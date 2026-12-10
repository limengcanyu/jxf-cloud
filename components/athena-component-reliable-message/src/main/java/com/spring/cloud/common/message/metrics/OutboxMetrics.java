package com.spring.cloud.common.message.metrics;

import com.spring.cloud.common.message.model.OutboxStatus;
import com.spring.cloud.common.message.store.OutboxStore;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.binder.MeterBinder;
import lombok.extern.slf4j.Slf4j;

import java.time.Duration;
import java.util.Map;

/**
 * 把本地消息表的积压与死信条数挂到 Micrometer。
 * <p>
 * 死信最大的问题是「没人知道它出现了」，只靠人打开管理端点看等于没有运维价值。
 * 查询做了一层 TTL 缓存：Prometheus 每 15 秒抓一次，不能每次都打一遍 {@code GROUP BY}。
 */
@Slf4j
public class OutboxMetrics implements MeterBinder {

    /**
     * 待投递条数。
     */
    public static final String PENDING_METRIC = "athena.outbox.pending";

    /**
     * 死信条数，大于 0 就该有人看。
     */
    public static final String DEAD_METRIC = "athena.outbox.dead";

    private final OutboxStore outboxStore;

    private final Duration cacheTtl;

    private volatile Map<OutboxStatus, Long> cached = Map.of();

    private volatile long cachedAtNanos = Long.MIN_VALUE;

    public OutboxMetrics(OutboxStore outboxStore, Duration cacheTtl) {
        this.outboxStore = outboxStore;
        this.cacheTtl = cacheTtl;
    }

    @Override
    public void bindTo(MeterRegistry registry) {
        Gauge.builder(PENDING_METRIC, this, metrics -> metrics.count(OutboxStatus.PENDING))
                .description("本地消息表里待投递的条数")
                .register(registry);
        Gauge.builder(DEAD_METRIC, this, metrics -> metrics.count(OutboxStatus.FAILED))
                .description("本地消息表里重试耗尽的死信条数")
                .register(registry);
    }

    /**
     * 读某个状态的条数，走缓存。
     */
    double count(OutboxStatus status) {
        return current().getOrDefault(status, 0L);
    }

    private Map<OutboxStatus, Long> current() {
        if (fresh()) {
            return cached;
        }
        synchronized (this) {
            if (fresh()) {
                return cached;
            }
            try {
                cached = Map.copyOf(outboxStore.countByStatus());
            } catch (UnsupportedOperationException e) {
                log.debug("当前 OutboxStore 不支持状态统计，outbox 指标恒为 0：{}", e.getMessage());
                cached = Map.of();
            }
            cachedAtNanos = System.nanoTime();
            return cached;
        }
    }

    private boolean fresh() {
        return cachedAtNanos != Long.MIN_VALUE && System.nanoTime() - cachedAtNanos < cacheTtl.toNanos();
    }
}
