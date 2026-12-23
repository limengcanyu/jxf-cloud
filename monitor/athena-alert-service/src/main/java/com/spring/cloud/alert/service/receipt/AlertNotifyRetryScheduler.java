package com.spring.cloud.alert.service.receipt;

import java.time.Duration;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.SmartLifecycle;

/**
 * 重投定时器：单线程按 {@code interval} 跑一轮。不依赖 {@code @EnableScheduling}，
 * 单轮异常只记日志，不让一次数据库抖动把任务打死。
 *
 * <p>锁在 {@link AlertNotifyRetryService} 里：定时线程与手工触发共用同一把，
 * 撞上时后来者拿到 {@code skipped}，这里只负责排下一轮与暴露「下一轮什么时候跑」。</p>
 */
@Slf4j
public class AlertNotifyRetryScheduler implements SmartLifecycle {

    private final AlertNotifyRetryService service;

    private final long intervalMillis;

    /**
     * 预计下一次运行的时间戳（毫秒），0 表示一次都没跑过。
     */
    private final AtomicLong nextRunEpochMilli = new AtomicLong();

    private final ScheduledExecutorService executor = Executors.newSingleThreadScheduledExecutor(runnable -> {
        Thread thread = new Thread(runnable, "athena-alert-notify-retry");
        thread.setDaemon(true);
        return thread;
    });

    private volatile boolean running;

    public AlertNotifyRetryScheduler(AlertNotifyRetryService service, Duration interval) {
        long millis = interval == null ? 0 : interval.toMillis();
        if (millis <= 0) {
            throw new IllegalArgumentException("athena.alert.notify.retry.interval 必须大于 0：" + interval);
        }
        this.service = service;
        this.intervalMillis = millis;
    }

    @Override
    public void start() {
        executor.scheduleWithFixedDelay(this::runOnce, intervalMillis, intervalMillis, TimeUnit.MILLISECONDS);
        running = true;
        log.info("告警通知重投已启动，间隔 {} ms", intervalMillis);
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
    AlertNotifyRetryService.RunResult runOnce() {
        try {
            return service.runOnce();
        } finally {
            nextRunEpochMilli.set(System.currentTimeMillis() + intervalMillis);
        }
    }

    public long nextRunEpochMilli() {
        return nextRunEpochMilli.get();
    }

    public long intervalMillis() {
        return intervalMillis;
    }
}
