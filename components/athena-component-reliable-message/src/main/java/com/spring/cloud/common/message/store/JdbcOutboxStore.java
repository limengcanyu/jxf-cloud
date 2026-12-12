package com.spring.cloud.common.message.store;

import com.spring.cloud.common.message.model.OutboxMessage;
import com.spring.cloud.common.message.model.OutboxStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.ResultSet;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * 基于 JdbcTemplate 的本地消息存储。
 * <p>
 * 抢占用 {@code SELECT ... FOR UPDATE SKIP LOCKED} + 状态置 SENDING，两条连接并发扫描也不会拿到同一条记录；
 * 表名来自配置，入库前做白名单校验，避免配置注入拼接出任意 SQL。
 */
public class JdbcOutboxStore implements OutboxStore {

    private static final Pattern SAFE_TABLE_NAME = Pattern.compile("[A-Za-z0-9_]+");

    /**
     * 单次重投与死信摘要的条数上限，防止一条 curl 把所有死信一次性放回队列。
     */
    private static final int MAX_REPLAY_BATCH = 200;

    private static final String COLUMNS = "id, message_id, topic, payload, status, owner, retry_count, "
            + "next_retry_at, last_error, created_at, updated_at";

    private static final RowMapper<OutboxMessage> ROW_MAPPER = (ResultSet rs, int rowNum) -> OutboxMessage.builder()
            .id(rs.getLong("id"))
            .messageId(rs.getString("message_id"))
            .topic(rs.getString("topic"))
            .payload(rs.getString("payload"))
            .status(OutboxStatus.valueOf(rs.getString("status")))
            .owner(rs.getString("owner"))
            .retryCount(rs.getInt("retry_count"))
            .nextRetryAt(toInstant(rs.getTimestamp("next_retry_at")))
            .lastError(rs.getString("last_error"))
            .createdAt(toInstant(rs.getTimestamp("created_at")))
            .updatedAt(toInstant(rs.getTimestamp("updated_at")))
            .build();

    private final JdbcTemplate jdbcTemplate;

    private final TransactionTemplate transactionTemplate;

    private final String table;

    public JdbcOutboxStore(JdbcTemplate jdbcTemplate, TransactionTemplate transactionTemplate, String table) {
        if (table == null || !SAFE_TABLE_NAME.matcher(table).matches()) {
            throw new IllegalArgumentException("athena.reliable-message.outbox-table 不合法：" + table);
        }
        this.jdbcTemplate = jdbcTemplate;
        this.transactionTemplate = transactionTemplate;
        this.table = table;
    }

    @Override
    public void save(OutboxMessage message) {
        String sql = "INSERT INTO " + table + " (message_id, topic, payload, status, owner, retry_count, "
                + "next_retry_at, last_error, created_at, updated_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";
        Timestamp now = Timestamp.from(message.createdAt() == null ? Instant.now() : message.createdAt());
        jdbcTemplate.update(sql, message.messageId(), message.topic(), message.payload(),
                OutboxStatus.PENDING.name(), null, 0,
                Timestamp.from(message.nextRetryAt() == null ? now.toInstant() : message.nextRetryAt()),
                null, now, now);
    }

    @Override
    public List<OutboxMessage> claim(String owner, Instant now, Duration lockTimeout, int limit) {
        String sql = "SELECT " + COLUMNS + " FROM " + table
                + " WHERE (status = 'PENDING' AND next_retry_at <= ?)"
                + " OR (status = 'SENDING' AND updated_at <= ?)"
                + " ORDER BY id LIMIT ? FOR UPDATE SKIP LOCKED";
        Timestamp nowTs = Timestamp.from(now);
        Timestamp staleTs = Timestamp.from(now.minus(lockTimeout));
        List<OutboxMessage> locked = transactionTemplate.execute(status -> {
            List<OutboxMessage> found = jdbcTemplate.query(sql, ROW_MAPPER, nowTs, staleTs, limit);
            for (OutboxMessage message : found) {
                jdbcTemplate.update("UPDATE " + table
                        + " SET status = 'SENDING', owner = ?, updated_at = ? WHERE id = ?", owner, nowTs, message.id());
            }
            return found;
        });
        if (locked == null || locked.isEmpty()) {
            return List.of();
        }
        return locked.stream()
                .map(message -> OutboxMessage.builder()
                        .id(message.id())
                        .messageId(message.messageId())
                        .topic(message.topic())
                        .payload(message.payload())
                        .status(OutboxStatus.SENDING)
                        .owner(owner)
                        .retryCount(message.retryCount())
                        .nextRetryAt(message.nextRetryAt())
                        .lastError(message.lastError())
                        .createdAt(message.createdAt())
                        .updatedAt(now)
                        .build())
                .toList();
    }

