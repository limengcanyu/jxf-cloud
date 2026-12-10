package com.spring.cloud.common.message.kafka;

import com.spring.cloud.common.message.config.ReliableMessageAutoConfiguration;
import com.spring.cloud.common.message.consumer.ReliableMessageConsumer;
import com.spring.cloud.common.message.kafka.metrics.ConsumerMetricsRecorder;
import com.spring.cloud.common.message.kafka.metrics.MicrometerConsumerMetricsRecorder;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.util.StringUtils;

/**
 * 消费侧装配：提供 {@link ReliableKafkaListener} 模板。
 * <p>
 * 单独一个类是因为它依赖 core 装配出的 {@code ReliableMessageConsumer}，必须排在 core 之后；
 * 而发送侧为了抢在默认 {@code MessageSender} 前面，必须排在 core 之前。两者顺序相反，只能拆开。
 */
@AutoConfiguration(after = ReliableMessageAutoConfiguration.class)
@ConditionalOnClass(KafkaTemplate.class)
@ConditionalOnBean(ReliableMessageConsumer.class)
@ConditionalOnProperty(prefix = "athena.reliable-message.kafka", name = "enabled", havingValue = "true",
        matchIfMissing = true)
@EnableConfigurationProperties(ReliableMessageKafkaProperties.class)
public class ReliableMessageKafkaConsumerAutoConfiguration {

    /**
     * 消费标识缺省取 {@code spring.application.name}，业务侧再拼 handler 名组成去重键。
     */
    @Bean
    @ConditionalOnMissingBean
    public ReliableKafkaListener reliableKafkaListener(ReliableMessageConsumer reliableMessageConsumer,
                                                       ReliableMessageKafkaProperties properties,
                                                       Environment environment,
                                                       ObjectProvider<ConsumerMetricsRecorder> metrics) {
        String consumerId = properties.getConsumerId();
        if (!StringUtils.hasText(consumerId)) {
            consumerId = environment.getProperty("spring.application.name", "athena");
        }
        return new ReliableKafkaListener(reliableMessageConsumer, consumerId,
                metrics.getIfAvailable(() -> ConsumerMetricsRecorder.NOOP));
    }

    /**
     * micrometer 是 optional：装在 classpath 上才装配真实指标，否则监听器用 NOOP，不影响消费。
     */
    @Configuration(proxyBeanMethods = false)
    @ConditionalOnClass(MeterRegistry.class)
    static class MetricsConfiguration {

        @Bean
        @ConditionalOnMissingBean
        public ConsumerMetricsRecorder consumerMetricsRecorder(ObjectProvider<MeterRegistry> meterRegistry) {
            MeterRegistry registry = meterRegistry.getIfAvailable();
            return registry == null ? ConsumerMetricsRecorder.NOOP : new MicrometerConsumerMetricsRecorder(registry);
        }
    }
}
