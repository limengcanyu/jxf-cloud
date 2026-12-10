package com.spring.cloud.alert.service.consumer;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.listener.DefaultErrorHandler;
import org.springframework.util.backoff.FixedBackOff;

/**
 * 通知类消息的重试策略：间隔 1 秒重试 3 次，仍失败则记日志跳过。
 *
 * <p>Spring Kafka 默认是 9 次，对「晚到就失去意义」的通知不值得重试这么久；也不进死信队列，
 * 通知类事件没人回放，真需要补偿时再单独做。
 */
@Configuration(proxyBeanMethods = false)
public class KafkaConsumerConfiguration {

    @Bean
    public DefaultErrorHandler kafkaErrorHandler() {
        return new DefaultErrorHandler(new FixedBackOff(1000L, 3L));
    }
}
