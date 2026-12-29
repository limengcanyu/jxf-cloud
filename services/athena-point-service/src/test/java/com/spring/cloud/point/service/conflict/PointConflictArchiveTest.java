package com.spring.cloud.point.service.conflict;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.Arrays;
import java.util.stream.Collectors;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.mysql.MySQLContainer;
import org.testcontainers.utility.DockerImageName;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * 冲突明细归档：只删窗口外、分批受 {@code max-batches × batch-size} 约束、行数跟着更新。
 *
 * <p>窗口内一行都不能动——这张表是追溯证据，删早了就再也查不到「谁把 adjustNo 换了账户」。</p>
 */
class PointConflictArchiveTest {

    private static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");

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

    private PointConflictArchiveMetrics metrics;

    @BeforeEach
    void setUp() {
        DriverManagerDataSource dataSource = new DriverManagerDataSource();
        dataSource.setUrl(MYSQL.getJdbcUrl());
        dataSource.setUsername(MYSQL.getUsername());
        dataSource.setPassword(MYSQL.getPassword());
        jdbcTemplate = new JdbcTemplate(dataSource);
        jdbcTemplate.update("DELETE FROM point_idempotency_conflict");
        metrics = new PointConflictArchiveMetrics(new SimpleMeterRegistry());
    }

    @Test
    @DisplayName("只删窗口外：保留窗口内一行不动")
    void keepsRowsInsideWindow() {
        insertOld("D-old-1", 100);
        insertOld("D-old-2", 120);
        insertOld("A-old-3", 200);
        insertOld("C-fresh-1", 1);
        insertOld("C-fresh-2", 3);

        PointConflictArchiver archiver = new PointConflictArchiver(jdbcTemplate, 100, 20, metrics);
        int deleted = archiver.archiveOnce(Instant.now().minus(java.time.Duration.ofDays(90)));

        assertEquals(3, deleted);
        assertEquals(2, rows());
        assertEquals(2L, metrics.rows(), "行数 Gauge 要跟着刷新");
        assertEquals(3L, metrics.deletedRows());
        assertEquals(0L, metrics.failedRounds());
    }

    @Test
    @DisplayName("分批：一轮删满 max-batches × batch-size 就停，下一轮接着删")
    void stopsAtBatchCapAndContinuesNextRound() {
        for (int i = 0; i < 5; i++) {
            insertOld("D-batch-" + i, 200);
        }
        PointConflictArchiver archiver = new PointConflictArchiver(jdbcTemplate, 2, 2, metrics);
        Instant cutoff = Instant.now().minus(java.time.Duration.ofDays(90));

        assertEquals(4, archiver.archiveOnce(cutoff), "batch-size=2、max-batches=2 单轮最多 4 条");
        assertEquals(1, rows());
        assertEquals(1, archiver.archiveOnce(cutoff), "第二轮删完剩下的 1 条");
        assertEquals(0, rows());
        assertEquals(0, archiver.archiveOnce(cutoff), "清完后再跑是 0，不会报错");
    }

    @Test
    @DisplayName("删不满一批提前结束：不会白跑满 max-batches")
    void stopsEarlyWhenBatchNotFull() {
        insertOld("D-one", 400);
        PointConflictArchiver archiver = new PointConflictArchiver(jdbcTemplate, 500, 20, metrics);

        assertEquals(1, archiver.archiveOnce(Instant.now().minus(java.time.Duration.ofDays(90))));
        assertEquals(0, rows());
    }

    private void insertOld(String bizKey, int daysAgo) {
        LocalDateTime createdAt = LocalDateTime.now(ZONE).minusDays(daysAgo);
        jdbcTemplate.update("INSERT INTO point_idempotency_conflict (kind, biz_key, expected_code, expected_count,"
                        + " actual_code, actual_count, created_at) VALUES (?, ?, ?, ?, ?, ?, ?)",
                kindOf(bizKey), bizKey, "C-account", 10, "C-other", 20, createdAt);
    }

    private static String kindOf(String bizKey) {
        return switch (bizKey.charAt(0)) {
            case 'A' -> "ADJUST";
            case 'C' -> "CREDIT";
            default -> "DEDUCT";
        };
    }

    private int rows() {
        Integer count = jdbcTemplate.queryForObject("SELECT COUNT(*) FROM point_idempotency_conflict", Integer.class);
        return count == null ? 0 : count;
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
                    throw new IllegalStateException("读取脚本失败：" + candidate, e);
                }
            }
        }
        throw new IllegalStateException("找不到脚本：" + relativePath);
    }
}
