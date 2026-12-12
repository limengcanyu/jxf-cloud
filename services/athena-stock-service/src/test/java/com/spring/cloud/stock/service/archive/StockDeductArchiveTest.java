package com.spring.cloud.stock.service.archive;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.mysql.MySQLContainer;
import org.testcontainers.utility.DockerImageName;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 幂等表归档：只删窗口外的键，窗口内的一个都不能动。
 *
 * <p>不起 Spring 上下文：归档只有 JdbcTemplate 一个依赖。</p>
 */
class StockDeductArchiveTest {

    private static final MySQLContainer MYSQL = new MySQLContainer(DockerImageName.parse("mysql:8.4"))
            .withDatabaseName("seata_stock")
            .withUsername("test")
            .withPassword("test");

    private static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");

    static {
        MYSQL.start();
        initSchema();
    }

    private JdbcTemplate jdbcTemplate;

    private StockDeductArchiveMetrics metrics;

    @BeforeEach
    void setUp() {
        DriverManagerDataSource dataSource = new DriverManagerDataSource();
        dataSource.setUrl(MYSQL.getJdbcUrl());
        dataSource.setUsername(MYSQL.getUsername());
        dataSource.setPassword(MYSQL.getPassword());
        jdbcTemplate = new JdbcTemplate(dataSource);
        jdbcTemplate.update("DELETE FROM stock_deduct");
        metrics = new StockDeductArchiveMetrics(new SimpleMeterRegistry());
    }

    @Test
    @DisplayName("只删窗口外的行：40 天前删掉、10 天前保留、正好等于 cutoff 的保留")
    void deletesOnlyRowsOlderThanCutoff() {
        insert("old", 40);
        insert("recent", 10);
        insert("boundary", 0);

        Instant cutoff = Instant.now().minus(Duration.ofDays(30));
        assertEquals(1, archiver(100, 10).archiveOnce(cutoff));

        assertEquals(2, count());
        assertEquals(0, countOf("old"));
        assertEquals(1, countOf("recent"));
        assertEquals(1, countOf("boundary"));
    }

    @Test
    @DisplayName("分批生效：batch=2、maxBatches=3 时 7 条过期一轮只删 6 条，下一轮删完")
    void deletesInBatches() {
        for (int i = 0; i < 7; i++) {
            insert("old-" + i, 40);
        }

        StockDeductArchiver archiver = archiver(2, 3);
        Instant cutoff = Instant.now().minus(Duration.ofDays(30));

        assertEquals(6, archiver.archiveOnce(cutoff), "maxBatches=3、batch=2，单轮上限就是 6");
        assertEquals(1, count());
        assertEquals(1, archiver.archiveOnce(cutoff));
        assertEquals(0, count());
    }

    @Test
    @DisplayName("窗口外没有行时返回 0，窗口内的行一行不动")
    void doesNothingWhenNothingIsOld() {
        insert("recent-1", 5);
        insert("recent-2", 20);

        assertEquals(0, archiver(100, 10).archiveOnce(Instant.now().minus(Duration.ofDays(30))));
        assertEquals(2, count());
    }

    @Test
    @DisplayName("删除行数进 Counter：两轮共删 4 条，Counter 累计为 4")
    void countsDeletedRows() {
        for (int i = 0; i < 4; i++) {
            insert("old-" + i, 40);
        }

        StockDeductArchiver archiver = archiver(100, 10);
        Instant cutoff = Instant.now().minus(Duration.ofDays(30));
        archiver.archiveOnce(cutoff);
        archiver.archiveOnce(cutoff);

        assertEquals(4.0, metrics.deletedCounter().count());
    }

    @Test
    @DisplayName("行数 Gauge 每轮采样一次：5 条里删掉 3 条后读数为 2")
    void samplesTableRows() {
        for (int i = 0; i < 3; i++) {
            insert("old-" + i, 40);
        }
        insert("recent-1", 5);
        insert("recent-2", 6);

        archiver(100, 10).archiveOnce(Instant.now().minus(Duration.ofDays(30)));

        assertEquals(2L, metrics.rows(), "行数只增不减通常说明调用方每次都用新键");
    }

