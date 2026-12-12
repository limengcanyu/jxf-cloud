package com.spring.cloud.common.message.archive;

import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * outbox 表归档：删掉已经投递成功且超过保留窗口的 {@code SENT} 行。
 * <p>
 * 只删 {@code SENT}：{@code PENDING} 还没投出去、{@code SENDING} 正在别人手里（或已僵死待回收）、
 * {@code FAILED} 是死信要留给人工看——删掉就再也查不出「哪条消息什么时候因为什么失败」。
 * <p>
 * 分批删而不是一条 DELETE 删到底：不带 LIMIT 的删除会锁住大范围行，长事务把从库延迟和 binlog
 * 一起推高。单轮最多删 {@code maxBatches × batchLimit} 行，积压再大也分摊到多轮里消化。
 * <p>
 * 保留窗口可按 topic 分档（{@code retention-by-topic}）：高频 topic 用短窗口防表膨胀，
 * 长尾审计 topic 给更长窗口。默认档删除时排除已配置的 topic，否则长窗口配置会被默认档提前删掉。
 */
@Slf4j
public class OutboxArchiver {

    private static final Pattern SAFE_TABLE_NAME = Pattern.compile("[A-Za-z0-9_]+");

    /**
     * 每个窗口的下限，和默认 retention 同一条规则：再短就等于把投递凭证直接扔掉。
     */
    private static final Duration MIN_RETENTION = Duration.ofDays(1);

    private final JdbcTemplate jdbcTemplate;

    private final String table;

    private final int batchLimit;

    private final int maxBatches;

    /**
     * topic → 窗口；顺序决定预算分配顺序（先覆盖档、后默认档）。
     */
    private final Map<String, Duration> retentionByTopic;

    public OutboxArchiver(JdbcTemplate jdbcTemplate, String table, int batchLimit, int maxBatches) {
        this(jdbcTemplate, table, batchLimit, maxBatches, Collections.emptyMap());
    }

    public OutboxArchiver(JdbcTemplate jdbcTemplate, String table, int batchLimit, int maxBatches,
                          Map<String, Duration> retentionByTopic) {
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
        this.retentionByTopic = new LinkedHashMap<>();
        if (retentionByTopic != null) {
            retentionByTopic.forEach(this::addTopicRetention);
        }
    }

    /**
     * 按各 topic 的窗口删 {@code SENT} 行，返回本次删除总数。
     *
     * @param now              当前时间；窗口从这里减出来，调度器不重复算时间
     * @param defaultRetention 未单独配置的 topic 用这个窗口
     */
    public int archiveOnce(Instant now, Duration defaultRetention) {
        if (defaultRetention == null || defaultRetention.compareTo(MIN_RETENTION) < 0) {
            throw new IllegalArgumentException(
                    "athena.reliable-message.outbox-archive.retention 不能小于 1 天：" + defaultRetention);
        }
        // 共享预算：所有档加起来不超过 maxBatches 批，避免配的 topic 越多单轮删得越狠
        int[] budget = {maxBatches};
        Map<String, Integer> deletedByTopic = new LinkedHashMap<>();
        int total = 0;
        for (Map.Entry<String, Duration> entry : retentionByTopic.entrySet()) {
            if (budget[0] == 0) {
                break;
            }
            Instant cutoff = now.minus(entry.getValue());
            int deleted = deleteBatches("status = 'SENT' AND topic = ? AND updated_at < ?",
                    new Object[]{entry.getKey(), Timestamp.from(cutoff)}, budget);
            if (deleted > 0) {
                total += deleted;
                deletedByTopic.put(entry.getKey(), deleted);
            }
        }
        int defaultDeleted = 0;
        if (budget[0] > 0) {
            Instant cutoff = now.minus(defaultRetention);
            if (retentionByTopic.isEmpty()) {
                defaultDeleted = deleteBatches("status = 'SENT' AND updated_at < ?",
                        new Object[]{Timestamp.from(cutoff)}, budget);
            } else {
                String placeholders = String.join(", ", Collections.nCopies(retentionByTopic.size(), "?"));
                Object[] args = new Object[retentionByTopic.size() + 1];
                int index = 0;
                for (String topic : retentionByTopic.keySet()) {
                    args[index++] = topic;
                }
                args[index] = Timestamp.from(cutoff);
                // 排除已配置的 topic：不排除的话，配了 90 天也会在第 30 天被默认档删掉
                defaultDeleted = deleteBatches(
                        "status = 'SENT' AND topic NOT IN (" + placeholders + ") AND updated_at < ?",
                        args, budget);
            }
            total += defaultDeleted;
        }
        if (total > 0) {
            log.info("outbox 表归档完成：table={}, deleted={}, byTopic={}, 默认档={}, 剩余批次预算={}",
                    table, total, deletedByTopic, defaultDeleted, budget[0]);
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

    /**
     * 跑一批删一批，直到删不满一批或预算用完。
     * <p>
     * 删不满一批说明窗口外已经清完，提前结束，不必跑满预算；空批不扣预算，否则前一个档
     * 空跑一次就能把后面档的预算吃掉，本轮默认档永远轮不到。
     */
    private int deleteBatches(String where, Object[] args, int[] budget) {
        int total = 0;
        while (budget[0] > 0) {
            int deleted = jdbcTemplate.update("DELETE FROM " + table + " WHERE " + where
                    + " LIMIT " + batchLimit, args);
            total += deleted;
            if (deleted == 0) {
                break;
            }
            budget[0]--;
            if (deleted < batchLimit) {
                break;
            }
        }
        return total;
    }

    private void addTopicRetention(String topic, Duration retention) {
        if (topic == null || topic.isBlank()) {
            throw new IllegalArgumentException(
                    "athena.reliable-message.outbox-archive.retention-by-topic 的 topic 不能为空");
        }
        if (retention == null || retention.compareTo(MIN_RETENTION) < 0) {
            throw new IllegalArgumentException("athena.reliable-message.outbox-archive.retention-by-topic["
                    + topic + "] 不能小于 1 天：" + retention);
        }
        retentionByTopic.put(topic.trim(), retention);
    }
}
