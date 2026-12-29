package com.spring.cloud.order.service.audit;

import com.spring.cloud.common.exception.ApiException;
import com.spring.cloud.order.service.dto.OrderKindAuditView;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.ZonedDateTime;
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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 订单「腿」体检的真实行为：真 MySQL、纯 JDBC，不启 Spring 上下文。
 *
 * <p>建表**故意不带 {@code CHECK}**：这个体检正是给「约束还没加上的老库」用的，带上约束就插不进脏行，
 * 也就验不到它该报的东西。</p>
 */
class OrderKindAuditTest {

    private static final MySQLContainer MYSQL = new MySQLContainer(DockerImageName.parse("mysql:8.4"))
            .withLabel("io.jxf.project", "jxf-cloud")
            .withDatabaseName("seata_order")
            .withUsername("test")
            .withPassword("test")
            .withUrlParam("connectTimeout", "5000")
            .withUrlParam("socketTimeout", "60000");

    /**
     * 老库形态：没有 {@code ck_order_kind}。
     */
    private static final String OLD_SCHEMA = "CREATE TABLE IF NOT EXISTS order_tbl ("
            + " id INT AUTO_INCREMENT PRIMARY KEY,"
            + " user_id VARCHAR(64) NOT NULL,"
            + " commodity_code VARCHAR(64) NOT NULL,"
            + " count INT NOT NULL,"
            + " money DECIMAL(10, 2) NOT NULL,"
            + " kind VARCHAR(16) NULL)";

    /**
     * 一个「连得上、但没有 order_tbl」的库：{@code information_schema} 人人可读、也不需要建库权限
     * （测试用户 {@code test} 没有 {@code CREATE DATABASE}，建空库那条路走不通）。
     */
    private static final String NO_ORDER_TABLE_DB = "information_schema";

    static {
        MYSQL.start();
        execute(OLD_SCHEMA);
    }

    private JdbcTemplate jdbcTemplate;

    @BeforeEach
    void setUp() {
        jdbcTemplate = template("seata_order");
        execute("DELETE FROM order_tbl");
    }

    @Test
    @DisplayName("只有 STOCK / POINT / NULL：clean=true，dirty 为空，nullRows 数得对")
    void reportsClean() {
        insert("STOCK");
        insert("POINT");
        insert(null);
        insert(null);

        OrderKindAuditView view = new OrderKindAudit(jdbcTemplate).audit();

        assertTrue(view.clean());
        assertTrue(view.dirty().isEmpty(), "干净时给空数组，不是 null");
        assertEquals(2, view.nullRows(), "历史单要单独报，但不计入脏行");
        assertFalse(view.checkedAt().isAfter(ZonedDateTime.now().plusMinutes(1)), "时刻是这次查询");
    }

    @Test
    @DisplayName("3 行 stock + 1 行 股票：clean=false，两类分组、按行数倒序")
    void reportsDirtyGroups() {
        insert("stock");
        insert("stock");
        insert("stock");
        insert("股票");
        insert("STOCK");

        OrderKindAuditView view = new OrderKindAudit(jdbcTemplate).audit();

        assertFalse(view.clean());
        assertEquals(2, view.dirty().size(), "STOCK 是合法值，不该进脏行");
        assertEquals("stock", view.dirty().get(0).kind(), "行数多的排前面");
        assertEquals(3, view.dirty().get(0).rows());
        assertEquals("股票", view.dirty().get(1).kind());
        assertEquals(1, view.dirty().get(1).rows());
        assertEquals(0, view.nullRows());
    }

    @Test
    @DisplayName("表不存在：构造不抛（不挡启动），现查抛 503 不给「干净」")
    void missingTableIsUnknown() {
        JdbcTemplate empty = template(NO_ORDER_TABLE_DB);

        assertDoesNotThrow(() -> new OrderKindAudit(empty), "体检把服务挡在门外比要防的问题更严重");

        ApiException e = assertThrows(ApiException.class, () -> new OrderKindAudit(empty).audit());
        assertEquals(HttpStatus.SERVICE_UNAVAILABLE, e.getStatus());
        assertTrue(e.getMessage().contains("没有结论"), e.getMessage());
    }

    @Test
    @DisplayName("库连不上：构造不抛，现查抛 503")
    void unreachableDatabaseIsUnknown() {
        JdbcTemplate dead = new JdbcTemplate(new DriverManagerDataSource(
                "jdbc:mysql://127.0.0.1:1/nowhere?connectTimeout=1000", "test", "test"));

        assertDoesNotThrow(() -> new OrderKindAudit(dead));
        assertThrows(ApiException.class, () -> new OrderKindAudit(dead).audit());
    }

    private JdbcTemplate template(String database) {
        return new JdbcTemplate(new DriverManagerDataSource(
                MYSQL.getJdbcUrl().replace("seata_order", database), MYSQL.getUsername(), MYSQL.getPassword()));
    }

    private void insert(String kind) {
        execute("INSERT INTO order_tbl(user_id, commodity_code, count, money, kind) VALUES ('U000001', 'p1', 1, 5.00, "
                + (kind == null ? "NULL" : "'" + kind + "'") + ")");
    }

    private static void execute(String sql) {
        try (Connection connection = DriverManager.getConnection(MYSQL.getJdbcUrl(), MYSQL.getUsername(),
                MYSQL.getPassword());
             Statement statement = connection.createStatement()) {
            statement.execute(sql);
        } catch (SQLException e) {
            throw new IllegalStateException("执行 SQL 失败：" + sql, e);
        }
    }
}
