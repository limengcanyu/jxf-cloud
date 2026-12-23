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
import java.time.Instant;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/**
 * 把告警推到一个 HTTP webhook。
 *
 * <p>失败不让 Alertmanager 重投（重投会再来一遍，仍然发不出去，只会雪崩）：告警已经落库，
 * 通知发不出去的补偿是**入重投队列**，由 {@link AlertNotifyRetryScheduler} 按退避重发。</p>
 */
@Slf4j
public class AlertWebhookNotifier {

    /**
     * 补发时带的头。首发不带，对端可以用它区分「这条是补的」，忽略它也不影响解析。
     */
    private static final String RETRY_HEADER = "X-Athena-Retry";

    private static final String SIGNATURE_HEADER = "X-Athena-Signature";

    /**
     * 严重度等级。只认这三个词，未知一律当「不知道多严重」放行。
     */
    private static final Map<String, Integer> SEVERITY_RANK = Map.of("critical", 3, "warning", 2, "info", 1);

    private static final String MIN_NONE = "none";

    private static final String KIND_RESOLVED = "resolved";

    private final AlertNotifyProperties.Webhook config;

    private final AlertNotifyProperties.Retry retry;

    private final AlertReceiptMetrics metrics;

    private final AlertNotifyRetryRepository retryRepository;

    private final ObjectMapper objectMapper;

    private final HttpClient client;

    private final String secret;

    /**
     * 推群的最小严重度等级；0 表示不过滤。
     */
    private final int minSeverityRank;

