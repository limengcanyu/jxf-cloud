package com.spring.cloud.common.message.core;

import com.spring.cloud.common.message.config.ReliableMessageProperties;
import com.spring.cloud.common.message.model.OutboxMessage;
import com.spring.cloud.common.message.store.OutboxStore;
import com.spring.cloud.common.message.transport.MessageSender;
import lombok.extern.slf4j.Slf4j;

import java.time.Duration;
import java.time.Instant;
import java.util.List;

/**
 * 投递器：抢占一批消息 → 逐条投递 → 按结果标记状态。
 * <p>
 * 只有它知道重试策略；存储层只负责状态流转，传输层只负责送出去。
 */
@Slf4j
public class OutboxDispatcher {

    private static final int MAX_ERROR_LENGTH = 500;

    private final OutboxStore outboxStore;

    private final MessageSender messageSender;

    private final ReliableMessageProperties properties;

    private final String instanceId;

    public OutboxDispatcher(OutboxStore outboxStore, MessageSender messageSender,
                            ReliableMessageProperties properties, String instanceId) {
        this.outboxStore = outboxStore;
        this.messageSender = messageSender;
        this.properties = properties;
        this.instanceId = instanceId;
    }

    /**
     * 跑一轮：没有待投递消息时直接返回空结果。
     */
    public DispatchResult dispatchOnce() {
        Instant now = Instant.now();
        List<OutboxMessage> messages = outboxStore.claim(instanceId, now,
                properties.getLockTimeout(), properties.getBatchSize());
        if (messages.isEmpty()) {
            return DispatchResult.empty();
        }
        int sent = 0;
        int retried = 0;
        int dead = 0;
        for (OutboxMessage message : messages) {
            Instant dispatchAt = Instant.now();
            try {
                messageSender.send(message);
                outboxStore.markSent(message.id(), dispatchAt);
                sent++;
            } catch (Exception e) {
                int attempts = message.retryCount() + 1;
                String error = truncate(e.getClass().getSimpleName() + ": " + e.getMessage());
                if (attempts >= properties.getMaxRetry()) {
                    outboxStore.markDead(message.id(), error, dispatchAt);
                    log.error("消息重试耗尽转死信：messageId={}, topic={}, attempts={}",
                            message.messageId(), message.topic(), attempts, e);
                    dead++;
                } else {
                    Instant nextRetryAt = dispatchAt.plus(backoff(attempts));
                    outboxStore.markRetry(message.id(), error, nextRetryAt, dispatchAt);
                    log.warn("消息投递失败，第 {} 次重试预计 {}：messageId={}, topic={}, error={}",
                            attempts, nextRetryAt, message.messageId(), message.topic(), error);
                    retried++;
                }
            }
        }
        if (sent + retried + dead > 0) {
            log.info("本地消息投递完成：claim={}, sent={}, retried={}, dead={}",
                    messages.size(), sent, retried, dead);
        }
        return new DispatchResult(messages.size(), sent, retried, dead);
    }

    /**
     * 指数退避：initial × 2^(attempts-1)，不超过 maxBackoff。
     */
    Duration backoff(int attempts) {
        Duration initial = properties.getInitialBackoff();
        Duration max = properties.getMaxBackoff();
        long millis = initial.toMillis();
        for (int i = 1; i < attempts && millis < max.toMillis(); i++) {
            millis = Math.min(millis * 2, max.toMillis());
        }
        return Duration.ofMillis(Math.min(millis, max.toMillis()));
    }

    private static String truncate(String error) {
        if (error == null) {
            return null;
        }
        return error.length() <= MAX_ERROR_LENGTH ? error : error.substring(0, MAX_ERROR_LENGTH);
    }
}
