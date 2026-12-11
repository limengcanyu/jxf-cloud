package com.spring.cloud.point.service.expiry;

import java.time.LocalDateTime;
import java.util.List;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * 过期任务的 SQL 层：查到期批次、清批、写负流水、扣余额。
 */
@Slf4j
@Repository
public class PointExpireRepository {

    private final JdbcTemplate jdbcTemplate;

    public PointExpireRepository(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    /**
     * 到期且还有剩余的批次，按 id 升序取一批。走 {@code idx_expire}。
     */
    public List<ExpiredLot> findExpired(LocalDateTime now, int limit) {
        return jdbcTemplate.query("""
                SELECT id, point_code, remaining FROM point_lot
                WHERE expire_at IS NOT NULL AND expire_at <= ? AND remaining > 0
                ORDER BY id
                LIMIT ?""",
                (rs, rowNum) -> new ExpiredLot(rs.getLong("id"), rs.getString("point_code"),
                        rs.getInt("remaining")),
                now, limit);
    }

    /**
     * 乐观清零：只有剩余量还是查出来的那个值才清得动。返回 0 说明别人先处理了，本轮跳过。
     */
    public int clearLot(long lotId, int expectedRemaining) {
        return jdbcTemplate.update("""
                UPDATE point_lot SET remaining = 0 WHERE id = ? AND remaining = ?""",
                lotId, expectedRemaining);
    }

    /**
     * 写一条负数流水，{@code message_id = point-expire:<lotId>}。撞唯一键说明这批已经冲减过。
     *
     * @return true 表示首次写入
     */
    public boolean insertFlow(long lotId, String pointCode, int count, LocalDateTime createdAt) {
        try {
            jdbcTemplate.update("""
                    INSERT INTO point_flow(message_id, point_code, count, order_id, created_at)
                    VALUES (?, ?, ?, NULL, ?)""", "point-expire:" + lotId, pointCode, -count, createdAt);
            return true;
        } catch (DuplicateKeyException e) {
            log.info("过期流水已存在，跳过：lotId={}", lotId);
            return false;
        }
    }

    /**
     * 条件扣余额：余额不够就影响 0 行，绝不让余额变负。
     */
    public int deductBalance(String pointCode, int count) {
        return jdbcTemplate.update("""
                UPDATE point_tbl SET count = count - ? WHERE point_code = ? AND count >= ?""",
                count, pointCode, count);
    }

    /**
     * 一个到期批次。
     *
     * @param id        批次 id，也是过期流水的幂等键
     * @param pointCode 积分账户
     * @param remaining 到期时还剩多少
     */
    public record ExpiredLot(long id, String pointCode, int remaining) {
    }
}
