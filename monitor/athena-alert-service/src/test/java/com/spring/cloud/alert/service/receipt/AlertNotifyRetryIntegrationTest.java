package com.spring.cloud.alert.service.receipt;

import com.sun.net.httpserver.HttpServer;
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
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 重投链路的真库用例：首发失败入队、退避到期后重投成功即删、连败到上限转死信、死信能 replay。
 *
 * <p>桩 HTTP 服务记录每次请求的报文与 {@code X-Athena-Retry} 头，用来钉「重投发的是原文字节」。</p>
 */
class AlertNotifyRetryIntegrationTest {

    private static final MySQLContainer MYSQL = new MySQLContainer(DockerImageName.parse("mysql:8.4"))
            .withLabel("io.jxf.project", "jxf-cloud")
            .withDatabaseName("alert")
            .withUsername("test")
            .withPassword("test")
            .withUrlParam("connectTimeout", "5000")
            .withUrlParam("socketTimeout", "60000");

    private static final String SECRET = "s3cret";

    private static HttpServer server;

    private static final AtomicInteger HITS = new AtomicInteger();

    private static final AtomicInteger STATUS = new AtomicInteger(200);

    private static final AtomicReference<String> FIRST_BODY = new AtomicReference<>();

    private static final AtomicReference<String> LAST_BODY = new AtomicReference<>();

    private static final AtomicReference<String> FIRST_SIGNATURE = new AtomicReference<>();

    private static final AtomicReference<String> LAST_SIGNATURE = new AtomicReference<>();

    private static final AtomicReference<String> LAST_RETRY_HEADER = new AtomicReference<>();

    private SimpleMeterRegistry registry;

    private JdbcTemplate jdbcTemplate;

    private AlertNotifyRetryRepository retryRepository;

    private AlertNotifyRetryService retryService;

    private AlertReceiptService receiptService;

    private AlertNotifyProperties.Retry retryConfig;

