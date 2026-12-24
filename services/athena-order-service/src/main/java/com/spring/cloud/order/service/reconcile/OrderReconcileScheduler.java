package com.spring.cloud.order.service.reconcile;

import lombok.extern.slf4j.Slf4j;
import org.springframework.context.SmartLifecycle;

import java.time.Duration;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantLock;

/**
 * 履约对账定时器：单线程按 {@code interval} 跑一轮。与库存对账、归档任务同一套写法——
 * 不依赖 {@code @EnableScheduling}，单轮异常只记日志，不让一次下游抖动把任务打死。
 *
 * <p>调度线程与 {@code GET /order/reconciler} 都会调 {@link #runOnce()}，
 * 用 {@link #roundLock} 串行化：已有轮次在跑时另一侧拿到 {@code skipped=true}，不排队。</p>
 *
 * <p>每跑完一轮（成功或失败）都往 {@link OrderReconcileRounds} 记一条——告警响之后值班要看的
 * 是「那一轮查到了什么」，现查给不出这个答案（见 reconcile-last-round.md）。被锁跳过的不记：
 * 那不是一轮，没有结论。</p>
 */
@Slf4j
public class OrderReconcileScheduler implements SmartLifecycle {

    private final OrderReconciler reconciler;

    private final OrderReconcileRounds rounds;

    private final Duration interval;

    private final int limit;

    private final OrderReconcileSweep sweep;

    private final long intervalMillis;

    /**
     * 包内可见：测试直接占用它来构造「有一轮正在跑」的确定性场景。
     */
    final ReentrantLock roundLock = new ReentrantLock();

    private final AtomicLong nextRunEpochMilli = new AtomicLong();

    private final AtomicInteger lastTotal = new AtomicInteger();

    private final ScheduledExecutorService executor = Executors.newSingleThreadScheduledExecutor(runnable -> {
        Thread thread = new Thread(runnable, "athena-order-reconciler");
        thread.setDaemon(true);
        return thread;
    });

    private volatile boolean running;

    public OrderReconcileScheduler(OrderReconciler reconciler, OrderReconcileRounds rounds, Duration interval,
                                   int limit) {
        this(reconciler, rounds, new OrderReconcileSweep(), interval, limit);
    }

    public OrderReconcileScheduler(OrderReconciler reconciler, OrderReconcileRounds rounds,
                                   OrderReconcileSweep sweep, Duration interval, int limit) {
        long millis = interval.toMillis();
        if (millis <= 0) {
            throw new IllegalArgumentException("athena.order.reconcile.interval 必须大于 0：" + interval);
        }
        this.reconciler = reconciler;
        this.rounds = rounds;
        this.interval = interval;
        this.intervalMillis = millis;
        this.limit = limit;
        this.sweep = sweep == null ? new OrderReconcileSweep() : sweep;
    }

    @Override
    public void start() {
        executor.scheduleWithFixedDelay(this::reconcileSafely, intervalMillis, intervalMillis,
                TimeUnit.MILLISECONDS);
        running = true;
        log.info("订单履约对账已启动，间隔 {} ms，每轮扫 {} 笔", intervalMillis, limit);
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
     * 跑一轮，异常只记录不抛出。
     */
    void reconcileSafely() {
        runOnce();
    }

    /**
     * 跑一轮并返回结果，定时线程与端点共用。
     *
     * <p>失败轮也必须排下一轮，否则任务一直报错时 {@code nextRunAt} 会停在过去，看起来像「任务死了」。</p>
     */
    RunResult runOnce() {
        if (!roundLock.tryLock()) {
            log.info("已有履约对账轮次在跑，本次跳过");
            return RunResult.skip();
        }
        long start = System.nanoTime();
        try {
            OrderReconcileReport report = reconciler.reconcileOnce(limit, sweep.fromId());
            sweep.advance(report, pageSize());
            lastTotal.set(report.total());
            long elapsed = elapsedMillis(start);
            rounds.record(report, elapsed);
            return new RunResult(false, true, report.total(), report, elapsed);
        } catch (Exception e) {
            lastTotal.set(0);
            reconciler.recordFailure();
            log.error("订单履约对账失败（库存服务不可用或降级时会持续出现）：{}", e.getMessage(), e);
            long elapsed = elapsedMillis(start);
            rounds.recordFailure(e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage(), elapsed);
            return new RunResult(false, false, 0, null, elapsed);
        } finally {
            nextRunEpochMilli.set(System.currentTimeMillis() + intervalMillis);
            roundLock.unlock();
        }
    }

    /**
     * 最近一轮的不一致条数（失败为 0）。
     */
    public int lastTotal() {
        return lastTotal.get();
    }

    /**
     * 下一轮从哪个 id 往下扫；{@code null} 表示从最新开始（开局或一圈扫完）。
     */
    public Integer sweepFromId() {
        return sweep.fromId();
    }

    private int pageSize() {
        return Math.max(1, Math.min(limit, OrderReconciler.MAX_LIMIT));
    }

    /**
     * 预计下一轮的时间戳（毫秒），0 表示还没跑过。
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

    /**
     * 定时间隔，端点回显用。
     */
    public Duration interval() {
        return interval;
    }

    private static long elapsedMillis(long startNanos) {
        return Duration.ofNanos(System.nanoTime() - startNanos).toMillis();
    }

    /**
     * 单轮结果。
     *
     * @param skipped        是否因已有轮次在跑而跳过
     * @param success        是否成功跑完（false 表示没结论）
     * @param total          本轮不一致条数
     * @param report         本轮结果，跳过或失败时为 {@code null}
     * @param durationMillis 本轮墙钟耗时（毫秒）
     */
    public record RunResult(boolean skipped, boolean success, int total, OrderReconcileReport report,
                            long durationMillis) {

        /**
         * 被锁挡下。
         */
        public static RunResult skip() {
            return new RunResult(true, false, 0, null, 0);
        }
    }
}
