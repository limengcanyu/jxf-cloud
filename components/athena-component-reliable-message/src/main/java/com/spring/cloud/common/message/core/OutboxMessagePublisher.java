package com.spring.cloud.common.message.core;

import com.spring.cloud.common.message.model.OutboxMessage;
import com.spring.cloud.common.message.store.OutboxStore;

import java.time.Instant;
import java.util.UUID;

/**
 * 事务内写 outbox 的入口。
 * <p>
 * 在 {@code @Transactional} 的业务方法里调用时，INSERT 与业务写库共用同一个本地事务：
 * 业务回滚则消息一起消失，业务提交则消息一定在表里等着被投递。
 */
public class OutboxMessagePublisher {

    private final OutboxStore outboxStore;

    public OutboxMessagePublisher(OutboxStore outboxStore) {
        this.outboxStore = outboxStore;
    }

    /**
     * 发布一条消息，messageId 随机生成。
     */
    public String publish(String topic, String payload) {
        return publish(UUID.randomUUID().toString(), topic, payload);
    }

    /**
     * 用业务主键拼出 messageId 发布，重复提交会被 uk_message_id 挡住，天然防重。
     */
    public String publish(String messageId, String topic, String payload) {
        Instant now = Instant.now();
        outboxStore.save(OutboxMessage.builder()
                .messageId(messageId)
                .topic(topic)
                .payload(payload)
                .nextRetryAt(now)
                .createdAt(now)
                .build());
        return messageId;
    }
}
