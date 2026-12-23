package com.spring.cloud.alert.service.receipt;

import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.List;
import java.util.Map;

/**
 * 告警回执：把 Alertmanager webhook 记账、维护确认状态、给值班交接提供查询。
 */
@Service
public class AlertReceiptService {

    static final int DEFAULT_LIMIT = 50;

    static final int MAX_LIMIT = 200;

    private static final String STATUS_FIRING = "FIRING";

    private static final String STATUS_RESOLVED = "RESOLVED";

    private final AlertReceiptRepository repository;

    private final AlertReceiptMetrics metrics;

    private final AlertWebhookNotifier notifier;

    public AlertReceiptService(AlertReceiptRepository repository, AlertReceiptMetrics metrics,
                               AlertWebhookNotifier notifier) {
        this.repository = repository;
        this.metrics = metrics;
        this.notifier = notifier;
    }

    /**
     * 落库一条 webhook。同一批里个别告警缺 fingerprint / alertname 时跳过并打点（脏数据不该让整批失败），
     * 写库异常则原样抛出——Alertmanager 收不到 200 会重投，重复由唯一键收敛。
     */
    public Receipt receive(AlertmanagerPayload payload) {
        if (payload == null || payload.alerts() == null || payload.alerts().isEmpty()) {
            return new Receipt(0, 0);
        }
        Instant now = Instant.now();
        int recorded = 0;
        int skipped = 0;
        for (AlertmanagerPayload.Alert alert : payload.alerts()) {
            String fingerprint = trim(alert.fingerprint());
            Map<String, String> labels = alert.labels() == null ? Map.of() : alert.labels();
            Map<String, String> annotations = alert.annotations() == null ? Map.of() : alert.annotations();
            String alertName = trim(labels.get("alertname"));
            if (fingerprint == null || alertName == null || alert.startsAt() == null) {
                skipped++;
                metrics.event("skipped");
                continue;
            }
            String status = STATUS_RESOLVED.equalsIgnoreCase(alert.status()) ? STATUS_RESOLVED : STATUS_FIRING;
            AlertEventWrite write = new AlertEventWrite(fingerprint, alertName,
                    trim(labels.get("severity")), trim(labels.get("application")), status,
                    trim(annotations.get("summary")), trim(annotations.get("runbook_url")),
                    trim(payload.groupKey()), alert.startsAt(), alert.endsAt(), now);
            String previous = repository.findStatus(fingerprint, alert.startsAt()).orElse(null);
            try {
                repository.upsertEvent(write);
            } catch (RuntimeException e) {
                metrics.event("failed");
                throw e;
            }
            recorded++;
            metrics.event(status.toLowerCase());
            if (shouldNotify(previous, status)) {
                notifier.fire(write);
            } else {
                metrics.notify("webhook", kind(status), "skipped");
            }
        }
        return new Receipt(recorded, skipped);
    }

    /**
     * 确认一个告警。确认的是该 fingerprint 的「最近一轮 FIRING」；
     * 告警已经恢复（最新一轮不是 FIRING）时返回 404——确认一条已经结束的告警没有意义。
     */
    public AckResult ack(AckRequest request) {
        if (request == null) {
            throw new AlertReceiptException("400", "请求体不能为空：{fingerprint, by, note}");
        }
        String fingerprint = trim(request.fingerprint());
        if (fingerprint == null) {
            throw new AlertReceiptException("400", "缺 fingerprint");
        }
        String by = trim(request.by());
        if (by == null) {
            throw new AlertReceiptException("400", "缺 by（谁确认的）");
        }
        AlertEvent event = repository.findLatestFiring(fingerprint)
                .orElseThrow(() -> new AlertReceiptException("404", "没有对应的 FIRING 告警：" + fingerprint));
        Instant ackAt = Instant.now();
        repository.upsertAck(event.fingerprint(), event.alertName(), by, trim(request.note()),
                ackAt, event.startsAt());
        metrics.ack();
        return new AckResult(event.fingerprint(), event.alertName(), event.startsAt(), by, ackAt,
                trim(request.note()));
    }

    public List<AlertEvent> pending(Integer limit) {
        return repository.findPending(clamp(limit));
    }

    /**
     * @param since 可选，ISO-8601（如 {@code 2026-12-13T00:00:00Z}）；不传则从最早一条开始
     */
    public List<AlertEvent> events(String since, Integer limit) {
        Instant from = parseSince(since);
        return repository.findEvents(from, clamp(limit));
    }

    /**
     * 只有「状态发生转换」才推：首次响、响过之后恢复。重投与「没见过它响就来的恢复」都不推。
     */
    private static boolean shouldNotify(String previous, String current) {
        if (STATUS_FIRING.equals(current)) {
            return !STATUS_FIRING.equals(previous);
        }
        return STATUS_FIRING.equals(previous);
    }

    private static String kind(String status) {
        return STATUS_RESOLVED.equals(status) ? "resolved" : "firing";
    }

    private static Instant parseSince(String since) {
        String value = trim(since);
        if (value == null) {
            return Instant.EPOCH;
        }
        try {
            return Instant.parse(value);
        } catch (RuntimeException e) {
            throw new AlertReceiptException("400", "since 要 ISO-8601（如 2026-12-13T00:00:00Z）：" + value);
        }
    }

    private static int clamp(Integer limit) {
        if (limit == null || limit <= 0) {
            return DEFAULT_LIMIT;
        }
        return Math.min(limit, MAX_LIMIT);
    }

    private static String trim(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    /**
     * @param recorded 落库条数（重复投递也算，唯一键收敛成同一行）
     * @param skipped  缺关键字段被跳过的条数
     */
    public record Receipt(int recorded, int skipped) {
    }

    public record AckResult(String fingerprint, String alertName, Instant startsAt, String ackBy, Instant ackAt,
                            String note) {
    }
}
