package com.spring.cloud.common.message.core;

import lombok.extern.slf4j.Slf4j;
import org.springframework.context.SmartLifecycle;

import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * 投递定时器：一个实例一个线程，按 {@code dispatch-interval} 跑 {@link OutboxDispatcher#dispatchOnce()}。
 * <p>
 * 不依赖 {@code @EnableScheduling}，避免组件把全局调度开关强加给宿主服务；
 * 单轮异常只记日志，不让线程死掉，否则一次数据库抖动就要重启服务才能恢复。
 */
@Slf4j
public class OutboxDispatchScheduler implements SmartLifecycle {

    private final OutboxDispatcher dispatcher;

    private final long intervalMillis;

    private final ScheduledExecutorService executor = Executors.newSingleThreadScheduledExecutor(runnable -> {
        Thread thread = new Thread(runnable, "athena-outbox-dispatcher");
        thread.setDaemon(true);
        return thread;
    });

    private volatile boolean running;

    public OutboxDispatchScheduler(OutboxDispatcher dispatcher, long intervalMillis) {
        this.dispatcher = dispatcher;
        this.intervalMillis = intervalMillis;
    }

    @Override
    public void start() {
        executor.scheduleWithFixedDelay(this::dispatchSafely, intervalMillis, intervalMillis, TimeUnit.MILLISECONDS);
        running = true;
        log.info("本地消息投递已启动，间隔 {} ms", intervalMillis);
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
     * 单轮投递，异常只记录不抛出；包可见，测试可直接驱动。
     */
    void dispatchSafely() {
        try {
            dispatcher.dispatchOnce();
        } catch (Exception e) {
            log.error("本地消息投递轮次失败（表未建或数据库不可用时会持续出现）：{}", e.getMessage(), e);
        }
    }
}
