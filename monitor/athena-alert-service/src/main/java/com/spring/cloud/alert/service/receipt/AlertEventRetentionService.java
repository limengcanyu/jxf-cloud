package com.spring.cloud.alert.service.receipt;

import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;

/**
 * 告警事件留存：删掉「已恢复且早于窗口」的 {@code alert_event}，再清掉随之变成孤儿的 {@code alert_ack}。
 *
 * <p><b>{@code FIRING} 一行都不删</b>：它不是历史，是「现在还在响」的事实，
 * {@code /alert/pending}、没人确认的告警、恢复通知的去重判断都靠它。</p>
 *
 * <p><b>边界必须用 {@link Timestamp#from(Instant)}，不能折成北京墙钟</b>：
 * {@code alert_event.received_at}、{@code alert_ack.ack_at} 都由 {@code AlertReceiptRepository}
 * 用 {@code Timestamp.from(instant)} 写入、{@code getTimestamp(...).toInstant()} 读回，
 * 整张表是「瞬时折进字面量」的口径。以前这里折成
 * {@code LocalDateTime.ofInstant(cutoff, ZONE)} 再比，JVM 时区一旦是 UTC，
 * 存进去的是 UTC 墙钟、比的是北京墙钟，cutoff 晚 8 小时 → <b>多删 8 小时的事件与确认</b>。
 * 详见 {@code docs/design/time-zone-audit.md} 的 D3。</p>
 */
@Slf4j
public class AlertEventRetentionService {

    private static final String EVENT_TABLE = "alert_event";

    private static final String ACK_TABLE = "alert_ack";

    /**
     * 窗口下限：告警事件是复盘与追责的依据，比一个月还短的窗口基本可以断定是配错。
     */
    static final int MIN_DAYS = 30;

    private final JdbcTemplate jdbcTemplate;

    private final int days;

    private final int batchSize;

    private final int maxBatches;

    private final AlertReceiptMetrics metrics;

    public AlertEventRetentionService(JdbcTemplate jdbcTemplate, int days, int batchSize, int maxBatches,
                                      AlertReceiptMetrics metrics) {
        if (days < MIN_DAYS) {
            throw new IllegalArgumentException("athena.alert.retention.days 不能小于 " + MIN_DAYS + "：" + days);
        }
        if (batchSize <= 0) {
            throw new IllegalArgumentException("athena.alert.retention.batch-size 必须大于 0：" + batchSize);
        }
        if (maxBatches <= 0) {
            throw new IllegalArgumentException("athena.alert.retention.max-batches 必须大于 0：" + maxBatches);
        }
        this.jdbcTemplate = jdbcTemplate;
        this.days = days;
        this.batchSize = batchSize;
        this.maxBatches = maxBatches;
        this.metrics = metrics;
    }

    /**
     * 预演：现在跑一轮会删多少、还有多少在响（后者永远不会被删，摆出来让人放心）。
     */
    public Snapshot preview(Instant now) {
        Instant cutoff = now.minus(Duration.ofDays(days));
        Timestamp boundary = Timestamp.from(cutoff);
        return new Snapshot(days, cutoff,
                count("SELECT COUNT(*) FROM " + EVENT_TABLE
                        + " WHERE status = 'RESOLVED' AND received_at < ?", boundary),
                count("SELECT COUNT(*) FROM " + ACK_TABLE + " a LEFT JOIN (SELECT DISTINCT fingerprint FROM "
                        + EVENT_TABLE + ") e ON e.fingerprint = a.fingerprint"
                        + " WHERE e.fingerprint IS NULL AND a.ack_at < ?", boundary),
                count("SELECT COUNT(*) FROM " + EVENT_TABLE + " WHERE status <> 'RESOLVED'", null));
    }

    /**
     * 删一轮：先删事件（分批），再删孤儿确认（一条 DELETE，每 fingerprint 一行、量小）。
     */
    public PurgeResult purgeOnce(Instant cutoff) {
        Timestamp boundary = Timestamp.from(cutoff);
        int deletedEvents = 0;
        int batches = 0;
        for (int round = 0; round < maxBatches; round++) {
            int deleted = jdbcTemplate.update("DELETE FROM " + EVENT_TABLE
                    + " WHERE status = 'RESOLVED' AND received_at < ? ORDER BY id LIMIT " + batchSize, boundary);
            deletedEvents += deleted;
            if (deleted > 0) {
                batches++;
            }
            if (deleted < batchSize) {
                break;
            }
        }
        // 顺序不能反：事件没删干净时，ack 还能对应上，删了会让待确认列表重新变红。
        int deletedAcks = jdbcTemplate.update("DELETE a FROM " + ACK_TABLE + " a LEFT JOIN (SELECT DISTINCT fingerprint"
                + " FROM " + EVENT_TABLE + ") e ON e.fingerprint = a.fingerprint"
                + " WHERE e.fingerprint IS NULL AND a.ack_at < ?", boundary);
        if (deletedEvents > 0) {
            metrics.eventPurged(deletedEvents);
            log.warn("告警事件留存：删除 {} 条已恢复事件（早于 {}，共 {} 批）与 {} 条孤儿确认",
                    deletedEvents, cutoff, batches, deletedAcks);
        }
        return new PurgeResult(deletedEvents, deletedAcks, cutoff, batches);
    }

    private long count(String sql, Timestamp boundary) {
        Long value = boundary == null
                ? jdbcTemplate.queryForObject(sql, Long.class)
                : jdbcTemplate.queryForObject(sql, Long.class, boundary);
        return value == null ? 0L : value;
    }

    /**
     * @param days       保留天数
     * @param cutoff     这一轮的截止时刻
     * @param deletable  会被删掉的条数（已恢复且超期）
     * @param orphanAcks 会被删掉的确认条数（对应事件已不存在）
     * @param firing     永远不会被删的条数
     */
    public record Snapshot(int days, Instant cutoff, long deletable, long orphanAcks, long firing) {
    }

    /**
     * @param deletedEvents 本轮删掉的事件条数
     * @param deletedAcks   本轮删掉的孤儿确认条数
     * @param cutoff        判定用的截止时刻
     * @param batches       事件删了几批
     */
    public record PurgeResult(int deletedEvents, int deletedAcks, Instant cutoff, int batches) {
    }
}
