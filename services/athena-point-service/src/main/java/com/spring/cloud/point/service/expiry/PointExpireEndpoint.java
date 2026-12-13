package com.spring.cloud.point.service.expiry;

import java.time.Duration;
import java.time.Instant;
import org.springframework.boot.actuate.endpoint.annotation.Endpoint;
import org.springframework.boot.actuate.endpoint.annotation.ReadOperation;
import org.springframework.boot.actuate.endpoint.annotation.WriteOperation;

/**
 * 过期任务管理端点，id 为 {@code point-expiry}，即 {@code /actuator/point-expiry}。
 *
 * <p>读操作给快照（是否在跑、上一轮结果、下一轮时间），写操作同步跑一轮。
 * 默认不装配，要显式打开 {@code athena.point.expiry.admin.enabled}；
 * 真正能从 HTTP 访问还需要把 {@code point-expiry} 加进
 * {@code management.endpoints.web.exposure.include}——两把锁都开才留路径。
 *
 * <p>触发不排队：已有一轮在跑时直接返回 {@code skipped=true}。运维要的是「现在能不能跑」，
 * 排队执行会让人误以为点了没反应。
 */
@Endpoint(id = "point-expiry")
public class PointExpireEndpoint {

    private final PointExpireScheduler scheduler;

    private final PointExpireMetrics metrics;

    private final PointExpireProperties properties;

    public PointExpireEndpoint(PointExpireScheduler scheduler, PointExpireMetrics metrics,
                              PointExpireProperties properties) {
        this.scheduler = scheduler;
        this.metrics = metrics;
        this.properties = properties;
    }

    /**
     * 快照：读数与 Prometheus 同源（都取自 {@link PointExpireMetrics} 的计数器），
     * 不会出现「端点说跑了 12 轮、指标说 11 轮」。
     * <p>
     * {@code running} 是定时器生命周期状态，{@code inFlight} 是「此刻是否有一轮在跑」，两者分开看。
     */
    @ReadOperation
    public Snapshot snapshot() {
        long nextRun = scheduler.nextRunEpochMilli();
        return new Snapshot(scheduler.isRunning(), scheduler.inFlight(), properties.getInterval(),
                properties.getBatchSize(), metrics.runs(), metrics.failures(),
                metrics.lastRunMillis(), scheduler.lastExpiredBatches(),
                nextRun > 0 ? Instant.ofEpochMilli(nextRun) : null);
    }

    /**
     * 手动触发一轮，同步返回结果。
     * <p>
     * 整轮抛异常（表缺失、数据库不可用）时返回 {@code success=false} 而不是让端点 5xx：
     * 查询任务状态不该因为任务本身坏了而变成 500，失败已经记进 {@code round.failures} 与日志。
     */
    @WriteOperation
    public TriggerResult trigger() {
        PointExpireScheduler.RunResult result = scheduler.runOnce();
        return new TriggerResult(result.skipped(), result.success(), result.expiredBatches(),
                result.durationMillis());
    }

    /**
     * 端点读数快照。
     *
     * @param running            定时器是否已启动
     * @param inFlight           当前是否有一轮正在跑
     * @param interval           配置的扫描间隔
     * @param batchSize          单轮最多处理批次
     * @param runs               累计轮数（成功失败都算）
     * @param roundFailures      整轮失败次数
     * @param lastRunMillis      最近一轮耗时（毫秒）
     * @param lastExpiredBatches 最近一轮处理的批次数（整轮失败为 0）
     * @param nextRunAt          预计下一轮时间，还没跑过时为 {@code null}
     */
    public record Snapshot(boolean running, boolean inFlight, Duration interval, int batchSize,
                           long runs, long roundFailures, long lastRunMillis, int lastExpiredBatches,
                           Instant nextRunAt) {
    }

    /**
     * 触发结果：{@code skipped=true} 表示已有一轮在跑、本次没有执行。
     */
    public record TriggerResult(boolean skipped, boolean success, int expiredBatches, long durationMillis) {
    }
}
