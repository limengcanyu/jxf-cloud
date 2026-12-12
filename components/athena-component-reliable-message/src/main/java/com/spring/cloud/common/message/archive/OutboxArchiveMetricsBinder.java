package com.spring.cloud.common.message.archive;

import io.micrometer.core.instrument.FunctionCounter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.binder.MeterBinder;

/**
 * 把归档读数挂到 Micrometer：{@code athena.outbox.archive{result=deleted|failed}} 与
 * {@code athena.outbox.rows}。
 * <p>
 * 做成 {@link MeterBinder} 而不是构造期注入 {@link MeterRegistry}：只有引了 micrometer-core、
 * 没开 metrics 自动装配的容器里也不会有注册表，构造期注入会让整个组件启动失败。
 */
public class OutboxArchiveMetricsBinder implements MeterBinder {

    private final OutboxArchiveMetrics metrics;

    public OutboxArchiveMetricsBinder(OutboxArchiveMetrics metrics) {
        this.metrics = metrics;
    }

    @Override
    public void bindTo(MeterRegistry registry) {
        FunctionCounter.builder(OutboxArchiveMetrics.ARCHIVE_METRIC, metrics, OutboxArchiveMetrics::deletedTotal)
                .tag("result", "deleted")
                .description("outbox 表累计归档删除行数")
                .register(registry);
        FunctionCounter.builder(OutboxArchiveMetrics.ARCHIVE_METRIC, metrics, OutboxArchiveMetrics::failureTotal)
                .tag("result", "failed")
                .description("outbox 表归档失败轮数")
                .register(registry);
        Gauge.builder(OutboxArchiveMetrics.ROWS_METRIC, metrics, OutboxArchiveMetrics::rows)
                .description("outbox 表当前行数，每轮归档后采样")
                .register(registry);
    }
}
