package com.spring.cloud.stock.service.archive;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;

import java.util.concurrent.atomic.AtomicLong;

/**
 * 账本归档指标：
 * <ul>
 *   <li>{@code athena.stock.ledger.archive{result=deleted|failed}} —— 累计删除行数 / 失败轮数；</li>
 *   <li>{@code athena.stock.ledger.rows} —— 账本当前行数，每轮归档后采样一次；</li>
 *   <li>{@code athena.stock.ledger.archive.duration} —— 最近一轮归档耗时（秒）。</li>
 * </ul>
 *
 * <p>刻意不配套「表增长」告警：账本按设计每个商品至少留一行，商品数涨行数就涨，
 * 拿行数报警只会变成噪音。行数仍然暴露，用来回答「删得动吗」。</p>
 */
public class StockLedgerArchiveMetrics {

    private final Counter deleted;

    private final Counter failed;

    private final AtomicLong rows = new AtomicLong();

    private final AtomicLong lastRunMillis = new AtomicLong();

    public StockLedgerArchiveMetrics(MeterRegistry registry) {
        this.deleted = Counter.builder("athena.stock.ledger.archive")
                .tag("result", "deleted")
                .description("库存账本归档累计删除行数")
                .register(registry);
        this.failed = Counter.builder("athena.stock.ledger.archive")
                .tag("result", "failed")
                .description("库存账本归档失败轮数")
                .register(registry);
        Gauge.builder("athena.stock.ledger.rows", rows, AtomicLong::doubleValue)
                .description("库存账本当前行数（每轮归档后采样）")
                .register(registry);
        Gauge.builder("athena.stock.ledger.archive.duration", lastRunMillis, value -> value.get() / 1000.0)
                .baseUnit("seconds")
                .description("库存账本归档最近一轮耗时")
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

    /**
     * 记录最近一轮耗时（毫秒）；Gauge 读数除以 1000 暴露成秒。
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

    /**
     * 当前采样到的行数。
     */
    long rows() {
        return rows.get();
    }

    Counter deletedCounter() {
        return deleted;
    }

    Counter failedCounter() {
        return failed;
    }
}
