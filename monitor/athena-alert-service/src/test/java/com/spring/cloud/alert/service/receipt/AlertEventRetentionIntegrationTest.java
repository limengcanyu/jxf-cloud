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
 * 告警事件留存的真库用例：超期 RESOLVED 删、未超期留、FIRING 再老也不删、孤儿确认才删、一轮只删上限。
 *
 * <p>「FIRING 再老也不删」是这里最关键的一条：它不是历史，是「现在还在响」的事实，
 * {@code /alert/pending} 和恢复通知的去重都靠它。</p>
 */
class AlertEventRetentionIntegrationTest {

    private static final MySQLContainer MYSQL = new MySQLContainer(DockerImageName.parse("mysql:8.4"))
            .withLabel("io.jxf.project", "jxf-cloud")
            .withDatabaseName("alert")
            .withUsername("test")
            .withPassword("test")
            .withUrlParam("connectTimeout", "5000")
            .withUrlParam("socketTimeout", "60000");

    private static final Instant ANCIENT = Instant.parse("2024-01-01T00:00:00Z");

    private static final int DAYS = 180;

    private SimpleMeterRegistry registry;

    private JdbcTemplate jdbcTemplate;

    private AlertEventRetentionService service;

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
        jdbcTemplate.update("DELETE FROM alert_event");
        jdbcTemplate.update("DELETE FROM alert_ack");
        registry = new SimpleMeterRegistry();
        service = new AlertEventRetentionService(jdbcTemplate, DAYS, 500, 20,
                new AlertReceiptMetrics(registry, new AlertReceiptRepository(jdbcTemplate)));
    }

    @Test
    @DisplayName("超期的已恢复事件被删，返回删掉的条数")
    void purgesExpiredResolved() {
        event("fp-r1", "RESOLVED", ANCIENT);
        event("fp-r2", "RESOLVED", ANCIENT.plusSeconds(60));

        AlertEventRetentionService.PurgeResult result = service.purgeOnce(cutoff());

        assertEquals(2, result.deletedEvents());
        assertEquals(0, events(), "两条都早于窗口，全删");
        assertEquals(2.0, purgedCount());
    }

    @Test
    @DisplayName("还没到窗口的已恢复事件留着：边界按 received_at 判")
    void keepsRecentResolved() {
        event("fp-n1", "RESOLVED", Instant.now().minus(Duration.ofDays(3)));
        event("fp-n2", "RESOLVED", Instant.now().minus(Duration.ofDays(400)));

        AlertEventRetentionService.PurgeResult result = service.purgeOnce(cutoff());

        assertEquals(1, result.deletedEvents());
        assertEquals(1, events());
        assertEquals(1, jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM alert_event WHERE fingerprint = 'fp-n1'", Integer.class));
    }

    @Test
    @DisplayName("FIRING 再老也不删：删了等于告警系统失忆")
    void neverPurgesFiring() {
        event("fp-f1", "FIRING", ANCIENT);
        event("fp-f2", "RESOLVED", ANCIENT);

        AlertEventRetentionService.PurgeResult result = service.purgeOnce(Instant.now());

        assertEquals(1, result.deletedEvents(), "只删已恢复的");
        assertEquals(1, jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM alert_event WHERE fingerprint = 'fp-f1' AND status = 'FIRING'",
                Integer.class), "FIRING 用「现在」当截止也不许删");
    }

    @Test
    @DisplayName("确认记录跟着事件走：孤儿删、还有事件的留、刚确认的留")
    void purgesOrphanAcksOnly() {
        // 孤儿：事件早被删了，ack 也早于窗口
        ack("fp-o1", ANCIENT);
        // 还有事件（未超期），ack 再老也得留——它还是这条告警的「已确认」标记
        event("fp-o2", "RESOLVED", Instant.now().minus(Duration.ofDays(2)));
        ack("fp-o2", ANCIENT);
        // 孤儿但刚确认：别把人刚点的确认抹掉
        ack("fp-o3", Instant.now().minus(Duration.ofMinutes(5)));

        AlertEventRetentionService.PurgeResult result = service.purgeOnce(cutoff());

        assertEquals(0, result.deletedEvents());
        assertEquals(1, result.deletedAcks());
        assertEquals(1, jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM alert_ack WHERE fingerprint = 'fp-o2'", Integer.class));
        assertEquals(1, jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM alert_ack WHERE fingerprint = 'fp-o3'", Integer.class));
        assertEquals(0, jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM alert_ack WHERE fingerprint = 'fp-o1'", Integer.class));
    }

    @Test
    @DisplayName("留存边界精确到毫秒，且不随 JVM 时区变：事件与孤儿确认共用一个边界")
    void cutoffIsExactToMillisRegardlessOfJvmZone() {
        // cutoff 钉死，不取 now：换到 UTC 时 cutoff 若跟着偏，这条用例就失去意义
        Instant cutoff = LocalDateTime.of(2026, 6, 1, 0, 0, 0, 500_000_000)
                .atZone(ZoneId.of("Asia/Shanghai")).toInstant();
        event("fp-t1", "RESOLVED", cutoff.minusMillis(1));
        event("fp-t2", "RESOLVED", cutoff);
        event("fp-t3", "RESOLVED", cutoff.plusMillis(1));
        ack("fp-t4", cutoff.minusMillis(1));
        ack("fp-t5", cutoff);

        AlertEventRetentionService.PurgeResult result = service.purgeOnce(cutoff);

        assertEquals(1, result.deletedEvents(), "只有早 1 毫秒那条该删");
        assertEquals(1, result.deletedAcks(), "孤儿确认同理，落在 cutoff 上的留");
        assertEquals(2, events(), "正好落在 cutoff 上的也留：条件是严格小于");
        assertEquals(1, jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM alert_event WHERE fingerprint = 'fp-t2'", Integer.class));
        assertEquals(1, jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM alert_ack WHERE fingerprint = 'fp-t5'", Integer.class));
    }

    @Test
    @DisplayName("一轮最多删 max-batches * batch-size，剩下的下一轮接着删")
    void stopsAtBatchLimit() {
        service = new AlertEventRetentionService(jdbcTemplate, DAYS, 2, 3,
                new AlertReceiptMetrics(registry, new AlertReceiptRepository(jdbcTemplate)));
        for (int i = 0; i < 10; i++) {
            event("fp-l" + i, "RESOLVED", ANCIENT.plusSeconds(i));
        }

        AlertEventRetentionService.PurgeResult result = service.purgeOnce(Instant.now());

        assertEquals(6, result.deletedEvents(), "2 * 3 = 6");
        assertEquals(3, result.batches());
        assertEquals(4, events());

        assertEquals(4, service.purgeOnce(Instant.now()).deletedEvents(), "下一轮把剩下的删完");
        assertEquals(0, events());
    }

    @Test
    @DisplayName("预演只数不删：deletable / orphanAcks / firing 都给对")
    void previewCountsWithoutDeleting() {
        event("fp-p1", "RESOLVED", ANCIENT);
        event("fp-p2", "RESOLVED", Instant.now());
        event("fp-p3", "FIRING", ANCIENT);
        ack("fp-p4", ANCIENT);

        AlertEventRetentionService.Snapshot snapshot = service.preview(Instant.now());

        assertEquals(DAYS, snapshot.days());
        assertEquals(1, snapshot.deletable());
        assertEquals(1, snapshot.orphanAcks());
        assertEquals(1, snapshot.firing());
        assertEquals(3, events(), "预演一条都不许删");
        assertEquals(1, jdbcTemplate.queryForObject("SELECT COUNT(*) FROM alert_ack", Integer.class));
    }

    @Test
    @DisplayName("窗口短于 30 天、批量参数非正：构造期就失败")
    void rejectsSillySettings() {
        AlertReceiptMetrics metrics = new AlertReceiptMetrics(registry,
                new AlertReceiptRepository(jdbcTemplate));
        assertThrows(IllegalArgumentException.class,
                () -> new AlertEventRetentionService(jdbcTemplate, 7, 500, 20, metrics));
        assertThrows(IllegalArgumentException.class,
                () -> new AlertEventRetentionService(jdbcTemplate, DAYS, 0, 20, metrics));
        assertThrows(IllegalArgumentException.class,
                () -> new AlertEventRetentionService(jdbcTemplate, DAYS, 500, 0, metrics));
        assertThrows(IllegalArgumentException.class,
                () -> new AlertEventRetentionScheduler(service, metrics, DAYS, Duration.ZERO, true));
    }

    private static Instant cutoff() {
        return Instant.now().minus(Duration.ofDays(DAYS));
    }

    private void event(String fingerprint, String status, Instant receivedAt) {
        jdbcTemplate.update("INSERT INTO alert_event (fingerprint, alert_name, severity, application, status,"
                        + " summary, starts_at, received_at) VALUES (?, 'AthenaX', 'warning', 'athena-demo', ?,"
                        + " 'demo', ?, ?)",
                fingerprint, status, java.sql.Timestamp.from(receivedAt), java.sql.Timestamp.from(receivedAt));
    }

    private void ack(String fingerprint, Instant ackAt) {
        jdbcTemplate.update("INSERT INTO alert_ack (fingerprint, alert_name, ack_by, note, ack_at, starts_at)"
                        + " VALUES (?, 'AthenaX', 'rock', '看过', ?, ?)",
                fingerprint, java.sql.Timestamp.from(ackAt), java.sql.Timestamp.from(ackAt));
    }

    private int events() {
        return jdbcTemplate.queryForObject("SELECT COUNT(*) FROM alert_event", Integer.class);
    }

    private double purgedCount() {
        io.micrometer.core.instrument.Counter counter = registry.find("athena.alert.event.purged").counter();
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
