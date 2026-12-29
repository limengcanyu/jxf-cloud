package com.spring.cloud.order.service;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.testcontainers.mysql.MySQLContainer;
import org.testcontainers.utility.DockerImageName;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * {@code order_tbl.kind} 的约束真的在库里生效：真实 MySQL，直接走 JDBC。
 *
 * <p>验四件事：三个合法值（{@code STOCK}/{@code POINT}/{@code NULL}）都进得去——历史单不能被误伤；
 * 小写 {@code stock} 被拒；{@code STOCKY} 这种「长一点的脏值」被拒（不是被截断成合法值）；
 * {@code UPDATE} 路径同样被拒（只测 {@code INSERT} 会漏掉改数据这条最常走的歪路）。</p>
 */
class OrderKindConstraintTest {

    private static final MySQLContainer MYSQL = new MySQLContainer(DockerImageName.parse("mysql:8.4"))
            .withLabel("io.jxf.project", "jxf-cloud")
            .withDatabaseName("seata_order")
            .withUsername("test")
            .withPassword("test")
            .withUrlParam("connectTimeout", "5000")
            .withUrlParam("socketTimeout", "60000");

    /**
     * MySQL：CHECK 约束被违反。
     */
    private static final int CHECK_VIOLATED = 3819;

    static {
        MYSQL.start();
        initSchema();
    }

    @BeforeEach
    void clean() {
        execute("DELETE FROM order_tbl");
    }

    @Test
    @DisplayName("STOCK、POINT、NULL 都进得去：历史单不能被误伤")
    void acceptsLegalKinds() {
        insert("STOCK");
        insert("POINT");
        insert(null);
        assertEquals(3, count(), "三个合法值都该落地");
    }

    @Test
    @DisplayName("小写 stock 被拒：3819，约束名出现在错误里")
    void rejectsLowercase() {
        SQLException e = assertThrows(SQLException.class, () -> insertThrowing("stock"));
        assertEquals(CHECK_VIOLATED, e.getErrorCode(), e.getMessage());
        assertEquals(0, count());
    }

    @Test
    @DisplayName("STOCKY 被拒：长一点的脏值不会被截断成合法值")
    void rejectsLongerValue() {
        SQLException e = assertThrows(SQLException.class, () -> insertThrowing("STOCKY"));
        assertEquals(CHECK_VIOLATED, e.getErrorCode(), e.getMessage());
        assertEquals(0, count());
    }

    @Test
    @DisplayName("UPDATE 也拦：改数据的路径同样被约束挡住")
    void rejectsUpdate() {
        insert("STOCK");
        SQLException e = assertThrows(SQLException.class,
                () -> executeThrowing("UPDATE order_tbl SET kind = 'stock'"));
        assertEquals(CHECK_VIOLATED, e.getErrorCode(), e.getMessage());
        assertEquals("STOCK", queryKind());
    }

    /**
     * 插一行订单；SQLException 包成运行时异常——准备数据时不该失败。
     */
    private static void insert(String kind) {
        try {
            insertThrowing(kind);
        } catch (SQLException e) {
            throw new IllegalStateException("插入订单失败：" + kind, e);
        }
    }

    /**
     * 插一行订单并让 SQLException 原样抛出：断言「被约束挡住」时要用它。
     */
    private static void insertThrowing(String kind) throws SQLException {
        String kindSql = kind == null ? "NULL" : "'" + kind + "'";
        executeThrowing("INSERT INTO order_tbl(user_id, commodity_code, count, money, kind) "
                + "VALUES ('U000001', 'p1', 1, 5.00, " + kindSql + ")");
    }

    private static int count() {
        try (Connection connection = connection();
             Statement statement = connection.createStatement();
             var rs = statement.executeQuery("SELECT COUNT(*) FROM order_tbl")) {
            rs.next();
            return rs.getInt(1);
        } catch (SQLException e) {
            throw new IllegalStateException("统计失败", e);
        }
    }

    private static String queryKind() {
        try (Connection connection = connection();
             Statement statement = connection.createStatement();
             var rs = statement.executeQuery("SELECT kind FROM order_tbl")) {
            rs.next();
            return rs.getString(1);
        } catch (SQLException e) {
            throw new IllegalStateException("查询 kind 失败", e);
        }
    }

    /**
     * 执行并让 SQLException 原样抛出：断言「被约束挡住」时要用它。
     */
    private static void executeThrowing(String sql) throws SQLException {
        try (Connection connection = connection();
             Statement statement = connection.createStatement()) {
            statement.execute(sql);
        }
    }

    /**
     * 执行并把 SQLException 包成运行时异常：准备与清理用，不该失败。
     */
    private static void execute(String sql) {
        try {
            executeThrowing(sql);
        } catch (SQLException e) {
            throw new IllegalStateException("执行 SQL 失败：" + sql, e);
        }
    }

    private static Connection connection() throws SQLException {
        return DriverManager.getConnection(MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword());
    }

    private static void initSchema() {
        String schema = readScript("docs/sql/order.sql");
        try (Connection connection = connection();
             Statement statement = connection.createStatement()) {
            for (String rawSql : schema.split(";")) {
                String sql = rawSql.lines()
                        .filter(line -> !line.trim().startsWith("--"))
                        .reduce("", (left, right) -> left + "\n" + right)
                        .trim();
                if (!sql.isEmpty()) {
                    statement.execute(sql);
                }
            }
        } catch (SQLException e) {
            throw new IllegalStateException("初始化订单表失败", e);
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
