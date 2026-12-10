package com.spring.cloud.common.message.kafka;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;

/**
 * Kafka 桥接配置，前缀 {@code athena.reliable-message.kafka}。
 */
@ConfigurationProperties(prefix = "athena.reliable-message.kafka")
public class ReliableMessageKafkaProperties {

    /**
     * 是否装配 Kafka 桥接；服务里已有自定义 {@code MessageSender} 时桥接不会顶替它。
     */
    private boolean enabled = true;

    /**
     * 等 broker ack 的上限。必须小于 {@code athena.reliable-message.lock-timeout}（默认 60s），
     * 否则 SENDING 状态会被其它实例当成僵死任务回收，出现重复投递。
     */
    private Duration sendTimeout = Duration.ofSeconds(5);

    /**
     * 消费方标识前缀，默认取 {@code spring.application.name}；最终去重键是「前缀:handler 名」。
     */
    private String consumerId;

    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public Duration getSendTimeout() {
        return sendTimeout;
    }

    public void setSendTimeout(Duration sendTimeout) {
        this.sendTimeout = sendTimeout;
    }

    public String getConsumerId() {
        return consumerId;
    }

    public void setConsumerId(String consumerId) {
        this.consumerId = consumerId;
    }
}
