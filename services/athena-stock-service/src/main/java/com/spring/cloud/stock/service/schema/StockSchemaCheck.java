package com.spring.cloud.stock.service.schema;

import com.spring.cloud.common.exception.ApiException;
import com.spring.cloud.stock.service.dto.StockSchemaView;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * 超卖那道兜底在不在：{@code stock_tbl.count >= 0} 与账本两条 {@code CHECK}，逐条报有没有。
 *
 * <p>为什么需要它：{@code chk_stock_count} 是后来才加进 {@code docs/sql/stock.sql} 的
 * （提交 {@code a869981}），<b>加之前建好的库不会因为重跑脚本而获得它</b>——{@code CREATE TABLE
 * IF NOT EXISTS} 见到表就跳过。代码里的条件更新挡得住绝大部分超卖，但只要有路径绕过它，
 * 负库存就能写进库且没人拦。这是一种很安静的坏状态：服务照常启动、接口全部 200，
 * 只是那道兜底根本不存在。</p>
 *
 * <p>所以这里只做两件事：查一次、把结论说清楚。<b>不建约束</b>——启动期 DDL 会锁表、多实例会撞车，
 * 与 {@code ReleaseSchemaCheck} 同一个立场（见 {@code docs/design/stock-schema-check.md} 第 5 节）。</p>
 *
 * <p><b>永不抛异常</b>：构造函数抛异常会让整个 Spring 上下文起不来。一个结构体检把服务挡在门外，
 * 比它想防的问题严重得多。</p>
 */
@Slf4j
@Component
public class StockSchemaCheck {

    /** 期望存在的三条约束，顺序固定：缺的和在的都列出来，值班不用对着文档拼。 */
    static final List<Expectation> EXPECTED = List.of(
            new Expectation("stock_tbl", "chk_stock_count",
                    "ALTER TABLE stock_tbl ADD CONSTRAINT chk_stock_count CHECK (count >= 0);"),
            new Expectation("stock_ledger", "chk_ledger_kind",
                    "ALTER TABLE stock_ledger ADD CONSTRAINT chk_ledger_kind CHECK (kind IN ('IN', 'OUT', 'ADJUST'));"),
            new Expectation("stock_ledger", "chk_ledger_delta",
                    "ALTER TABLE stock_ledger ADD CONSTRAINT chk_ledger_delta"
                            + " CHECK ((kind = 'OUT' AND delta < 0) OR (kind <> 'OUT' AND delta <> 0));"));

    /** 约束名是常量，直接拼进 SQL，不吃外部输入。 */
    private static final String TABLES_QUERY = "SELECT COUNT(DISTINCT TABLE_NAME) FROM information_schema.TABLES"
            + " WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME IN ('stock_tbl', 'stock_ledger')";

    private static final String CONSTRAINTS_QUERY = "SELECT CONSTRAINT_NAME FROM information_schema.TABLE_CONSTRAINTS"
            + " WHERE TABLE_SCHEMA = DATABASE() AND CONSTRAINT_TYPE = 'CHECK'"
            + " AND CONSTRAINT_NAME IN ('chk_stock_count', 'chk_ledger_kind', 'chk_ledger_delta')";

    private final JdbcTemplate jdbcTemplate;

    public StockSchemaCheck(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
        try {
            StockSchemaView startup = check();
            if (startup.allPresent()) {
                log.info("库存约束三条都在：{}", EXPECTED.stream().map(Expectation::name).toList());
            } else {
                log.warn("库存约束缺 {} 条，兜底不完整（超卖/脏账本拦不住）。补上这些（只跑一次，重复执行会报 Duplicate）：{}",
                        startup.checked().stream().filter(c -> !c.present()).count(),
                        startup.checked().stream().filter(c -> !c.present()).map(StockSchemaView.Checked::alter).toList());
            }
        } catch (RuntimeException e) {
            log.warn("没查成库存约束（表还没建、库不可用或没权限），不影响启动：{}", e.getMessage());
        }
    }

    /**
     * 现查一次：{@code GET /stock/schema} 每次都走这里，不缓存。
     *
     * <p>这个端点存在的全部理由就是「刚跑完 ALTER 的人能立刻看到在位」，缓存换回来的只有
     * 「修好了还报缺」。</p>
     *
     * @throws ApiException 503：表还没建、库连不上、没权限——查不动就不给结论，
     *                      不能把「查不到」当成「没有约束」叫人去 ALTER（表都没建时那句 ALTER 是误导）
     */
    public StockSchemaView check() {
        Integer tables;
        Set<String> found;
        try {
            tables = jdbcTemplate.queryForObject(TABLES_QUERY, Integer.class);
            if (tables == null || tables < 2) {
                throw unavailable("库存表还没建全（stock_tbl / stock_ledger），先跑 docs/sql/stock.sql");
            }
            found = new HashSet<>(jdbcTemplate.queryForList(CONSTRAINTS_QUERY, String.class));
        } catch (DataAccessException e) {
            Throwable cause = e.getMostSpecificCause();
            String note = cause.getMessage() == null ? cause.getClass().getSimpleName() : cause.getMessage();
            throw unavailable("查不到库存约束（库不可用或没权限）: " + note);
        }
        List<StockSchemaView.Checked> checked = new ArrayList<>(EXPECTED.size());
        for (Expectation expectation : EXPECTED) {
            boolean present = found.contains(expectation.name());
            checked.add(new StockSchemaView.Checked(expectation.table(), expectation.name(), present,
                    present ? null : expectation.alter()));
        }
        return new StockSchemaView(checked.stream().allMatch(StockSchemaView.Checked::present),
                List.copyOf(checked), LocalDateTime.now());
    }

    private static ApiException unavailable(String message) {
        return new ApiException(HttpStatus.SERVICE_UNAVAILABLE, message);
    }

    /** 一条期望存在的约束：哪张表、叫什么、缺了补哪句。 */
    record Expectation(String table, String name, String alter) {
    }
}