    @BeforeAll
    static void startAll() throws IOException {
        MYSQL.start();
        initSchema();
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/hook", exchange -> {
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            if (HITS.getAndIncrement() == 0) {
                FIRST_BODY.set(body);
                FIRST_SIGNATURE.set(exchange.getRequestHeaders().getFirst("X-Athena-Signature"));
            }
            LAST_BODY.set(body);
            LAST_SIGNATURE.set(exchange.getRequestHeaders().getFirst("X-Athena-Signature"));
            LAST_RETRY_HEADER.set(exchange.getRequestHeaders().getFirst("X-Athena-Retry"));
            exchange.sendResponseHeaders(STATUS.get(), -1);
            exchange.close();
        });
        server.start();
    }

    @AfterAll
    static void stopAll() {
        if (server != null) {
            server.stop(0);
        }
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
        jdbcTemplate.update("DELETE FROM alert_notify_retry");
        HITS.set(0);
        STATUS.set(200);
        FIRST_BODY.set(null);
        LAST_BODY.set(null);
        FIRST_SIGNATURE.set(null);
        LAST_SIGNATURE.set(null);
        LAST_RETRY_HEADER.set(null);

        registry = new SimpleMeterRegistry();
        AlertReceiptRepository repository = new AlertReceiptRepository(jdbcTemplate);
        retryRepository = new AlertNotifyRetryRepository(jdbcTemplate);
        AlertReceiptMetrics metrics = new AlertReceiptMetrics(registry, repository);
        retryConfig = retryConfig();
        AlertWebhookNotifier notifier = new AlertWebhookNotifier(webhookConfig(), retryConfig, metrics,
                retryRepository);
        retryService = new AlertNotifyRetryService(retryRepository, notifier, metrics, retryConfig, registry);
        receiptService = new AlertReceiptService(repository, metrics, notifier);
    }

    @Test
    @DisplayName("首发失败入队；到期重投成功即删，补发带 X-Athena-Retry 且报文与签名和首发一致")
    void retriesUntilDelivered() {
        STATUS.set(503);

        receiptService.receive(payload("firing", "fp-r1", "2026-12-13T08:00:00Z"));

        assertEquals(1, rows(), "首发失败要入队");
        Map<String, Object> queued = jdbcTemplate.queryForMap(
                "SELECT kind, status, attempts FROM alert_notify_retry");
        assertEquals("firing", queued.get("kind"));
        assertEquals("PENDING", queued.get("status"));
        assertEquals(1, ((Number) queued.get("attempts")).intValue());
        assertEquals(1.0, retryCount("queued"));

        STATUS.set(200);
        makeDue();

        AlertNotifyRetryService.RunResult result = retryService.runOnce();

        assertEquals(1, result.sent());
        assertEquals(0, rows(), "发成功即删行");
        assertEquals(1.0, retryCount("sent"));
        assertEquals("1", LAST_RETRY_HEADER.get(), "补发要带次数");
        assertEquals(FIRST_BODY.get(), LAST_BODY.get(), "重投必须发原文字节");
        assertEquals(FIRST_SIGNATURE.get(), LAST_SIGNATURE.get(), "报文一样签名才对得上");
    }

    @Test
    @DisplayName("连败到上限转死信：attempts 落在 3、状态 DEAD")
    void goesDeadAfterMaxAttempts() {
        STATUS.set(503);
        receiptService.receive(payload("firing", "fp-r2", "2026-12-13T08:00:00Z"));

        makeDue();
        assertEquals(1, retryService.runOnce().failed());
        assertEquals(2, attempts("fp-r2"));

        makeDue();
        AlertNotifyRetryService.RunResult second = retryService.runOnce();

        assertEquals(1, second.dead());
        Map<String, Object> row = jdbcTemplate.queryForMap(
                "SELECT status, attempts FROM alert_notify_retry WHERE fingerprint = 'fp-r2'");
        assertEquals("DEAD", row.get("status"));
        assertEquals(3, ((Number) row.get("attempts")).intValue());
        assertEquals(1.0, retryCount("exhausted"));
    }

    @Test
    @DisplayName("同一轮同一种通知重复失败：表里只一行，attempts 不被重复入队重置")
    void enqueueIsIdempotentPerTarget() {
        Instant startsAt = Instant.parse("2026-12-13T08:00:00Z");
        Instant now = Instant.now();

        retryRepository.enqueue("fp-r3", "AthenaX", "firing", startsAt, "{}", 1, now.plusSeconds(10), "HTTP 500", now);
        jdbcTemplate.update("UPDATE alert_notify_retry SET attempts = 3");
        retryRepository.enqueue("fp-r3", "AthenaX", "firing", startsAt, "{}", 1, now.plusSeconds(10), "HTTP 502", now);

        assertEquals(1, rows());
        Map<String, Object> row = jdbcTemplate.queryForMap(
                "SELECT attempts, last_error FROM alert_notify_retry WHERE fingerprint = 'fp-r3'");
        assertEquals(3, ((Number) row.get("attempts")).intValue(), "重复入队不能把退避打回起点");
        assertEquals("HTTP 502", row.get("last_error"));
    }

    @Test
    @DisplayName("死信 replay 后能发出去，记 replayed")
    void replaysDeadLetter() {
        STATUS.set(503);
        receiptService.receive(payload("firing", "fp-r4", "2026-12-13T08:00:00Z"));
        makeDue();
        retryService.runOnce();
        makeDue();
        retryService.runOnce();
        long id = jdbcTemplate.queryForObject(
                "SELECT id FROM alert_notify_retry WHERE fingerprint = 'fp-r4'", Long.class);

        AlertNotifyRetryService.ReplayResult replay = retryService.replay(id);
        assertEquals(id, replay.id());
        Map<String, Object> row = jdbcTemplate.queryForMap(
                "SELECT status, attempts FROM alert_notify_retry WHERE id = ?", id);
        assertEquals("PENDING", row.get("status"));
        assertEquals(0, ((Number) row.get("attempts")).intValue());

        STATUS.set(200);
        makeDue();
        assertEquals(1, retryService.runOnce().sent());
        assertEquals(0, rows());
        assertEquals(1.0, retryCount("replayed"));
    }

    @Test
    @DisplayName("replay 的语义：不是死信 409、没有这条 404")
    void replayRejectsWrongState() {
        Instant startsAt = Instant.parse("2026-12-13T08:00:00Z");
        Instant now = Instant.now();
        retryRepository.enqueue("fp-r5", "AthenaX", "firing", startsAt, "{}", 1, now.plusSeconds(10), "HTTP 500", now);
        long pendingId = jdbcTemplate.queryForObject(
                "SELECT id FROM alert_notify_retry WHERE fingerprint = 'fp-r5'", Long.class);

        AlertReceiptException notDead = assertThrows(AlertReceiptException.class,
                () -> retryService.replay(pendingId));
        assertEquals("409", notDead.code());

        AlertReceiptException missing = assertThrows(AlertReceiptException.class,
                () -> retryService.replay(999_999L));
        assertEquals("404", missing.code());
    }

    @Test
    @DisplayName("summary 的 pending/dead 与库一致，列表按状态筛")
    void reportsCountsAndLists() {
        Instant startsAt = Instant.parse("2026-12-13T08:00:00Z");
        Instant now = Instant.now();
        retryRepository.enqueue("fp-r6", "AthenaX", "firing", startsAt, "{}", 1, now.plusSeconds(10), "e", now);
        retryRepository.enqueue("fp-r7", "AthenaX", "resolved", startsAt, "{}", 1, now.plusSeconds(10), "e", now);
        retryRepository.enqueue("fp-r8", "AthenaX", "firing", startsAt, "{}", 1, now.plusSeconds(10), "e", now);
        jdbcTemplate.update("UPDATE alert_notify_retry SET status = 'DEAD' WHERE fingerprint = 'fp-r8'");

        Map<String, Integer> counts = retryService.counts();
        assertEquals(2, counts.get(AlertNotifyRetryRecord.PENDING));
        assertEquals(1, counts.get(AlertNotifyRetryRecord.DEAD));
        assertEquals(2, retryService.list(null, null).size());
        assertEquals(1, retryService.list("dead", null).size());
        assertEquals("fp-r8", retryService.list("dead", null).get(0).fingerprint());
    }

    @Test
    @DisplayName("retry 关掉：首发失败只记账，一行都不入队")
    void doesNotEnqueueWhenRetryDisabled() {
        STATUS.set(503);
        retryConfig.setEnabled(false);

        receiptService.receive(payload("firing", "fp-r9", "2026-12-13T08:00:00Z"));

        assertEquals(0, rows());
        assertTrue(retryService.runOnce().skipped());
        assertEquals(1.0, notifyCount("firing", "failed"));
    }

    private int attempts(String fingerprint) {
        return jdbcTemplate.queryForObject(
                "SELECT attempts FROM alert_notify_retry WHERE fingerprint = ?", Integer.class, fingerprint);
    }

    private int rows() {
        return jdbcTemplate.queryForObject("SELECT COUNT(*) FROM alert_notify_retry", Integer.class);
    }

    private void makeDue() {
        jdbcTemplate.update("UPDATE alert_notify_retry SET next_attempt_at = DATE_SUB(NOW(3), INTERVAL 1 SECOND)");
    }

    private double retryCount(String result) {
        io.micrometer.core.instrument.Counter counter = registry.find("athena.alert.notify.retry")
                .tag("result", result).counter();
        return counter == null ? 0.0 : counter.count();
    }

    private double notifyCount(String kind, String result) {
        io.micrometer.core.instrument.Counter counter = registry.find("athena.alert.notify")
                .tag("channel", "webhook").tag("kind", kind).tag("result", result).counter();
        return counter == null ? 0.0 : counter.count();
    }

    private static AlertNotifyProperties.Webhook webhookConfig() {
        AlertNotifyProperties.Webhook config = new AlertNotifyProperties.Webhook();
        config.setEnabled(true);
        config.setUrl("http://127.0.0.1:" + server.getAddress().getPort() + "/hook");
        config.setTimeout(Duration.ofSeconds(2));
        config.setSecret(SECRET);
        return config;
    }

    private static AlertNotifyProperties.Retry retryConfig() {
        AlertNotifyProperties.Retry retry = new AlertNotifyProperties.Retry();
        retry.setMaxAttempts(3);
        retry.setInitialDelay(Duration.ofMillis(1));
        retry.setMultiplier(2);
        retry.setMaxDelay(Duration.ofMillis(10));
        retry.setInterval(Duration.ofSeconds(1));
        retry.setBatchSize(20);
        retry.setClaimLease(Duration.ofSeconds(5));
        return retry;
    }

    private static AlertmanagerPayload payload(String status, String fingerprint, String startsAt) {
        Map<String, String> labels = Map.of("alertname", "AthenaX", "severity", "critical",
                "application", "order-service");
        Map<String, String> annotations = Map.of("summary", "5xx 超过 1%",
                "runbook_url", "https://example.com/runbook.md#alert-athenax");
        AlertmanagerPayload.Alert alert = new AlertmanagerPayload.Alert(status, labels, annotations,
                Instant.parse(startsAt), null, fingerprint);
        return new AlertmanagerPayload("4", status, "{}", List.of(alert));
    }

    private static void initSchema() {
        StringBuilder script = new StringBuilder(readSchemaScript("alert.sql"));
        try (Connection connection = DriverManager.getConnection(MYSQL.getJdbcUrl(), MYSQL.getUsername(),
                MYSQL.getPassword());
             Statement statement = connection.createStatement()) {
            for (String rawSql : script.toString().split(";")) {
                String sql = stripComments(rawSql);
                if (!sql.isEmpty()) {
                    statement.execute(sql);
                }
            }
        } catch (SQLException e) {
            throw new IllegalStateException("初始化告警表失败", e);
        }
    }

    private static String stripComments(String sql) {
        return Arrays.stream(sql.split("\n"))
                .filter(line -> !line.trim().startsWith("--"))
                .collect(Collectors.joining("\n"))
                .trim();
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
