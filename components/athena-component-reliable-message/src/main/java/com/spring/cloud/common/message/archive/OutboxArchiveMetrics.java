package com.spring.cloud.common.message.archive;

import java.time.Instant;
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

    /**
     * 预计下一次归档的毫秒时间戳，0 表示还没写过（从未启动过定时器）。
     */
    private final AtomicLong nextRunEpochMilli = new AtomicLong();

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
     * 记录预计下一次执行时间，由调度器在本轮结束后（或启动时）写入。
     */
    void recordNextRunAt(Instant nextRunAt) {
        nextRunEpochMilli.set(nextRunAt == null ? 0L : nextRunAt.toEpochMilli());
    }

    /**
     * 上一轮的读数快照，给管理端点用；不暴露内部字段。
     */
    public Snapshot snapshot() {
        long nextRun = nextRunEpochMilli.get();
        return new Snapshot(deleted.get(), failed.get(), rows.get(),
                nextRun == 0L ? null : Instant.ofEpochMilli(nextRun));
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
     * 读数快照。{@code rows} 是上一轮归档后采样的行数，最多滞后一个 {@code interval}；
     * {@code nextRunAt} 是预计下一轮时间，从未跑过为 {@code null}。
     */
    public record Snapshot(long deleted, long failed, long rows, Instant nextRunAt) {
    }
}
