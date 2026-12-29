package com.spring.cloud.alert.service.receipt;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.mysql.MySQLContainer;
import org.testcontainers.utility.DockerImageName;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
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
import java.util.Arrays;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * 死信清理的真库用例：超期 DEAD 删、未超期留、PENDING 再老也不删、一轮只删上限那么多、
 * replay 过又从新的 updated_at 起算。
 *
 * <p>「PENDING 再老也不删」是这里最关键的一条：删掉等于把这条通知彻底丢了，不能靠窗口长短兜。</p>
 */
class AlertNotifyRetryArchiverIntegrationTest {

    private static final MySQLContainer MYSQL = new MySQLContainer(DockerImageName.parse("mysql:8.4"))
            .withLabel("io.jxf.project", "jxf-cloud")
            .withDatabaseName("alert")
            .withUsername("test")
            .withPassword("test")
            .withUrlParam("connectTimeout", "5000")
            .withUrlParam("socketTimeout", "60000");

    private static final Instant OLD = Instant.parse("2026-01-01T00:00:00Z");

    private SimpleMeterRegistry registry;

    private JdbcTemplate jdbcTemplate;

    private AlertNotifyRetryArchiver archiver;

    @BeforeAll
    static void startAll() {
        MYSQL.start();
        initSchema();
    }

    @AfterAll
    static void stopAll() {
        MYSQL.stop();
    }

    @BeforeEach
    void setUp() {
        DriverManagerDataSource dataSource = new DriverManagerDataSource();
        dataSource.setUrl(MYSQL.getJdbcUrl());
        dataSource.setUsername(MYSQL.getUsername());
        dataSource.setPassword(MYSQL.getPassword());
        jdbcTemplate = new JdbcTemplate(dataSource);
        jdbcTemplate.update("DELETE FROM alert_notify_retry");
        registry = new SimpleMeterRegistry();
        AlertReceiptMetrics metrics = new AlertReceiptMetrics(registry, new AlertReceiptRepository(jdbcTemplate));
        archiver = new AlertNotifyRetryArchiver(jdbcTemplate, 200, 10, metrics);
    }

    @Test
    @DisplayName("超期死信被删，返回删掉的条数")
    void purgesExpiredDead() {
        insert("fp-a1", "DEAD", OLD);
        insert("fp-a2", "DEAD", OLD.plusSeconds(60));

        int deleted = archiver.purgeOnce(Instant.now().minus(Duration.ofDays(30)));

        assertEquals(2, deleted);
        assertEquals(0, rows(), "两条都早于窗口，全删");
        assertEquals(2.0, purgedCount());
    }

    @Test
    @DisplayName("还没到窗口的死信留着：边界按 updated_at 判")
    void keepsRecentDead() {
        insert("fp-a3", "DEAD", Instant.now().minus(Duration.ofDays(3)));
        insert("fp-a4", "DEAD", Instant.now().minus(Duration.ofDays(40)));

        int deleted = archiver.purgeOnce(Instant.now().minus(Duration.ofDays(30)));

        assertEquals(1, deleted);
        assertEquals(1, rows());
        assertEquals(1, jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM alert_notify_retry WHERE fingerprint = 'fp-a3'", Integer.class));
    }

    @Test
    @DisplayName("PENDING 再老也不删：删掉等于把这条通知彻底丢了")
    void neverPurgesPending() {
        insert("fp-a5", "PENDING", OLD);
        insert("fp-a6", "DEAD", OLD);

        int deleted = archiver.purgeOnce(Instant.now());

        assertEquals(1, deleted, "只删死信");
        assertEquals(1, jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM alert_notify_retry WHERE fingerprint = 'fp-a5' AND status = 'PENDING'",
                Integer.class), "PENDING 用了「现在」当截止也不许删");
    }

