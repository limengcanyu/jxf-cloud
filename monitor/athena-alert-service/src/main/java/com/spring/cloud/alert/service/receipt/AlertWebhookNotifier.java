package com.spring.cloud.alert.service.receipt;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 把「新响的告警」推到一个 HTTP webhook。
 *
 * <p>失败只打 {@code WARN} 并计 {@code result=failed}：告警已经落库，出站失败不该让
 * Alertmanager 重投（重投会再来一遍，仍然发不出去，只会雪崩）。</p>
 */
@Slf4j
public class AlertWebhookNotifier {

    private static final String CHANNEL = "webhook";

    private static final String SIGNATURE_HEADER = "X-Athena-Signature";

    private final AlertNotifyProperties.Webhook config;

    private final AlertReceiptMetrics metrics;

    private final ObjectMapper objectMapper;

    private final HttpClient client;

    private final String secret;

    /**
     * 配置校验放在构造期：{@code enabled=true} 却漏了 URL，应该在启动时炸，而不是等第一条告警来了才发现推不出去。
     */
    public AlertWebhookNotifier(AlertNotifyProperties.Webhook config, AlertReceiptMetrics metrics) {
        this.config = config;
        this.metrics = metrics;
        this.objectMapper = new ObjectMapper();
        this.secret = trimToNull(config.getSecret());
        Duration timeout = config.getTimeout();
        if (timeout == null || timeout.isZero() || timeout.isNegative()) {
            throw new IllegalStateException("athena.alert.notify.webhook.timeout 必须为正：" + timeout);
        }
        if (config.isEnabled()) {
            String url = trimToNull(config.getUrl());
            if (url == null) {
                throw new IllegalStateException("athena.alert.notify.webhook.enabled=true 时必须配 url");
            }
            URI uri = URI.create(url);
            String scheme = uri.getScheme();
            if (!"http".equalsIgnoreCase(scheme) && !"https".equalsIgnoreCase(scheme)) {
                throw new IllegalStateException("athena.alert.notify.webhook.url 只支持 http(s)：" + url);
            }
        }
        this.client = HttpClient.newBuilder().connectTimeout(timeout).build();
    }

    /**
     * 推一条新响的告警。开关关着、或调用方判定不该发时，记 {@code skipped} 直接返回。
     */
    void fire(AlertEventWrite event) {
        String kind = kind(event.status());
        if (!config.isEnabled()) {
            metrics.notify(CHANNEL, kind, "skipped");
            return;
        }
        String body = toJson(event);
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(config.getUrl().trim()))
                .timeout(config.getTimeout())
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8));
        if (secret != null) {
            builder.header(SIGNATURE_HEADER, "sha256=" + sign(body));
        }
        try {
            HttpResponse<String> response = client.send(builder.build(),
                    HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (response.statusCode() / 100 == 2) {
                metrics.notify(CHANNEL, kind, "sent");
            } else {
                metrics.notify(CHANNEL, kind, "failed");
                log.warn("告警 webhook 返回 {}：fingerprint={}, alertname={}, body={}",
                        response.statusCode(), event.fingerprint(), event.alertName(), truncate(response.body()));
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            metrics.notify(CHANNEL, kind, "failed");
            log.warn("告警 webhook 被中断：fingerprint={}, alertname={}", event.fingerprint(), event.alertName());
        } catch (Exception e) {
            metrics.notify(CHANNEL, kind, "failed");
            log.warn("告警 webhook 发送失败：fingerprint={}, alertname={}，原因：{}",
                    event.fingerprint(), event.alertName(), e.toString());
        }
    }

    /**
     * 出站体只带值班要看的字段：谁的、多重、什么时候开始、去看哪。
     */
    private String toJson(AlertEventWrite event) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("fingerprint", event.fingerprint());
        payload.put("alertname", event.alertName());
        payload.put("severity", event.severity());
        payload.put("application", event.application());
        payload.put("status", event.status());
        payload.put("summary", event.summary());
        payload.put("runbookUrl", event.runbookUrl());
        payload.put("startsAt", event.startsAt() == null ? null : event.startsAt().toString());
        payload.put("endsAt", event.endsAt() == null ? null : event.endsAt().toString());
        try {
            return objectMapper.writeValueAsString(payload);
        } catch (JsonProcessingException e) {
            // 字段全是字符串与 null，正常走不到这里；真到了就让 fire 的 catch 记 failed。
            throw new IllegalStateException("告警 webhook 报文序列化失败", e);
        }
    }

    /**
     * 指标上的 {@code kind}：响了 / 好了。由状态推导，不给调用方多一个必传参数。
     */
    private static String kind(String status) {
        return "RESOLVED".equals(status) ? "resolved" : "firing";
    }

    private String sign(String body) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return HexFormat.of().formatHex(mac.doFinal(body.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException("告警 webhook 签名失败", e);
        }
    }

    private static String truncate(String value) {
        if (value == null) {
            return "";
        }
        return value.length() <= 200 ? value : value.substring(0, 200) + "...";
    }

    private static String trimToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }
}
