package com.spring.cloud.stock.service.archive;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;

import java.util.concurrent.atomic.AtomicLong;

/**
 * 归档指标：
 * <ul>
 *   <li>{@code athena.stock.deduct.archive{result=deleted|failed}} —— 累计删除行数 / 失败轮数；</li>
 *   <li>{@code athena.stock.deduct.rows} —— 幂等表当前行数，每轮归档后采样一次；</li>
 *   <li>{@code athena.stock.deduct.archive.duration} —— 最近一轮归档耗时（秒）。</li>
 * </ul>
 *
 * <p>为什么要暴露行数：归档删了多少是「过程」，表有多大才是「结果」。行数只增不减通常意味着
 * 调用方每次都用新键（幂等键用错），这时候删得再多也追不上写入。</p>
 */
public class StockDeductArchiveMetrics {

    private final Counter deleted;

    private final Counter failed;

    private final AtomicLong rows = new AtomicLong();

    private final AtomicLong lastRunMillis = new AtomicLong();

    public StockDeductArchiveMetrics(MeterRegistry registry) {
        this.deleted = Counter.builder("athena.stock.deduct.archive")
                .tag("result", "deleted")
                .description("库存幂等表归档累计删除行数")
                .register(registry);
        this.failed = Counter.builder("athena.stock.deduct.archive")
                .tag("result", "failed")
                .description("库存幂等表归档失败轮数")
                .register(registry);
        Gauge.builder("athena.stock.deduct.rows", rows, AtomicLong::doubleValue)
                .description("库存幂等表当前行数（每轮归档后采样）")
                .register(registry);
        Gauge.builder("athena.stock.deduct.archive.duration", lastRunMillis, value -> value.get() / 1000.0)
                .baseUnit("seconds")
                .description("库存幂等表归档最近一轮耗时")
                .register(registry);
    }

    /**
     * 记录一轮删掉的行数。
     */
    void recordDeleted(int count) {
        if (count > 0) {
            deleted.increment(count);
        }
    }

    /**
     * 记录一轮失败。失败也计数，否则「删不动」在监控上看不出来。
     */
    void recordFailure() {
        failed.increment();
    }

    /**
     * 采样当前行数。
     */
    void updateRows(long count) {
        rows.set(count);
    }

    Counter deletedCounter() {
        return deleted;
    }

    Counter failedCounter() {
        return failed;
    }

    long rows() {
        return rows.get();
    }

    /**
     * 记录最近一轮耗时（毫秒）；Gauge 读数除以 1000 暴露成秒，别把毫秒数当秒报出去。
     */
    void updateLastRunMillis(long millis) {
        lastRunMillis.set(Math.max(millis, 0L));
    }

    /**
     * 累计删除行数，管理端点用。
     */
    long deletedRows() {
        return (long) deleted.count();
    }

    /**
     * 失败轮数，管理端点用。
     */
    long failedRounds() {
        return (long) failed.count();
    }

    /**
     * 最近一轮耗时（毫秒），一次都没跑过时为 0。
     */
    long lastRunMillis() {
        return lastRunMillis.get();
    }
}
