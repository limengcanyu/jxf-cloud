package com.spring.cloud.alert.service.receipt;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ThreadLocalRandom;

/**
 * 重投队列的读写。与 {@link AlertReceiptRepository} 同样只走拼好参数的 SQL。
 *
 * <p>发成功即删行：表里长期只留「还没发出去的」与「发不出去的」，规模由失败量决定。</p>
 */
@Repository
public class AlertNotifyRetryRepository {

    private static final String COLUMNS = "id, channel, fingerprint, alert_name, kind, starts_at, payload, status, "
            + "attempts, next_attempt_at, last_error, created_at, updated_at";

    /**
     * 同一轮的同一种通知只会有一行：重复入队只刷新报文与错误，**不动 attempts 与 next_attempt_at**——
     * 否则重复投递的 FIRING 会把退避打回起点，甚至把已经 DEAD 的行复活。
     */
    private static final String ENQUEUE = """
            INSERT INTO alert_notify_retry (channel, fingerprint, alert_name, kind, starts_at, payload, status,
                                            attempts, next_attempt_at, last_error, created_at, updated_at)
            VALUES (?, ?, ?, ?, ?, ?, 'PENDING', ?, ?, ?, ?, ?)
            ON DUPLICATE KEY UPDATE payload = VALUES(payload), last_error = VALUES(last_error),
                                    updated_at = VALUES(updated_at)
            """;

    /**
     * 抢占到期行：先把 next_attempt_at 推到「现在 + 租约」，再回读这批。
     * 两个实例同时扫，先 UPDATE 的那个把行抢走，后一个的 WHERE 已经匹配不上。
     */
    private static final String CLAIM = """
            UPDATE alert_notify_retry SET next_attempt_at = ?, updated_at = ?
            WHERE status = 'PENDING' AND next_attempt_at <= ?
            ORDER BY next_attempt_at, id LIMIT ?
            """;

    private static final RowMapper<AlertNotifyRetryRecord> ROW_MAPPER = (rs, rowNum) -> toRecord(rs);

    private final JdbcTemplate jdbcTemplate;

    public AlertNotifyRetryRepository(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    public void enqueue(String fingerprint, String alertName, String kind, Instant startsAt, String payload,
                        int attempts, Instant nextAttemptAt, String lastError, Instant now) {
        jdbcTemplate.update(ENQUEUE, AlertNotifyRetryService.CHANNEL, fingerprint, alertName, kind,
                timestamp(startsAt), payload, attempts, timestamp(nextAttemptAt), lastError,
                timestamp(now), timestamp(now));
    }

    /**
     * 抢一批到期行。返回的这批在租约内不会被第二个实例再抢到（同毫秒同租约值的极端情况除外，
     * 那种情况最坏是同一条发两次，与 Alertmanager 自己的重投语义一致）。
     */
    public List<AlertNotifyRetryRecord> claimDue(Instant now, Duration lease, int limit) {
        if (limit <= 0) {
            return List.of();
        }
        // 租约值加一个毫秒级随机扰动：两个实例在同一毫秒抢，回读时也不会互相把对方的行算进来。
        Instant leaseUntil = now.plus(lease)
                .plusMillis(ThreadLocalRandom.current().nextInt(0, 1000))
                .truncatedTo(ChronoUnit.MILLIS);
        jdbcTemplate.update(CLAIM, timestamp(leaseUntil), timestamp(now), timestamp(now), limit);
        return jdbcTemplate.query("SELECT " + COLUMNS + " FROM alert_notify_retry "
                + "WHERE status = 'PENDING' AND next_attempt_at = ? ORDER BY id", ROW_MAPPER,
                timestamp(leaseUntil));
    }

    public void deleteSent(long id) {
        jdbcTemplate.update("DELETE FROM alert_notify_retry WHERE id = ?", id);
    }

    public void markRetry(long id, int attempts, Instant nextAttemptAt, String lastError, Instant now) {
        jdbcTemplate.update("UPDATE alert_notify_retry SET attempts = ?, next_attempt_at = ?, last_error = ?, "
                + "updated_at = ? WHERE id = ?", attempts, timestamp(nextAttemptAt), truncate(lastError),
                timestamp(now), id);
    }

    public void markDead(long id, int attempts, String lastError, Instant now) {
        jdbcTemplate.update("UPDATE alert_notify_retry SET status = 'DEAD', attempts = ?, last_error = ?, "
                + "updated_at = ? WHERE id = ?", attempts, truncate(lastError), timestamp(now), id);
    }

    /**
     * 死信改回待发。只动 DEAD 行，返回影响行数：0 表示这一行不是死信（或已不存在），由调用方区分 409/404。
     */
    public int markForReplay(long id, Instant now) {
        return jdbcTemplate.update("UPDATE alert_notify_retry SET status = 'PENDING', attempts = 0, "
                + "next_attempt_at = ?, last_error = NULL, updated_at = ? WHERE id = ? AND status = 'DEAD'",
                timestamp(now), timestamp(now), id);
    }

    public Optional<AlertNotifyRetryRecord> findById(long id) {
        List<AlertNotifyRetryRecord> rows = jdbcTemplate.query(
                "SELECT " + COLUMNS + " FROM alert_notify_retry WHERE id = ?", ROW_MAPPER, id);
        return rows.stream().findFirst();
    }

    public List<AlertNotifyRetryRecord> find(String status, int limit) {
        return jdbcTemplate.query("SELECT " + COLUMNS + " FROM alert_notify_retry WHERE status = ? "
                + "ORDER BY updated_at DESC, id DESC LIMIT ?", ROW_MAPPER, status, limit);
    }

    /**
     * 按状态计数。用一条 GROUP BY 而不是两次 COUNT，summary 端点只查一次库。
     */
    public Map<String, Integer> countByStatus() {
        Map<String, Integer> counts = new LinkedHashMap<>();
        counts.put(AlertNotifyRetryRecord.PENDING, 0);
        counts.put(AlertNotifyRetryRecord.DEAD, 0);
        jdbcTemplate.query("SELECT status, COUNT(*) AS n FROM alert_notify_retry GROUP BY status",
                rs -> {
                    counts.put(rs.getString("status"), rs.getInt("n"));
                });
        return counts;
    }

    private static AlertNotifyRetryRecord toRecord(ResultSet rs) throws SQLException {
        return new AlertNotifyRetryRecord(
                rs.getLong("id"),
                rs.getString("channel"),
                rs.getString("fingerprint"),
                rs.getString("alert_name"),
                rs.getString("kind"),
                instant(rs.getTimestamp("starts_at")),
                rs.getString("payload"),
                rs.getString("status"),
                rs.getInt("attempts"),
                instant(rs.getTimestamp("next_attempt_at")),
                rs.getString("last_error"),
                instant(rs.getTimestamp("created_at")),
                instant(rs.getTimestamp("updated_at")));
    }

    private static String truncate(String value) {
        if (value == null) {
            return null;
        }
        return value.length() <= 500 ? value : value.substring(0, 500);
    }

    private static Timestamp timestamp(Instant instant) {
        return instant == null ? null : Timestamp.from(instant);
    }

    private static Instant instant(Timestamp timestamp) {
        return timestamp == null ? null : timestamp.toInstant();
    }
}
