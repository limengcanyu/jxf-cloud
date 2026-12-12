package com.spring.cloud.common.message.patrol;

import lombok.extern.slf4j.Slf4j;
import org.springframework.context.SmartLifecycle;

import java.time.Instant;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * 巡检定时器：单线程按 {@code interval} 跑一轮，与积分过期、归档任务同一套写法——
 * 不依赖 {@code @EnableScheduling}，单轮异常只记日志 + 计数，不让一次数据库抖动把任务打死。
 */
@Slf4j
public class OutboxPatrolScheduler implements SmartLifecycle {

    private final OutboxPatrol patrol;

    private final OutboxPatrolMetrics metrics;

    private final long intervalMillis;

    private final ScheduledExecutorService executor = Executors.newSingleThreadScheduledExecutor(runnable -> {
        Thread thread = new Thread(runnable, "athena-outbox-patrol");
        thread.setDaemon(true);
        return thread;
    });

    private volatile boolean running;

    public OutboxPatrolScheduler(OutboxPatrol patrol, OutboxPatrolMetrics metrics, long intervalMillis) {
        if (intervalMillis <= 0) {
            throw new IllegalArgumentException("athena.reliable-message.patrol.interval 必须大于 0：" + intervalMillis);
        }
        this.patrol = patrol;
        this.metrics = metrics;
        this.intervalMillis = intervalMillis;
    }

    @Override
    public void start() {
        executor.scheduleWithFixedDelay(this::inspectSafely, intervalMillis, intervalMillis,
                TimeUnit.MILLISECONDS);
        metrics.recordNextRunAt(Instant.now().plusMillis(intervalMillis));
        running = true;
        log.info("outbox 补偿巡检已启动，间隔 {} ms", intervalMillis);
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
    void inspectSafely() {
        long startNanos = System.nanoTime();
        try {
            patrol.inspectOnce();
        } catch (Exception e) {
            metrics.recordFailure();
            log.error("outbox 巡检失败（表未建或数据库不可用时会持续出现）：{}", e.getMessage(), e);
        } finally {
            // 用 nanoTime：currentTimeMillis 会被 NTP 校时拉回去，算出负数
            metrics.recordRunMillis(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos));
            // 心跳：这一轮真跑完了，与成功失败无关
            metrics.recordRun();
            // 失败轮也要写：否则 nextRunAt 停在过去，看起来像巡检死了
            metrics.recordNextRunAt(Instant.now().plusMillis(intervalMillis));
        }
    }
}