    /**
     * 配置校验放在构造期：{@code enabled=true} 却漏了 URL，应该在启动时炸，而不是等第一条告警来了才发现推不出去。
     */
    public AlertWebhookNotifier(AlertNotifyProperties.Webhook config, AlertNotifyProperties.Retry retry,
                                AlertReceiptMetrics metrics, AlertNotifyRetryRepository retryRepository) {
        this.config = config;
        this.retry = retry;
        this.metrics = metrics;
        this.retryRepository = retryRepository;
        this.objectMapper = new ObjectMapper();
        this.secret = trimToNull(config.getSecret());
        Duration timeout = config.getTimeout();
        if (timeout == null || timeout.isZero() || timeout.isNegative()) {
            throw new IllegalStateException("athena.alert.notify.webhook.timeout 必须为正：" + timeout);
        }
        validateRetry(timeout);
        this.minSeverityRank = minSeverityRank(config.getMinSeverity());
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
     * 重投参数配错就在启动时失败：{@code multiplier <= 1} 退避不增长、{@code maxDelay < initialDelay}
     * 等于把上限写反、租约短于单次超时会让两个实例抢同一条——这三种都不该等到第一条告警才发现。
     */
    private void validateRetry(Duration timeout) {
        if (retry.getMaxAttempts() < 1) {
            throw new IllegalStateException("athena.alert.notify.retry.max-attempts 必须 >= 1：" + retry.getMaxAttempts());
        }
        Duration initial = retry.getInitialDelay();
        if (initial == null || initial.isZero() || initial.isNegative()) {
            throw new IllegalStateException("athena.alert.notify.retry.initial-delay 必须为正：" + initial);
        }
        if (retry.getMultiplier() <= 1) {
            throw new IllegalStateException("athena.alert.notify.retry.multiplier 必须 > 1：" + retry.getMultiplier());
        }
        Duration maxDelay = retry.getMaxDelay();
        if (maxDelay == null || maxDelay.compareTo(initial) < 0) {
            throw new IllegalStateException("athena.alert.notify.retry.max-delay 不能短于 initial-delay："
                    + maxDelay + " < " + initial);
        }
        Duration lease = retry.getClaimLease();
        if (lease == null || lease.compareTo(timeout) <= 0) {
            throw new IllegalStateException("athena.alert.notify.retry.claim-lease 必须大于 webhook.timeout："
                    + lease + " <= " + timeout);
        }
    }

    /**
     * 推一条新响的告警。开关关着、或调用方判定不该发时，记 {@code skipped} 直接返回。
     *
     * <p>发失败时按 {@code athena.alert.notify.retry.enabled} 决定要不要入队；入队本身失败也只记
     * {@code WARN}——告警已经落库，为一条发不出去的通知让 Alertmanager 重投整批，代价更大。</p>
     */
    void fire(AlertEventWrite event) {
        String kind = kind(event.status());
        if (!config.isEnabled()) {
            metrics.notify(AlertNotifyRetryService.CHANNEL, kind, "skipped");
            return;
        }
        if (belowMinSeverity(event, kind)) {
            metrics.notify(AlertNotifyRetryService.CHANNEL, kind, "skipped");
            // 只影响推群，告警本身已经落库；不打这条日志，值班会问「为什么这条没进群」。
            log.info("告警未达推群门槛，只落库：alertname={}, severity={}, min-severity={}",
                    event.alertName(), event.severity(), config.getMinSeverity());
            return;
        }
        String body;
        try {
            body = toJson(event);
        } catch (RuntimeException e) {
            metrics.notify(AlertNotifyRetryService.CHANNEL, kind, "failed");
            log.warn("告警 webhook 报文序列化失败：fingerprint={}, alertname={}，原因：{}",
                    event.fingerprint(), event.alertName(), e.toString());
            return;
        }
        SendResult result = send(body, 0);
        if (result.sent()) {
            metrics.notify(AlertNotifyRetryService.CHANNEL, kind, "sent");
            return;
        }
        metrics.notify(AlertNotifyRetryService.CHANNEL, kind, "failed");
        log.warn("告警 webhook 发送失败：fingerprint={}, alertname={}，原因：{}",
                event.fingerprint(), event.alertName(), result.error());
        enqueue(event, kind, body, result.error());
    }

    /**
     * 真正发一次。{@code attempts} 为 0 表示首发，大于 0 时带上 {@code X-Athena-Retry} 头。
     *
     * <p>入参是**报文原文**而不是事件对象：重投必须原样发，重新序列化会让签名变掉。</p>
     */
    SendResult send(String body, int attempts) {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(config.getUrl().trim()))
                .timeout(config.getTimeout())
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8));
        if (attempts > 0) {
            builder.header(RETRY_HEADER, String.valueOf(attempts));
        }
        if (secret != null) {
            builder.header(SIGNATURE_HEADER, "sha256=" + sign(body));
        }
        try {
            HttpResponse<String> response = client.send(builder.build(),
                    HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (response.statusCode() / 100 == 2) {
                return SendResult.ok();
            }
            return SendResult.failed("HTTP " + response.statusCode() + " " + truncate(response.body()));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return SendResult.failed("被中断：" + e);
        } catch (Exception e) {
            return SendResult.failed(e.toString());
        }
    }

    private void enqueue(AlertEventWrite event, String kind, String body, String error) {
        if (!retry.isEnabled()) {
            return;
        }
        try {
            Instant now = Instant.now();
            retryRepository.enqueue(event.fingerprint(), event.alertName(), kind, event.startsAt(), body,
                    1, now.plus(AlertNotifyRetryBackoff.delay(retry, 1)), error, now);
            metrics.retry("queued");
        } catch (RuntimeException e) {
            log.warn("告警通知入重投队列失败（表没建或库不可用）：fingerprint={}, alertname={}，原因：{}",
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
            // 字段全是字符串与 null，正常走不到这里；真到了就让调用方记 failed。
            throw new IllegalStateException("告警 webhook 报文序列化失败", e);
        }
    }

    /**
     * 指标上的 {@code kind}：响了 / 好了。由状态推导，不给调用方多一个必传参数。
     */
    /**
     * 该不该因为严重度不够而不推。
     *
     * <p>三条例外比等级比较更重要：{@code resolved} 永远推（恢复不通知会让人以为还在响）、
     * {@code severity} 缺失或不在已知词里也推（不知道多严重就当严重）。</p>
     */
    private boolean belowMinSeverity(AlertEventWrite event, String kind) {
        if (minSeverityRank <= 0 || KIND_RESOLVED.equals(kind)) {
            return false;
        }
        Integer actual = SEVERITY_RANK.get(lower(event.severity()));
        return actual != null && actual < minSeverityRank;
    }

    /**
     * {@code none} 或空 → 0（不过滤）；只认 {@code none/warning/critical}，其他一律启动失败。
     */
    private static int minSeverityRank(String minSeverity) {
        String value = lower(minSeverity);
        if (value == null || value.isEmpty() || MIN_NONE.equals(value)) {
            return 0;
        }
        Integer rank = SEVERITY_RANK.get(value);
        // info 不是合法配置值：降噪配到「只推 info 以上」等于没配，直说配错。
        if (rank == null || rank < 2) {
            throw new IllegalStateException("athena.alert.notify.webhook.min-severity 只支持 none/warning/critical："
                    + minSeverity);
        }
        return rank;
    }

    /**
     * 空值统一成空串：{@code Map.of} 不接受 null 键的查询，少一处 NPE 就少一处「缺 severity 时整条通知炸掉」。
     */
    private static String lower(String value) {
        return value == null ? "" : value.trim().toLowerCase(Locale.ROOT);
    }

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

    /**
     * 一次发送的结果。失败时 {@code error} 带上状态码与响应体开头，进库前会被截断到 500 字。
     */
    record SendResult(boolean sent, String error) {

        static SendResult ok() {
            return new SendResult(true, null);
        }

        static SendResult failed(String error) {
            return new SendResult(false, error);
        }
    }
}
