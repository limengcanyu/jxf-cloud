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

    private AlertNotifyRetryRepository retryRepository;

    private ObjectMapper objectMapper;

    private HttpServer server;

    private final AtomicInteger hits = new AtomicInteger();

    private final AtomicReference<String> lastBody = new AtomicReference<>();

    private final AtomicReference<String> lastSignature = new AtomicReference<>();

    private final AtomicReference<String> lastRetryHeader = new AtomicReference<>();

    @BeforeEach
    void setUp() throws IOException {
        registry = new SimpleMeterRegistry();
        metrics = new AlertReceiptMetrics(registry, org.mockito.Mockito.mock(AlertReceiptRepository.class));
        retryRepository = org.mockito.Mockito.mock(AlertNotifyRetryRepository.class);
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
    @DisplayName("首发失败入队，重投次数从 1 起、下次时间在将来")
    void enqueuesOnFailure() throws IOException {
        startServer(503, 0);

        notifier(config(url(), (String) null)).fire(event());

        org.mockito.ArgumentCaptor<Instant> next = org.mockito.ArgumentCaptor.forClass(Instant.class);
        org.mockito.ArgumentCaptor<Instant> now = org.mockito.ArgumentCaptor.forClass(Instant.class);
        org.mockito.Mockito.verify(retryRepository).enqueue(
                org.mockito.ArgumentMatchers.eq("fp-1"),
                org.mockito.ArgumentMatchers.eq("AthenaX"),
                org.mockito.ArgumentMatchers.eq("firing"),
                org.mockito.ArgumentMatchers.any(Instant.class),
                org.mockito.ArgumentMatchers.contains("\"alertname\":\"AthenaX\""),
                org.mockito.ArgumentMatchers.eq(1),
                next.capture(),
                org.mockito.ArgumentMatchers.contains("HTTP 503"),
                now.capture());
        assertTrue(next.getValue().isAfter(now.getValue()), "第一次重投要排到将来");
        assertEquals(1.0, retryCount("queued"));
    }

    @Test
    @DisplayName("发成功不入队")
    void doesNotEnqueueOnSuccess() throws IOException {
        startServer(200, 0);

        notifier(config(url(), (String) null)).fire(event());

        org.mockito.Mockito.verifyNoInteractions(retryRepository);
        assertEquals(0.0, retryCount("queued"));
    }

    @Test
    @DisplayName("retry 关掉：失败只记账，不入队")
    void doesNotEnqueueWhenRetryDisabled() throws IOException {
        startServer(503, 0);

        notifier(config(url(), (String) null), retryConfig(false)).fire(event());

        org.mockito.Mockito.verifyNoInteractions(retryRepository);
        assertEquals(1.0, count("failed"));
        assertEquals(0.0, retryCount("queued"));
    }

    @Test
    @DisplayName("首发不带 X-Athena-Retry，补发带上次数")
    void setsRetryHeaderOnReplay() throws IOException {
        startServer(200, 0);
        AlertWebhookNotifier notifier = notifier(config(url(), (String) null));

        notifier.fire(event());
        assertNull(lastRetryHeader.get(), "首发不该带补发头");

        notifier.send("{\"alertname\":\"AthenaX\"}", 3);
        assertEquals("3", lastRetryHeader.get());
    }

    @Test
    @DisplayName("重投参数配错在启动时就炸")
    void rejectsBadRetryConfig() {
        AlertNotifyProperties.Webhook config = config("http://127.0.0.1:1/hook", null);

        AlertNotifyProperties.Retry zeroAttempts = retryConfig(true);
        zeroAttempts.setMaxAttempts(0);
        assertThrows(IllegalStateException.class, () -> notifier(config, zeroAttempts));

        AlertNotifyProperties.Retry flatBackoff = retryConfig(true);
        flatBackoff.setMultiplier(1);
        assertThrows(IllegalStateException.class, () -> notifier(config, flatBackoff));

        AlertNotifyProperties.Retry invertedDelay = retryConfig(true);
        invertedDelay.setMaxDelay(Duration.ofMillis(500));
        assertThrows(IllegalStateException.class, () -> notifier(config, invertedDelay));

        AlertNotifyProperties.Retry shortLease = retryConfig(true);
        shortLease.setClaimLease(Duration.ofMillis(500));
        assertThrows(IllegalStateException.class, () -> notifier(config, shortLease));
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
        return notifier(config, retryConfig(true));
    }

    private AlertWebhookNotifier notifier(AlertNotifyProperties.Webhook config, AlertNotifyProperties.Retry retry) {
        return new AlertWebhookNotifier(config, retry, metrics, retryRepository);
    }

    private static AlertNotifyProperties.Retry retryConfig(boolean enabled) {
        AlertNotifyProperties.Retry retry = new AlertNotifyProperties.Retry();
        retry.setEnabled(enabled);
        retry.setInitialDelay(Duration.ofSeconds(1));
        retry.setMaxDelay(Duration.ofSeconds(10));
        retry.setClaimLease(Duration.ofSeconds(30));
        return retry;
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
            lastRetryHeader.set(exchange.getRequestHeaders().getFirst("X-Athena-Retry"));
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

    private double retryCount(String result) {
        io.micrometer.core.instrument.Counter counter = registry.find("athena.alert.notify.retry")
                .tag("result", result).counter();
        return counter == null ? 0.0 : counter.count();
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

    @Test
    @DisplayName("min-severity=none：warning 照推，默认行为不变")
    void pushesWarningByDefault() throws IOException {
        startServer(200, 0);

        notifier(configSeverity(url(), "none")).fire(event("warning"));

        assertEquals(1, hits.get());
        assertEquals(1.0, count("firing", "sent"));
    }

    @Test
    @DisplayName("min-severity=critical：warning 的 firing 不推、记 skipped、不入重投队列")
    void suppressesWarningWhenMinCritical() throws IOException {
        startServer(200, 0);

        notifier(configSeverity(url(), "critical")).fire(event("warning"));

        assertEquals(0, hits.get(), "一条请求都不该发");
        assertEquals(1.0, count("firing", "skipped"));
        assertEquals(0.0, count("firing", "sent"));
        assertEquals(0.0, retryCount("queued"), "主动不发不是发送失败，不能攒进重投队列");
    }

    @Test
    @DisplayName("min-severity=critical：critical 照推")
    void pushesCriticalWhenMinCritical() throws IOException {
        startServer(200, 0);

        notifier(configSeverity(url(), "critical")).fire(event("critical"));

        assertEquals(1, hits.get());
        assertEquals(1.0, count("firing", "sent"));
    }

    @Test
    @DisplayName("min-severity=critical：resolved 永远推（恢复不通知会让人以为还在响）")
    void alwaysPushesResolved() throws IOException {
        startServer(200, 0);

        notifier(configSeverity(url(), "critical")).fire(resolvedEvent("warning"));

        assertEquals(1, hits.get());
        assertEquals(1.0, count("resolved", "sent"));
    }

    @Test
    @DisplayName("min-severity=critical：severity 缺失也推（不知道多严重就当严重）")
    void pushesWhenSeverityMissing() throws IOException {
        startServer(200, 0);

        notifier(configSeverity(url(), "critical")).fire(event(null));

        assertEquals(1, hits.get());
        assertEquals(1.0, count("firing", "sent"));
    }

    @Test
    @DisplayName("min-severity 写错：构造期就失败，别静默当成 none")
    void rejectsUnknownMinSeverity() {
        AlertNotifyProperties.Webhook config = configSeverity("http://127.0.0.1:1/hook", "high");

        assertThrows(IllegalStateException.class, () -> notifier(config));
    }

    private AlertNotifyProperties.Webhook configSeverity(String url, String minSeverity) {
        AlertNotifyProperties.Webhook config = config(url, null);
        config.setMinSeverity(minSeverity);
        return config;
    }

    private static AlertEventWrite resolvedEvent() {
        return new AlertEventWrite("fp-1", "AthenaX", "critical", "order-service", "RESOLVED",
                "5xx 超过 1%", "https://example.com/runbook.md#alert-athenax", "{}",
                Instant.parse("2026-12-13T08:00:00Z"), Instant.parse("2026-12-13T08:30:00Z"),
                Instant.parse("2026-12-13T08:30:05Z"));
    }

    private static AlertEventWrite event() {
        return event("critical");
    }

    private static AlertEventWrite event(String severity) {
        return new AlertEventWrite("fp-1", "AthenaX", severity, "order-service", "FIRING",
                "5xx 超过 1%", "https://example.com/runbook.md#alert-athenax", "{}",
                Instant.parse("2026-12-13T08:00:00Z"), null, Instant.parse("2026-12-13T08:00:05Z"));
    }

    private static AlertEventWrite resolvedEvent(String severity) {
        return new AlertEventWrite("fp-1", "AthenaX", severity, "order-service", "RESOLVED",
                "5xx 超过 1%", "https://example.com/runbook.md#alert-athenax", "{}",
                Instant.parse("2026-12-13T08:00:00Z"), Instant.parse("2026-12-13T08:30:00Z"),
                Instant.parse("2026-12-13T08:30:05Z"));
    }
}
