package com.spring.cloud.common.message.model;

import lombok.Builder;

import java.time.Instant;

/**
 * 一条本地消息。
 */
@Builder
public record OutboxMessage(
        Long id,
        String messageId,
        String topic,
        String payload,
        OutboxStatus status,
        String owner,
        int retryCount,
        Instant nextRetryAt,
        String lastError,
        Instant createdAt,
        Instant updatedAt) {
}
