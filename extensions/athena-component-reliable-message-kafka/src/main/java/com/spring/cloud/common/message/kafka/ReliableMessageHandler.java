package com.spring.cloud.common.message.kafka;

/**
 * 业务处理函数：只关心「这条消息要干什么」，去重与异常传播由 {@link ReliableKafkaListener} 负责。
 */
@FunctionalInterface
public interface ReliableMessageHandler {

    /**
     * 处理一条消息，失败直接抛异常即可，监听器会撤销去重标记并把异常交给 Kafka 重试。
     */
    void handle(String topic, String payload);
}
