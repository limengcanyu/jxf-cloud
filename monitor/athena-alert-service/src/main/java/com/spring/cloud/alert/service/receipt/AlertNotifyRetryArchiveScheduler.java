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
 * 死信清理定时器：默认一小时一轮。与重投那轮（15 秒）不在一个量级，所以是**另一个**定时器，不混在一起。
 *
 * <p>不与重投那轮共用锁：清理只动 {@code DEAD}，与发送 {@code PENDING} 没有互斥关系。</p>
 */
@Slf4j
public class AlertNotifyRetryArchiveScheduler implements SmartLifecycle {

    private final AlertNotifyRetryArchiver archiver;

    private final AlertReceiptMetrics metrics;

    private final Duration retention;

    private final long intervalMillis;

    private final boolean enabled;

    final ReentrantLock roundLock = new ReentrantLock();

    private final AtomicLong nextRunEpochMilli = new AtomicLong();

    private final AtomicInteger lastPurged = new AtomicInteger();

    private final ScheduledExecutorService executor = Executors.newSingleThreadScheduledExecutor(runnable -> {
        Thread thread = new Thread(runnable, "athena-alert-notify-archive");
        thread.setDaemon(true);
        return thread;
    });

    private volatile boolean running;

    public AlertNotifyRetryArchiveScheduler(AlertNotifyRetryArchiver archiver, AlertReceiptMetrics metrics,
                                            Duration retention, Duration interval, boolean enabled) {
        if (retention == null || retention.compareTo(AlertNotifyRetryArchiver.MIN_RETENTION) < 0) {
            throw new IllegalArgumentException("athena.alert.notify.retry.archive.retention 不能短于 "
                    + AlertNotifyRetryArchiver.MIN_RETENTION + "：" + retention);
        }
        long millis = interval == null ? 0 : interval.toMillis();
        if (millis <= 0) {
            throw new IllegalArgumentException("athena.alert.notify.retry.archive.interval 必须大于 0：" + interval);
        }
        this.archiver = archiver;
        this.metrics = metrics;
        this.retention = retention;
        this.intervalMillis = millis;
        this.enabled = enabled;
    }

    @Override
    public void start() {
        if (!enabled) {
            log.info("死信清理未启用（athena.alert.notify.retry.archive.enabled=false）");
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
     * 跑一轮并排下一轮。{@code nextRunAt} 在 {@code finally} 里写：失败轮也必须排下一轮，
     * 否则任务一直报错时这个时间会停在过去，看起来像「任务死了」而不是「任务在报错」。
     */
    RunResult runOnce() {
        if (!enabled) {
            return RunResult.skip();
        }
        if (!roundLock.tryLock()) {
            log.info("已有死信清理轮次在跑，本次跳过");
            return RunResult.skip();
        }
        long start = System.nanoTime();
        try {
            Instant cutoff = Instant.now().minus(retention);
            int deleted = archiver.purgeOnce(cutoff);
            lastPurged.set(deleted);
            return RunResult.of(true, deleted, cutoff, elapsedMillis(start));
        } catch (Exception e) {
            lastPurged.set(0);
            metrics.retryArchiveFailed();
            // 不抛出去：一轮失败不能让定时器停摆，nextRunAt 在 finally 里照常往后排。
            log.error("死信清理这一轮失败，下一轮照常排", e);
            return RunResult.of(false, 0, null, elapsedMillis(start));
        } finally {
            nextRunEpochMilli.set(System.currentTimeMillis() + intervalMillis);
            roundLock.unlock();
        }
    }

    /**
     * 最近一轮删掉的行数；整轮失败或跳过时为 0。
     */
    public int lastPurged() {
        return lastPurged.get();
    }

    public long nextRunEpochMilli() {
        return nextRunEpochMilli.get();
    }

    public Duration retention() {
        return retention;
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
     * @param deleted        本轮删除条数
     * @param cutoff         判定用的截止时刻，跳过或失败时为 null
     * @param durationMillis 本轮墙钟耗时（毫秒）
     */
    public record RunResult(boolean skipped, boolean success, int deleted, Instant cutoff, long durationMillis) {

        static RunResult skip() {
            return new RunResult(true, false, 0, null, 0);
        }

        static RunResult of(boolean success, int deleted, Instant cutoff, long durationMillis) {
            return new RunResult(false, success, deleted, cutoff, durationMillis);
        }
    }
}
