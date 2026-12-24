package com.spring.cloud.stock.service.reconcile;

import java.time.Duration;
import java.util.concurrent.locks.ReentrantLock;
import lombok.extern.slf4j.Slf4j;

/**
 * 「跑一轮库存对账」的唯一入口：定时器与 {@code GET /stock/reconciler} 都走这里。
 *
 * <p>为什么要收在一处：库存对账是<b>四次全表扫描</b>，调度与端点撞上就是八条全表 SQL 并发打同一个库，
 * 而且两次结果会互相覆盖 {@code athena.stock.reconcile.last.mismatch} 与累计 Counter——诊断时看到的数
 * 是两次混杂的。用 {@link ReentrantLock#tryLock()} 串行化：已有轮次在跑时另一侧直接拿到
 * {@code skipped=true}，不排队、不等待（见 stock-reconciler-last-round.md 第 7 节）。</p>
 *
 * <p>两条路径的差别只有一个：<b>调度轮写缓存，现查不写</b>。告警只由调度驱动，手工点一次把现场挤掉，
 * 正好毁掉缓存想保护的东西。失败的处理也不同——调度轮记一条 {@code success=false} 的缓存（库存侧
 * 没有 failed 计数，这是唯一痕迹），现查轮把异常原样抛给调用方，由端点层决定状态码。</p>
 */
@Slf4j
public class StockReconcileRunner {

    private final StockReconciler reconciler;

    private final StockReconcileRounds rounds;

    /**
     * 包内可见：测试直接占用它来构造「有一轮正在跑」的确定性场景。
     */
    final ReentrantLock roundLock = new ReentrantLock();

    public StockReconcileRunner(StockReconciler reconciler, StockReconcileRounds rounds) {
        this.reconciler = reconciler;
        this.rounds = rounds;
    }

    /**
     * 定时器跑的一轮：成功与失败都记进缓存，异常只记日志不抛出。
     *
     * @return 本轮结果；被锁挡下时 {@code skipped=true} 且不写缓存（那不是一轮，没有结论）
     */
    public RunResult runScheduled() {
        if (!roundLock.tryLock()) {
            log.info("已有库存对账轮次在跑，本次调度跳过");
            return RunResult.skip();
        }
        long start = System.nanoTime();
        try {
            StockReconcileReport report = reconciler.reconcileOnce();
            long elapsed = elapsedMillis(start);
            rounds.record(report, elapsed);
            return new RunResult(false, true, report.total(), report, elapsed);
        } catch (Exception e) {
            long elapsed = elapsedMillis(start);
            String message = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
            log.error("库存对账失败（表未建或数据库不可用时会持续出现）：{}", message, e);
            rounds.recordFailure(message, elapsed);
            reconciler.recordFailure();
            return new RunResult(false, false, 0, null, elapsed);
        } finally {
            roundLock.unlock();
        }
    }

    /**
     * 端点现查的一轮：不写缓存，异常原样抛出（表没建、库连不上要让人看见，不是静默成一份空报告）。
     *
     * @return 本轮结果；被锁挡下时 {@code skipped=true}
     */
    public RunResult runLive() {
        if (!roundLock.tryLock()) {
            log.info("已有库存对账轮次在跑，本次现查跳过");
            return RunResult.skip();
        }
        long start = System.nanoTime();
        try {
            StockReconcileReport report = reconciler.reconcileOnce();
            return new RunResult(false, true, report.total(), report, elapsedMillis(start));
        } finally {
            roundLock.unlock();
        }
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
     * 单轮结果。
     *
     * @param skipped        是否因已有轮次在跑而跳过
     * @param success        是否成功跑完（false 表示没结论）
     * @param total          本轮不一致条数
     * @param report         本轮结果，跳过或失败时为 {@code null}
     * @param durationMillis 本轮墙钟耗时（毫秒）
     */
    public record RunResult(boolean skipped, boolean success, int total, StockReconcileReport report,
                            long durationMillis) {

        /**
         * 被锁挡下。
         */
        public static RunResult skip() {
            return new RunResult(true, false, 0, null, 0);
        }
    }
}
