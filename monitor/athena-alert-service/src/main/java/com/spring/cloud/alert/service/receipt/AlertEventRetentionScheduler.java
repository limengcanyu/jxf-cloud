package com.spring.cloud.alert.service.receipt;

import lombok.extern.slf4j.Slf4j;
import org.springframework.context.SmartLifecycle;

import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantLock;

/**
 * 事件留存定时器：默认一天一轮。比死信清理（1h）还慢一个量级，因为这件事既不急、也不该频繁扫大表。
 *
 * <p>与死信清理、重投都不共用锁：它只删「已恢复且半年前」的行，跟发送、跟死信都没交集。</p>
 */
@Slf4j
public class AlertEventRetentionScheduler implements SmartLifecycle {

    private final AlertEventRetentionService service;

    private final AlertReceiptMetrics metrics;

    private final int days;

    private final long intervalMillis;

    private final boolean enabled;

    final ReentrantLock roundLock = new ReentrantLock();

    private final AtomicLong nextRunEpochMilli = new AtomicLong();

    private final AtomicInteger lastPurged = new AtomicInteger();

    private final ScheduledExecutorService executor = Executors.newSingleThreadScheduledExecutor(runnable -> {
        Thread thread = new Thread(runnable, "athena-alert-event-retention");
        thread.setDaemon(true);
        return thread;
    });

    private volatile boolean running;

    public AlertEventRetentionScheduler(AlertEventRetentionService service, AlertReceiptMetrics metrics, int days,
                                        Duration interval, boolean enabled) {
        if (days < AlertEventRetentionService.MIN_DAYS) {
            throw new IllegalArgumentException("athena.alert.retention.days 不能小于 "
                    + AlertEventRetentionService.MIN_DAYS + "：" + days);
        }
        long millis = interval == null ? 0 : interval.toMillis();
        if (millis <= 0) {
            throw new IllegalArgumentException("athena.alert.retention.interval 必须大于 0：" + interval);
        }
        this.service = service;
        this.metrics = metrics;
        this.days = days;
        this.intervalMillis = millis;
        this.enabled = enabled;
    }

    @Override
    public void start() {
        if (!enabled) {
            log.info("告警事件留存未启用（athena.alert.retention.enabled=false）");
        }
        executor.scheduleWithFixedDelay(this::runOnce, intervalMillis, intervalMillis, TimeUnit.MILLISECONDS);
        running = true;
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
     * 跑一轮并排下一轮。{@code nextRunAt} 在 {@code finally} 里写：失败轮也要排下一轮，
     * 否则任务一直报错时这个时间会停在过去，看起来像「任务死了」。
     */
    RunResult runOnce() {
        if (!enabled) {
            return RunResult.skip();
        }
        if (!roundLock.tryLock()) {
            log.info("已有告警事件留存轮次在跑，本次跳过");
            return RunResult.skip();
        }
        long start = System.nanoTime();
        try {
            Instant cutoff = Instant.now().minus(Duration.ofDays(days));
            AlertEventRetentionService.PurgeResult result = service.purgeOnce(cutoff);
            lastPurged.set(result.deletedEvents());
            return RunResult.of(true, result, elapsedMillis(start));
        } catch (Exception e) {
            lastPurged.set(0);
            metrics.eventRetentionFailed();
            // 不抛出去：一轮失败不能让定时器停摆。
            log.error("告警事件留存这一轮失败，下一轮照常排", e);
            return RunResult.of(false, null, elapsedMillis(start));
        } finally {
            nextRunEpochMilli.set(System.currentTimeMillis() + intervalMillis);
            roundLock.unlock();
        }
    }

    /**
     * 最近一轮删掉的事件条数；跳过或失败时为 0。
     */
    public int lastPurged() {
        return lastPurged.get();
    }

    public long nextRunEpochMilli() {
        return nextRunEpochMilli.get();
    }

    public int days() {
        return days;
    }

    public Duration interval() {
        return Duration.ofMillis(intervalMillis);
    }

    public boolean enabled() {
        return enabled;
    }

    public boolean inFlight() {
        return roundLock.isLocked();
    }

    private static long elapsedMillis(long startNanos) {
        return Duration.ofNanos(System.nanoTime() - startNanos).toMillis();
    }

    /**
     * @param skipped        是否被开关或锁挡下
     * @param success        是否跑完（失败也算跑过，只是没删成）
     * @param result         本轮结果，跳过或失败时为 null
     * @param durationMillis 本轮墙钟耗时（毫秒）
     */
    public record RunResult(boolean skipped, boolean success, AlertEventRetentionService.PurgeResult result,
                            long durationMillis) {

        static RunResult skip() {
            return new RunResult(true, false, null, 0);
        }

        static RunResult of(boolean success, AlertEventRetentionService.PurgeResult result, long durationMillis) {
            return new RunResult(false, success, result, durationMillis);
        }
    }
}
