package com.spring.cloud.point.service.adjust;

import com.spring.cloud.point.service.dto.PointAdjustResult;
import com.spring.cloud.point.service.dto.PointAdjustView;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.List;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * 调账的 SQL 层：审计表、账户行锁、余额写入、流水。
 */
@Repository
public class PointAdjustRepository {

    private static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");

    private static final DateTimeFormatter DISPLAY_FORMAT =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSS");

    private final JdbcTemplate jdbcTemplate;

    public PointAdjustRepository(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    /**
     * 按幂等键查审计记录（连同 mode），没有返回 null。
     *
     * <p>{@code mode} 可能为 NULL：本次改动之前写的老行没有这一列。
     * 老行的 {@code count} 语义不可考（{@code REPAIR} 存的是差额），所以调用方对老行只比账户。</p>
     */
    public StoredAdjust findStored(String adjustNo) {
        List<StoredAdjust> rows = jdbcTemplate.query("""
                SELECT adjust_no, point_code, count, mode, balance_before, balance_after
                FROM point_adjust WHERE adjust_no = ?""",
                (rs, rowNum) -> new StoredAdjust(new PointAdjustResult(rs.getString("adjust_no"),
                        rs.getString("point_code"), rs.getInt("count"), rs.getInt("balance_before"),
                        rs.getInt("balance_after"), false), rs.getString("mode")),
                adjustNo);
        return rows.isEmpty() ? null : rows.get(0);
    }

    /**
     * 锁住账户行并读余额，账户不存在返回 null。必须在事务内调用。
     */
    public Integer lockBalance(String pointCode) {
        List<Integer> rows = jdbcTemplate.queryForList(
                "SELECT count FROM point_tbl WHERE point_code = ? FOR UPDATE", Integer.class, pointCode);
        return rows.isEmpty() ? null : rows.get(0);
    }

    /**
     * 写余额。持有行锁时写绝对值是安全的，不用 {@code count = count + ?} 是因为要同时拿到改前改后。
     */
    public void saveBalance(String pointCode, int balance) {
        jdbcTemplate.update("""
                INSERT INTO point_tbl(point_code, count) VALUES (?, ?)
                ON DUPLICATE KEY UPDATE count = ?""", pointCode, balance, balance);
    }

    /**
     * 写审计记录。撞 {@code uk_adjust_no} 抛 {@link org.springframework.dao.DuplicateKeyException}，
     * 由 service 判断是并发同号请求。
     */
    public void insertAdjust(PointAdjustResult result, String mode, String reason, String operator) {
        jdbcTemplate.update("""
                INSERT INTO point_adjust(adjust_no, point_code, count, mode, balance_before, balance_after, reason,
                                         operator, created_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)""",
                result.adjustNo(), result.pointCode(), result.count(), mode, result.balanceBefore(),
                result.balanceAfter(), reason, operator, LocalDateTime.now(ZONE));
    }

    /**
     * 写调账流水。这里不吞 {@code DuplicateKeyException}：同号调账应该在审计表那一步就被挡住。
     */
    public void insertFlow(String adjustNo, String pointCode, int count) {
        jdbcTemplate.update("""
                INSERT INTO point_flow(message_id, point_code, count, order_id, created_at)
                VALUES (?, ?, ?, NULL, ?)""", "point-adjust:" + adjustNo, pointCode, count, LocalDateTime.now(ZONE));
    }

    /**
     * 某账户的调账记录，按 {@code id} 倒序，最多 {@code limit} 条。
     *
     * <p>{@code beforeId} 为空时走不带游标的 SQL：两条语句分开写，避免 {@code (? IS NULL OR id < ?)}
     * 让优化器用不上 {@code idx_point_code_id}。
     */
    public List<PointAdjustView> recentAdjusts(String pointCode, Long beforeId, int limit) {
        String baseSql = """
                SELECT id, adjust_no, count, balance_before, balance_after, reason, operator, created_at
                FROM point_adjust
                WHERE point_code = ?""";
        if (beforeId == null) {
            return jdbcTemplate.query(baseSql + " ORDER BY id DESC LIMIT ?", this::mapView, pointCode, limit);
        }
        return jdbcTemplate.query(baseSql + " AND id < ? ORDER BY id DESC LIMIT ?", this::mapView,
                pointCode, beforeId, limit);
    }

    private PointAdjustView mapView(ResultSet rs, int rowNum) throws SQLException {
        Timestamp createdAt = rs.getTimestamp("created_at");
        return new PointAdjustView(rs.getLong("id"), rs.getString("adjust_no"), rs.getInt("count"),
                rs.getInt("balance_before"), rs.getInt("balance_after"), rs.getString("reason"),
                rs.getString("operator"),
                createdAt == null ? null : createdAt.toLocalDateTime().format(DISPLAY_FORMAT));
    }

    /**
     * 某账户的流水合计，REPAIR 模式的唯一依据。
     */
    public int flowTotal(String pointCode) {
        Integer total = jdbcTemplate.queryForObject(
                "SELECT COALESCE(SUM(count), 0) FROM point_flow WHERE point_code = ?", Integer.class, pointCode);
        return total == null ? 0 : total;
    }

    public int countAdjust(String adjustNo) {
        Integer total = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM point_adjust WHERE adjust_no = ?", Integer.class, adjustNo);
        return total == null ? 0 : total;
    }

    /**
     * 审计记录连同它的 mode。{@code mode} 为 NULL 表示本次改动之前写的老行。
     */
    public record StoredAdjust(PointAdjustResult result, String mode) {
    }
}
