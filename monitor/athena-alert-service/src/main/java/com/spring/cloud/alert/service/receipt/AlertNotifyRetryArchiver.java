package com.spring.cloud.alert.service.receipt;

import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;

/**
 * 死信清理：{@code DEAD} 行留到保留窗口之外就分批删。
 *
 * <p><b>只删 {@code DEAD}</b>：{@code PENDING} 还没发出去，删掉等于把这条通知彻底丢了。</p>
 *
 * <p>分批删而不是一条 DELETE 删到底：不带 {@code LIMIT} 的删除会锁住大范围行，
 * 长事务把从库延迟与 binlog 一起推高（与冲突明细归档同一个理由）。</p>
 *
 * <p><b>边界必须用 {@link Timestamp#from(Instant)}，不能折成北京墙钟</b>：这张表的
 * {@code starts_at / next_attempt_at / created_at / updated_at} 全部由
 * {@code AlertNotifyRetryRepository} 用 {@code Timestamp.from(instant)} 写入、用
 * {@code getTimestamp(...).toInstant()} 读回，整张表是「瞬时折进字面量」的口径。
 * 以前这里折成 {@code LocalDateTime.ofInstant(cutoff, ZONE)} 再比，JVM 时区一旦是 UTC，
 * 存进去的是 UTC 墙钟、比的是北京墙钟，cutoff 晚 8 小时 → <b>多删 8 小时的死信</b>。
 * 详见 {@code docs/design/time-zone-audit.md} 的 D2。</p>
 */
@Slf4j
public class AlertNotifyRetryArchiver {

    private static final String TABLE = "alert_notify_retry";

    /**
     * 保留窗口的下限：死信是「这条通知彻底没送达」的唯一凭证，比一周还短的窗口基本可以断定是配错。
     */
    static final Duration MIN_RETENTION = Duration.ofDays(7);

    private final JdbcTemplate jdbcTemplate;

    private final int batchSize;

    private final int maxBatches;

    private final AlertReceiptMetrics metrics;

    public AlertNotifyRetryArchiver(JdbcTemplate jdbcTemplate, int batchSize, int maxBatches,
                                    AlertReceiptMetrics metrics) {
        if (batchSize <= 0) {
            throw new IllegalArgumentException("athena.alert.notify.retry.archive.batch-size 必须大于 0：" + batchSize);
        }
        if (maxBatches <= 0) {
            throw new IllegalArgumentException("athena.alert.notify.retry.archive.max-batches 必须大于 0："
                    + maxBatches);
        }
        this.jdbcTemplate = jdbcTemplate;
        this.batchSize = batchSize;
        this.maxBatches = maxBatches;
        this.metrics = metrics;
    }

    /**
     * 删掉 {@code status='DEAD' AND updated_at < cutoff} 的行，返回本次删除总数。
     *
     * <p>删不满一批说明窗口外已经清完，提前结束，不必跑满 {@code max-batches}。</p>
     */
    public int purgeOnce(Instant cutoff) {
        Timestamp boundary = Timestamp.from(cutoff);
        int total = 0;
        int batches = 0;
        for (int round = 0; round < maxBatches; round++) {
            int deleted = jdbcTemplate.update("DELETE FROM " + TABLE
                    + " WHERE status = 'DEAD' AND updated_at < ? ORDER BY id LIMIT " + batchSize, boundary);
            total += deleted;
            if (deleted > 0) {
                batches++;
            }
            if (deleted < batchSize) {
                break;
            }
        }
        if (total > 0) {
            metrics.retryPurged(total);
            // 一条汇总而不是逐条：量大的时候逐条只会把日志冲垮，fingerprint 在重投失败那条 WARN 里已经出现过。
            log.warn("死信清理：删除 {} 条（早于 {} 的最后一次尝试），共 {} 批", total, cutoff, batches);
        }
        return total;
    }
}
