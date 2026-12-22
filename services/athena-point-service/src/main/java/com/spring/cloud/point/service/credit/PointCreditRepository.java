package com.spring.cloud.point.service.credit;

import com.spring.cloud.point.service.dto.PointFlowView;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Optional;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * 积分入账的 SQL 层。用 JdbcTemplate 而不是 MyBatis-Plus，是因为这里要的是「一条 INSERT 撞唯一键就停」
 * 这种精确到语句的行为，包一层 ORM 反而看不清。
 */
@Slf4j
@Repository
public class PointCreditRepository {

    private static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");

    private static final DateTimeFormatter DISPLAY_FORMAT =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSS");

    private final JdbcTemplate jdbcTemplate;

    public PointCreditRepository(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    /**
     * 写一条流水。撞 {@code uk_message_id} 说明这条消息已经入过账。
     *
     * @return true 表示首次写入，可以继续加余额；false 表示重复
     */
    public boolean insertFlow(String messageId, String pointCode, int count, Integer orderId) {
        try {
            jdbcTemplate.update("""
                    INSERT INTO point_flow(message_id, point_code, count, order_id, created_at)
                    VALUES (?, ?, ?, ?, ?)""",
                    messageId, pointCode, count, orderId, LocalDateTime.ofInstant(Instant.now(), ZONE));
            return true;
        } catch (DuplicateKeyException e) {
            log.debug("流水已存在，跳过重复入账：messageId={}", messageId);
            return false;
        }
    }

    /**
     * 按 {@code messageId} 查已入账的流水，没有返回空。
     *
     * <p>只在「撞了唯一键」这条冷路径上调用：用来判断这次要记的和库里那笔是不是同一笔。</p>
     */
    public Optional<StoredFlow> findFlow(String messageId) {
        List<StoredFlow> rows = jdbcTemplate.query("""
                SELECT point_code, count, order_id
                FROM point_flow WHERE message_id = ?""",
                (rs, rowNum) -> new StoredFlow(rs.getString("point_code"), rs.getInt("count"),
                        rs.getObject("order_id", Integer.class)),
                messageId);
        return rows.stream().findFirst();
    }

    /**
     * 加余额。账户不存在时直接建；已存在时把加法交给数据库，避免读改写丢更新。
     */
    public void increaseBalance(String pointCode, int count) {
        jdbcTemplate.update("""
                INSERT INTO point_tbl(point_code, count) VALUES (?, ?)
                ON DUPLICATE KEY UPDATE count = count + ?""", pointCode, count, count);
    }

    /**
     * 查余额，账户不存在返回 0。给测试和后续查询接口用。
     */
    public int balance(String pointCode) {
        List<Integer> counts = jdbcTemplate.queryForList(
                "SELECT count FROM point_tbl WHERE point_code = ?", Integer.class, pointCode);
        return counts.isEmpty() ? 0 : counts.get(0);
    }

    /**
     * 某账户的最近流水，按入账时间倒序。
     *
     * <p>排序带上 {@code id DESC}：同一毫秒两笔时 {@code created_at} 相同，只靠时间排序结果不稳定，
     * 分页/对账都会看到「同一条记录出现在两页」。只走 {@code idx_point_code_created}，不额外加索引。
     */
    public List<PointFlowView> recentFlows(String pointCode, int limit) {
        return jdbcTemplate.query("""
                SELECT message_id, count, order_id, created_at
                FROM point_flow
                WHERE point_code = ?
                ORDER BY created_at DESC, id DESC
                LIMIT ?""",
                (rs, rowNum) -> {
                    String messageId = rs.getString("message_id");
                    int count = rs.getInt("count");
                    // order_id 可空，用 getObject 而不是 getInt + wasNull，避免和后面读 count 的顺序纠缠
                    Integer orderId = rs.getObject("order_id", Integer.class);
                    Timestamp createdAt = rs.getTimestamp("created_at");
                    return new PointFlowView(messageId, count, orderId,
                            createdAt == null ? null : createdAt.toLocalDateTime().format(DISPLAY_FORMAT));
                },
                pointCode, limit);
    }

    /**
     * 查某条消息的流水条数，用于断言幂等。
     */
    public int countFlow(String messageId) {
        Integer total = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM point_flow WHERE message_id = ?", Integer.class, messageId);
        return total == null ? 0 : total;
    }

    /**
     * 已入账流水的身份字段。{@code orderId} 只为日志留证，不参与比对。
     */
    public record StoredFlow(String pointCode, int count, Integer orderId) {
    }
}
