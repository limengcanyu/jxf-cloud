package com.spring.cloud.point.service.deduct;

import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.List;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * 扣减的 SQL 层。两件事必须原子：写负数流水、按条件扣余额。
 */
@Slf4j
@Repository
public class PointDeductRepository {

    private static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");

    private final JdbcTemplate jdbcTemplate;

    public PointDeductRepository(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    /**
     * 写一条负数流水，撞 {@code uk_message_id} 说明这张扣减单已经处理过。
     *
     * @return true 表示首次写入
     */
    public boolean insertFlow(String deductNo, String pointCode, int count, Integer orderId) {
        try {
            jdbcTemplate.update("""
                    INSERT INTO point_flow(message_id, point_code, count, order_id, created_at)
                    VALUES (?, ?, ?, ?, ?)""",
                    "point-deduct:" + deductNo, pointCode, -count, orderId, LocalDateTime.now(ZONE));
            return true;
        } catch (DuplicateKeyException e) {
            log.debug("扣减流水已存在：deductNo={}", deductNo);
            return false;
        }
    }

    /**
     * 条件扣减：余额够才扣，由数据库判定，避免「先读后写」丢更新。
     *
     * @return 影响行数；0 表示余额不足或账户不存在
     */
    public int deductBalance(String pointCode, int count) {
        return jdbcTemplate.update("""
                UPDATE point_tbl SET count = count - ? WHERE point_code = ? AND count >= ?""",
                count, pointCode, count);
    }

    /**
     * 查余额，账户不存在返回 0。
     */
    public int balance(String pointCode) {
        List<Integer> rows = jdbcTemplate.queryForList(
                "SELECT count FROM point_tbl WHERE point_code = ?", Integer.class, pointCode);
        return rows.isEmpty() ? 0 : rows.get(0);
    }

    /**
     * 按幂等键查已处理的扣减流水。
     */
    public DeductedFlow findDeductedFlow(String deductNo) {
        List<DeductedFlow> rows = jdbcTemplate.query("""
                SELECT point_code, count FROM point_flow WHERE message_id = ?""",
                (rs, rowNum) -> new DeductedFlow(rs.getString("point_code"), -rs.getInt("count")),
                "point-deduct:" + deductNo);
        return rows.isEmpty() ? null : rows.get(0);
    }

    /**
     * 已扣减的账户与数量。
     *
     * @param pointCode 积分账户
     * @param count     扣减数量，正数（流水里存的是负值，取出时已取反）
     */
    public record DeductedFlow(String pointCode, int count) {
    }
}
