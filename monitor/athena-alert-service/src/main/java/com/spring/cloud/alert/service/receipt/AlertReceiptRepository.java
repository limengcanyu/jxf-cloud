package com.spring.cloud.alert.service.receipt;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

/**
 * 告警回执的读写。全部走拼好参数的 SQL，不用 ORM：两张表、六条语句，ORM 只会多一层要维护的映射。
 */
@Repository
public class AlertReceiptRepository {

    /**
     * 重复投递靠唯一键 (fingerprint, starts_at) 收敛；恢复通知复用同一行，改状态并补 ends_at。
     * MySQL 8 的 {@code VALUES()} 已标记 deprecated 但仍在支持范围内，换成别名语法会绑死 8.0.19+。
     */
    private static final String UPSERT_EVENT = """
            INSERT INTO alert_event (fingerprint, alert_name, severity, application, status, summary, runbook_url,
                                     group_key, starts_at, ends_at, received_at)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            ON DUPLICATE KEY UPDATE status = VALUES(status), ends_at = VALUES(ends_at),
                                    summary = VALUES(summary), runbook_url = VALUES(runbook_url),
                                    severity = VALUES(severity), application = VALUES(application),
                                    group_key = VALUES(group_key), received_at = VALUES(received_at)
            """;

    private static final String UPSERT_ACK = """
            INSERT INTO alert_ack (fingerprint, alert_name, ack_by, note, ack_at, starts_at)
            VALUES (?, ?, ?, ?, ?, ?)
            ON DUPLICATE KEY UPDATE alert_name = VALUES(alert_name), ack_by = VALUES(ack_by),
                                    note = VALUES(note), ack_at = VALUES(ack_at), starts_at = VALUES(starts_at)
            """;

    /**
     * 未确认 = 该 fingerprint 的最新一轮是 FIRING，且没有 starts_at 不早于这一轮的确认。
     * 子查询先按 fingerprint 取 MAX(starts_at)，避免「历史某轮 FIRING」被误算成现在还在响。
     */
    private static final String PENDING_SELECT = """
            SELECT e.id, e.fingerprint, e.alert_name, e.severity, e.application, e.status, e.summary,
                   e.runbook_url, e.group_key, e.starts_at, e.ends_at, e.received_at, a.ack_at, a.ack_by
            FROM alert_event e
            JOIN (SELECT fingerprint, MAX(starts_at) AS starts_at FROM alert_event GROUP BY fingerprint) latest
              ON latest.fingerprint = e.fingerprint AND latest.starts_at = e.starts_at
            LEFT JOIN alert_ack a ON a.fingerprint = e.fingerprint AND a.starts_at >= e.starts_at
            WHERE e.status = 'FIRING' AND a.fingerprint IS NULL
            """;

    private static final RowMapper<AlertEvent> ROW_MAPPER = (rs, rowNum) -> toEvent(rs);

    private final JdbcTemplate jdbcTemplate;

    public AlertReceiptRepository(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    public void upsertEvent(AlertEventWrite event) {
        jdbcTemplate.update(UPSERT_EVENT,
                event.fingerprint(), event.alertName(), event.severity(), event.application(), event.status(),
                event.summary(), event.runbookUrl(), event.groupKey(),
                timestamp(event.startsAt()), timestamp(event.endsAt()), timestamp(event.receivedAt()));
    }

    /**
     * 这一轮（同 fingerprint + starts_at）此前的状态：{@code null} 表示还没入过库。
     * 通知要不要发，取决于「这次是什么」与「之前是什么」的转换，所以读的是状态而不是存在性。
     *
     * <p>必须在 {@code upsertEvent} <b>之前</b>调用，否则读到的已经是本次写进去的值。</p>
     */
    public Optional<String> findStatus(String fingerprint, Instant startsAt) {
        List<String> hit = jdbcTemplate.queryForList(
                "SELECT status FROM alert_event WHERE fingerprint = ? AND starts_at = ? LIMIT 1",
                String.class, fingerprint, timestamp(startsAt));
        return hit.stream().findFirst();
    }

    public void upsertAck(String fingerprint, String alertName, String by, String note,
                          Instant ackAt, Instant startsAt) {
        jdbcTemplate.update(UPSERT_ACK, fingerprint, alertName, by, note,
                timestamp(ackAt), timestamp(startsAt));
    }

    /**
     * 取该 fingerprint 最近一轮 FIRING（含已恢复的：恢复后 status 变 RESOLVED，这里就查不到，
     * 这正是 ack 想要的语义——确认一个已经恢复的告警没有意义）。
     */
    public Optional<AlertEvent> findLatestFiring(String fingerprint) {
        List<AlertEvent> rows = jdbcTemplate.query(
                "SELECT e.id, e.fingerprint, e.alert_name, e.severity, e.application, e.status, e.summary, "
                        + "e.runbook_url, e.group_key, e.starts_at, e.ends_at, e.received_at, a.ack_at, a.ack_by "
                        + "FROM alert_event e LEFT JOIN alert_ack a "
                        + "ON a.fingerprint = e.fingerprint AND a.starts_at >= e.starts_at "
                        + "WHERE e.fingerprint = ? AND e.status = 'FIRING' ORDER BY e.starts_at DESC LIMIT 1",
                ROW_MAPPER, fingerprint);
        return rows.stream().findFirst();
    }

    public List<AlertEvent> findPending(int limit) {
        return jdbcTemplate.query(PENDING_SELECT + " ORDER BY e.starts_at DESC LIMIT ?", ROW_MAPPER, limit);
    }

    public int countPending() {
        Integer count = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM (" + PENDING_SELECT + ") pending", Integer.class);
        return count == null ? 0 : count;
    }

    public List<AlertEvent> findEvents(Instant since, int limit) {
        return jdbcTemplate.query(
                "SELECT e.id, e.fingerprint, e.alert_name, e.severity, e.application, e.status, e.summary, "
                        + "e.runbook_url, e.group_key, e.starts_at, e.ends_at, e.received_at, a.ack_at, a.ack_by "
                        + "FROM alert_event e LEFT JOIN alert_ack a "
                        + "ON a.fingerprint = e.fingerprint AND a.starts_at >= e.starts_at "
                        + "WHERE e.received_at >= ? ORDER BY e.received_at DESC, e.id DESC LIMIT ?",
                ROW_MAPPER, timestamp(since), limit);
    }

    private static AlertEvent toEvent(ResultSet rs) throws SQLException {
        return new AlertEvent(
                rs.getLong("id"),
                rs.getString("fingerprint"),
                rs.getString("alert_name"),
                rs.getString("severity"),
                rs.getString("application"),
                rs.getString("status"),
                rs.getString("summary"),
                rs.getString("runbook_url"),
                rs.getString("group_key"),
                instant(rs.getTimestamp("starts_at")),
                instant(rs.getTimestamp("ends_at")),
                instant(rs.getTimestamp("received_at")),
                instant(rs.getTimestamp("ack_at")),
                rs.getString("ack_by"));
    }

    private static Timestamp timestamp(Instant instant) {
        return instant == null ? null : Timestamp.from(instant);
    }

    private static Instant instant(Timestamp timestamp) {
        return timestamp == null ? null : timestamp.toInstant();
    }
}
