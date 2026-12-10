package com.spring.cloud.common.message.transport;

import com.spring.cloud.common.message.model.OutboxMessage;

/**
 * 投递 SPI：真正把消息送到 MQ / HTTP 端点的动作由服务侧实现。
 * <p>
 * 实现只管「送出去」，抛异常即视为失败，重试与死信由投递器决定。
 */
@FunctionalInterface
public interface MessageSender {

    /**
     * 投递一条消息，失败必须抛异常。
     */
    void send(OutboxMessage message);
}