    @Test
    @DisplayName("截止时刻精确到毫秒，且不随 JVM 时区变：边界那一毫秒必须留住")
    void cutoffIsExactToMillisRegardlessOfJvmZone() {
        // cutoff 钉死在一个具体时刻，不取 now——否则换到 UTC 时 cutoff 跟着一起偏，用例就永远绿
        Instant cutoff = LocalDateTime.of(2026, 6, 1, 0, 0, 0, 500_000_000)
                .atZone(ZoneId.of("Asia/Shanghai")).toInstant();
        insert("fp-m1", "DEAD", cutoff.minusMillis(1));
        insert("fp-m2", "DEAD", cutoff);
        insert("fp-m3", "DEAD", cutoff.plusMillis(1));

        int deleted = archiver.purgeOnce(cutoff);

        assertEquals(1, deleted, "只有早 1 毫秒那条该删");
        assertEquals(2, rows(), "正好落在 cutoff 上的也留：条件是严格小于");
        assertEquals(0, jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM alert_notify_retry WHERE fingerprint = 'fp-m1'", Integer.class));
    }

    @Test
    @DisplayName("一轮最多删 max-batches * batch-size，剩下的下一轮接着删")
    void stopsAtBatchLimit() {
        archiver = new AlertNotifyRetryArchiver(jdbcTemplate, 2, 3,
                new AlertReceiptMetrics(registry, new AlertReceiptRepository(jdbcTemplate)));
        for (int i = 0; i < 10; i++) {
            insert("fp-l" + i, "DEAD", OLD.plusSeconds(i));
        }

        int deleted = archiver.purgeOnce(Instant.now());

        assertEquals(6, deleted, "2 * 3 = 6");
        assertEquals(4, rows());

        assertEquals(4, archiver.purgeOnce(Instant.now()), "下一轮把剩下的删完");
        assertEquals(0, rows());
    }

    @Test
    @DisplayName("被 replay 过又死掉的行，按新的 updated_at 算寿命")
    void replayRestartsLifetime() {
        // created_at 很旧，但最后一次尝试是两天前——人工救过，应该重新算
        jdbcTemplate.update("INSERT INTO alert_notify_retry (channel, fingerprint, alert_name, kind, starts_at,"
                        + " payload, status, attempts, next_attempt_at, last_error, created_at, updated_at)"
                        + " VALUES ('webhook', 'fp-a7', 'AthenaX', 'firing', NOW(3), '{}', 'DEAD', 5, NOW(3),"
                        + " 'HTTP 503', ?, ?)",
                java.sql.Timestamp.from(OLD), java.sql.Timestamp.from(Instant.now().minus(Duration.ofDays(2))));

        int deleted = archiver.purgeOnce(Instant.now().minus(Duration.ofDays(30)));

        assertEquals(0, deleted);
        assertEquals(1, rows(), "寿命从最后一次尝试起算，不能因为 created_at 老就删");
    }

    @Test
    @DisplayName("保留窗口短于 7 天、批量参数非正：构造期就失败")
    void rejectsSillySettings() {
        AlertReceiptMetrics metrics = new AlertReceiptMetrics(registry, new AlertReceiptRepository(jdbcTemplate));
        assertThrows(IllegalArgumentException.class,
                () -> new AlertNotifyRetryArchiveScheduler(archiver, metrics, Duration.ofDays(3),
                        Duration.ofHours(1), true));
        assertThrows(IllegalArgumentException.class,
                () -> new AlertNotifyRetryArchiver(jdbcTemplate, 0, 10, metrics));
        assertThrows(IllegalArgumentException.class,
                () -> new AlertNotifyRetryArchiver(jdbcTemplate, 10, 0, metrics));
    }

    private void insert(String fingerprint, String status, Instant updatedAt) {
        jdbcTemplate.update("INSERT INTO alert_notify_retry (channel, fingerprint, alert_name, kind, starts_at,"
                        + " payload, status, attempts, next_attempt_at, last_error, created_at, updated_at)"
                        + " VALUES ('webhook', ?, 'AthenaX', 'firing', ?, '{}', ?, 3, ?, 'HTTP 503', ?, ?)",
                fingerprint, java.sql.Timestamp.from(updatedAt), status, java.sql.Timestamp.from(updatedAt),
                java.sql.Timestamp.from(updatedAt), java.sql.Timestamp.from(updatedAt));
    }

    private int rows() {
        return jdbcTemplate.queryForObject("SELECT COUNT(*) FROM alert_notify_retry", Integer.class);
    }

    private double purgedCount() {
        io.micrometer.core.instrument.Counter counter = registry.find("athena.alert.notify.retry.purged").counter();
        return counter == null ? 0.0 : counter.count();
    }

    private static void initSchema() {
        String script = readSchemaScript("alert.sql");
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
            throw new IllegalStateException("初始化告警表失败", e);
        }
    }

    private static String readSchemaScript(String fileName) {
        Path[] candidates = {Path.of("docs/sql/" + fileName),
                Path.of("../../docs/sql/" + fileName),
                Path.of("../../../docs/sql/" + fileName)};
        for (Path candidate : candidates) {
            if (Files.exists(candidate)) {
                try {
                    return Files.readString(candidate, StandardCharsets.UTF_8);
                } catch (IOException e) {
                    throw new IllegalStateException("读取 " + candidate + " 失败", e);
                }
            }
        }
        throw new IllegalStateException("未找到 docs/sql/" + fileName + "，集成测试无法初始化表结构");
    }
}