    @Override
    public void markSent(Long id, Instant now) {
        jdbcTemplate.update("UPDATE " + table
                + " SET status = 'SENT', last_error = NULL, updated_at = ? WHERE id = ?", Timestamp.from(now), id);
    }

    @Override
    public void markRetry(Long id, String error, Instant nextRetryAt, Instant now) {
        jdbcTemplate.update("UPDATE " + table
                        + " SET status = 'PENDING', retry_count = retry_count + 1, next_retry_at = ?, last_error = ?, "
                        + "updated_at = ? WHERE id = ?",
                Timestamp.from(nextRetryAt), error, Timestamp.from(now), id);
    }

    @Override
    public void markDead(Long id, String error, Instant now) {
        jdbcTemplate.update("UPDATE " + table
                        + " SET status = 'FAILED', retry_count = retry_count + 1, last_error = ?, updated_at = ? "
                        + "WHERE id = ?",
                error, Timestamp.from(now), id);
    }

    @Override
    public Optional<OutboxMessage> findByMessageId(String messageId) {
        List<OutboxMessage> found = jdbcTemplate.query("SELECT " + COLUMNS + " FROM " + table + " WHERE message_id = ?",
                ROW_MAPPER, messageId);
        return found.stream().findFirst();
    }

    @Override
    public Map<OutboxStatus, Long> countByStatus() {
        Map<OutboxStatus, Long> counts = new EnumMap<>(OutboxStatus.class);
        for (OutboxStatus status : OutboxStatus.values()) {
            counts.put(status, 0L);
        }
        jdbcTemplate.query("SELECT status, COUNT(*) AS total FROM " + table + " GROUP BY status",
                rs -> {
                    counts.put(OutboxStatus.valueOf(rs.getString("status")), rs.getLong("total"));
                });
        return counts;
    }

    @Override
    public List<OutboxMessage> findDead(int limit) {
        int safeLimit = Math.max(1, Math.min(limit, MAX_REPLAY_BATCH));
        return jdbcTemplate.query("SELECT " + COLUMNS + " FROM " + table
                + " WHERE status = 'FAILED' ORDER BY updated_at DESC, id DESC LIMIT ?", ROW_MAPPER, safeLimit);
    }

    @Override
    public int replayDead(Collection<String> messageIds, Instant now) {
        if (messageIds == null || messageIds.isEmpty()) {
            return 0;
        }
        List<String> ids = messageIds.stream()
                .filter(Objects::nonNull)
                .map(String::trim)
                .filter(id -> !id.isEmpty())
                .distinct()
                .limit(MAX_REPLAY_BATCH)
                .toList();
        if (ids.isEmpty()) {
            return 0;
        }
        String placeholders = String.join(",", Collections.nCopies(ids.size(), "?"));
        Timestamp nowTs = Timestamp.from(now);
        List<Object> args = new ArrayList<>(ids.size() + 2);
        args.add(nowTs);
        args.add(nowTs);
        args.addAll(ids);
        return jdbcTemplate.update("UPDATE " + table
                + " SET status = 'PENDING', retry_count = 0, next_retry_at = ?, owner = NULL, last_error = NULL,"
                + " updated_at = ? WHERE status = 'FAILED' AND message_id IN (" + placeholders + ")",
                args.toArray());
    }

    @Override
    public Map<OutboxStatus, Long> countStale(Instant pendingBefore, Instant sendingBefore) {
        Map<OutboxStatus, Long> counts = new EnumMap<>(OutboxStatus.class);
        counts.put(OutboxStatus.PENDING, 0L);
        counts.put(OutboxStatus.SENDING, 0L);
        jdbcTemplate.query("SELECT status, COUNT(*) AS total FROM " + table
                        + " WHERE (status = 'PENDING' AND updated_at < ?)"
                        + " OR (status = 'SENDING' AND updated_at < ?) GROUP BY status",
                rs -> {
                    counts.put(OutboxStatus.valueOf(rs.getString("status")), rs.getLong("total"));
                },
                Timestamp.from(pendingBefore), Timestamp.from(sendingBefore));
        return counts;
    }

    @Override
    public Optional<Instant> oldestDeadUpdatedAt() {
        List<Timestamp> found = jdbcTemplate.query("SELECT MIN(updated_at) FROM " + table
                        + " WHERE status = 'FAILED'",
                (rs, rowNum) -> rs.getTimestamp(1));
        return found.isEmpty() ? Optional.empty() : Optional.ofNullable(toInstant(found.get(0)));
    }

    private static Instant toInstant(Timestamp timestamp) {
        return timestamp == null ? null : timestamp.toInstant();
    }
}
