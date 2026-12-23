package com.spring.cloud.alert.service.receipt;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 出站 webhook 的行为：什么算发成功、什么算失败、签名头对不对、关着开关时一条都不发。
 * 桩用 JDK 自带的 {@link HttpServer}，不起容器也不引第三方依赖。
 */
class AlertWebhookNotifierTest {

    private SimpleMeterRegistry registry;

    private AlertReceiptMetrics metrics;

    private ObjectMapper objectMapper;

    private HttpServer server;

    private final AtomicInteger hits = new AtomicInteger();

    private final AtomicReference<String> lastBody = new AtomicReference<>();

    private final AtomicReference<String> lastSignature = new AtomicReference<>();

    @BeforeEach
    void setUp() throws IOException {
        registry = new SimpleMeterRegistry();
        metrics = new AlertReceiptMetrics(registry, org.mockito.Mockito.mock(AlertReceiptRepository.class));
        objectMapper = new ObjectMapper();
    }

    @AfterEach
    void tearDown() {
        if (server != null) {
            server.stop(0);
        }
    }

    @Test
    @DisplayName("2xx 记 sent，报文里带 alertname 与 startsAt")
    void sendsOn2xx() throws IOException {
        startServer(200, 0);

        notifier(config(url(), (String) null)).fire(event());

        assertEquals(1, hits.get());
        assertEquals(1.0, count("sent"));
        assertEquals("AthenaX", objectMapper.readTree(lastBody.get()).get("alertname").asText());
        assertNull(lastSignature.get(), "没配 secret 就不该带签名头");
    }

    @Test
    @DisplayName("非 2xx 记 failed，不抛")
    void failsOnNon2xx() throws IOException {
        startServer(500, 0);

        notifier(config(url(), (String) null)).fire(event());

        assertEquals(1.0, count("failed"));
        assertEquals(0.0, count("sent"));
    }

    @Test
    @DisplayName("连不上记 failed，不抛")
    void failsWhenUnreachable() throws IOException {
        int deadPort;
        try (ServerSocket socket = new ServerSocket(0)) {
            deadPort = socket.getLocalPort();
        }

        notifier(config("http://127.0.0.1:" + deadPort + "/hook", (String) null)).fire(event());

        assertEquals(1.0, count("failed"));
    }

    @Test
    @DisplayName("超过 timeout 记 failed")
    void failsOnTimeout() throws IOException {
        startServer(200, 400);

        notifier(configTimeout(url(), Duration.ofMillis(100))).fire(event());

        assertEquals(1.0, count("failed"));
    }

    @Test
    @DisplayName("配了 secret 就带 HMAC-SHA256 签名头")
    void signsBody() throws Exception {
        startServer(200, 0);

        notifier(config(url(), "s3cret")).fire(event());

        assertEquals("sha256=" + hmac(lastBody.get(), "s3cret"), lastSignature.get());
    }

    @Test
    @DisplayName("恢复报文带 endsAt，指标 kind=resolved")
    void sendsResolvedWithEndsAt() throws Exception {
        startServer(200, 0);

        notifier(config(url(), (String) null)).fire(resolvedEvent());

        assertEquals("RESOLVED", objectMapper.readTree(lastBody.get()).get("status").asText());
        assertEquals("2026-12-13T08:30:00Z", objectMapper.readTree(lastBody.get()).get("endsAt").asText());
        assertEquals(1.0, count("resolved", "sent"));
        assertEquals(0.0, count("firing", "sent"), "恢复不该混进响了那条");
    }

    @Test
    @DisplayName("响了那条报文里 endsAt 为 null")
    void firingHasNoEndsAt() throws Exception {
        startServer(200, 0);

        notifier(config(url(), (String) null)).fire(event());

        assertTrue(objectMapper.readTree(lastBody.get()).get("endsAt").isNull());
    }

    @Test
    @DisplayName("开关关着：记 skipped，一个请求都不发")
    void skipsWhenDisabled() {
        AlertNotifyProperties.Webhook config = new AlertNotifyProperties.Webhook();
        config.setEnabled(false);

        notifier(config).fire(event());

        assertEquals(0, hits.get());
        assertEquals(1.0, count("skipped"));
    }

    @Test
    @DisplayName("配置错在启动时就炸，而不是等第一条告警")
    void rejectsBadConfig() {
        AlertNotifyProperties.Webhook noUrl = new AlertNotifyProperties.Webhook();
        noUrl.setEnabled(true);
        assertThrows(IllegalStateException.class, () -> notifier(noUrl));

        AlertNotifyProperties.Webhook badScheme = new AlertNotifyProperties.Webhook();
        badScheme.setEnabled(true);
        badScheme.setUrl("ftp://example.com/hook");
        assertThrows(IllegalStateException.class, () -> notifier(badScheme));

        AlertNotifyProperties.Webhook badTimeout = new AlertNotifyProperties.Webhook();
        badTimeout.setTimeout(Duration.ZERO);
        assertThrows(IllegalStateException.class, () -> notifier(badTimeout));

        AlertNotifyProperties.Webhook disabledNoUrl = new AlertNotifyProperties.Webhook();
        disabledNoUrl.setEnabled(false);
        notifier(disabledNoUrl);
    }

    private AlertWebhookNotifier notifier(AlertNotifyProperties.Webhook config) {
        return new AlertWebhookNotifier(config, metrics);
    }

    private AlertNotifyProperties.Webhook config(String url, String secret) {
        AlertNotifyProperties.Webhook config = new AlertNotifyProperties.Webhook();
        config.setEnabled(true);
        config.setUrl(url);
        config.setSecret(secret);
        return config;
    }

    private AlertNotifyProperties.Webhook configTimeout(String url, Duration timeout) {
        AlertNotifyProperties.Webhook config = config(url, null);
        config.setTimeout(timeout);
        return config;
    }

    private void startServer(int status, long delayMillis) throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/hook", exchange -> {
            hits.incrementAndGet();
            lastBody.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            lastSignature.set(exchange.getRequestHeaders().getFirst("X-Athena-Signature"));
            if (delayMillis > 0) {
                try {
                    Thread.sleep(delayMillis);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            exchange.sendResponseHeaders(status, -1);
            exchange.close();
        });
        server.start();
    }

    private String url() {
        return "http://127.0.0.1:" + server.getAddress().getPort() + "/hook";
    }

    private double count(String result) {
        return count("firing", result);
    }

    private double count(String kind, String result) {
        io.micrometer.core.instrument.Counter counter = registry.find("athena.alert.notify")
                .tag("channel", "webhook").tag("kind", kind).tag("result", result).counter();
        return counter == null ? 0.0 : counter.count();
    }

    private static String hmac(String body, String secret) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        return HexFormat.of().formatHex(mac.doFinal(body.getBytes(StandardCharsets.UTF_8)));
    }

    private static AlertEventWrite resolvedEvent() {
        return new AlertEventWrite("fp-1", "AthenaX", "critical", "order-service", "RESOLVED",
                "5xx 超过 1%", "https://example.com/runbook.md#alert-athenax", "{}",
                Instant.parse("2026-12-13T08:00:00Z"), Instant.parse("2026-12-13T08:30:00Z"),
                Instant.parse("2026-12-13T08:30:05Z"));
    }

    private static AlertEventWrite event() {
        return new AlertEventWrite("fp-1", "AthenaX", "critical", "order-service", "FIRING",
                "5xx 超过 1%", "https://example.com/runbook.md#alert-athenax", "{}",
                Instant.parse("2026-12-13T08:00:00Z"), null, Instant.parse("2026-12-13T08:00:05Z"));
    }
}
