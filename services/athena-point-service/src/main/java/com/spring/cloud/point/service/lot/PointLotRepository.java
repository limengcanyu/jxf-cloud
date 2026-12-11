package com.spring.cloud.point.service.lot;

import java.time.Duration;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.List;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * 批次读写的 SQL 层。账户余额是批次剩余量之和，余额够不够仍由 {@code point_tbl} 的条件更新判定。
 */
@Slf4j
@Repository
public class PointLotRepository {

    private static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");

    private final JdbcTemplate jdbcTemplate;

    public PointLotRepository(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    /**
     * 为一次入账建批。{@code ttl <= 0} 时 {@code expire_at} 为 NULL，表示永不过期。
     */
    public void insertCreditLot(String pointCode, String messageId, int count, Duration ttl) {
        LocalDateTime now = LocalDateTime.now(ZONE);
        LocalDateTime expireAt = ttl == null || ttl.isZero() || ttl.isNegative() ? null : now.plus(ttl);
        jdbcTemplate.update("""
                INSERT INTO point_lot(point_code, message_id, count, remaining, expire_at, created_at)
                VALUES (?, ?, ?, ?, ?, ?)""", pointCode, messageId, count, count, expireAt, now);
    }

    /**
     * 建一个永不过期的批次。用于存量回填与 REPAIR 修复时补齐差额。
     */
    public void insertPermanentLot(String pointCode, String messageId, int count) {
        jdbcTemplate.update("""
                INSERT INTO point_lot(point_code, message_id, count, remaining, expire_at, created_at)
                VALUES (?, ?, ?, ?, NULL, ?)""", pointCode, messageId, count, count, LocalDateTime.now(ZONE));
    }

    /**
     * 先到期先扣：按 {@code expire_at} 升序消耗，永不过期（NULL）的批次排在最后。
     *
     * <p>{@code FOR UPDATE} 锁住该账户所有有剩余的批次，防止两笔扣减同时消耗同一批。
     * 返回值可能小于 {@code count}（存量账户还没回填批次），调用方据此决定是否记日志，
     * 余额是否够仍由 {@code point_tbl} 条件更新裁决。
     *
     * @return 实际消耗的积分数
     */
    public int consumeFifo(String pointCode, int count) {
        List<LotRow> rows = jdbcTemplate.query("""
                SELECT id, remaining FROM point_lot
                WHERE point_code = ? AND remaining > 0
                ORDER BY expire_at IS NULL, expire_at, id
                FOR UPDATE""",
                (rs, rowNum) -> new LotRow(rs.getLong("id"), rs.getInt("remaining")),
                pointCode);
        int left = count;
        int consumed = 0;
        for (LotRow row : rows) {
            if (left <= 0) {
                break;
            }
            int take = Math.min(left, row.remaining());
            jdbcTemplate.update("UPDATE point_lot SET remaining = remaining - ? WHERE id = ?", take, row.id());
            left -= take;
            consumed += take;
        }
        if (consumed == 0) {
            log.debug("账户没有可用批次，按存量账户处理：pointCode={}, count={}", pointCode, count);
        } else if (consumed < count) {
            log.warn("批次不足以覆盖本次扣减，账已不平，等对账处理：pointCode={}, 需要={}, 消耗={}",
                    pointCode, count, consumed);
        }
        return consumed;
    }

    /**
     * 某账户的批次剩余合计。
     */
    public int lotTotal(String pointCode) {
        Integer total = jdbcTemplate.queryForObject(
                "SELECT COALESCE(SUM(remaining), 0) FROM point_lot WHERE point_code = ?", Integer.class, pointCode);
        return total == null ? 0 : total;
    }

    /**
     * 某账户的批次条数，测试用来断言不会重复建批。
     */
    public int countLots(String pointCode) {
        Integer total = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM point_lot WHERE point_code = ?", Integer.class, pointCode);
        return total == null ? 0 : total;
    }

    /**
     * 某批的剩余量，批不存在返回 -1。
     */
    public int remaining(long lotId) {
        List<Integer> rows = jdbcTemplate.queryForList(
                "SELECT remaining FROM point_lot WHERE id = ?", Integer.class, lotId);
        return rows.isEmpty() ? -1 : rows.get(0);
    }

    /**
     * 某账户最早到期的批次 id，按扣减顺序取第一个有剩余的批次，测试用。
     */
    public Long firstRemainingLotId(String pointCode) {
        List<Long> rows = jdbcTemplate.queryForList("""
                SELECT id FROM point_lot
                WHERE point_code = ? AND remaining > 0
                ORDER BY expire_at IS NULL, expire_at, id
                LIMIT 1""", Long.class, pointCode);
        return rows.isEmpty() ? null : rows.get(0);
    }

    /**
     * 某账户的批次明细（只取有剩余的批）。
     *
     * <p>排序与 {@link #consumeFifo} 完全一致：返回的第一条就是下一笔扣减会先消耗的批次。</p>
     *
     * @param includeExpired 是否带上「已过期但仍有剩余」的批次；默认视图只看可用批次
     */
    public List<LotSnapshot> lots(String pointCode, LocalDateTime now, boolean includeExpired, int limit) {
        String sql = includeExpired
                ? """
                SELECT id, message_id, count, remaining, expire_at, created_at FROM point_lot
                WHERE point_code = ? AND remaining > 0
                ORDER BY expire_at IS NULL, expire_at, id
                LIMIT ?"""
                : """
                SELECT id, message_id, count, remaining, expire_at, created_at FROM point_lot
                WHERE point_code = ? AND remaining > 0 AND (expire_at IS NULL OR expire_at > ?)
                ORDER BY expire_at IS NULL, expire_at, id
                LIMIT ?""";
        Object[] args = includeExpired
                ? new Object[]{pointCode, limit}
                : new Object[]{pointCode, now, limit};
        return jdbcTemplate.query(sql, (rs, rowNum) -> new LotSnapshot(
                rs.getLong("id"),
                rs.getString("message_id"),
                rs.getInt("count"),
                rs.getInt("remaining"),
                rs.getObject("expire_at", LocalDateTime.class),
                rs.getObject("created_at", LocalDateTime.class)), args);
    }

    /**
     * 未过期且有剩余的批次数，不受明细 limit 影响。
     */
    public int availableLotCount(String pointCode, LocalDateTime now) {
        Integer total = jdbcTemplate.queryForObject("""
                SELECT COUNT(*) FROM point_lot
                WHERE point_code = ? AND remaining > 0 AND (expire_at IS NULL OR expire_at > ?)""",
                Integer.class, pointCode, now);
        return total == null ? 0 : total;
    }

    /**
     * 未过期批次的剩余合计，即当前真正能用的积分。
     */
    public int availableRemaining(String pointCode, LocalDateTime now) {
        Integer total = jdbcTemplate.queryForObject("""
                SELECT COALESCE(SUM(remaining), 0) FROM point_lot
                WHERE point_code = ? AND remaining > 0 AND (expire_at IS NULL OR expire_at > ?)""",
                Integer.class, pointCode, now);
        return total == null ? 0 : total;
    }

    /**
     * 已过期但仍有剩余的合计。正常情况应为 0，大于 0 说明过期清理没跑。
     */
    public int expiredRemaining(String pointCode, LocalDateTime now) {
        Integer total = jdbcTemplate.queryForObject("""
                SELECT COALESCE(SUM(remaining), 0) FROM point_lot
                WHERE point_code = ? AND remaining > 0 AND expire_at IS NOT NULL AND expire_at <= ?""",
                Integer.class, pointCode, now);
        return total == null ? 0 : total;
    }

    /**
     * 最近一次到期时间，没有待到期批次返回 null。
     */
    public LocalDateTime nextExpireAt(String pointCode, LocalDateTime now) {
        List<LocalDateTime> rows = jdbcTemplate.queryForList("""
                SELECT MIN(expire_at) FROM point_lot
                WHERE point_code = ? AND remaining > 0 AND expire_at > ?""",
                LocalDateTime.class, pointCode, now);
        return rows.isEmpty() ? null : rows.get(0);
    }

    private record LotRow(long id, int remaining) {
    }

    /**
     * 批次明细行，交给 service 组装成对外视图。
     */
    public record LotSnapshot(long id, String messageId, int count, int remaining,
                              LocalDateTime expireAt, LocalDateTime createdAt) {
    }
}
