package com.spring.cloud.common.message.consumer;

import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;

import java.sql.Timestamp;
import java.time.Instant;

/**
 * 消费去重表归档：只保留近期窗口，窗口外的行分批删掉。
 * <p>
 * 语义上要清楚：<b>删掉的键等于不再去重</b>。去重表是「最近见过哪些消息」的窗口，不是永久账本，
 * 所以保留窗口必须长于消息可能被重投的最长间隔（含人工从死信补投），默认 7 天。
 * <p>
 * 分批删而不是一条 DELETE 删到底：不带 LIMIT 的删除会锁住大范围行，长事务把从库延迟和 binlog
 * 一起推高。单轮最多删 {@code maxBatches × batchLimit} 行，积压再大也分摊到多轮里消化。
 */
@Slf4j
public class ConsumedMessageArchiver {

    private final JdbcTemplate jdbcTemplate;

    private final String table;

    private final int batchLimit;

    private final int maxBatches;

    public ConsumedMessageArchiver(JdbcTemplate jdbcTemplate, String table, int batchLimit, int maxBatches) {
        if (batchLimit <= 0) {
            throw new IllegalArgumentException("athena.reliable-message.archive.batch-limit 必须大于 0：" + batchLimit);
        }
        if (maxBatches <= 0) {
            throw new IllegalArgumentException("athena.reliable-message.archive.max-batches 必须大于 0：" + maxBatches);
        }
        this.jdbcTemplate = jdbcTemplate;
        this.table = JdbcMessageDeduplicator.requireSafeTable(table);
        this.batchLimit = batchLimit;
        this.maxBatches = maxBatches;
    }

    /**
     * 删掉 {@code consumed_at < cutoff} 的行，返回本次删除总数。
     * <p>
     * 删不满一批说明窗口外已经清完，提前结束，不必跑满 {@code maxBatches} 轮。
     */
    public int archiveOnce(Instant cutoff) {
        int total = 0;
        for (int round = 0; round < maxBatches; round++) {
            int deleted = jdbcTemplate.update("DELETE FROM " + table + " WHERE consumed_at < ? LIMIT " + batchLimit,
                    Timestamp.from(cutoff));
            total += deleted;
            if (deleted < batchLimit) {
                break;
            }
        }
        if (total > 0) {
            log.info("消费去重表归档完成：table={}, cutoff={}, deleted={}", table, cutoff, total);
        }
        return total;
    }
}
