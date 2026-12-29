package com.spring.cloud.stock.service.schema;

import com.spring.cloud.common.exception.ApiException;
import com.spring.cloud.stock.service.dto.StockSchemaView;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Arrays;
import java.util.List;
import java.util.stream.Collectors;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.mysql.MySQLContainer;
import org.testcontainers.utility.DockerImageName;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 结构体检：三条 {@code CHECK} 与三条 {@code idx_created_at} 在不在、缺了给不给 ALTER、
 * 查不动会不会把人带沟里。
 *
 * <p>真 MySQL、纯 JDBC，不启 Spring：这里要钉的是「对着一个真实库能看到什么」，
 * 而 Spring 上下文只会让它慢、让它不稳。表用 {@code docs/sql/stock.sql} 建——
 * 与线上同一个脚本，别处手写的 DDL 会把这个体检验成假的。</p>
 */
class StockSchemaCheckTest {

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
    }

    @BeforeEach
    void restoreSchema() {
        // 上一个用例可能把某条 DROP 掉了：先删再建，让每个用例都从「六条都在」出发。
        dropConstraint("stock_tbl", "chk_stock_count");
        dropConstraint("stock_ledger", "chk_ledger_kind");
        dropConstraint("stock_ledger", "chk_ledger_delta");
        addConstraint("ALTER TABLE stock_tbl ADD CONSTRAINT chk_stock_count CHECK (count >= 0)");
        addConstraint("ALTER TABLE stock_ledger ADD CONSTRAINT chk_ledger_kind"
                + " CHECK (kind IN ('IN', 'OUT', 'ADJUST'))");
        addConstraint("ALTER TABLE stock_ledger ADD CONSTRAINT chk_ledger_delta"
                + " CHECK ((kind = 'OUT' AND delta < 0) OR (kind <> 'OUT' AND delta <> 0))");
        for (String table : List.of("stock_ledger", "stock_deduct", "stock_adjust")) {
            if (!indexExists(table, "idx_created_at")) {
                addConstraint("ALTER TABLE " + table + " ADD KEY idx_created_at (created_at)");
            }
        }
    }

    @Test
    @DisplayName("六条都在：allPresent=true，逐条 present，全都不给 alter")
    void reportsAllPresent() {
        StockSchemaView view = check().check();

        assertTrue(view.allPresent());
        assertEquals(List.of("chk_stock_count", "chk_ledger_kind", "chk_ledger_delta",
                        "idx_created_at", "idx_created_at", "idx_created_at"),
                view.checked().stream().map(StockSchemaView.Checked::name).toList());
        assertEquals(List.of(true, true, true, true, true, true),
                view.checked().stream().map(StockSchemaView.Checked::present).toList());
        assertTrue(view.checked().stream().allMatch(c -> c.alter() == null), "在位就不该给 ALTER，会让人以为还得再跑");
        assertEquals(List.of("stock_tbl", "stock_ledger", "stock_ledger",
                        "stock_ledger", "stock_deduct", "stock_adjust"),
                view.checked().stream().map(StockSchemaView.Checked::table).toList());
        assertNotNull(view.checkedAt());
    }

    @Test
    @DisplayName("老库缺账本那条 created_at 索引：只报它，带 ALTER，另外两条索引仍在位")
    void reportsMissingArchiveIndex() {
        dropIndex("stock_ledger", "idx_created_at");

        StockSchemaView view = check().check();

        assertFalse(view.allPresent());
        StockSchemaView.Checked missing = view.checked().get(3);
        assertEquals("stock_ledger", missing.table());
        assertEquals("idx_created_at", missing.name());
        assertFalse(missing.present());
        assertEquals("ALTER TABLE stock_ledger ADD KEY idx_created_at (created_at);", missing.alter());
        assertTrue(view.checked().subList(4, 6).stream().allMatch(StockSchemaView.Checked::present),
                "别的表的同名索引不能被连坐");
    }

    @Test
    @DisplayName("模拟老库缺 chk_stock_count：只报那一条，带可粘贴的 ALTER，另外两条仍在位")
    void reportsMissingCountCheck() {
        dropConstraint("stock_tbl", "chk_stock_count");

        StockSchemaView view = check().check();

        assertFalse(view.allPresent());
        StockSchemaView.Checked missing = view.checked().get(0);
        assertEquals("chk_stock_count", missing.name());
        assertFalse(missing.present());
        assertEquals("ALTER TABLE stock_tbl ADD CONSTRAINT chk_stock_count CHECK (count >= 0);", missing.alter());
        assertTrue(view.checked().subList(1, 3).stream().allMatch(StockSchemaView.Checked::present));
        assertTrue(view.checked().subList(1, 3).stream().allMatch(c -> c.alter() == null));
    }

    @Test
    @DisplayName("库里有库没表：构造不抛，现查 503——不能叫人对着不存在的表去 ALTER")
    void missingTablesIsUnavailable() {
        StockSchemaCheck onEmptySchema = new StockSchemaCheck(jdbcTemplateFor(MYSQL.getJdbcUrl()
                .replace("/seata_stock", "/information_schema")));

        ApiException error = assertThrows(ApiException.class, onEmptySchema::check);
        assertEquals(HttpStatus.SERVICE_UNAVAILABLE, error.getStatus());
        assertTrue(error.getMessage().contains("还没建全"), error.getMessage());
    }

    @Test
    @DisplayName("库连不上：构造只 WARN 不挡启动，现查 503")
    void unreachableIsUnavailableButStartupSurvives() {
        StockSchemaCheck unreachable = assertDoesNotThrow(() -> new StockSchemaCheck(
                jdbcTemplateFor("jdbc:mysql://127.0.0.1:1/seata_stock?connectTimeout=1500")));

        ApiException error = assertThrows(ApiException.class, unreachable::check);
        assertEquals(HttpStatus.SERVICE_UNAVAILABLE, error.getStatus());
        assertTrue(error.getMessage().contains("查不到库存结构"), error.getMessage());
    }

    private static StockSchemaCheck check() {
        return new StockSchemaCheck(jdbcTemplateFor(MYSQL.getJdbcUrl()));
    }

    private static JdbcTemplate jdbcTemplateFor(String url) {
        DriverManagerDataSource dataSource = new DriverManagerDataSource(url, MYSQL.getUsername(), MYSQL.getPassword());
        dataSource.setDriverClassName("com.mysql.cj.jdbc.Driver");
        return new JdbcTemplate(dataSource);
    }

    private static void dropConstraint(String table, String name) {
        // MySQL 的 DROP CHECK 没有 IF EXISTS，对不存在的约束报 3940；先问字典表再删，比认错误码稳
        try (Connection connection = connect()) {
            Integer exists = new JdbcTemplate(jdbcTemplateFor(MYSQL.getJdbcUrl()).getDataSource())
                    .queryForObject("SELECT COUNT(*) FROM information_schema.TABLE_CONSTRAINTS"
                            + " WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = ? AND CONSTRAINT_NAME = ?",
                            Integer.class, table, name);
            if (exists == null || exists == 0) {
                return;
            }
            try (Statement statement = connection.createStatement()) {
                statement.execute("ALTER TABLE " + table + " DROP CHECK " + name);
            }
        } catch (SQLException | IOException e) {
            throw new IllegalStateException("删约束 " + name + " 失败", e);
        }
    }

    private static boolean indexExists(String table, String index) {
        Integer exists = jdbcTemplateFor(MYSQL.getJdbcUrl()).queryForObject(
                "SELECT COUNT(*) FROM information_schema.STATISTICS"
                        + " WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = ? AND INDEX_NAME = ?",
                Integer.class, table, index);
        return exists != null && exists > 0;
    }

    private static void dropIndex(String table, String index) {
        try (Connection connection = connect(); Statement statement = connection.createStatement()) {
            statement.execute("ALTER TABLE " + table + " DROP INDEX " + index);
        } catch (SQLException | IOException e) {
            throw new IllegalStateException("删索引 " + index + " 失败", e);
        }
    }

    private static void addConstraint(String alter) {
        try (Connection connection = connect(); Statement statement = connection.createStatement()) {
            statement.execute(alter);
        } catch (SQLException | IOException e) {
            throw new IllegalStateException("补约束失败: " + alter, e);
        }
    }

    private static Connection connect() throws SQLException, IOException {
        return DriverManager.getConnection(MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword());
    }

    private static void initSchema() {
        String schema = readScript("docs/sql/stock.sql");
        try (Connection connection = connect(); Statement statement = connection.createStatement()) {
            for (String rawSql : schema.split(";")) {
                String sql = Arrays.stream(rawSql.split("\n"))
                        .filter(line -> !line.trim().startsWith("--"))
                        .collect(Collectors.joining("\n"))
                        .trim();
                if (!sql.isEmpty()) {
                    statement.execute(sql);
                }
            }
        } catch (SQLException | IOException e) {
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
