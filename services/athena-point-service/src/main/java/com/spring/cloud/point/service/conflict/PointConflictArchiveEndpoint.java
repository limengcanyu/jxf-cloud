package com.spring.cloud.point.service.conflict;

import java.time.Duration;
import java.time.Instant;
import org.springframework.boot.actuate.endpoint.annotation.Endpoint;
import org.springframework.boot.actuate.endpoint.annotation.ReadOperation;
import org.springframework.boot.actuate.endpoint.annotation.WriteOperation;

/**
 * 冲突明细归档管理端点，id 为 {@code point-conflict-archive}。
 *
 * <p>读操作给快照（是否在跑、上一轮删了多少、表有多大、下一轮时间），写操作同步跑一轮。
 * 默认不装配，要显式打开 {@code athena.point.conflict-archive.admin.enabled}，
 * 再把 {@code point-conflict-archive} 加进 {@code management.endpoints.web.exposure.include}。</p>
 *
 * <p>触发不排队：已有一轮在跑时直接返回 {@code skipped=true}。</p>
 */
@Endpoint(id = "point-conflict-archive")
public class PointConflictArchiveEndpoint {

    private final PointConflictArchiveScheduler scheduler;

    private final PointConflictArchiveMetrics metrics;

    private final PointConflictArchiveProperties properties;

    public PointConflictArchiveEndpoint(PointConflictArchiveScheduler scheduler,
                                        PointConflictArchiveMetrics metrics,
                                        PointConflictArchiveProperties properties) {
        this.scheduler = scheduler;
        this.metrics = metrics;
        this.properties = properties;
    }

    /**
     * 快照：读数与 Prometheus 同源，{@code rows} 是最近一轮归档后的采样值，不是实时 {@code COUNT(*)}。
     */
    @ReadOperation
    public Snapshot snapshot() {
        long nextRun = scheduler.nextRunEpochMilli();
        return new Snapshot(scheduler.isRunning(), scheduler.inFlight(), properties.getRetention(),
                properties.getInterval(), metrics.deletedRows(), metrics.failedRounds(), metrics.rows(),
                scheduler.lastDeleted(), metrics.lastRunMillis(),
                nextRun > 0 ? Instant.ofEpochMilli(nextRun) : null);
    }

    /**
     * 手动触发一轮，同步返回结果。整轮抛异常时返回 {@code success=false} 而不是让端点 5xx。
     */
    @WriteOperation
    public TriggerResult trigger() {
        PointConflictArchiveScheduler.RunResult result = scheduler.runOnce();
        return new TriggerResult(result.skipped(), result.success(), result.deleted(), metrics.rows(),
                result.durationMillis());
    }

    /**
     * 端点读数快照。
     *
     * @param running        定时器是否已启动
     * @param inFlight       当前是否有一轮正在跑
     * @param retention      保留窗口
     * @param interval       跑批间隔
     * @param deletedTotal   累计删除行数
     * @param failedRounds   失败轮数
     * @param rows           最近一轮采样到的表行数
     * @param lastDeleted    最近一轮删除行数（整轮失败为 0）
     * @param lastRunMillis  最近一轮耗时（毫秒）
     * @param nextRunAt      预计下一轮时间，还没跑过时为 {@code null}
     */
    public record Snapshot(boolean running, boolean inFlight, Duration retention, Duration interval,
                           long deletedTotal, long failedRounds, long rows, int lastDeleted,
                           long lastRunMillis, Instant nextRunAt) {
    }

    /**
     * 触发结果：{@code skipped=true} 表示已有一轮在跑、本次没有执行。
     */
    public record TriggerResult(boolean skipped, boolean success, int deleted, long rows, long durationMillis) {
    }
}
