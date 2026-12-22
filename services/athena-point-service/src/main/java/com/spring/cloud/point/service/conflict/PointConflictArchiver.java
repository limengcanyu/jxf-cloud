package com.spring.cloud.point.service.conflict;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * 冲突明细归档：只留近期窗口，窗口外的行分批删掉。
 *
 * <p>与 {@code stock_deduct} 归档的语义差别要说清：那边删掉的键等于不再去重，删早了会重复扣减；
 * 这里删掉的只是旁路证据，幂等仍由 {@code uk_deduct_no}/{@code uk_adjust_no}/{@code uk_message_id} 保证，
 * 所以窗口可以更长、风险更低。</p>
 *
 * <p>分批删而不是一条 DELETE 删到底：不带 LIMIT 的删除会锁住大范围行，长事务把从库延迟与 binlog 一起推高。</p>
 */
@Slf4j
public class PointConflictArchiver {

    private static final String TABLE = "point_idempotency_conflict";

    private static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");

    private final JdbcTemplate jdbcTemplate;

    private final int batchSize;

    private final int maxBatches;

    private final PointConflictArchiveMetrics metrics;

    public PointConflictArchiver(JdbcTemplate jdbcTemplate, int batchSize, int maxBatches,
                                 PointConflictArchiveMetrics metrics) {
        if (batchSize <= 0) {
            throw new IllegalArgumentException("athena.point.conflict-archive.batch-size 必须大于 0：" + batchSize);
        }
        if (maxBatches <= 0) {
            throw new IllegalArgumentException("athena.point.conflict-archive.max-batches 必须大于 0：" + maxBatches);
        }
        this.jdbcTemplate = jdbcTemplate;
        this.batchSize = batchSize;
        this.maxBatches = maxBatches;
        this.metrics = metrics;
    }

    /**
     * 删掉 {@code created_at < cutoff} 的行，返回本次删除总数。
     *
     * <p>{@code ORDER BY id} 让每批从最老的开始删（{@code id} 自增，与时间同向）；
     * 删不满一批说明窗口外已经清完，提前结束，不必跑满 {@code max-batches}。</p>
     */
    public int archiveOnce(Instant cutoff) {
        LocalDateTime boundary = LocalDateTime.ofInstant(cutoff, ZONE);
        int total = 0;
        for (int round = 0; round < maxBatches; round++) {
            int deleted = jdbcTemplate.update("DELETE FROM " + TABLE
                    + " WHERE created_at < ? ORDER BY id LIMIT " + batchSize, boundary);
            total += deleted;
            if (deleted < batchSize) {
                break;
            }
        }
        if (total > 0) {
            log.info("冲突明细归档完成：cutoff={}, deleted={}", boundary, total);
        }
        metrics.recordDeleted(total);
        metrics.updateRows(countRows());
        return total;
    }

    /**
     * 精确行数，每轮只查一次；不能放进 Gauge 的 supplier，否则每次抓取都要扫一遍索引。
     */
    private long countRows() {
        Long count = jdbcTemplate.queryForObject("SELECT COUNT(*) FROM " + TABLE, Long.class);
        return count == null ? 0L : count;
    }
}
