package com.spring.cloud.order.service.archive;

import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * 归档默认关闭（{@code athena.order.request-archive.enabled=true} 才装配）：
 * 它会删掉幂等键，删早了会让迟到的重发再下一单，必须显式打开。
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(prefix = "athena.order.request-archive", name = "enabled", havingValue = "true")
@EnableConfigurationProperties(OrderRequestArchiveProperties.class)
public class OrderRequestArchiveConfiguration {

    @Bean
    public OrderRequestArchiveMetrics orderRequestArchiveMetrics(MeterRegistry meterRegistry) {
        return new OrderRequestArchiveMetrics(meterRegistry);
    }

    @Bean
    public OrderRequestArchiver orderRequestArchiver(JdbcTemplate jdbcTemplate,
                                                     OrderRequestArchiveProperties properties,
                                                     OrderRequestArchiveMetrics metrics) {
        return new OrderRequestArchiver(jdbcTemplate, properties.getBatchSize(), properties.getMaxBatches(),
                metrics);
    }

    @Bean
    public OrderRequestArchiveScheduler orderRequestArchiveScheduler(OrderRequestArchiver archiver,
                                                                     OrderRequestArchiveMetrics metrics,
                                                                     OrderRequestArchiveProperties properties) {
        return new OrderRequestArchiveScheduler(archiver, metrics, properties.getRetention(),
                properties.getInterval());
    }
}
