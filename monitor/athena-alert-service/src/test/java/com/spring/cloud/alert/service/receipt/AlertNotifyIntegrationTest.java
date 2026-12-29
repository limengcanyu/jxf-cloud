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
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * 「什么时候该发通知」的真库用例：首次响发一条、Alertmanager 重投不再发、恢复不发、
 * 发不出去也不影响落库（{@code receive} 不抛，回执仍算 recorded）。
 */
class AlertNotifyIntegrationTest {

    private static final MySQLContainer MYSQL = new MySQLContainer(DockerImageName.parse("mysql:8.4"))
            .withLabel("io.jxf.project", "jxf-cloud")
            .withDatabaseName("alert")
            .withUsername("test")
            .withPassword("test")
            .withUrlParam("connectTimeout", "5000")
            .withUrlParam("socketTimeout", "60000");

    private static HttpServer server;

    private static final AtomicInteger HITS = new AtomicInteger();

    private static volatile int responseStatus = 200;

    private SimpleMeterRegistry registry;

    private AlertReceiptService service;

    private JdbcTemplate jdbcTemplate;

    @BeforeAll
    static void startAll() throws IOException {
        MYSQL.start();
        initSchema();
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/hook", exchange -> {
            HITS.incrementAndGet();
            exchange.getRequestBody().readAllBytes();
            exchange.sendResponseHeaders(responseStatus, -1);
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
        responseStatus = 200;
        registry = new SimpleMeterRegistry();
        AlertReceiptRepository repository = new AlertReceiptRepository(jdbcTemplate);
        AlertReceiptMetrics metrics = new AlertReceiptMetrics(registry, repository);
        service = new AlertReceiptService(repository, metrics, notifier(metrics, true));
    }

    @Test
    @DisplayName("首次响发一条；同一批重投不再发")
    void notifiesOnlyOnce() {
        AlertReceiptService.Receipt first = service.receive(payload("firing", "fp-1", "2026-12-13T08:00:00Z"));
        AlertReceiptService.Receipt second = service.receive(payload("firing", "fp-1", "2026-12-13T08:00:00Z"));

        assertEquals(1, first.recorded());
        assertEquals(1, second.recorded(), "重投仍算落库一条（唯一键收敛）");
        assertEquals(1, HITS.get(), "只推一次");
        assertEquals(1.0, count("firing", "sent"));
        assertEquals(1.0, count("firing", "skipped"));
    }

    @Test
    @DisplayName("没见过它响就来的恢复：不推")
    void doesNotNotifyOnResolved() {
        service.receive(payload("resolved", "fp-2", "2026-12-13T08:00:00Z"));

        assertEquals(0, HITS.get(), "没见过它响，恢复不该推");
        assertEquals(1.0, count("resolved", "skipped"));
        assertEquals(0.0, count("resolved", "sent"));
    }

    @Test
    @DisplayName("同一 fingerprint 的下一轮 FIRING 是新事件，要再发一条")
    void notifiesOnNewRound() {
        service.receive(payload("firing", "fp-3", "2026-12-13T08:00:00Z"));
        service.receive(payload("firing", "fp-3", "2026-12-13T09:00:00Z"));

        assertEquals(2, HITS.get());
        assertEquals(2.0, count("firing", "sent"));
    }

    @Test
    @DisplayName("发不出去也不影响落库：receive 不抛，仍 recorded=1")
    void keepsReceiptWhenDeliveryFails() {
        responseStatus = 503;

        AlertReceiptService.Receipt receipt = service.receive(payload("firing", "fp-4", "2026-12-13T08:00:00Z"));

        assertEquals(1, receipt.recorded());
        assertEquals(1, jdbcTemplate.queryForObject("SELECT COUNT(*) FROM alert_event", Integer.class));
        assertEquals(1.0, count("firing", "failed"));
    }

    @Test
    @DisplayName("响了之后恢复：推一条 kind=resolved")
    void notifiesOnResolveTransition() {
        service.receive(payload("firing", "fp-6", "2026-12-13T08:00:00Z"));
        service.receive(payload("resolved", "fp-6", "2026-12-13T08:00:00Z"));

        assertEquals(2, HITS.get());
        assertEquals(1.0, count("firing", "sent"));
        assertEquals(1.0, count("resolved", "sent"));
    }

    @Test
    @DisplayName("恢复报文重投：不再推")
    void doesNotNotifyOnRepeatedResolve() {
        service.receive(payload("firing", "fp-7", "2026-12-13T08:00:00Z"));
        service.receive(payload("resolved", "fp-7", "2026-12-13T08:00:00Z"));
        service.receive(payload("resolved", "fp-7", "2026-12-13T08:00:00Z"));

        assertEquals(2, HITS.get());
        assertEquals(1.0, count("resolved", "sent"));
        assertEquals(1.0, count("resolved", "skipped"));
    }

    @Test
    @DisplayName("开关关着：落库照常，通知一条不发")
    void skipsWhenDisabled() {
        AlertReceiptRepository repository = new AlertReceiptRepository(jdbcTemplate);
        AlertReceiptMetrics metrics = new AlertReceiptMetrics(registry, repository);
        service = new AlertReceiptService(repository, metrics, notifier(metrics, false));

        AlertReceiptService.Receipt receipt = service.receive(payload("firing", "fp-5", "2026-12-13T08:00:00Z"));

        assertEquals(1, receipt.recorded());
        assertEquals(0, HITS.get());
        assertEquals(1.0, count("firing", "skipped"));
    }

    private AlertWebhookNotifier notifier(AlertReceiptMetrics metrics, boolean enabled) {
        AlertNotifyProperties.Webhook config = new AlertNotifyProperties.Webhook();
        config.setEnabled(enabled);
        config.setUrl("http://127.0.0.1:" + server.getAddress().getPort() + "/hook");
        config.setTimeout(Duration.ofSeconds(2));
        return new AlertWebhookNotifier(config, retryConfig(), metrics,
                new AlertNotifyRetryRepository(jdbcTemplate));
    }

    private static AlertNotifyProperties.Retry retryConfig() {
        AlertNotifyProperties.Retry retry = new AlertNotifyProperties.Retry();
        retry.setInitialDelay(Duration.ofMillis(1));
        retry.setMaxDelay(Duration.ofMillis(10));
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

    private double count(String kind, String result) {
        io.micrometer.core.instrument.Counter counter = registry.find("athena.alert.notify")
                .tag("channel", "webhook").tag("kind", kind).tag("result", result).counter();
        return counter == null ? 0.0 : counter.count();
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
