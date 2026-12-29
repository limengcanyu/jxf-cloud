package com.spring.cloud.point.service.reconcile;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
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
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.mysql.MySQLContainer;
import org.testcontainers.utility.DockerImageName;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 真实 MySQL 上的对账：正常账户不许误报，余额偏大、偏小、孤儿流水都要能定位到账户与差额。
 *
 * <p>不起 Spring 上下文：对账只有 JdbcTemplate 一个依赖，把 seata/eureka 那一套拉起来只会让用例变慢变脆。
 */
class PointReconcilerTest {

    private static final MySQLContainer MYSQL = new MySQLContainer(DockerImageName.parse("mysql:8.4"))
            .withLabel("io.jxf.project", "jxf-cloud")
            .withDatabaseName("seata_point")
            .withUsername("test")
            .withPassword("test")
            .withUrlParam("connectTimeout", "5000")
            .withUrlParam("socketTimeout", "60000");

    static {
        MYSQL.start();
        initSchema();
    }

    private JdbcTemplate jdbcTemplate;

    private SimpleMeterRegistry registry;

    private PointReconciler reconciler;

    @BeforeEach
    void setUp() {
        DriverManagerDataSource dataSource = new DriverManagerDataSource();
        dataSource.setUrl(MYSQL.getJdbcUrl());
        dataSource.setUsername(MYSQL.getUsername());
        dataSource.setPassword(MYSQL.getPassword());
        jdbcTemplate = new JdbcTemplate(dataSource);
        jdbcTemplate.update("DELETE FROM point_flow");
        jdbcTemplate.update("DELETE FROM point_tbl");
        jdbcTemplate.update("DELETE FROM point_lot");

        registry = new SimpleMeterRegistry();
        reconciler = new PointReconciler(new PointReconcileRepository(jdbcTemplate), registry, 20);
    }

    @Test
    @DisplayName("正常账户零误报")
    void reportsNothingWhenBalanced() {
        credit("m-1", "U-ok", 10);
        credit("m-2", "U-ok", 5);

        PointReconciler.ReconcileResult result = reconciler.reconcileOnce();

        assertEquals(0, result.total());
        assertEquals(0, gauge());
    }

    @Test
    @DisplayName("余额偏大与偏小都能查出，diff 正负正确")
    void findsBothDirections() {
        credit("m-1", "U-more", 10);
        credit("m-2", "U-less", 10);
        jdbcTemplate.update("UPDATE point_tbl SET count = 15 WHERE point_code = 'U-more'");
        jdbcTemplate.update("UPDATE point_tbl SET count = 4 WHERE point_code = 'U-less'");

        PointReconciler.ReconcileResult result = reconciler.reconcileOnce();

        assertEquals(2, result.balanceMismatches());
        assertEquals(0, result.orphanFlows());

        List<BalanceMismatch> mismatches = new PointReconcileRepository(jdbcTemplate).findBalanceMismatches(20);
        BalanceMismatch more = mismatches.stream().filter(m -> m.pointCode().equals("U-more")).findFirst().orElseThrow();
        BalanceMismatch less = mismatches.stream().filter(m -> m.pointCode().equals("U-less")).findFirst().orElseThrow();
        assertEquals(5, more.diff());
        assertEquals(-6, less.diff());
    }

    @Test
    @DisplayName("余额有、批次没有：抓出没有批次支撑的余额")
    void findsBalanceWithoutLots() {
        credit("m-1", "U-nolot", 30);
        jdbcTemplate.update("DELETE FROM point_lot WHERE point_code = 'U-nolot'");

        PointReconciler.ReconcileResult result = reconciler.reconcileOnce();

        assertEquals(0, result.balanceMismatches(), "余额与流水仍是平的");
        assertEquals(1, result.lotMismatches());
        LotMismatch mismatch = new PointReconcileRepository(jdbcTemplate).findLotMismatches(20).get(0);
        assertEquals("U-nolot", mismatch.pointCode());
        assertEquals(30, mismatch.balance());
        assertEquals(0, mismatch.lotTotal());
        assertEquals(30, mismatch.diff());
    }

