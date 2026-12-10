package com.spring.cloud.common.message.consumer;

import lombok.extern.slf4j.Slf4j;

/**
 * 消费侧入口：先占去重标记，再跑业务；业务抛异常时撤销标记并把异常抛给 MQ 客户端去重投。
 */
@Slf4j
public class ReliableMessageConsumer {

    private final MessageDeduplicator deduplicator;

    public ReliableMessageConsumer(MessageDeduplicator deduplicator) {
        this.deduplicator = deduplicator;
    }

    /**
     * 返回 false 表示这条消息之前已经处理过，handler 没有执行。
     */
    public boolean consumeOnce(String consumer, String messageId, Runnable handler) {
        if (!deduplicator.markConsumed(consumer, messageId)) {
            log.info("重复消息已忽略：consumer={}, messageId={}", consumer, messageId);
            return false;
        }
        try {
            handler.run();
            return true;
        } catch (RuntimeException e) {
            deduplicator.remove(consumer, messageId);
            throw e;
        }
    }
}
