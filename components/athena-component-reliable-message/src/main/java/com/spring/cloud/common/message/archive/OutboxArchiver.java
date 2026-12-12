package com.spring.cloud.common.message.archive;

import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.regex.Pattern;

/**
 * outbox 表归档：删掉已经投递成功且超过保留窗口的 {@code SENT} 行。
 * <p>
 * 只删 {@code SENT}：{@code PENDING} 还没投出去、{@code SENDING} 正在别人手里（或已僵死待回收）、
 * {@code FAILED} 是死信要留给人工看——删掉就再也查不出「哪条消息什么时候因为什么失败」。
 * <p>
 * 分批删而不是一条 DELETE 删到底：不带 LIMIT 的删除会锁住大范围行，长事务把从库延迟和 binlog
 * 一起推高。单轮最多删 {@code maxBatches × batchLimit} 行，积压再大也分摊到多轮里消化。
 */
@Slf4j
public class OutboxArchiver {

    private static final Pattern SAFE_TABLE_NAME = Pattern.compile("[A-Za-z0-9_]+");

    private final JdbcTemplate jdbcTemplate;

    private final String table;

    private final int batchLimit;

    private final int maxBatches;

    public OutboxArchiver(JdbcTemplate jdbcTemplate, String table, int batchLimit, int maxBatches) {
        if (batchLimit <= 0) {
            throw new IllegalArgumentException(
                    "athena.reliable-message.outbox-archive.batch-limit 必须大于 0：" + batchLimit);
        }
        if (maxBatches <= 0) {
            throw new IllegalArgumentException(
                    "athena.reliable-message.outbox-archive.max-batches 必须大于 0：" + maxBatches);
        }
        if (table == null || !SAFE_TABLE_NAME.matcher(table).matches()) {
            throw new IllegalArgumentException("athena.reliable-message.outbox-table 不合法：" + table);
        }
        this.jdbcTemplate = jdbcTemplate;
        this.table = table;
        this.batchLimit = batchLimit;
        this.maxBatches = maxBatches;
    }

    /**
     * 删掉 {@code status = 'SENT' AND updated_at < cutoff} 的行，返回本次删除总数。
     * <p>
     * 删不满一批说明窗口外已经清完，提前结束，不必跑满 {@code maxBatches} 轮。
     */
    public int archiveOnce(Instant cutoff) {
        int total = 0;
        for (int round = 0; round < maxBatches; round++) {
            int deleted = jdbcTemplate.update("DELETE FROM " + table
                            + " WHERE status = 'SENT' AND updated_at < ? LIMIT " + batchLimit,
                    Timestamp.from(cutoff));
            total += deleted;
            if (deleted < batchLimit) {
                break;
            }
        }
        if (total > 0) {
            log.info("outbox 表归档完成：table={}, cutoff={}, deleted={}", table, cutoff, total);
        }
        return total;
    }

    /**
     * 表当前行数，每轮归档后采样一次给 Gauge 用。
     * <p>
     * 不放进 Gauge 的 supplier：{@code COUNT(*)} 要扫索引，每次抓取都算一遍不划算。
     */
    public long rowCount() {
        Long rows = jdbcTemplate.queryForObject("SELECT COUNT(*) FROM " + table, Long.class);
        return rows == null ? 0L : rows;
    }
}
