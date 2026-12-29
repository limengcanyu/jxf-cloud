package com.spring.cloud.stock.service.schema;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Arrays;
import java.util.Map;
import java.util.stream.Collectors;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.mysql.MySQLContainer;
import org.testcontainers.utility.DockerImageName;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * 归档删的是老行，还是把整张表扫一遍：真 MySQL、20 万行、看执行计划。
 *
 * <p>这条不是「索引存在吗」（那个由 {@link StockSchemaCheckTest} 查字典表），而是「优化器会不会用它」。
 * 两者都必要：索引在、但 `WHERE` 的列不是索引前导列时，字典表查得到、执行计划照样 `type=ALL`——
 * 第 43 件之前的三张表就是这种状态。</p>
 *
 * <p>断言写死 `type=range` 与 `key=idx_created_at`：数据量、分布、`ANALYZE TABLE` 都在这里钉住，
 * 跑出来是什么就是什么，不接受「大约走了索引」。</p>
 */
class StockArchiveIndexTest {

    private static final int ROWS = 200_000;

    private static final MySQLContainer MYSQL = new MySQLContainer(DockerImageName.parse("mysql:8.4"))
            .withLabel("io.jxf.project", "jxf-cloud")
            .withDatabaseName("seata_stock")
            .withUsername("test")
            .withPassword("test")
            .withUrlParam("connectTimeout", "5000")
            .withUrlParam("socketTimeout", "60000");

    static {
        MYSQL.start();
        initSchema();
        seed();
    }

    @Test
    @DisplayName("账本归档：EXPLAIN DELETE 走 idx_created_at 的 range")
    void ledgerArchiveUsesIndex() {
        assertRangeScan("stock_ledger");
    }

    @Test
    @DisplayName("幂等表归档：EXPLAIN DELETE 走 idx_created_at 的 range")
    void deductArchiveUsesIndex() {
        assertRangeScan("stock_deduct");
    }

    @Test
    @DisplayName("调整凭据归档：EXPLAIN DELETE 走 idx_created_at 的 range")
    void adjustArchiveUsesIndex() {
        assertRangeScan("stock_adjust");
    }

    /**
     * 执行计划只看两列：{@code type} 与 {@code key}。`rows` 是估算值，不同版本会变，不进断言。
     *
     * <p>用 {@code EXPLAIN DELETE} 而不是 {@code EXPLAIN SELECT}：要钉的就是归档那条语句本身，
     * 换成 SELECT 等于假设优化器对两者给同一套路径。</p>
     */
    private static void assertRangeScan(String table) {
        Map<String, Object> plan = jdbc().queryForMap(
                "EXPLAIN DELETE FROM " + table + " WHERE created_at < ? LIMIT 1000",
                Timestamp.from(Instant.now().minus(30, ChronoUnit.DAYS)));
        assertEquals("range", String.valueOf(plan.get("type")),
                table + " 的归档语句退化成全表扫了，执行计划：" + plan);
        assertEquals("idx_created_at", String.valueOf(plan.get("key")),
                table + " 没走 idx_created_at，执行计划：" + plan);
    }

    private static JdbcTemplate jdbc() {
        DriverManagerDataSource dataSource = new DriverManagerDataSource(MYSQL.getJdbcUrl(),
                MYSQL.getUsername(), MYSQL.getPassword());
        dataSource.setDriverClassName("com.mysql.cj.jdbc.Driver");
        return new JdbcTemplate(dataSource);
    }

    /**
     * 三张表各灌 20 万行，`created_at` 铺在最近 400 天。
     *
     * <p>为什么非得这个量级：几万行时优化器在「全表扫」和「索引 range」之间会摇摆，断言就成了
     * 碰运气。20 万行、窗口命中一半，range 是它稳定的选择。</p>
     */
    private static void seed() {
        // 整段跑在同一个连接上：DriverManagerDataSource 每条语句换一个连接，
        // SET SESSION 会落在上一个连接里，随后的递归 CTE 仍然被默认的 1000 层卡住。
        try (Connection connection = DriverManager.getConnection(MYSQL.getJdbcUrl(), MYSQL.getUsername(),
                MYSQL.getPassword()); Statement statement = connection.createStatement()) {
            statement.execute("SET SESSION cte_max_recursion_depth = " + (ROWS + 1000));
            statement.execute("""
                    INSERT INTO stock_ledger (commodity_code, kind, delta, balance_after, ref_no, created_at)
                    WITH RECURSIVE seq(n) AS (SELECT 1 UNION ALL SELECT n + 1 FROM seq WHERE n < %d)
                    SELECT CONCAT('p-', n %% 500), 'OUT', -1, 1000000 - n, CONCAT('out-', n),
                           NOW(3) - INTERVAL (n %% 400) DAY
                    FROM seq""".formatted(ROWS));
            statement.execute("""
                    INSERT INTO stock_deduct (deduct_no, commodity_code, count, created_at)
                    WITH RECURSIVE seq(n) AS (SELECT 1 UNION ALL SELECT n + 1 FROM seq WHERE n < %d)
                    SELECT CONCAT('d-', n), CONCAT('p-', n %% 500), 1, NOW(3) - INTERVAL (n %% 400) DAY
                    FROM seq""".formatted(ROWS));
            statement.execute("""
                    INSERT INTO stock_adjust (adjust_no, commodity_code, target_count, delta,
                                              balance_before, balance_after, reason, operator, created_at)
                    WITH RECURSIVE seq(n) AS (SELECT 1 UNION ALL SELECT n + 1 FROM seq WHERE n < %d)
                    SELECT CONCAT('a-', n), CONCAT('p-', n %% 500), 100, 1, 99, 100, '盘点', 'tester',
                           NOW(3) - INTERVAL (n %% 400) DAY
                    FROM seq""".formatted(ROWS));
            for (String table : new String[] {"stock_ledger", "stock_deduct", "stock_adjust"}) {
                statement.execute("ANALYZE TABLE " + table);
            }
        } catch (SQLException e) {
            throw new IllegalStateException("灌测试数据失败", e);
        }
    }

    private static void initSchema() {
        String schema = readScript("docs/sql/stock.sql");
        try (Connection connection = DriverManager.getConnection(MYSQL.getJdbcUrl(), MYSQL.getUsername(),
                MYSQL.getPassword()); Statement statement = connection.createStatement()) {
            for (String rawSql : schema.split(";")) {
                String sql = Arrays.stream(rawSql.split("\n"))
                        .filter(line -> !line.trim().startsWith("--"))
                        .collect(Collectors.joining("\n"))
                        .trim();
                if (!sql.isEmpty()) {
                    statement.execute(sql);
                }
            }
        } catch (SQLException e) {
            throw new IllegalStateException("初始化库存表失败", e);
        }
    }

    private static String readScript(String relativePath) {
        Path[] candidates = {Path.of(relativePath), Path.of("../../" + relativePath),
                Path.of("../../../" + relativePath)};
        for (Path candidate : candidates) {
            if (Files.exists(candidate)) {
                try {
                    return Files.readString(candidate);
                } catch (IOException e) {
                    throw new IllegalStateException("读取 " + candidate + " 失败", e);
                }
            }
        }
        throw new IllegalStateException("未找到 " + relativePath);
    }
}
