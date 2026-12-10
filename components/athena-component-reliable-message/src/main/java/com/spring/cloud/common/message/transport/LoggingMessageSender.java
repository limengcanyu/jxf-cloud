package com.spring.cloud.common.message.transport;

import com.spring.cloud.common.message.model.OutboxMessage;
import lombok.extern.slf4j.Slf4j;

/**
 * 默认投递实现：只写日志，用于组件刚接入、尚未绑定 MQ 的服务。
 * <p>
 * 它让链路可以立即跑通（消息会从 PENDING 走到 SENT），但同时说明消息并未真正离开本进程，
 * 生产环境必须用服务自己的实现覆盖它。
 */
@Slf4j
public class LoggingMessageSender implements MessageSender {

    @Override
    public void send(OutboxMessage message) {
        log.warn("未配置 MessageSender，消息仅记录不投递：topic={}, messageId={}, payload={}",
                message.topic(), message.messageId(), message.payload());
    }
}
