package com.spring.cloud.order.service.audit;

import com.spring.cloud.common.exception.ApiException;
import com.spring.cloud.order.service.dto.OrderKindAuditView;
import com.spring.cloud.order.service.dto.OrderKindAuditView.Dirty;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.time.ZonedDateTime;
import java.util.List;

/**
 * 订单表 {@code kind} 的体检：整张表里有几行判不了、分别是什么值。
 *
 * <p>上一件给这一列加了 {@code CHECK}，但建表脚本对已有库什么都不做——老库要人手工 {@code ALTER}，
 * 而脏行存在时那条 {@code ALTER} 只报「被违反」，不说有几行、什么值。运行期的脏行更安静：
 * 对账只认 {@code STOCK}，单笔体检认 {@code STOCK}/{@code POINT}，两边都判不了，只在
 * {@code unclassified} 的一个计数里留个影（见 {@code docs/design/order-kind-audit.md} 第 1 节）。</p>
 *
 * <p><b>启动时只说不做、永不抛</b>：构造函数抛异常会让整个上下文起不来，一个体检把服务挡在门外
 * 比它想防的问题严重得多（与 {@code ReleaseSchemaCheck} 同一条理由）。</p>
 */
@Slf4j
@Component
public class OrderKindAudit {

    /**
     * 与约束用同一个比较口径：不带 {@code BINARY} 时 {@code 'stock'} 会被 SQL 当成 {@code 'STOCK'}，
     * 直接不计入脏行——而它恰恰是 Java 认不出来的那种值。
     */
    static final String DIRTY_QUERY = "SELECT kind, COUNT(*) AS cnt FROM order_tbl"
            + " WHERE kind IS NOT NULL AND BINARY kind NOT IN ('STOCK', 'POINT')"
            + " GROUP BY kind ORDER BY COUNT(*) DESC";

    static final String NULL_ROWS_QUERY = "SELECT COUNT(*) FROM order_tbl WHERE kind IS NULL";

    /**
     * 看是哪几行：WARN 里给出去，值班不用自己想 SQL。
     */
    static final String SAMPLE_SQL = "SELECT id, commodity_code, kind FROM order_tbl"
            + " WHERE kind IS NOT NULL AND BINARY kind NOT IN ('STOCK', 'POINT') ORDER BY id LIMIT 50;";

    /**
     * 改完再加约束；重复执行会报 1826（Duplicate check constraint name），说明加过了。
     */
    static final String ALTER_SQL = "ALTER TABLE order_tbl ADD CONSTRAINT ck_order_kind"
            + " CHECK (BINARY kind IN ('STOCK', 'POINT'));";

    private final JdbcTemplate jdbcTemplate;

    public OrderKindAudit(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
        try {
            report(audit());
        } catch (RuntimeException e) {
            log.warn("没查成订单 kind 体检（表不存在、库不可用或没权限），不影响启动：{}", e.getMessage());
        }
    }

    /**
     * 现查一次。
     *
     * @throws ApiException 503 查不动——不给「干净」这种看起来像结论的答案
     */
    public OrderKindAuditView audit() {
        try {
            List<Dirty> dirty = jdbcTemplate.query(DIRTY_QUERY,
                    (rs, rowNum) -> new Dirty(rs.getString("kind"), rs.getLong("cnt")));
            Long nullRows = jdbcTemplate.queryForObject(NULL_ROWS_QUERY, Long.class);
            return new OrderKindAuditView(dirty.isEmpty(), List.copyOf(dirty),
                    nullRows == null ? 0L : nullRows, ZonedDateTime.now());
        } catch (DataAccessException e) {
            throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE,
                    "订单 kind 体检查不动（" + e.getMostSpecificCause().getMessage() + "），没有结论");
        }
    }

    private void report(OrderKindAuditView view) {
        if (view.clean()) {
            log.info("订单 kind 干净：没有非法值，历史单（kind 为空）{} 行", view.nullRows());
            return;
        }
        long total = view.dirty().stream().mapToLong(Dirty::rows).sum();
        StringBuilder detail = new StringBuilder();
        for (Dirty d : view.dirty()) {
            detail.append(detail.isEmpty() ? "" : "、").append('"').append(d.kind()).append("\" ")
                    .append(d.rows()).append(" 行");
        }
        log.warn("订单 kind 有 {} 行判不了（对账进 unclassified、单笔体检是 UNKNOWN_KIND，两处都跳过）：{}。"
                        + "先看是哪几行：{}，改完再加约束：{}",
                total, detail, SAMPLE_SQL, ALTER_SQL);
    }
}
