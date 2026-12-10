package com.spring.cloud.common.message.consumer;

import lombok.extern.slf4j.Slf4j;
import org.springframework.context.SmartLifecycle;

import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * 归档定时器：单线程按 {@code interval} 跑一次 {@link ConsumedMessageArchiver#archiveOnce(Instant)}。
 * <p>
 * 与 {@code OutboxDispatchScheduler} 一样不依赖 {@code @EnableScheduling}；单轮异常只记日志，
 * 不让线程死掉，否则一次数据库抖动就要重启服务才能恢复归档。
 */
@Slf4j
public class ConsumedMessageArchiveScheduler implements SmartLifecycle {

    private final ConsumedMessageArchiver archiver;

    private final Duration retention;

    private final long intervalMillis;

    private final ScheduledExecutorService executor = Executors.newSingleThreadScheduledExecutor(runnable -> {
        Thread thread = new Thread(runnable, "athena-consumed-archiver");
        thread.setDaemon(true);
        return thread;
    });

    private volatile boolean running;

    public ConsumedMessageArchiveScheduler(ConsumedMessageArchiver archiver, Duration retention, long intervalMillis) {
        this.archiver = archiver;
        this.retention = retention;
        this.intervalMillis = intervalMillis;
    }

    @Override
    public void start() {
        executor.scheduleWithFixedDelay(this::archiveSafely, intervalMillis, intervalMillis,
                TimeUnit.MILLISECONDS);
        running = true;
        log.info("消费去重表归档已启动，保留 {}，间隔 {} ms", retention, intervalMillis);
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
            log.error("消费去重表归档失败（表未建或数据库不可用时会持续出现）：{}", e.getMessage(), e);
        }
    }
}
