package com.spring.cloud.alert.service.receipt;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.stereotype.Component;

/**
 * 回执指标。{@code athena_alert_pending} 是抓取时查库的 Gauge：查库失败返回 NaN，
 * 宁可这条指标暂时没有值，也不要把整个 {@code /actuator/prometheus} 打成 500。
 */
@Component
public class AlertReceiptMetrics {

    private final MeterRegistry registry;

    private final AlertReceiptRepository repository;

    public AlertReceiptMetrics(MeterRegistry registry, AlertReceiptRepository repository) {
        this.registry = registry;
        this.repository = repository;
        Gauge.builder("athena.alert.pending", this, AlertReceiptMetrics::pendingOrNaN)
                .description("当前未确认的告警条数")
                .strongReference(true)
                .register(registry);
    }

    /**
     * @param status firing / resolved / skipped / failed
     */
    public void event(String status) {
        registry.counter("athena.alert.event", "status", status).increment();
    }

    /**
     * @param kind   firing / resolved
     * @param result sent / failed / skipped
     */
    public void notify(String channel, String kind, String result) {
        registry.counter("athena.alert.notify", "channel", channel, "kind", kind, "result", result).increment();
    }

    /**
     * @param result queued / sent / failed / exhausted / replayed
     */
    public void retry(String result) {
        registry.counter("athena.alert.notify.retry", "result", result).increment();
    }

    /**
     * @param deleted 本轮清掉的死信条数
     */
    public void retryPurged(int deleted) {
        registry.counter("athena.alert.notify.retry.purged").increment(deleted);
    }

    /**
     * 整轮清理失败（连库都没连上之类）。
     */
    public void retryArchiveFailed() {
        registry.counter("athena.alert.notify.retry.archive.failed").increment();
    }

    /**
     * @param deleted 本轮清掉的过期告警事件条数
     */
    public void eventPurged(int deleted) {
        registry.counter("athena.alert.event.purged").increment(deleted);
    }

    /**
     * 整轮事件留存清理失败（SQL 报错、连不上库）。
     */
    public void eventRetentionFailed() {
        registry.counter("athena.alert.event.retention.failed").increment();
    }

    public void ack() {
        registry.counter("athena.alert.ack").increment();
    }

    private double pendingOrNaN() {
        try {
            return repository.countPending();
        } catch (RuntimeException e) {
            return Double.NaN;
        }
    }
}
