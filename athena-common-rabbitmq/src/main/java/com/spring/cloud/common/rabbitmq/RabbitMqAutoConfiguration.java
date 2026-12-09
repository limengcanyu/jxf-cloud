package com.spring.cloud.common.rabbitmq;

import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.context.annotation.Import;

@AutoConfiguration
@ConditionalOnClass(RabbitTemplate.class)
@Import({ReceiveMessageService.class, SendMessageService.class})
public class RabbitMqAutoConfiguration {
}
