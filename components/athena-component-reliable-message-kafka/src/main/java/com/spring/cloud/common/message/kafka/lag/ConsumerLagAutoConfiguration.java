package com.spring.cloud.common.message.kafka.lag;

import io.micrometer.core.instrument.MeterRegistry;
import org.apache.kafka.clients.admin.AdminClient;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.core.env.Environment;
import org.springframework.util.StringUtils;

import java.util.List;

/**
 * lag 采集装配：默认关闭，{@code athena.reliable-message.kafka.lag.enabled=true} 时生效。
 *
 * <p>开关、{@code AdminClient}、{@code MeterRegistry} 缺一个就不装配——采集本身要靠 micrometer 才有意义。</p>
 */
@AutoConfiguration(afterName = {
        "org.springframework.boot.micrometer.metrics.autoconfigure.MetricsAutoConfiguration",
        "org.springframework.boot.micrometer.metrics.autoconfigure.export.simple.SimpleMetricsExportAutoConfiguration"})
@ConditionalOnClass({AdminClient.class, MeterRegistry.class})
@ConditionalOnBean(MeterRegistry.class)
@ConditionalOnProperty(prefix = "athena.reliable-message.kafka.lag", name = "enabled", havingValue = "true")
@EnableConfigurationProperties(ConsumerLagProperties.class)
public class ConsumerLagAutoConfiguration {

    @Bean
    @ConditionalOnMissingBean
    public ConsumerLagCollector consumerLagCollector(ConsumerLagProperties properties, Environment environment) {
        String bootstrapServers = properties.getBootstrapServers();
        if (!StringUtils.hasText(bootstrapServers)) {
            bootstrapServers = environment.getProperty("spring.kafka.bootstrap-servers", "localhost:9092");
        }
        return new ConsumerLagCollector(bootstrapServers);
    }

    @Bean
    @ConditionalOnMissingBean
    public ConsumerLagMetrics consumerLagMetrics(MeterRegistry meterRegistry) {
        return new ConsumerLagMetrics(meterRegistry);
    }

    @Bean
    @ConditionalOnMissingBean
    public ConsumerLagMonitor consumerLagMonitor(ConsumerLagProperties properties, ConsumerLagCollector collector,
                                                 ConsumerLagMetrics metrics, Environment environment) {
        return new ConsumerLagMonitor(properties, collector, metrics, resolveGroupIds(properties, environment));
    }

    private List<String> resolveGroupIds(ConsumerLagProperties properties, Environment environment) {
        if (!properties.getGroupIds().isEmpty()) {
            return properties.getGroupIds();
        }
        String groupId = environment.getProperty("spring.kafka.consumer.group-id");
        return StringUtils.hasText(groupId) ? List.of(groupId) : List.of();
    }
}
