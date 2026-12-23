package com.spring.cloud.alert.service.receipt;

import java.time.Instant;

/**
 * 重投队列里的一行。
 *
 * <p>{@code payload} 是首发时序列化好的报文原文，重投原样发出去——重新序列化会让
 * {@code X-Athena-Signature} 对不上，对端也就无法判断这是不是同一条的补发。</p>
 */
public record AlertNotifyRetryRecord(long id,
                                     String channel,
                                     String fingerprint,
                                     String alertName,
                                     String kind,
                                     Instant startsAt,
                                     String payload,
                                     String status,
                                     int attempts,
                                     Instant nextAttemptAt,
                                     String lastError,
                                     Instant createdAt,
                                     Instant updatedAt) {

    static final String PENDING = "PENDING";

    static final String DEAD = "DEAD";

    public boolean dead() {
        return DEAD.equals(status);
    }
}
