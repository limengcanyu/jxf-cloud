package com.spring.cloud.point.service.consumer;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.listener.DefaultErrorHandler;
import org.springframework.util.backoff.FixedBackOff;

/**
 * 入账失败的重试策略：间隔 1 秒重试 3 次，仍失败则记日志跳过。
 *
 * <p>失败方向是「少加一笔」而不是「多加一笔」：流水没写进去，余额也没动，重放时不会错账。
 */
@Configuration(proxyBeanMethods = false)
public class KafkaConsumerConfiguration {

    @Bean
    public DefaultErrorHandler kafkaErrorHandler() {
        return new DefaultErrorHandler(new FixedBackOff(1000L, 3L));
    }
}