    @Test
    @DisplayName("按先到期先扣消耗批次后，对账仍然为 0")
    void staysBalancedAfterLotConsumption() {
        credit("m-1", "U-deduct", 10);
        credit("m-2", "U-deduct", 5);
        // 模拟扣掉 13：先扣光先到期那批，再扣 3。扣减同时写负流水，三条数才都等于 2
        jdbcTemplate.update("UPDATE point_lot SET remaining = 0 WHERE message_id = 'm-1'");
        jdbcTemplate.update("UPDATE point_lot SET remaining = 2 WHERE message_id = 'm-2'");
        jdbcTemplate.update("""
                INSERT INTO point_flow(message_id, point_code, count, order_id, created_at)
                VALUES ('point-deduct:reconcile', 'U-deduct', -13, NULL, NOW(3))""");
        jdbcTemplate.update("UPDATE point_tbl SET count = 2 WHERE point_code = 'U-deduct'");

        PointReconciler.ReconcileResult result = reconciler.reconcileOnce();

        assertEquals(0, result.total());
    }

    @Test
    @DisplayName("有流水没有账户行单独归类，diff 是负的流水合计")
    void findsOrphanFlows() {
        credit("m-1", "U-gone", 30);
        jdbcTemplate.update("DELETE FROM point_tbl WHERE point_code = 'U-gone'");

        PointReconciler.ReconcileResult result = reconciler.reconcileOnce();

        assertEquals(0, result.balanceMismatches());
        assertEquals(1, result.orphanFlows());
        BalanceMismatch orphan = new PointReconcileRepository(jdbcTemplate).findOrphanFlows(20).get(0);
        assertEquals("U-gone", orphan.pointCode());
        assertEquals(0, orphan.balance());
        assertEquals(-30, orphan.diff());
    }

    @Test
    @DisplayName("max-mismatch 截断生效，且 gauge 反映最近一轮而不是累计")
    void truncatesAndTracksLastRound() {
        credit("m-a", "U-a", 10);
        credit("m-b", "U-b", 10);
        jdbcTemplate.update("UPDATE point_tbl SET count = 99");
        PointReconciler limited = new PointReconciler(new PointReconcileRepository(jdbcTemplate), registry, 1);

        PointReconciler.ReconcileResult first = limited.reconcileOnce();
        assertEquals(1, first.balanceMismatches());

        jdbcTemplate.update("UPDATE point_tbl SET count = 10");
        PointReconciler.ReconcileResult second = limited.reconcileOnce();
        assertEquals(0, second.total());
        assertEquals(0, gauge());
    }

    @Test
    @DisplayName("Counter 累计、Gauge 取最近一轮")
    void recordsMetrics() {
        credit("m-1", "U-x", 10);
        jdbcTemplate.update("UPDATE point_tbl SET count = 20 WHERE point_code = 'U-x'");

        reconciler.reconcileOnce();
        // 余额被改大后，余额对流水、余额对批次两条检查都会命中同一账户
        assertEquals(2, gauge());
        reconciler.reconcileOnce();
        assertEquals(2, gauge(), "gauge 是最近一轮，不是累计");

        Counter counter = registry.find(PointReconciler.MISMATCH_METRIC).counter();
        assertTrue(counter != null && counter.count() == 4, "counter 应累计两轮各两条");
    }

    private void credit(String messageId, String pointCode, int count) {
        jdbcTemplate.update("""
                INSERT INTO point_flow(message_id, point_code, count, order_id, created_at)
                VALUES (?, ?, ?, NULL, NOW(3))""", messageId, pointCode, count);
        jdbcTemplate.update("""
                INSERT INTO point_lot(point_code, message_id, count, remaining, expire_at, created_at)
                VALUES (?, ?, ?, ?, NULL, NOW(3))""", pointCode, messageId, count, count);
        jdbcTemplate.update("""
                INSERT INTO point_tbl(point_code, count) VALUES (?, ?)
                ON DUPLICATE KEY UPDATE count = count + ?""", pointCode, count, count);
    }

    private double gauge() {
        Gauge gauge = registry.find(PointReconciler.LAST_MISMATCH_METRIC).gauge();
        return gauge == null ? 0 : gauge.value();
    }

    private static void initSchema() {
        String script = readScript("docs/sql/point.sql");
        try (Connection connection = DriverManager.getConnection(MYSQL.getJdbcUrl(), MYSQL.getUsername(),
                MYSQL.getPassword());
             Statement statement = connection.createStatement()) {
            for (String rawSql : script.split(";")) {
                String sql = Arrays.stream(rawSql.split("\n"))
                        .filter(line -> !line.trim().startsWith("--"))
                        .collect(Collectors.joining("\n"))
                        .trim();
                if (!sql.isEmpty()) {
                    statement.execute(sql);
                }
            }
        } catch (SQLException e) {
            throw new IllegalStateException("初始化积分表失败", e);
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
        throw new IllegalStateException("未找到 " + relativePath + "，集成测试无法初始化表结构");
    }
}
