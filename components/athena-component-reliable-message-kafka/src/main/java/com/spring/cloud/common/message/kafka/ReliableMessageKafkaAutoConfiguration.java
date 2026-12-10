package com.spring.cloud.common.message.kafka;

import com.spring.cloud.common.message.config.ReliableMessageAutoConfiguration;
import com.spring.cloud.common.message.transport.MessageSender;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.kafka.core.KafkaTemplate;

/**
 * 发送侧装配：把 outbox 的默认日志投递换成 Kafka。
 * <p>
 * 必须跑在 core 的 {@link ReliableMessageAutoConfiguration} 之前。两边都用
 * {@code @ConditionalOnMissingBean(MessageSender.class)}，谁先注册谁生效；排在后面就只能拿到
 * {@code LoggingMessageSender}，消息永远发不出去。同时要排在 Boot 的 Kafka 自动配置之后，否则
 * 判断 {@code KafkaTemplate} 是否存在时它还没注册。
 */
@AutoConfiguration(before = ReliableMessageAutoConfiguration.class,
        afterName = "org.springframework.boot.kafka.autoconfigure.KafkaAutoConfiguration")
@ConditionalOnClass(KafkaTemplate.class)
@ConditionalOnProperty(prefix = "athena.reliable-message.kafka", name = "enabled", havingValue = "true",
        matchIfMissing = true)
@EnableConfigurationProperties(ReliableMessageKafkaProperties.class)
public class ReliableMessageKafkaAutoConfiguration {

    @Bean
    @ConditionalOnBean(KafkaTemplate.class)
    @ConditionalOnMissingBean(MessageSender.class)
    public KafkaMessageSender kafkaMessageSender(KafkaTemplate<Object, Object> kafkaTemplate,
                                                 ReliableMessageKafkaProperties properties) {
        return new KafkaMessageSender(kafkaTemplate, properties.getSendTimeout());
    }
}
