package com.spring.cloud.alert.service.receipt;

import java.time.Instant;

/**
 * 写 {@code alert_event} 需要的字段（和 {@link AlertEvent} 分开：这张表是追加/覆盖写，
 * 不需要把查询用的 ack 列也带进来）。
 */
public record AlertEventWrite(String fingerprint,
                              String alertName,
                              String severity,
                              String application,
                              String status,
                              String summary,
                              String runbookUrl,
                              String groupKey,
                              Instant startsAt,
                              Instant endsAt,
                              Instant receivedAt) {
}
