package com.spring.cloud.order.service.reconcile;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;

import java.util.List;

/**
 * 对账只读查询：订单侧只读自己的库。
 *
 * <p>用 {@code id <= ?} 的键集分页而不是时间窗：对账关心「最近这批单」，
 * 不给 {@code order_tbl} 加 {@code created_at} 就不必回填历史（见 order-fulfillment-reconcile.md 第 4 节）。</p>
 */
public class OrderReconcileRepository {

    private static final RowMapper<OrderRow> ROW_MAPPER = (rs, rowNum) -> new OrderRow(rs.getInt("id"),
            rs.getString("commodity_code"), rs.getInt("count"), rs.getString("kind"));

    private final JdbcTemplate jdbcTemplate;

    public OrderReconcileRepository(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    /**
     * 当前最大订单 id；表里没有订单时为 {@code null}。
     */
    public Integer findMaxId() {
        return jdbcTemplate.queryForObject("SELECT MAX(id) FROM order_tbl", Integer.class);
    }

    /**
     * 按 id 倒序取最近的一页订单。
     */
    public List<OrderRow> findOrders(int maxId, int limit) {
        return jdbcTemplate.query("SELECT id, commodity_code, count, kind FROM order_tbl "
                + "WHERE id <= ? ORDER BY id DESC LIMIT ?", ROW_MAPPER, maxId, limit);
    }

    /**
     * 按主键取一行订单；没有这张单时为 {@code null}。
     */
    public OrderRow findById(int id) {
        List<OrderRow> rows = jdbcTemplate.query(
                "SELECT id, commodity_code, count, kind FROM order_tbl WHERE id = ?", ROW_MAPPER, id);
        return rows.isEmpty() ? null : rows.get(0);
    }

    /**
     * 同一 id 上界内、{@code kind} 为空的历史单数。
     */
    public int countUnclassified(int maxId) {
        Integer count = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM order_tbl WHERE kind IS NULL AND id <= ?", Integer.class, maxId);
        return count == null ? 0 : count;
    }

    /**
     * 一行订单。
     *
     * @param id            订单主键
     * @param commodityCode 商品编码
     * @param count         数量
     * @param kind          {@code STOCK} / {@code POINT} / {@code null}（历史单）
     */
    public record OrderRow(int id, String commodityCode, int count, String kind) {
    }
}
