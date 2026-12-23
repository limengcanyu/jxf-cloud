package com.spring.cloud.stock.service.reconcile;

import java.time.Duration;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.SmartLifecycle;

/**
 * 对账定时器：单线程按 {@code interval} 跑一轮。与积分对账、归档任务同一套写法——
 * 不依赖 {@code @EnableScheduling}，单轮异常只记日志，不让一次数据库抖动把任务打死。
 */
@Slf4j
public class StockReconcileScheduler implements SmartLifecycle {

    private final StockReconciler reconciler;

    private final Duration interval;

    private final long intervalMillis;

    private final ScheduledExecutorService executor = Executors.newSingleThreadScheduledExecutor(runnable -> {
        Thread thread = new Thread(runnable, "athena-stock-reconciler");
        thread.setDaemon(true);
        return thread;
    });

    private volatile boolean running;

    public StockReconcileScheduler(StockReconciler reconciler, Duration interval) {
        long millis = interval.toMillis();
        if (millis <= 0) {
            throw new IllegalArgumentException("athena.stock.reconcile.interval 必须大于 0：" + interval);
        }
        this.reconciler = reconciler;
        this.interval = interval;
        this.intervalMillis = millis;
    }

    @Override
    public void start() {
        executor.scheduleWithFixedDelay(this::reconcileSafely, intervalMillis, intervalMillis,
                TimeUnit.MILLISECONDS);
        running = true;
        log.info("库存对账已启动，间隔 {}", interval);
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
    void reconcileSafely() {
        try {
            reconciler.reconcileOnce();
        } catch (Exception e) {
            log.error("库存对账失败（表未建或数据库不可用时会持续出现）：{}", e.getMessage(), e);
        }
    }
}
