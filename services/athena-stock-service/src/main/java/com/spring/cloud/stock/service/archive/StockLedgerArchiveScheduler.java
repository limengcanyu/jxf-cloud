package com.spring.cloud.stock.service.archive;

import com.spring.cloud.stock.service.StockTimes;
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
 * 账本归档定时器：单线程按 {@code interval} 跑一轮。与幂等表归档同一套写法——
 * 不依赖 {@code @EnableScheduling}，单轮异常只记日志，不让一次数据库抖动把任务打死。
 *
 * <p>调度线程与 {@code /actuator/stock-ledger-archive} 的触发线程都会调 {@link #runOnce()}，
 * 用 {@link #roundLock} 串行化：已有轮次在跑时另一侧拿到 {@code skipped=true}，不排队。</p>
 */
@Slf4j
public class StockLedgerArchiveScheduler implements SmartLifecycle {

    /**
     * 保留窗口的下限：账本是审计材料，比一周还短的窗口基本可以断定是配置写错。
     */
    private static final Duration MIN_RETENTION = Duration.ofDays(7);

    private final StockLedgerArchiver archiver;

    private final StockLedgerArchiveMetrics metrics;

    private final Duration retention;

    private final long intervalMillis;

    /**
     * 包内可见：测试直接占用它来构造「有一轮正在跑」的确定性场景。
     */
    final ReentrantLock roundLock = new ReentrantLock();

    /**
     * 预计下一次运行的时间戳（毫秒），0 表示一次都没跑过。
     */
    private final AtomicLong nextRunEpochMilli = new AtomicLong();

    /**
     * 最近一轮删除的行数；整轮失败时为 0。
     */
    private final AtomicInteger lastDeleted = new AtomicInteger();

    private final ScheduledExecutorService executor = Executors.newSingleThreadScheduledExecutor(runnable -> {
        Thread thread = new Thread(runnable, "athena-stock-ledger-archiver");
        thread.setDaemon(true);
        return thread;
    });

    private volatile boolean running;

    public StockLedgerArchiveScheduler(StockLedgerArchiver archiver, StockLedgerArchiveMetrics metrics,
                                       Duration retention, Duration interval) {
        if (retention == null || retention.compareTo(MIN_RETENTION) < 0) {
            throw new IllegalArgumentException(
                    "athena.stock.ledger-archive.retention 不能短于 " + MIN_RETENTION + "：" + retention);
        }
        long millis = interval.toMillis();
        if (millis <= 0) {
            throw new IllegalArgumentException("athena.stock.ledger-archive.interval 必须大于 0：" + interval);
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
        log.info("库存账本归档已启动，保留 {}，间隔 {} ms", retention, intervalMillis);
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
        runOnce();
    }

    /**
     * 跑一轮并返回结果，定时线程与手动触发共用。
     *
     * <p>{@code nextRunAt} 在 {@code finally} 里写：失败轮也必须排下一轮，否则任务一直报错时这个时间
     * 会停在过去，看起来像「任务死了」而不是「任务在报错」。</p>
     */
    RunResult runOnce() {
        if (!roundLock.tryLock()) {
            log.info("已有账本归档轮次在跑，本次跳过");
            return RunResult.skip();
        }
        long start = System.nanoTime();
        try {
            int deleted = archiver.archiveOnce(StockTimes.now().minus(retention));
            lastDeleted.set(deleted);
            return RunResult.of(true, deleted, elapsedMillis(start));
        } catch (Exception e) {
            lastDeleted.set(0);
            metrics.recordFailure();
            log.error("库存账本归档失败（表未建或数据库不可用时会持续出现）：{}", e.getMessage(), e);
            return RunResult.of(false, 0, elapsedMillis(start));
        } finally {
            metrics.updateLastRunMillis(elapsedMillis(start));
            nextRunEpochMilli.set(System.currentTimeMillis() + intervalMillis);
            roundLock.unlock();
        }
    }

    /**
     * 最近一轮删除的行数（整轮失败为 0）。
     */
    public int lastDeleted() {
        return lastDeleted.get();
    }

    /**
     * 最近一轮因「对账点名过」而放过的行数。
     */
    public int lastProtected() {
        return archiver.lastProtected();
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
     * @param deleted        本轮删除的行数
     * @param durationMillis 本轮墙钟耗时（毫秒），跳过时为 0
     */
    public record RunResult(boolean skipped, boolean success, int deleted, long durationMillis) {

        /**
         * 被锁挡下。
         */
        public static RunResult skip() {
            return new RunResult(true, false, 0, 0);
        }

        /**
         * 跑完一轮。
         */
        public static RunResult of(boolean success, int deleted, long durationMillis) {
            return new RunResult(false, success, deleted, durationMillis);
        }
    }
}
