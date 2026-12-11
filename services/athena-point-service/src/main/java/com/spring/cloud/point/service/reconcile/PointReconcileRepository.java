package com.spring.cloud.point.service.reconcile;

import java.util.List;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * 对账查询。三条都是整表聚合，一条 SQL 拿全，而不是「先查所有账户再逐个 SUM」的 N+1。
 */
@Repository
public class PointReconcileRepository {

    private final JdbcTemplate jdbcTemplate;

    public PointReconcileRepository(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    /**
     * 余额与流水合计不一致的账户。从 {@code point_tbl} 出发，看不到「有流水没账户行」的情况。
     */
    public List<BalanceMismatch> findBalanceMismatches(int limit) {
        return jdbcTemplate.query("""
                SELECT p.point_code AS point_code, p.count AS balance, COALESCE(SUM(f.count), 0) AS flow_total
                FROM point_tbl p
                LEFT JOIN point_flow f ON f.point_code = p.point_code
                GROUP BY p.point_code, p.count
                HAVING p.count <> COALESCE(SUM(f.count), 0)
                LIMIT ?""",
                (rs, rowNum) -> new BalanceMismatch(rs.getString("point_code"), rs.getInt("balance"),
                        rs.getInt("flow_total")),
                limit);
    }

    /**
     * 余额与批次剩余合计不一致的账户。余额是混合数时，过期任务无法判断该扣哪批，所以这条必须单独查。
     */
    public List<LotMismatch> findLotMismatches(int limit) {
        return jdbcTemplate.query("""
                SELECT p.point_code AS point_code, p.count AS balance, COALESCE(SUM(l.remaining), 0) AS lot_total
                FROM point_tbl p
                LEFT JOIN point_lot l ON l.point_code = p.point_code
                GROUP BY p.point_code, p.count
                HAVING p.count <> COALESCE(SUM(l.remaining), 0)
                LIMIT ?""",
                (rs, rowNum) -> new LotMismatch(rs.getString("point_code"), rs.getInt("balance"),
                        rs.getInt("lot_total")),
                limit);
    }

    /**
     * 有流水但账户行不存在——通常是有人手工删了 {@code point_tbl}，比余额算错更严重。
     *
     * <p>{@code balance} 固定为 0，因此 {@code diff} 是负的流水合计，含义是「余额整个丢了」。
     */
    public List<BalanceMismatch> findOrphanFlows(int limit) {
        return jdbcTemplate.query("""
                SELECT f.point_code AS point_code, SUM(f.count) AS flow_total
                FROM point_flow f
                LEFT JOIN point_tbl p ON p.point_code = f.point_code
                WHERE p.id IS NULL
                GROUP BY f.point_code
                LIMIT ?""",
                (rs, rowNum) -> new BalanceMismatch(rs.getString("point_code"), 0, rs.getInt("flow_total")),
                limit);
    }
}
