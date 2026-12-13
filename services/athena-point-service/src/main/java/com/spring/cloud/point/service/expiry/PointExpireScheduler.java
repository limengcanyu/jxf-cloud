package com.spring.cloud.point.service.expiry;

import java.time.Duration;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantLock;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.SmartLifecycle;

/**
 * 过期定时器：单线程按 {@code interval} 跑一轮。与对账任务同一套写法——
 * 不依赖 {@code @EnableScheduling}，单轮异常只记日志，不让一次数据库抖动把任务打死。
 *
 * <p>调度线程与 {@code /actuator/point-expiry} 的触发线程都会调 {@link #runOnce()}，
 * 用 {@link #roundLock} 串行化：已有轮次在跑时，另一侧拿到 {@code skipped=true} 而不是排队，
 * 避免两轮同时扫同一批到期批次。
 */
@Slf4j
public class PointExpireScheduler implements SmartLifecycle {

    private final PointExpirer expirer;

    private final PointExpireMetrics metrics;

    private final Duration interval;

    private final long intervalMillis;

    /**
     * 包内可见：测试直接占用它来构造「有一轮正在跑」的确定性场景，不用真的制造慢查询。
     */
    final ReentrantLock roundLock = new ReentrantLock();

    /**
     * 预计下一次运行的时间戳（毫秒），0 表示一次都没跑过。
     */
    private final AtomicLong nextRunEpochMilli = new AtomicLong();

    /**
     * 最近一轮处理的批次数；整轮失败时为 0。
     */
    private final AtomicInteger lastExpiredBatches = new AtomicInteger();

    private final ScheduledExecutorService executor = Executors.newSingleThreadScheduledExecutor(runnable -> {
        Thread thread = new Thread(runnable, "athena-point-expirer");
        thread.setDaemon(true);
        return thread;
    });

    private volatile boolean running;

    public PointExpireScheduler(PointExpirer expirer, PointExpireMetrics metrics, Duration interval) {
        long millis = interval.toMillis();
        if (millis <= 0) {
            throw new IllegalArgumentException("athena.point.expiry.interval 必须大于 0：" + interval);
        }
        this.expirer = expirer;
        this.metrics = metrics == null ? new PointExpireMetrics(null) : metrics;
        this.interval = interval;
        this.intervalMillis = millis;
    }

    @Override
    public void start() {
        executor.scheduleWithFixedDelay(this::expireSafely, intervalMillis, intervalMillis,
                TimeUnit.MILLISECONDS);
        running = true;
        log.info("积分过期任务已启动，间隔 {}", interval);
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
     * 跑一轮，异常只记录不抛出。定时线程的唯一入口。
     */
    void expireSafely() {
        runOnce();
    }

    /**
     * 跑一轮并返回结果，定时线程与手动触发共用。
     * <p>
     * 轮数在 {@code finally} 里记：任务一直失败时也要能看出来「它还活着、只是没成功」——
     * 只在成功分支记的话，停摆和一直报错在看板上长得一样。
     */
    RunResult runOnce() {
        if (!roundLock.tryLock()) {
            log.info("已有过期轮次在跑，本次跳过");
            return RunResult.skip();
        }
        long start = System.nanoTime();
        try {
            int done = expirer.expireOnce();
            lastExpiredBatches.set(done);
            return RunResult.of(true, done, elapsedMillis(start));
        } catch (Exception e) {
            lastExpiredBatches.set(0);
            metrics.recordFailure();
            log.error("积分过期任务失败（表未建或数据库不可用时会持续出现）：{}", e.getMessage(), e);
            return RunResult.of(false, 0, elapsedMillis(start));
        } finally {
            metrics.recordRun(elapsedMillis(start));
            nextRunEpochMilli.set(System.currentTimeMillis() + intervalMillis);
            roundLock.unlock();
        }
    }

    /**
     * 最近一轮处理的批次数（整轮失败为 0）。
     */
    public int lastExpiredBatches() {
        return lastExpiredBatches.get();
    }

    /**
     * 预计下一次运行的时间戳（毫秒），0 表示还没跑过。
     */
    public long nextRunEpochMilli() {
        return nextRunEpochMilli.get();
    }

    /**
     * 当前是否有一轮正在跑。
     */
    public boolean inFlight() {
        return roundLock.isLocked();
    }

    private static long elapsedMillis(long startNanos) {
        return Duration.ofNanos(System.nanoTime() - startNanos).toMillis();
    }

    /**
     * 单轮结果：{@code skipped} 表示被锁挡下、什么都没做；{@code success=false} 表示这一轮抛了异常。
     *
     * @param skipped        是否因已有轮次在跑而跳过
     * @param success        是否成功跑完
     * @param expiredBatches 本轮成功处理的批次数
     * @param durationMillis 本轮墙钟耗时（毫秒），跳过时为 0
     */
    public record RunResult(boolean skipped, boolean success, int expiredBatches, long durationMillis) {

        /**
         * 被锁挡下。
         */
        public static RunResult skip() {
            return new RunResult(true, false, 0, 0);
        }

        /**
         * 跑完一轮。
         */
        public static RunResult of(boolean success, int expiredBatches, long durationMillis) {
            return new RunResult(false, success, expiredBatches, durationMillis);
        }
    }
}
