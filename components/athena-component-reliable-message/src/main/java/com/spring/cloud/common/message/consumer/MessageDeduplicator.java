package com.spring.cloud.common.message.consumer;

/**
 * 消费去重 SPI：以 {@code (consumer, messageId)} 为唯一键，重复消息必须被挡住。
 */
public interface MessageDeduplicator {

    /**
     * 标记已消费：首次返回 true，重复返回 false。
     */
    boolean markConsumed(String consumer, String messageId);

    /**
     * 撤销标记：业务处理失败时调用，让下一次重投能真正重跑。
     */
    void remove(String consumer, String messageId);
}