    @Test
    @DisplayName("表不存在时 scheduler 只记日志不抛出：一次数据库故障不能把任务打死")
    void schedulerToleratesMissingTable() {
        StockDeductArchiver broken = new StockDeductArchiver(jdbcTemplate, "stock_deduct_missing", 100, 10,
                metrics);
        StockDeductArchiveScheduler scheduler = new StockDeductArchiveScheduler(broken, metrics,
                Duration.ofDays(30), Duration.ofHours(1));

        assertDoesNotThrow(scheduler::archiveSafely);
        assertEquals(1.0, metrics.failedCounter().count(), "失败必须计数，否则「删不动」在监控上看不出来");
        assertEquals(0.0, metrics.deletedCounter().count());
    }

    @Test
    @DisplayName("scheduler 跑一轮就是按保留窗口删：30 天前的没了，29 天前的还在")
    void schedulerUsesRetentionWindow() {
        insert("too-old", 40);
        insert("just-inside", 29);

        StockDeductArchiveScheduler scheduler = new StockDeductArchiveScheduler(
                archiver(100, 10), metrics, Duration.ofDays(30), Duration.ofHours(1));
        scheduler.archiveSafely();

        assertEquals(0, countOf("too-old"));
        assertEquals(1, countOf("just-inside"));
    }

    @Test
    @DisplayName("参数校验：批量/批数/保留窗口/表名写错一律拒绝装配")
    void rejectsInvalidConfiguration() {
        assertTrue(assertThrows(IllegalArgumentException.class,
                () -> new StockDeductArchiver(jdbcTemplate, 0, 10, metrics)).getMessage().contains("batch-size"));
        assertTrue(assertThrows(IllegalArgumentException.class,
                () -> new StockDeductArchiver(jdbcTemplate, 100, 0, metrics)).getMessage().contains("max-batches"));
        assertTrue(assertThrows(IllegalArgumentException.class,
                () -> new StockDeductArchiver(jdbcTemplate, "stock_deduct; DROP TABLE x", 100, 10, metrics))
                .getMessage().contains("表名"));

        StockDeductArchiver archiver = archiver(100, 10);
        assertTrue(assertThrows(IllegalArgumentException.class,
                () -> new StockDeductArchiveScheduler(archiver, metrics, Duration.ofHours(23),
                        Duration.ofHours(1))).getMessage().contains("retention"));
        assertTrue(assertThrows(IllegalArgumentException.class,
                () -> new StockDeductArchiveScheduler(archiver, metrics, Duration.ofDays(30), Duration.ZERO))
                .getMessage().contains("interval"));
    }

    private StockDeductArchiver archiver(int batchSize, int maxBatches) {
        return new StockDeductArchiver(jdbcTemplate, batchSize, maxBatches, metrics);
    }

    private void insert(String deductNo, int daysAgo) {
        jdbcTemplate.update("INSERT INTO stock_deduct(deduct_no, commodity_code, count, created_at) "
                        + "VALUES (?, 'product-1', 1, ?)",
                deductNo, LocalDateTime.now(ZONE).minusDays(daysAgo));
    }

    private int count() {
        Integer value = jdbcTemplate.queryForObject("SELECT COUNT(*) FROM stock_deduct", Integer.class);
        return value == null ? -1 : value;
    }

    private int countOf(String deductNo) {
        Integer value = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM stock_deduct WHERE deduct_no = ?", Integer.class, deductNo);
        return value == null ? -1 : value;
    }

    private static void initSchema() {
        String schema = readScript("docs/sql/stock.sql");
        try (Connection connection = DriverManager.getConnection(MYSQL.getJdbcUrl(), MYSQL.getUsername(),
                MYSQL.getPassword());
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
