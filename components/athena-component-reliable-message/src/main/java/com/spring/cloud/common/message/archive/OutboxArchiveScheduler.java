package com.spring.cloud.common.message.archive;

import lombok.extern.slf4j.Slf4j;
import org.springframework.context.SmartLifecycle;

import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * 归档定时器：单线程按 {@code interval} 跑一次
 * {@link OutboxArchiver#archiveOnce(Instant, Duration)}。
 * <p>
 * 与 {@code OutboxDispatchScheduler}、{@code ConsumedMessageArchiveScheduler} 同一套写法——不依赖
 * {@code @EnableScheduling}，单轮异常只记日志 + 计数，不让一次数据库抖动把任务打死。
 */
@Slf4j
public class OutboxArchiveScheduler implements SmartLifecycle {

    private final OutboxArchiver archiver;

    private final OutboxArchiveMetrics metrics;

    private final Duration retention;

    private final long intervalMillis;

    private final ScheduledExecutorService executor = Executors.newSingleThreadScheduledExecutor(runnable -> {
        Thread thread = new Thread(runnable, "athena-outbox-archiver");
        thread.setDaemon(true);
        return thread;
    });

    private volatile boolean running;

    public OutboxArchiveScheduler(OutboxArchiver archiver, OutboxArchiveMetrics metrics, Duration retention,
                                  long intervalMillis) {
        if (retention == null || retention.compareTo(Duration.ofDays(1)) < 0) {
            throw new IllegalArgumentException(
                    "athena.reliable-message.outbox-archive.retention 不能小于 1 天：" + retention);
        }
        if (intervalMillis <= 0) {
            throw new IllegalArgumentException(
                    "athena.reliable-message.outbox-archive.interval 必须大于 0：" + intervalMillis);
        }
        this.archiver = archiver;
        this.metrics = metrics;
        this.retention = retention;
        this.intervalMillis = intervalMillis;
    }

    @Override
    public void start() {
        executor.scheduleWithFixedDelay(this::archiveSafely, intervalMillis, intervalMillis,
                TimeUnit.MILLISECONDS);
        metrics.recordNextRunAt(Instant.now().plusMillis(intervalMillis));
        running = true;
        log.info("outbox 表归档已启动，保留 {} ，间隔 {} ms", retention, intervalMillis);
    }

    @Override
    public void stop() {
        running = false;
        executor.shutdownNow();
    }

    @Override
    public boolean isRunning() {
        return running;
    }

    /**
     * 跑一轮，异常只记录不抛出；包可见，测试可直接驱动。
     */
    void archiveSafely() {
        try {
            int deleted = archiver.archiveOnce(Instant.now(), retention);
            metrics.recordDeleted(deleted);
            metrics.recordRows(archiver.rowCount());
        } catch (Exception e) {
            metrics.recordFailure();
            log.error("outbox 表归档失败（表未建或数据库不可用时会持续出现）：{}", e.getMessage(), e);
        } finally {
            // 失败轮也要写：否则 nextRunAt 停在过去，看起来像归档任务死了
            metrics.recordNextRunAt(Instant.now().plusMillis(intervalMillis));
        }
    }
}
