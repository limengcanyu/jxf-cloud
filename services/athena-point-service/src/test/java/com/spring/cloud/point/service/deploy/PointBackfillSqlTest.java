package com.spring.cloud.point.service.deploy;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.mysql.MySQLContainer;
import org.testcontainers.utility.DockerImageName;
import org.yaml.snakeyaml.Yaml;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 回填脚本的真假之分：跑在真实 MySQL 上，断言的是「批次合计是否等于余额」。
 *
 * <p>SQL 不在测试里抄一份，直接读部署清单里 ConfigMap 的那段——否则改了清单、测试还绿，
 * 真跑起来才发现回填多算或漏算。</p>
 */
class PointBackfillSqlTest {

    private static final MySQLContainer MYSQL = new MySQLContainer(DockerImageName.parse("mysql:8.4"))
            .withLabel("io.jxf.project", "jxf-cloud")
            .withDatabaseName("seata_point")
            .withUsername("test")
            .withPassword("test")
            .withUrlParam("connectTimeout", "5000")
            .withUrlParam("socketTimeout", "60000");

    private static final String BACKFILL_SQL = backfillSql();

    static {
        MYSQL.start();
        applySchema();
    }

    private JdbcTemplate jdbcTemplate;

    @BeforeEach
    void setUp() {
        DriverManagerDataSource dataSource = new DriverManagerDataSource(MYSQL.getJdbcUrl(),
                MYSQL.getUsername(), MYSQL.getPassword());
        jdbcTemplate = new JdbcTemplate(dataSource);
        jdbcTemplate.update("DELETE FROM point_lot");
        jdbcTemplate.update("DELETE FROM point_tbl");
    }

    @Test
    @DisplayName("只给没有批次的账户补一个永不过期批次，批次合计等于余额")
    void backfillsAccountsWithoutLots() {
        seedAccount("U-legacy", 120);
        seedAccount("U-zero", 0);

        runBackfill();

        assertEquals(List.of("point-backfill:U-legacy"), messageIds("U-legacy"));
        LotRow lot = lotOf("U-legacy");
        assertEquals(120, lot.count());
        assertEquals(120, lot.remaining());
        assertNull(lot.expireAt(), "回填批次必须永不过期");
        assertEquals(0, messageIds("U-zero").size(), "余额为 0 的账户不需要批次");
    }

    @Test
    @DisplayName("重复执行不新增行：脚本靠「账户没有任何批次」自幂等")
    void isIdempotent() {
        seedAccount("U-legacy", 30);

        runBackfill();
        runBackfill();

        assertEquals(1, messageIds("U-legacy").size());
        assertEquals(30, totalRemaining("U-legacy"));
    }

    @Test
    @DisplayName("已有批次的账户一律不动，即使余额比批次合计多")
    void leavesAlreadyBatchedAccountsAlone() {
        seedAccount("U-new", 70);
        jdbcTemplate.update("""
                INSERT INTO point_lot(point_code, message_id, count, remaining, expire_at, created_at)
                VALUES (?, ?, ?, ?, NULL, NOW(3))""", "U-new", "order-created:9", 40, 40);

        runBackfill();

        assertEquals(List.of("order-created:9"), messageIds("U-new"),
                "余额比批次合计多说明账已经不平，该走对账与 REPAIR，不能靠回填抹平");
    }

    private void runBackfill() {
        for (String rawSql : BACKFILL_SQL.split(";")) {
            String sql = stripComments(rawSql);
            if (!sql.isEmpty()) {
                jdbcTemplate.execute(sql);
            }
        }
    }

    private void seedAccount(String pointCode, int balance) {
        jdbcTemplate.update("INSERT INTO point_tbl(point_code, count) VALUES (?, ?)", pointCode, balance);
    }

    private List<String> messageIds(String pointCode) {
        return jdbcTemplate.queryForList("SELECT message_id FROM point_lot WHERE point_code = ? ORDER BY id",
                String.class, pointCode);
    }

    private int totalRemaining(String pointCode) {
        Integer total = jdbcTemplate.queryForObject(
                "SELECT COALESCE(SUM(remaining), 0) FROM point_lot WHERE point_code = ?", Integer.class, pointCode);
        return total == null ? 0 : total;
    }

    private LotRow lotOf(String pointCode) {
        return jdbcTemplate.queryForObject("""
                        SELECT count, remaining, expire_at FROM point_lot WHERE point_code = ?""",
                (rs, rowNum) -> new LotRow(rs.getInt("count"), rs.getInt("remaining"),
                        rs.getObject("expire_at")), pointCode);
    }

    private record LotRow(int count, int remaining, Object expireAt) {
    }

    @SuppressWarnings("unchecked")
    private static String backfillSql() {
        Path manifest = findManifest("deploy/kubernetes/45-point-backfill.yaml");
        try (InputStream in = Files.newInputStream(manifest)) {
            for (Object document : new Yaml().loadAll(in)) {
                Map<String, Object> item = (Map<String, Object>) document;
                if ("ConfigMap".equals(item.get("kind"))) {
                    Map<String, String> data = (Map<String, String>) item.get("data");
                    assertTrue(data.containsKey("backfill.sql"), "回填 ConfigMap 里没有 backfill.sql");
                    return data.get("backfill.sql");
                }
            }
        } catch (IOException e) {
            throw new IllegalStateException("读取回填清单失败", e);
        }
        throw new IllegalStateException("45-point-backfill.yaml 里没有 ConfigMap");
    }

    private static String stripComments(String sql) {
        return Arrays.stream(sql.split("\n"))
                .filter(line -> !line.trim().startsWith("--"))
                .collect(Collectors.joining("\n"))
                .trim();
    }

    private static void applySchema() {
        String schema = readScript("docs/sql/point.sql");
        try (Connection connection = DriverManager.getConnection(MYSQL.getJdbcUrl(), MYSQL.getUsername(),
                MYSQL.getPassword());
             Statement statement = connection.createStatement()) {
            for (String rawSql : schema.split(";")) {
                String sql = stripComments(rawSql);
                if (!sql.isEmpty()) {
                    statement.execute(sql);
                }
            }
        } catch (SQLException e) {
            throw new IllegalStateException("初始化积分表失败", e);
        }
    }

    private static String readScript(String relativePath) {
        try {
            return Files.readString(findManifest(relativePath));
        } catch (IOException e) {
            throw new IllegalStateException("读取 " + relativePath + " 失败", e);
        }
    }

    private static Path findManifest(String relativePath) {
        Path[] candidates = {Path.of(relativePath), Path.of("../../" + relativePath),
                Path.of("../../../" + relativePath)};
        for (Path candidate : candidates) {
            if (Files.exists(candidate)) {
                return candidate;
            }
        }
        throw new IllegalStateException("未找到 " + relativePath);
    }
}
