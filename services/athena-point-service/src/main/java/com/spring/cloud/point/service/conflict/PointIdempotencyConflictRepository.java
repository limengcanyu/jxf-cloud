package com.spring.cloud.point.service.conflict;

import com.spring.cloud.point.service.dto.PointIdempotencyConflictView;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * 幂等键冲突明细的 SQL 层。
 *
 * <p>只记「撞键且参数不一致」，同参重放（正常重试）不记：否则这张表会被正常流量灌满，
 * 真正要看的「钥匙被用来记另一笔」会被淹掉。</p>
 */
@Repository
public class PointIdempotencyConflictRepository {

    private static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");

    private static final DateTimeFormatter DISPLAY_FORMAT =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSS");

    private final JdbcTemplate jdbcTemplate;

    public PointIdempotencyConflictRepository(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    /**
     * 写一条冲突明细。{@code expected} 是库里那一笔，{@code actual} 是这次请求。
     */
    public void insert(String kind, String bizKey, String expectedCode, int expectedCount,
                       String actualCode, int actualCount) {
        jdbcTemplate.update("""
                INSERT INTO point_idempotency_conflict(kind, biz_key, expected_code, expected_count,
                                                       actual_code, actual_count, created_at)
                VALUES (?, ?, ?, ?, ?, ?, ?)""",
                kind, bizKey, expectedCode, expectedCount, actualCode, actualCount,
                LocalDateTime.now(ZONE));
    }

    /**
     * 最近若干条冲突，按 {@code id} 倒序。
     *
     * <p>带 {@code kind}、{@code bizKey} 与不带由拼接决定：{@code (? IS NULL OR kind = ?)}
     * 会让 {@code idx_kind_created} 用不上，{@code biz_key LIKE ...} 也用不上 {@code idx_biz_key}。</p>
     */
    public List<PointIdempotencyConflictView> recent(String kind, String bizKey, Long beforeId, int limit) {
        StringBuilder sql = new StringBuilder("""
                SELECT id, kind, biz_key, expected_code, expected_count, actual_code, actual_count, created_at
                FROM point_idempotency_conflict
                WHERE 1 = 1""");
        List<Object> args = new ArrayList<>();
        if (kind != null) {
            sql.append(" AND kind = ?");
            args.add(kind);
        }
        if (bizKey != null) {
            sql.append(" AND biz_key = ?");
            args.add(bizKey);
        }
        if (beforeId != null) {
            sql.append(" AND id < ?");
            args.add(beforeId);
        }
        sql.append(" ORDER BY id DESC LIMIT ?");
        args.add(limit);
        return jdbcTemplate.query(sql.toString(), this::mapView, args.toArray());
    }

    private PointIdempotencyConflictView mapView(ResultSet rs, int rowNum) throws SQLException {
        Timestamp createdAt = rs.getTimestamp("created_at");
        return new PointIdempotencyConflictView(rs.getLong("id"), rs.getString("kind"), rs.getString("biz_key"),
                rs.getString("expected_code"), rs.getInt("expected_count"),
                rs.getString("actual_code"), rs.getInt("actual_count"),
                createdAt == null ? null : createdAt.toLocalDateTime().format(DISPLAY_FORMAT));
    }
}
