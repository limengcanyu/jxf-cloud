package com.spring.cloud.stock.service.archive;

import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.regex.Pattern;

/**
 * 调整凭据归档：只保留窗口内的盘点凭据，窗口外的行分批删掉。
 *
 * <p>删掉的 {@code adjust_no} 等于删掉幂等键，但这里和扣减不一样：`targetCount` 的语义是
 * 「盘出来就是这个数」，同号重放还是置成同一个数，不会像扣减那样多扣一次。代价只是审计上
 * 多一笔账本行（见 {@code docs/design/stock-adjust-archive.md} 第 4.2 节）。</p>
 *
 * <p>分批删而不是一条 DELETE 删到底：不带 LIMIT 的删除会锁住大范围行，长事务把从库延迟和
 * binlog 一起推高。单轮最多删 {@code maxBatches × batchSize} 行，积压再大也分摊到多轮里消化。</p>
 */
@Slf4j
public class StockAdjustArchiver {

    private static final String DEFAULT_TABLE = "stock_adjust";

    private static final Pattern SAFE_TABLE = Pattern.compile("[A-Za-z0-9_]+");

    private final JdbcTemplate jdbcTemplate;

    private final String table;

    private final int batchSize;

    private final int maxBatches;

    private final StockAdjustArchiveMetrics metrics;

    public StockAdjustArchiver(JdbcTemplate jdbcTemplate, int batchSize, int maxBatches,
                               StockAdjustArchiveMetrics metrics) {
        this(jdbcTemplate, DEFAULT_TABLE, batchSize, maxBatches, metrics);
    }

    StockAdjustArchiver(JdbcTemplate jdbcTemplate, String table, int batchSize, int maxBatches,
                        StockAdjustArchiveMetrics metrics) {
        if (batchSize <= 0) {
            throw new IllegalArgumentException("athena.stock.adjust-archive.batch-size 必须大于 0：" + batchSize);
        }
        if (maxBatches <= 0) {
            throw new IllegalArgumentException("athena.stock.adjust-archive.max-batches 必须大于 0：" + maxBatches);
        }
        if (table == null || !SAFE_TABLE.matcher(table).matches()) {
            throw new IllegalArgumentException("表名只允许字母、数字和下划线：" + table);
        }
        this.jdbcTemplate = jdbcTemplate;
        this.table = table;
        this.batchSize = batchSize;
        this.maxBatches = maxBatches;
        this.metrics = metrics;
    }

    /**
     * 删掉 {@code created_at < cutoff} 的行，返回本次删除总数。
     *
     * <p>删不满一批说明窗口外已经清完，提前结束，不必跑满 {@code maxBatches} 轮。</p>
     */
    public int archiveOnce(Instant cutoff) {
        int total = 0;
        for (int round = 0; round < maxBatches; round++) {
            int deleted = jdbcTemplate.update("DELETE FROM " + table + " WHERE created_at < ? LIMIT " + batchSize,
                    Timestamp.from(cutoff));
            total += deleted;
            if (deleted < batchSize) {
                break;
            }
        }
        if (total > 0) {
            log.info("库存调整凭据归档完成：table={}, cutoff={}, deleted={}", table, cutoff, total);
        }
        metrics.recordDeleted(total);
        metrics.updateRows(countRows());
        return total;
    }

    /**
     * 精确行数，每轮只查一次。InnoDB 的 {@code COUNT(*)} 要扫索引，所以不能放进 Gauge 的 supplier
     * （每次抓取都算一遍），改成一轮采样一次。
     */
    private long countRows() {
        Long count = jdbcTemplate.queryForObject("SELECT COUNT(*) FROM " + table, Long.class);
        return count == null ? 0L : count;
    }
}
