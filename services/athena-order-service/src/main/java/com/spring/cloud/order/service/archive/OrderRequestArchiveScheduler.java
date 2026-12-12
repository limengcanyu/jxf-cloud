package com.spring.cloud.order.service.archive;

import lombok.extern.slf4j.Slf4j;
import org.springframework.context.SmartLifecycle;

import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * 归档定时器：单线程按 {@code interval} 跑一轮。与积分过期、库存归档同一套写法——
 * 不依赖 {@code @EnableScheduling}，单轮异常只记日志，不让一次数据库抖动把任务打死。
 */
@Slf4j
public class OrderRequestArchiveScheduler implements SmartLifecycle {

    /**
     * 保留窗口的下限：比一天还短的窗口基本可以断定是配置写错。
     */
    private static final Duration MIN_RETENTION = Duration.ofDays(1);

    private final OrderRequestArchiver archiver;

    private final OrderRequestArchiveMetrics metrics;

    private final Duration retention;

    private final long intervalMillis;

    private final ScheduledExecutorService executor = Executors.newSingleThreadScheduledExecutor(runnable -> {
        Thread thread = new Thread(runnable, "athena-order-request-archiver");
        thread.setDaemon(true);
        return thread;
    });

    private volatile boolean running;

    public OrderRequestArchiveScheduler(OrderRequestArchiver archiver, OrderRequestArchiveMetrics metrics,
                                        Duration retention, Duration interval) {
        if (retention == null || retention.compareTo(MIN_RETENTION) < 0) {
            throw new IllegalArgumentException(
                    "athena.order.request-archive.retention 不能短于 " + MIN_RETENTION + "：" + retention);
        }
        long millis = interval.toMillis();
        if (millis <= 0) {
            throw new IllegalArgumentException(
                    "athena.order.request-archive.interval 必须大于 0：" + interval);
        }
        this.archiver = archiver;
        this.metrics = metrics;
        this.retention = retention;
        this.intervalMillis = millis;
    }

    @Override
    public void start() {
        executor.scheduleWithFixedDelay(this::archiveSafely, intervalMillis, intervalMillis,
                TimeUnit.MILLISECONDS);
        running = true;
        log.info("下单幂等表归档已启动，保留 {}，间隔 {} ms", retention, intervalMillis);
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
            archiver.archiveOnce(Instant.now().minus(retention));
        } catch (Exception e) {
            metrics.recordFailure();
            log.error("下单幂等表归档失败（表未建或数据库不可用时会持续出现）：{}", e.getMessage(), e);
        }
    }
}
