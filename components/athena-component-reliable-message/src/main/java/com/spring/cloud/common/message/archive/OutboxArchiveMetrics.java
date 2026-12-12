package com.spring.cloud.common.message.archive;

import java.util.concurrent.atomic.AtomicLong;

/**
 * 归档读数，不依赖 Micrometer：没装指标库的服务照样能归档，指标只是可选的观测面。
 * <p>
 * 绑定到注册表见 {@link OutboxArchiveMetricsBinder}。
 */
public class OutboxArchiveMetrics {

    /**
     * 累计删除行数（{@code result=deleted}）。
     */
    public static final String ARCHIVE_METRIC = "athena.outbox.archive";

    /**
     * 表当前行数，每轮归档后采样一次。
     */
    public static final String ROWS_METRIC = "athena.outbox.rows";

    private final AtomicLong deleted = new AtomicLong();

    private final AtomicLong failed = new AtomicLong();

    private final AtomicLong rows = new AtomicLong();

    void recordDeleted(int count) {
        if (count > 0) {
            deleted.addAndGet(count);
        }
    }

    /**
     * 记录一轮失败；失败也计数，否则「删不动」在监控上看不出来。
     */
    void recordFailure() {
        failed.incrementAndGet();
    }

    void recordRows(long count) {
        rows.set(Math.max(0L, count));
    }

    /**
     * 上一轮的读数快照，给管理端点用；不暴露内部字段。
     */
    public Snapshot snapshot() {
        return new Snapshot(deleted.get(), failed.get(), rows.get());
    }

    long deletedTotal() {
        return deleted.get();
    }

    long failureTotal() {
        return failed.get();
    }

    long rows() {
        return rows.get();
    }

    /**
     * 读数快照。{@code rows} 是上一轮归档后采样的行数，最多滞后一个 {@code interval}。
     */
    public record Snapshot(long deleted, long failed, long rows) {
    }
}
