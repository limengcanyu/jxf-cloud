package com.spring.cloud.alert.service.receipt;

import java.time.Instant;

/**
 * 告警事件的一行（{@code alert_event}）。{@code status} 是 FIRING / RESOLVED。
 * 查未确认列表时 {@code ackAt} 为空的才可能出现——不为空说明这一轮已经有人确认过。
 */
public record AlertEvent(long id,
                         String fingerprint,
                         String alertName,
                         String severity,
                         String application,
                         String status,
                         String summary,
                         String runbookUrl,
                         String groupKey,
                         Instant startsAt,
                         Instant endsAt,
                         Instant receivedAt,
                         Instant ackAt,
                         String ackBy) {
}
